(ns dev.arkaitz.web-base
  "Public entry point of web-base: the handler that wires the base together and
  the server lifecycle. A library the host calls; it never calls the host back
  except through the functions the host hands it (SPEC §3).

  The wiring convention IS the product, so here it is, outermost first:

    request-id → security headers → proxy (opt-in) → body limit
    → [/wb/ assets → sessionless routes → host static → ] error boundary → session → subject
    → charset 415 → escape 400 → params → NUL 400 → i18n → declared-length 413 → multipart (declared routes only)
    → csrf
    → ring-handler
        router, per matched route: error → gate → render → coercion → guard → handler
        default handler: 404 / 405 / nil-handler 500

  Static assets answer before the session: a stylesheet fetch must not mint a
  session cookie, and a cookie on an asset defeats shared caches. They still
  carry the request id and the security headers. So do the host's `:sessionless`
  routes — a health probe, a webhook — which read no session and write none, whatever
  cookie arrives. The body limit sits outside all of them, so nothing reads more than
  it allows; a body whose declared length is past it is never read, and outside a
  sessionless path or an asset it goes on empty, to be answered with the host's error
  page just inside i18n and outside multipart and csrf (since 0.23.0). Multipart sits
  outside csrf because the token is one of its fields, and inside i18n so a refused
  upload's page speaks the negotiated language. Session sits
  just outside subject (the subject function reads the session), and subject outside
  everything after it, so a `:locale-fn` can read the subject and a refused request's
  page knows who asked (since 0.17.0); session sits outside csrf (the token lives
  in the session); params sits outside csrf because the token may arrive as a
  form field; the charset 415 sits just outside params, because params decodes the
  body and the query in the charset the request names, and threw on one the JVM lacks
  or dropped what it could not decode (since 0.32.3, the query since 0.32.4); the NUL
  400 sits just inside params, whose decoding it judges (since 0.37.0);
  i18n sits outside csrf so a refused request's error page speaks
  the negotiated language. Error sits outside gate and render inside the
  router: a predicate or a layout may throw, and a refusal is an error datum.
  The default handler runs outside router middleware, so the request id, the
  session and the security headers reach it from the outer stack while errors
  render on their own."
  (:require [dev.arkaitz.web-base.assets :as assets]
            [dev.arkaitz.web-base.error :as error]
            [dev.arkaitz.web-base.gate :as gate]
            [dev.arkaitz.web-base.htmx :as htmx]
            [dev.arkaitz.web-base.i18n :as i18n]
            [dev.arkaitz.web-base.log :as log]
            [dev.arkaitz.web-base.paths :as paths]
            [dev.arkaitz.web-base.plugin :as plugin]
            [dev.arkaitz.web-base.render :as render]
            [dev.arkaitz.web-base.response :as response]
            [dev.arkaitz.web-base.security :as security]
            [dev.arkaitz.web-base.server :as server]
            [dev.arkaitz.web-base.session :as session]
            [dev.arkaitz.web-base.shell :as shell]
            [dev.arkaitz.web-base.svg :as svg]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.tools.logging :as tools-log]
            [reitit.core :as r]
            [reitit.impl :as impl]
            [reitit.ring :as ring]
            [reitit.ring.coercion :as coercion]
            [ring.util.codec :as codec]
            [ring.util.mime-type :as mime]
            [ring.middleware.not-modified :as not-modified]
            [ring.middleware.multipart-params :as multipart]
            [ring.middleware.params :as params]
            [ring.util.request :as req])
  (:import [java.io File]
           [java.time Instant]
           [java.time.format DateTimeFormatter]
           [java.util Locale]
           [org.apache.commons.fileupload2.core FileUploadByteCountLimitException FileUploadException]))

(def subject-present?
  "The stock gate predicate."
  gate/subject-present?)

(defn rerender
  "The page at `path` rendered again for the request a handler is answering, with
  `form` — whatever the host's view reads, typically `{:values … :errors …}` — under
  `:wb/form`, and status 422 when the page renders as an ordinary 200.

  For a classic form that failed validation: the POST handler validates, and on
  failure answers `(rerender request \"/things\" {:values v :errors e})`, so the
  person gets the page they were on with what they typed and why it was refused —
  without a redirect that loses both, and without the POST handler rebuilding the
  page it does not own. The page's own `:get` handler runs, compiled as the router
  compiled it: its gate, coercion, guard and layouts apply as for any GET of that path. The
  request keeps its session, subject, locale and CSRF token; its form, body and
  parameters are dropped, and `path`'s own path and query parameters take their
  place. Views read `(:wb/form request)`, whose shape is the host's.

  A response the page answers with a redirect, an `HX-Redirect` or any status other
  than 200 is returned as it is.

  On an htmx request the page renders as any GET does under htmx: its content without
  its layouts, which lands inside whatever the form targeted. A form that swaps only
  itself, and still works without JavaScript, answers through `refuse-form` instead.

  Throws when `path` has no `:get` route, and when the request already carries
  `:wb/form` — a page that re-rendered into itself would never stop. Not a validation
  helper: the base still knows no schema (SPEC §7).

  **`path` is the host's own route, never input from the request.** Whatever GET it
  names runs as a side effect of this POST, as the caller — a logout, a link's
  redemption — so a path taken from a form field would let whoever submits it choose
  which."
  [request path form]
  (when (contains? request :wb/form)
    (throw (ex-info (str "web-base: rerender: " path " was reached from a rerender already")
                    {:path path})))
  (let [[uri qs] (str/split (str path) #"\?" 2)
        match    (some-> (::r/router request) (r/match-by-path uri))
        handler  (get-in match [:result :get :handler])]
    (when-not handler
      (throw (ex-info (str "web-base: rerender: no GET route for " path) {:path path})))
    (let [query    (if qs (codec/form-decode qs "UTF-8") {})
          query    (if (map? query) query {})
          response (handler (-> request
                                (dissoc :form-params :multipart-params :body :body-params :parameters
                                        :query-string :path-info)
                                (assoc :request-method :get
                                       :uri uri
                                       :query-params query
                                       :params query
                                       :path-params (:path-params match)
                                       ::r/match match
                                       :wb/form form)
                                (cond-> qs (assoc :query-string qs))))]
      (if (and (= 200 (:status response))
               (not (contains? (:headers response) "HX-Redirect")))
        (assoc response :status 422)
        response))))

(defn refuse-form
  "The answer to a form the host refused, for a page that works with and without
  JavaScript: an htmx swap gets `fragment` — the form with its errors, drawn by the
  handler — as a 422 (`response/unprocessable`), and a navigation gets the page at
  `path` rendered again with `form` under `:wb/form` (`rerender`, whose rules apply,
  `path` never taken from the request among them).

    (if-let [errors (validate values)]
      (wb/refuse-form request \"/things\" {:values values :errors errors}
                      (thing-form request values errors))
      (wb/form-done request \"/things\" (thing-row saved)))"
  [request path form fragment]
  (if (htmx/partial-request? request)
    (response/unprocessable fragment)
    (rerender request path form)))

(defn form-done
  "The answer to a form the host accepted, for a page that works with and without
  JavaScript: an htmx swap gets `fragment` with a 200, and a navigation a 303 to
  `location` (`response/see-other`), so a reload never posts twice."
  [request location fragment]
  (if (htmx/partial-request? request)
    (response/ok fragment)
    (response/see-other location)))

(defn- require-key! [config k]
  (when (nil? (get config k))
    (throw (ex-info (str "web-base: config needs " k) {:config-key [k]}))))

(def ^:private owned-keys
  "The keys of every map inside the config that the base reads, by path. The top level
  stays open — its unknown keys are the host's — but inside these a key nobody reads is
  a setting the host believes is in force: `:hts` for `:hsts` would otherwise serve
  without HSTS and say nothing. `:static` is reitit 0.10's `create-resource-handler`
  options. `:session`'s `:cookie-attrs` is Ring's, which refuses an unknown attribute on
  its own, at the first cookie it writes."
  {[:session]         #{:key :store :cookie-attrs :cookie-name :renew}
   [:session :renew]  #{:every-ms :absolute-ms}
   [:security]        #{:frame-options :csp :hsts :proxy-hops}
   [:security :hsts]  #{:max-age :include-subdomains?}
   [:i18n]            #{:dict :default-locale :locale-fn :locales}
   ;; `:paths` too: reitit reads it though its docstring does not list it.
   [:static]          #{:parameter :root :path :loader :index-files :index-redirect?
                        :canonicalize-uris? :not-found-handler :mime-types :allow-symlinks? :paths}})

(defn- refuse-unknown-keys!
  "Sorted by printed form so keys of mixed types cannot make the refusal throw."
  [config]
  (doseq [[path allowed] owned-keys
          :let [m (get-in config path)]
          :when (map? m)]
    (when-let [unknown (not-empty (sort-by pr-str (remove allowed (keys m))))]
      (throw (ex-info (str "web-base: unknown key" (when (next unknown) "s") " " (pr-str (vec unknown))
                           " in " (pr-str path) " — it takes " (pr-str (vec (sort allowed))))
                      {:config-key (conj path (first unknown))})))))

(def ^:private base-asset-options assets/base-root)

(defn- guarded-renderer
  "The host's `:render-error` as the base can trust it: a renderer that throws, or answers
  nil, is logged and answered with the base's bare page — it runs outside the outer error
  boundary, where nothing is left to catch it, and a nil would hand the request to the
  session this mount exists to avoid."
  [render-error bare-error]
  (fn [datum request]
    (let [answer (try (render-error datum request)
                      (catch Throwable t
                        (tools-log/error t "sessionless :render-error threw" {:request-id (:wb/request-id request)
                                                                             :uri        (log/path-of request)})
                        ::threw))]
      (cond
        (= ::threw answer) (bare-error datum request)
        (nil? answer)      (do (tools-log/error "sessionless :render-error answered nil" {:request-id (:wb/request-id request)
                                                                                           :uri        (log/path-of request)})
                               (bare-error datum request))
        :else              answer))))

(defn- sessionless-entry
  "A `:sessionless` value as one shape: a function or var is `{:handler it}`, and a
  `:render-error` the host gave is guarded."
  [v bare-error]
  (let [entry (if (map? v) v {:handler v})]
    (cond-> entry
      (:render-error entry) (update :render-error guarded-renderer bare-error))))

(defn- sessionless-finder
  "`(fn [uri] path)`: the `:sessionless` path that answers `uri` — the exact path, else
  the longest prefix ending in `/` under which it falls — or nil."
  [routes]
  (let [prefixes (sort-by (comp - count) (filter #(str/ends-with? % "/") (keys routes)))]
    (fn [uri]
      (if (contains? routes uri)
        uri
        (some #(when (str/starts-with? uri %) %) prefixes)))))

(defn- sessionless-renderer
  "`(fn [datum request] response)` for a request: the error renderer of the sessionless
  path that answers it, when that path declared one, else `render-error`. What the body
  limit refuses before any handler runs is rendered by it too, so an API mounted under
  a prefix answers its 413 in its own format."
  [routes render-error]
  (let [find      (sessionless-finder routes)
        renderers (update-vals routes #(:render-error (sessionless-entry % render-error)))]
    (fn [datum request]
      ((or (some-> (find (:uri request)) renderers) render-error) datum request))))

(defn- sessionless-handler
  "The host's `:sessionless` routes, any method, each inside the base's error middleware
  so a throw renders an error rather than reaching the server — with the route's own
  `:render-error` when it declares one (since 0.17.0), the base's bare page otherwise. A
  path ending in `/` answers everything under it — an API mounted beside the pages — and
  an exact path wins over it, the longest such prefix over a shorter one. A nil answer is
  a 500 too, logged: falling through to the next handler would hand the request to the
  session this mount exists to avoid."
  [routes render-error]
  (when (seq routes)
    (let [find     (sessionless-finder routes)
          handlers (update-vals routes
                                (fn [v]
                                  (let [{:keys [handler] :as entry} (sessionless-entry v render-error)
                                        render (or (:render-error entry) render-error)]
                                    [((:wrap (error/middleware render)) handler) render])))]
      (fn [request]
        (when-let [[h render] (some->> (find (:uri request)) (get handlers))]
          (or (h request)
              (do (tools-log/error "sessionless handler returned nil" {:request-id (:wb/request-id request)
                                                                :uri        (log/path-of request)})
                  (render {:status 500} request))))))))

(defn- handler-like? [x] (or (fn? x) (var? x)))

(defn- validate-sessionless! [routes]
  (when (some? routes)
    (when-not (and (map? routes)
                   (every? #(and (string? %) (str/starts-with? % "/") (not= "/" %) (not (str/starts-with? % "/wb/")))
                           (keys routes))
                   (every? #(or (handler-like? %)
                                (and (map? %)
                                     (handler-like? (:handler %))
                                     (every? #{:handler :render-error} (keys %))
                                     (or (nil? (:render-error %)) (handler-like? (:render-error %)))))
                           (vals routes)))
      (throw (ex-info (str "web-base: config :sessionless must be a map of path to handler — a function, or"
                           " {:handler f :render-error g} — each path starting with / and none under /wb/,"
                           " which is the base's, nor / itself, which would take every page away from the session")
                      {:config-key [:sessionless]})))))

(defn- covers?
  "Whether the sessionless `prefix` answers some path the route `template` matches,
  beyond the prefix itself, which `refuse-shadowing!` has already put to the router:
  segment by segment, a segment holding a parameter anywhere — `:org`, `{org}`,
  `acme-{id}`, `{ns/id}`, whose slash is no boundary — matching any segment. A
  catch-all, always last, needs no case of its own: a prefix that reaches it is a path
  the router matches, and one that stops short covers it as the route's remaining
  segments do. Over-matching only refuses at construction; missing one would open a
  gated page."
  [prefix template]
  (let [wild?    #(or (str/includes? % ":") (str/includes? % "{"))
        segments #(rest (str/split % #"/"))]
    ;; Only the template's braces are a parameter's: the prefix is a literal path, and
    ;; collapsing a `{` in it would misalign its segments.
    (loop [[p & ps :as pre] (segments prefix)
           [t & ts :as tem] (segments (str/replace template #"\{[^}]*\}" "{}"))]
      (cond (empty? pre) (boolean (seq tem))
            (empty? tem) false
            (or (= p t) (wild? t)) (recur ps ts)
            :else false))))

(defn- refuse-shadowing!
  "A sessionless path the router also matches — or a sessionless prefix that covers one
  of the router's routes — would serve that route with no gate, no subject, no session
  and no CSRF: silently, and a gated page would be open. Refused at construction, naming
  the path."
  [router routes]
  (when-let [taken (first (sort (filter (fn [path]
                                          (or (r/match-by-path router path)
                                              (and (str/ends-with? path "/")
                                                   (some #(covers? path %) (map first (r/routes router))))))
                                        (keys routes))))]
    (throw (ex-info (str "web-base: config :sessionless path " taken " is also one of :routes;"
                         " it would be served without the route's gate, session or CSRF")
                    {:config-key [:sessionless taken]}))))

(defn- logged-path
  "What the access line shows for a request's path: the matched route's template for a
  route whose data says `:wb/log-path :template` — a path that carries a secret, such
  as a sign-in token — and the `:uri` otherwise. Matched here, against the router, so
  the answer does not depend on any inner layer having run. Any other value, or the key
  on one method's data where a match cannot see it, is refused naming the route.

  A path that matches no route has no template. When it starts with the static part of a
  marked route's template — `/login/redeem/` for `/login/redeem/:token` — it logs as
  that part and `…` (since 0.17.0): a mistyped or truncated link to a marked route, a
  trailing slash, a segment a scanner appended, carries the secret all the same. A
  marked route whose template starts with its parameter (`/:token`) makes every request
  that matches no route — whatever answers it, a sessionless one included — log as `/…`.
  Anything else that matches nothing logs as it came; so does a prefix spelt in other
  case or with an encoded slash, which no route would answer either."
  [router]
  (doseq [[path data] (r/routes router)]
    (when-not (contains? #{nil :template} (:wb/log-path data))
      (throw (ex-info (str "web-base: route " path " has :wb/log-path " (pr-str (:wb/log-path data))
                           "; the only value is :template")
                      {:config-key [:routes path :wb/log-path]})))
    (doseq [[method method-data] (select-keys data ring/http-methods)
            :when (and (map? method-data) (contains? method-data :wb/log-path))]
      (throw (ex-info (str "web-base: route " path " sets :wb/log-path under " method
                           "; put it on the route's own data, where it covers every method")
                      {:config-key [:routes path method :wb/log-path]}))))
  (let [prefixes (->> (r/routes router)
                      (keep (fn [[template data]]
                              (when (= :template (:wb/log-path data))
                                ;; The earliest parameter, whichever its spelling: the
                                ;; first spelling found could sit after another.
                                (when-let [cut (some->> [":" "*" "{"] (keep #(str/index-of template %)) seq (apply min))]
                                  (subs template 0 cut)))))
                      distinct
                      (sort-by count >))]
    (fn [request]
      (let [uri   (:uri request)
            ;; A parameter segment is decoded by the match itself, and this runs before
            ;; any guard: a path it cannot decode matches nothing, so a marked route's
            ;; secret still logs behind its prefix and the request reaches the 400.
            match (try (r/match-by-path router uri)
                       (catch IllegalArgumentException _ nil))]
        (cond
          (= :template (get-in match [:data :wb/log-path])) (:template match)
          match                                             uri
          :else (if-let [prefix (some #(when (str/starts-with? (str uri) %) %) prefixes)]
                  (str prefix "…")
                  uri))))))

(defn- file-part?
  "Whether a multipart part sent under `filename` carries a file: it has a name, which the
  part a browser sends for a file input left empty does not. What `uploads` answers and
  what `:max-files` counts."
  [filename]
  (not (str/blank? filename)))

(defn- file-too-large?
  "Whether `e` is the parser's refusal of a file past `:max-file-size`. The parser applies
  that bound to every part, so a text field past it is refused the same way, and is no
  file too large."
  [^Throwable e]
  (some #(and (instance? FileUploadByteCountLimitException %)
              (file-part? (.getFileName ^FileUploadByteCountLimitException %)))
        (take-while some? (iterate #(.getCause ^Throwable %) e))))

(defn- too-large!
  "The 413 a refused upload is answered with, naming under `:wb/limit` the bound that
  fired, so the page can tell the person which one to fix: `:file-size`, `:files`, or
  `:body` for the body's own limit, which `error` renders from the body's failure. A
  part the parser refused for any other reason — a malformed body, a text field past
  `:max-file-size` — stays a bare 413."
  [^Throwable e]
  (cond
    (security/body-failure e)             (throw e)
    (= ::too-many-files (:type (ex-data e))) (error/throw! {:status 413 :wb/limit :files})
    (file-too-large? e)                   (error/throw! {:status 413 :wb/limit :file-size})
    :else                                 (error/throw! {:status 413})))

(def ^:private multipart-keys #{:max-file-size :max-files :max-body-bytes})

(defn- multipart-spec
  "`(fn [request] spec)`: the `:wb/multipart` spec of the route a `multipart/form-data`
  request is for, or nil. Only declared routes parse a multipart body — to disk, and
  before CSRF has judged the request, since the token is one of its fields — so an
  anonymous upload to any other path is never written anywhere. Each spec is checked at
  construction: `:max-file-size` required, `:max-files` and `:max-body-bytes` optional,
  positive, no other key, and never under one method, where a match would not see it.
  `:max-file-count`, which counted every part, is refused like any other (since 0.22.0). The body limit of a declared route is its `:max-body-bytes`, or its file size
  plus the base's own limit, for the fields beside the file."
  [router default-limit]
  (doseq [[path data] (r/routes router)
          :let [spec (:wb/multipart data)]]
    (when-not (or (nil? spec) (and (map? spec) (every? multipart-keys (keys spec)) (pos-int? (:max-file-size spec))
                   (every? #(or (nil? (get spec %)) (pos-int? (get spec %))) [:max-files :max-body-bytes])))
      (throw (ex-info (str "web-base: route " path " has :wb/multipart " (pr-str spec) "; it takes "
                           (pr-str (vec (sort multipart-keys))) ", positive numbers, :max-file-size required")
                      {:config-key [:routes path :wb/multipart]})))
    (doseq [[method method-data] (select-keys data ring/http-methods)
            :when (and (map? method-data) (contains? method-data :wb/multipart))]
      (throw (ex-info (str "web-base: route " path " sets :wb/multipart under " method
                           "; put it on the route's own data")
                      {:config-key [:routes path method :wb/multipart]}))))
  (fn [request]
    (when (= "multipart/form-data" (req/content-type request))
      (when-let [spec (get-in (r/match-by-path router (:uri request)) [:data :wb/multipart])]
        (update spec :max-body-bytes #(or % (+ (:max-file-size spec) default-limit)))))))

(defn- upload-file!
  "A new file, empty, in the JVM's temporary directory: where an upload is written."
  ^File []
  (File/createTempFile "wb-upload-" nil))

(defn- check-uploads-writable!
  "Refuses, when a route takes files, a temporary directory they could not be written to: it
  makes a file as an upload does, and writes a byte, since a full disk still makes empty
  ones. Without this the start and `/health` say nothing, and the first person to send a
  file is answered a 500."
  [router]
  (when-let [path (some (fn [[path data]] (when (:wb/multipart data) path)) (r/routes router))]
    (let [refuse! (fn [^Exception e]
                    (throw (ex-info (str "web-base: route " path " takes files (:wb/multipart) and the temporary directory, "
                                         (System/getProperty "java.io.tmpdir") ", cannot be written: " (ex-message e)
                                         ". Give the process one it can write, or name another with -Djava.io.tmpdir=<dir>")
                                    {:config-key [:routes path :wb/multipart]} e)))]
      (try
        (let [file (upload-file!)]
          (try (with-open [out (io/output-stream file)] (.write out 0))
               (finally (.delete file))))
        (catch java.io.IOException e (refuse! e))
        (catch SecurityException e (refuse! e))))))

(defn- request-store
  "A multipart store writing each file to a temporary file of its own, noted in
  `created` so the request can delete it when it ends. Ring's own store keeps them for
  an hour, and the parse runs before CSRF or any gate has judged the request, so an
  anonymous POST to a declared route would leave its upload on disk that long.

  A part with no file name — the one a browser sends for a file input left empty — is no
  file (`file-part?`) and is written nowhere: `uploads` leaves it out, and a body of
  thousands of them would otherwise be thousands of temporary files before CSRF runs.
  With `max-files`, the file past that many is refused before anything of it is written,
  so the disk holds at most `max-files` files of a request."
  [created max-files]
  (let [files (volatile! 0)]
    (fn [item]
      (if-not (file-part? (:filename item))
        (select-keys item [:filename :content-type])
        (do
          (when (and max-files (< max-files (vswap! files inc)))
            (throw (ex-info "web-base: more files than the route's :max-files" {:type ::too-many-files :max-files max-files})))
          (let [file (upload-file!)]
            (swap! created conj file)
            (io/copy (:stream item) file)
            (-> (select-keys item [:filename :content-type])
                (assoc :tempfile file :size (.length file)))))))))

(defn- delete-all! [created]
  (doseq [^File file @created]
    (when-not (or (.delete file) (not (.exists file)))
      (tools-log/warn "an uploaded temporary file could not be deleted" {:file (.getPath file)}))))

(defn- decodable-charset?
  "Whether the JVM decodes `charset`. An illegal name is one it cannot."
  [^String charset]
  (try (java.nio.charset.Charset/isSupported charset)
       (catch java.nio.charset.IllegalCharsetNameException _ false)))

(def ^:private header-alphabet
  "Every character a multipart body's boundaries and part headers are written in."
  "\r\n -:;=\"/._ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789")

(defn- ascii-compatible?
  "Whether `charset` reads a multipart body's boundaries and headers as ASCII does. The
  parser reads them in the request's charset, and one that does not — UTF-16, UTF-32,
  EBCDIC — never finds where a part's headers end, and threw an IllegalStateException
  (measured 2026-12-18, commons-fileupload2 through ring-core 1.15.5). Judged by decoding,
  as the parser reads: some charsets the JVM has only decode, and asking one to encode
  threw in turn."
  [^String charset]
  (= header-alphabet (String. (.getBytes ^String header-alphabet "US-ASCII") charset)))

(defn- holds-nul?
  "Whether a NUL character is anywhere in `x`: a string, or Ring's params — every name and
  value, a repeated field's each, and what a file part says of itself, never its content."
  [x]
  (boolean (some #(and (string? %) (str/includes? % "\u0000")) (tree-seq coll? seq x))))

(defn- wrap-multipart
  "Parses the multipart body of a request whose route declared `:wb/multipart`, with its
  limits, into `:multipart-params` and `:params`, where CSRF then reads its token. A file
  too large, too many files, or a body past the route's limit is the host's 413 page,
  its datum naming the bound under `:wb/limit`; a NUL
  in a field, or in a file's name or type, is the host's 400 page (since 0.37.0); a body
  the client broke off answers as the base's body limit does. Uploaded files live for
  the request: they are deleted once the response is returned, so a handler moves or
  copies what it keeps before answering, and never answers with the file itself."
  [handler spec-for render-error]
  (let [parse ((:wrap (error/middleware render-error))
               (fn [{::keys [spec created] :as request}]
                 (when-let [charset (req/character-encoding request)]
                   (when (and (decodable-charset? charset) (not (ascii-compatible? charset)))
                     (error/throw! {:status 415})))
                 (let [parsed
                       (try (multipart/multipart-params-request
                             (dissoc request ::spec ::created)
                             (assoc (select-keys spec [:max-file-size])
                                    :store (request-store created (:max-files spec))))
                            ;; A part past its size or anything the parser cannot read
                            ;; (FileUploadException), and the store's own count, thrown as
                            ;; ex-info. The body's own failures, read through this parse, keep
                            ;; their status.
                            (catch FileUploadException e (too-large! e))
                            (catch clojure.lang.ExceptionInfo e (too-large! e))
                            ;; Part headers that do not decode back to their line ends — a byte a
                            ;; multibyte charset (EUC-JP, Big5-HKSCS) reads together with the CR —
                            ;; are a body the parser cannot read, as a malformed one is (measured
                            ;; 2026-12-18; it was a 500).
                            (catch IllegalStateException e (too-large! e))
                            ;; A field decoded in a charset the JVM does not have — the
                            ;; header's, a part's own, or an html5 `_charset_` — is the
                            ;; client's 415, not a 500 (measured 2026-12-18).
                            (catch java.io.UnsupportedEncodingException _ (error/throw! {:status 415}))
                            (catch java.nio.charset.UnsupportedCharsetException _ (error/throw! {:status 415}))
                            (catch java.nio.charset.IllegalCharsetNameException _ (error/throw! {:status 415}))
                            ;; The parser refuses a file name no path can hold, and threw it as
                            ;; a 500 (measured 2026-12-26, commons-fileupload2 through ring-core
                            ;; 1.15.5). One with a NUL, or with half of a surrogate pair, is no
                            ;; file's anywhere: the client's 400. Any other is a name this
                            ;; server's locale cannot write, its own fault, and stays its 500.
                            (catch java.nio.file.InvalidPathException e
                              (if (or (holds-nul? (.getInput e))
                                      (not (.canEncode (.newEncoder java.nio.charset.StandardCharsets/UTF_8) (.getInput e))))
                                (error/throw! {:status 400})
                                (throw e))))]
                   (when (holds-nul? (:multipart-params parsed)) (error/throw! {:status 400}))
                   {::parsed parsed})))]
    (fn [request]
      (if-let [spec (spec-for request)]
        (let [created (atom [])]
          (try
            (let [answer (parse (assoc request ::spec spec ::created created))]
              (if-let [parsed (::parsed answer)]
                (handler parsed)
                answer))
            (finally (delete-all! created))))
        (handler request)))))

(defn- revalidated
  "`handler`'s answers marked `Cache-Control: no-cache` unless it set its own. With only
  `Last-Modified` a browser keeps an asset for a tenth of its age without asking, and
  served the previous deploy's stylesheet after one (seen 2026-11-05); `no-cache` makes
  every load ask, and `unchanged-exactly` answers 304 when nothing changed. From a jar,
  `Last-Modified` is the jar file's own time, so each deploy is a change."
  [handler]
  (fn [request]
    (when-let [response (handler request)]
      (if (some #(= "cache-control" (.toLowerCase (str %) Locale/ROOT)) (keys (:headers response)))
        response
        (assoc-in response [:headers "Cache-Control"] "no-cache")))))

(defn- unchanged-exactly
  "`handler`'s answer as a 304 only when the request's If-Modified-Since is the very date
  the answer carries, as nginx's `if_modified_since exact` does; any other date is the
  file. Ring's own `wrap-not-modified` also answers 304 to a later date, so redeploying the
  previous image — older files, older dates — left every returning browser on the newer
  ones. A 200 where a 304 would have done costs one download, never the wrong file."
  [handler]
  (fn [request]
    (when-let [response (handler request)]
      (let [since (get-in request [:headers "if-modified-since"])]
        (if (and since (= since (get-in response [:headers "Last-Modified"])))
          (not-modified/not-modified-response response request)
          response)))))

(def ^:private clamped-until
  "The last instant a clamping build writes: Nix and Jib set 1970, Buildpacks and zip
  1980-01-01. A real file's time is never this old."
  (Instant/parse "1980-01-02T00:00:00Z"))

(defn- dated
  "`handler`'s answers without a `Last-Modified` at or before `clamped-until`. Such a date
  says nothing about the bytes — every build writes the same one — and with it
  `unchanged-exactly` would keep a changed file for good; without it every load is the
  file. Do not clamp a jar's or an image's file times: a clamp to any other constant is
  a date this cannot tell from a real one."
  [handler]
  (fn [request]
    (when-let [response (handler request)]
      (let [date (get-in response [:headers "Last-Modified"])]
        (if (and date (not (.isAfter (Instant/from (.parse DateTimeFormatter/RFC_1123_DATE_TIME date)) clamped-until)))
          (update response :headers dissoc "Last-Modified")
          response)))))

(defn- refusing-unread
  "`asset`, except that its answer to a request whose declared body the limit refused
  is that refusal, rendered by `render`: an asset path never reaches the session layers
  the host's page is rendered inside, so it keeps the page it had before 0.23.0. The
  asset's own stream, never sent, is closed."
  [asset render]
  (fn [request]
    (when-let [response (asset request)]
      (if-let [datum (::security/declared-over request)]
        (do (when (instance? java.io.Closeable (:body response)) (.close ^java.io.Closeable (:body response)))
            (render datum request))
        response))))

(defn- coding-weights
  "The codings an `Accept-Encoding` value names, each with its weight, as RFC 9110 §12.5.3
  reads it: names compared case-insensitively, `q` from 0 to 1, a weight that does not parse
  counted as 0, so a malformed offer refuses rather than accepts."
  [header]
  (into {} (for [part (str/split (str header) #",")
                 :let [[coding & params] (map str/trim (str/split part #";"))
                       coding (.toLowerCase (str coding) Locale/ROOT)
                       q (some (fn [p] (when-let [[_ v] (re-matches #"(?i)q\s*=\s*(\S+)" p)] v)) params)
                       w (if q (or (parse-double q) 0.0) 1.0)]
                 :when (seq coding)]
             [coding (if (<= 0.0 w 1.0) w 0.0)])))

(defn- preferred-coding
  "Which of `available` (\"br\", \"gzip\") `header` accepts best, br first on equal weight;
  nil for none, the file as it is. `*` weighs every coding the header does not name."
  [header available]
  (when header
    (let [weights (coding-weights header)
          weight #(get weights % (get weights "*" 0.0))]
      (->> ["br" "gzip"] (filter available) (filter #(pos? (weight %)))
           (sort-by #(- (weight %))) first))))

(def ^:private variant-extension {"br" ".br" "gzip" ".gz"})

(defn- precompressed
  "`handler`, answering a file that has a precompressed sibling under the same root —
  `F.br`, `F.gz`, written by a build — with the one the request's `Accept-Encoding` takes
  best: its bytes, `Content-Encoding`, and the original's `Content-Type`. Every answer for
  such a file, the original's too, carries `Vary: Accept-Encoding`, so a shared cache keeps
  one per coding; a file without siblings is answered as before, with no `Vary`. A request
  that accepts neither gets the file itself, never a 406."
  [handler {:keys [path root]}]
  (fn [request]
    (let [uri  (:uri request)
          rel  (when (and path root (str/starts-with? uri path) (not (str/includes? uri "..")))
                 (str/replace (subs uri (count path)) #"^/" ""))
          here (fn [coding] (when (and rel (seq rel) (io/resource (str root "/" rel (variant-extension coding)))) coding))
          available (set (keep here ["br" "gzip"]))]
      (if (empty? available)
        (handler request)
        (let [coding (preferred-coding (get-in request [:headers "accept-encoding"]) available)
              answer (if coding
                       (some-> (handler (assoc request :uri (str uri (variant-extension coding))))
                               (assoc-in [:headers "Content-Encoding"] coding)
                               (assoc-in [:headers "Content-Type"] (or (mime/ext-mime-type uri) "application/octet-stream")))
                       (handler request))]
          (some-> answer (assoc-in [:headers "Vary"] "Accept-Encoding")))))))

(def ^:private immutable
  "A bundle's path names its bytes: another version is another path, so a browser keeps
  it a year and never asks."
  "public, max-age=31536000, immutable")

(def ^:private bundle-spelling
  "A path a resource handler may resolve to a bundle's file: its last segment a bundle's
  name in any case — a file system may not tell them apart — maybe followed by a slash,
  whatever segments come before it."
  #"(?i)/base-[0-9a-f]{8}\.(?:css|js)/?$")

(defn- bundles-only
  "`handler`, answering a bundle of the manifest — a path of `served` — `immutable` when it
  finds the file (a 200, or a 304 for it), and leaving any other path spelt like a bundle
  unanswered: a bundle a previous build left behind is not the one the manifest names. The
  path is read decoded, as the resource handler finds the file by it: `%2e` is a dot. A
  host's own file named like a bundle is therefore not served beside a manifest. Without
  a manifest, `handler` itself."
  [handler served]
  (if (empty? served)
    handler
    (fn [request]
      (let [uri (impl/url-decode (:uri request))]
        (cond (contains? served uri)    (let [response (handler request)]
                                          (cond-> response
                                            (#{200 304} (:status response)) (assoc-in [:headers "Cache-Control"] immutable)))
              (re-find bundle-spelling uri) nil
              :else                     (handler request))))))

(defn- asset-handler [options served render]
  (refusing-unread (revalidated (bundles-only (unchanged-exactly (dated (precompressed (ring/create-resource-handler options) options)))
                                               served))
                   render))

(defn- static-options
  "The host's `:static` as the base serves it — at `/` from `public` unless it says
  otherwise, reitit's own default root, spelt here so the manifest check reads the root
  the handler serves."
  [static]
  (merge {:path "/" :root "public"} static))

(defn- asset-roots
  "Every root the base serves files from, in the order it asks them."
  [assets static]
  (concat [base-asset-options] assets (when static [(static-options static)])))

(defn- check-static-readable!
  "A manifest is checked against the bytes the base reads from `:root`; a `:static` that
  finds its files through a `:loader` or `:paths` could serve others as `immutable`."
  [manifest static]
  (when-let [k (and (map? manifest) (seq manifest) (some #(when (contains? static %) %) [:loader :paths]))]
    (throw (ex-info (str "web-base: :asset-manifest cannot be checked against a :static with " k
                         " — the base reads the files of its :root")
                    {:config-key [:static k]}))))

(defn- resource-of
  "The classpath resource the base serves at `uri` from one of `roots`, or nil."
  [roots uri]
  (some (fn [{:keys [path root]}]
          (when (and (str/starts-with? uri path) (not (str/includes? uri "..")))
            (let [rel (str/replace (subs uri (count path)) #"^/" "")]
              (when (seq rel) (io/resource (str root "/" rel))))))
        roots))

(defn- refusing-undecodable
  "`handler`, answering 400 through `render` for a path the router and the resource
  handlers could not decode — an escape not followed by two hex digits — or that decodes
  to one with a NUL character (since 0.37.0), which no host can look up in PostgreSQL. Jetty
  refuses most of them before any handler runs, but not one after a `;`, so without this
  `/me;x=%zz` threw at the adapter (measured 2026-12-08, Jetty 12.1.8, every URI
  compliance). Decoded with the function that would have thrown, so the two cannot
  disagree."
  [handler render]
  (fn [request]
    (if (try (not (holds-nul? (impl/url-decode (:uri request))))
             (catch IllegalArgumentException _ false))
      (handler request)
      (render {:status 400} request))))

(defn- refusing-unknown-charset
  "`handler`, answering 415 through `render` for a request whose charset the JVM cannot
  decode and that carries an urlencoded body, or any non-empty query string under any
  content type — what Ring's params decode in that charset. On the body Ring threw, which the base
  answered as its own 500 and logged at ERROR with a stack (measured 2026-12-18, ring-core
  1.15.5); on the query it dropped every pair it could not decode and ran the route on
  what was left (measured 2026-12-19). The client's fault, now said as one. Judged by
  Ring's own predicates — `urlencoded-form?`, a body, `:query-string`,
  `character-encoding`. Any non-empty query string is refused whole, even one Ring happens
  to read or decodes nothing from (`?&`), since the charset it was sent in is unknown. A
  declared multipart body with such a query is this bare 415 too, before its own parse
  could answer the host's (since 0.32.4)."
  [handler render]
  (fn [request]
    (let [charset (req/character-encoding request)]
      (if (and charset
               (or (seq (:query-string request))
                   (and (req/urlencoded-form? request) (:body request)))
               (not (decodable-charset? charset)))
        (render {:status 415} request)
        (handler request)))))

(def ^:private malformed-escape
  "A `%` not followed by two hex digits: the escape Ring's form decoding cannot read."
  #"%(?![0-9A-Fa-f]{2})")

(defn- refusing-malformed-escapes
  "`handler`, answering 400 through `render` for a query string or an urlencoded body that
  holds an escape Ring cannot decode — `%zz`, `%4`, a `%` at the end. Ring's form decoding
  dropped every such pair without a word and ran the route on what was left (measured
  2026-12-19, ring-codec 1.3.0: `?a=%zz&b=x` reached it as `{\"b\" \"x\"}`). A token is
  dropped exactly when it holds such a `%`, and `&` and `=` are no hex digits, so matching
  the whole string finds exactly the requests that would lose a pair. Bytes that are no
  valid text in the charset are not this: Ring decodes them to U+FFFD, and they pass.

  The body is read here, in the charset Ring reads it in — the 415 before this has made
  sure the JVM has it — and handed on whole, as the same bytes, for params to read; it is
  bounded by the body limit, as Ring's read was, and a read that fails throws what Ring's
  would have (since 0.32.4)."
  [handler render]
  (fn [request]
    (let [refuse #(render {:status 400} request)
          query  (:query-string request)]
      (if (and query (re-find malformed-escape query))
        (refuse)
        (if (and (req/urlencoded-form? request) (:body request))
          (let [body           (.readAllBytes ^java.io.InputStream (:body request))
                ^String charset (or (req/character-encoding request) "UTF-8")]
            (if (re-find malformed-escape (String. body charset))
              (refuse)
              (handler (assoc request :body (java.io.ByteArrayInputStream. body)))))
          (handler request))))))

(defn- refusing-nul
  "`handler`, answering 400 through `render` for a query string or an urlencoded body with
  a NUL character in a name or a value. PostgreSQL stores none in any text, so one that
  reached a statement was a 500 in every host, sent by anyone (measured 2026-12-26).
  Judged on what Ring decoded, so in the charset it decoded it in, and on both maps apart:
  in `:params` a query field hides the form's (since 0.37.0)."
  [handler render]
  (fn [request]
    (if (holds-nul? [(:query-params request) (:form-params request)])
      (render {:status 400} request)
      (handler request))))

(def ^:private sprite-logical
  "The path a group's sprite is served at, before any fingerprint: `/wb/svg/<group>.svg`."
  #"/wb/svg/(.+)\.svg")

(defn- svg-index
  "`{group {:path logical :names #{…}}}` of every SVG group served, and in development
  `:bytes` and `:etag` too. With a release manifest, the groups are its `:files` at
  `/wb/svg/<group>.svg`, read from the bytes the manifest check has just verified; without
  one, they are built here from `svg/` under each root served, so a file that is not
  admitted refuses the start."
  [manifest roots]
  (if (seq manifest)
    (into {} (for [[logical {:keys [path]}] (:files manifest)
                   :let [[_ group] (re-matches sprite-logical logical)]
                   :when group]
               [group {:path  logical
                       :names (svg/names-in (slurp (resource-of roots path) :encoding "UTF-8"))}]))
    (into {} (for [[group g] (svg/groups roots)
                   :let [text (svg/sprite g)
                         bytes (.getBytes ^String text java.nio.charset.StandardCharsets/UTF_8)]]
               [group {:path  (str "/wb/svg/" group ".svg")
                       :names (set (keys (:symbols g)))
                       :bytes bytes
                       :etag  (str "\"" (assets/fingerprint bytes) "\"")}]))))

(defn- svg-handler
  "In development, each group's sprite at `/wb/svg/<group>.svg`, built at the start and
  revalidated on every load — `no-cache`, a 304 for the ETag of its bytes. A release
  serves its written sprites as files, and this answers nothing."
  [index render]
  (refusing-unread
    (fn [{:keys [uri request-method headers]}]
      (when (#{:get :head} request-method)
        (when-let [[_ group] (re-matches sprite-logical uri)]
          (when-let [{:keys [^bytes bytes etag]} (get index group)]
            (when bytes
              (if (= etag (get headers "if-none-match"))
                {:status 304 :headers {"ETag" etag "Cache-Control" "no-cache"}}
                {:status  200
                 :headers {"Content-Type" "image/svg+xml" "ETag" etag "Cache-Control" "no-cache"}
                 :body    (java.io.ByteArrayInputStream. bytes)}))))))
    render))

(defn- with-assets
  "Assets first — the base's `/wb/` before any other, so nothing can shadow the base's
  own, then each `:assets` root a plugin or the host named, then the host's sessionless
  routes, then its `:static`, then `app` for everything else. Only the assets answer
  conditional GETs with a 304: the resource handlers emit `Last-Modified` and nothing
  else honoured it, so every page load re-sent htmx whole. Every asset is revalidated on
  each load (`revalidated`). `render` answers an asset request the body limit refused."
  [assets static served svg-index sessionless render app]
  (apply ring/routes
         (remove nil? [(when (some :bytes (vals svg-index)) (svg-handler svg-index render))
                       (asset-handler base-asset-options served render)
                       (when (seq assets)
                         (apply ring/routes (map #(asset-handler % served render) assets)))
                       sessionless
                       (when static
                         (asset-handler (static-options static) served render))
                       app])))

(defn- other-origin?
  "Whether a browser takes `href` to another origin, read as it reads one: spaces and
  controls trimmed from the start, tabs and newlines dropped, a backslash taken for a
  slash — then a scheme, or two slashes. The end is never trimmed: only the start
  decides."
  [href]
  (let [read (-> href
                 (str/replace #"^[\x00-\x20]+" "")
                 (str/replace #"[\t\n\r]" "")
                 (str/replace "\\" "/"))]
    (boolean (re-find #"^(?:[a-zA-Z][a-zA-Z0-9+.-]*:|//)" read))))

(defn- route-vector? [x] (and (vector? x) (string? (first x))))

(def ^:private checks
  "The route keys a route's endpoints are checked by: the middleware that asks each, and
  its name in a refusal."
  {:wb/gate  [::gate/gate "gate" "widen"]
   :wb/guard [::gate/guard "guard" "drop"]})

(defn- check-method-gates!
  "A `:wb/gate` or `:wb/guard` under a method of a route that has children is refused
  (since 0.16.0, the guard since 0.22.0): reitit merges a parent's method data into its
  children's endpoints, where a child's handler or method data replaces it — a child
  declaring nothing, `:get handler`, wipes the parent's `:get` map whole — so a check
  there could be dropped by any route under it. On a route with children it goes on the
  route's own data, where it composes."
  [routes]
  (letfn [(walk [x]
            (cond
              (route-vector? x)
              (let [[path & more] x
                    data     (when (map? (first more)) (first more))
                    ;; Any sequence: reitit mounts children written as a list or made by
                    ;; `for`, and a check that saw vectors alone would miss them.
                    children (filter sequential? (if data (rest more) more))]
                (when (seq children)
                  (doseq [[k [_ noun harm]] (sort checks)
                          :when (some #(some? (get-in data [% k])) ring/http-methods)]
                    (throw (ex-info (str "web-base: route " path " declares " k " under a method and has routes"
                                         " under it, which could " harm " it — put the " noun " on the route's own data")
                                    {:config-key [:routes] :path path}))))
                (run! walk children))
              (sequential? x) (run! walk x)))]
    (walk routes)))

(defn- check-gates-wired!
  "Every endpoint whose data carries a `:wb/gate` or a `:wb/guard` has its middleware: a
  route's `:middleware ^:replace […]` replaces the base's own, and the check would be
  declared and never asked (since 0.16.0, the guard since 0.22.0)."
  [router]
  (doseq [[path _ result] (r/compiled-routes router)
          method ring/http-methods
          [k [mw noun]] (sort checks)
          :let [endpoint (get result method)]
          :when (and endpoint (some? (get-in endpoint [:data k])))]
    (when-not (some #(= mw (:name %)) (get-in endpoint [:data :middleware]))
      (throw (ex-info (str "web-base: route " path " declares " k " but its middleware no longer has the " noun
                           " — a :middleware ^:replace drops the base's own")
                      {:config-key [:routes] :path path})))))

(defn- check-login-path!
  "With a gate anywhere, the `:login-path` it sends people to must be a page: a route of
  this router that answers GET and is not gated itself. Otherwise every refusal is a
  redirect to a 404, or a loop — silent until somebody signs out (since 0.13.0). A plugin
  that mounts the login page and a host `:login-path` that wins over the plugin's while
  its routes stay put is how it happens. A gate on a route or on one of its methods
  counts. A login page on another origin — a single sign-on's — is not this router's to
  check, and passes."
  [router login-path]
  (when (and (string? login-path)
             (not (other-origin? login-path))
             (some (fn [[_ data]]
                     (or (some? (:wb/gate data))
                         (some #(some? (get-in data [% :wb/gate])) ring/http-methods)))
                   (r/routes router)))
    (let [path  (first (str/split login-path #"[?#]" 2))
          match (r/match-by-path router path)]
      (when-not (and match (get-in match [:result :get]))
        (throw (ex-info (str "web-base: :login-path " login-path " is not a page of this router — no route"
                             " answers GET there, so every gated refusal would lead nowhere")
                        {:config-key [:login-path]})))
      (when (some? (or (get-in match [:data :wb/gate]) (get-in match [:result :get :data :wb/gate])))
        (throw (ex-info (str "web-base: :login-path " login-path " is itself gated, so a refusal would"
                             " redirect to a page that refuses too")
                        {:config-key [:login-path]}))))))

(defn- check-assets!
  "Every asset root well formed, no path twice, none covering a route or a sessionless
  path — a stylesheet root that swallowed a page would serve it without its gate — and
  every stylesheet given once (`plugin/expand` refused any that is not a local path). A
  root matches the decoded path while the router matches the raw one, so `/p%2Fx` reaches a
  `/p/` root rather than a `/:x` route: it can only ever answer with a file of that root,
  never a page."
  [assets stylesheets router sessionless]
  (doseq [[i asset] (map-indexed vector assets)]
    (plugin/check-asset! asset [:assets i]))
  (when-let [twice (first (for [[p c] (frequencies (map :path assets)) :when (< 1 c)] p))]
    (throw (ex-info (str "web-base: asset path " twice " is given twice") {:config-key [:assets twice]})))
  (doseq [{:keys [path]} assets]
    (when (or (some #(covers? path %) (map first (r/routes router)))
              (r/match-by-path router path)
              (some #(str/starts-with? % path) (keys sessionless)))
      (throw (ex-info (str "web-base: asset path " path " covers one of :routes or :sessionless; it would"
                           " serve files where a page or a probe answers")
                      {:config-key [:assets path]}))))
  (when-let [twice (first (for [[p c] (frequencies stylesheets) :when (< 1 c)] p))]
    (throw (ex-info (str "web-base: stylesheet " twice " is given twice") {:config-key [:stylesheets twice]}))))

(defn- check-site-scripts!
  "The config's `:scripts`, its plugins' among them, each given once: `plugin/expand` has
  refused any that is not a local path."
  [scripts]
  (when-let [twice (first (for [[p c] (frequencies scripts) :when (< 1 c)] p))]
    (throw (ex-info (str "web-base: script " twice " is given twice") {:config-key [:scripts twice]}))))

(defn- wrap-page-assets
  "Puts `:wb/stylesheets`, `:wb/site-scripts`, `:wb/bundles` — the manifest's two
  bundles, each `{:path :integrity}` — and `:wb/files` — each single file's logical path
  to the one it is served at — and `:wb/svg`, each SVG group's sprite path and names, on
  every request, each only when there is one, outermost,
  so the shell links them on a page and on an error page alike."
  [handler stylesheets scripts manifest svg-index]
  (let [extra (cond-> {}
                (seq svg-index)   (assoc :wb/svg (update-vals svg-index #(select-keys % [:path :names])))
                (seq stylesheets) (assoc :wb/stylesheets (vec stylesheets))
                (seq scripts)     (assoc :wb/site-scripts (vec scripts))
                (seq manifest)    (assoc :wb/bundles (update-vals (select-keys manifest (keys assets/kinds))
                                                                  #(select-keys % [:path :integrity])))
                (seq (:files manifest)) (assoc :wb/files (update-vals (:files manifest) :path)))]
    (if (empty? extra)
      handler
      (fn [request] (handler (merge request extra))))))

(defn- build-router
  "The router `handler` answers with, and `router` hands out: one construction, so a
  path built outside a request is the path a request is answered at."
  [routes coercion login-path render-error]
  ;; Before the router: reitit refuses some of these trees for its own reasons, which
  ;; would hide this one's.
  (check-method-gates! routes)
  (ring/router routes
               {:meta-merge gate/merge-route-data
                :data (cond-> {:middleware [(error/middleware render-error)
                                            (gate/middleware {:login-path   login-path
                                                              :render-error render-error})
                                            render/middleware
                                            coercion/coerce-request-middleware
                                            gate/guard-middleware]}
                        coercion (assoc :coercion coercion))}))

(defn router
  "The router `handler` builds from `config`, plugins' routes included, built the same
  way — for a path built where neither a request nor the handler is at hand: an API that
  is itself one of the config's `:sessionless` handlers cannot take the handler it is
  part of. `(wb/path-for (wb/router config) name params)`."
  [config]
  (let [{:keys [routes coercion login-path error-layout] :as config} (plugin/expand config)]
    (require-key! config :routes)
    (build-router routes coercion login-path (error/renderer {:error-layout error-layout}))))

(defn handler
  "Builds the Ring handler from the host's config:

    :routes       reitit route data; per route `:wb/layouts` and `:wb/gate`, both
                  inherited by nested routes (layouts concatenate, a child's gate composes with its parent's);
                  `:wb/guard`, a predicate asked after coercion whose no is a 404, composed
                  as a gate is (since 0.22.0);
                  `:wb/log-path :template` logs the route's template instead of its path,
                  for a path that carries a secret; `:wb/multipart {:max-file-size n …}`
                  parses a file upload for that route alone
    :session      `{:key base64-or-bytes}` or `{:store s}` (required); `:renew
                  {:every-ms n :absolute-ms m}` slides the session (since 0.15.0, see
                  `session/wrap`)
    :subject-fn   request → subject or nil (default: always nil)
    :login-path   where a refusal without a subject goes (required iff a route has :wb/gate)
    :coercion     a reitit coercion, passed through (optional)
    :static       create-resource-handler options for the host's assets (optional)
    :error-layout slot function for error pages (optional)
    :i18n         `{:dict … :default-locale … :locales […] :locale-fn …}` (optional;
                  `:locales` since 0.12.0, the default alone when absent)
    :security     `{:frame-options … :csp … :hsts {:max-age seconds} :proxy-hops n}` (optional)
    :csrf         false to disable the anti-forgery token (on for anything else, nil included)
    :sessionless  `{\"/health\" handler \"/api/\" handler}` — answered before the session,
                  CSRF, i18n and subject, with the request id, security headers and body
                  limit only; a path ending in `/` takes everything under it, an exact
                  path winning; a handler is a function or a var, or `{:handler h
                  :render-error (fn [datum request] response)}` (since 0.17.0), whose
                  renderer answers the errors the base decides for that path — a throw,
                  a nil answer, the body limit's 413 — in the host's own format; a path
                  or prefix that covers one of :routes is refused, and so is `/` (optional)
    :max-body-bytes  the largest request body read, 200 000 by default; a route's
                  `:wb/multipart` sets its own (optional)
    :assets       `[{:path \"/name/\" :root \"classpath/prefix\"}]`, served beside `/wb/`,
                  before the session (optional)
    :stylesheets  `[\"/app.css\"]`, linked by the shell after the base's own (optional)
    :scripts      `[\"/js/app.js\"]`, loaded by the shell on every page, after the base's
                  own, under the CSP nonce: a page has no scripts of its own (optional,
                  since 0.25.0)
    :plugins      values that contribute these same keys, merged by `expand` (optional)
    :asset-manifest  `{:css {:path :integrity :members} :js {…}}`, written by a release
                  build (`dev.arkaitz.web-base.optimise`): the two bundles are served
                  `immutable` and linked by the shell, each with its `integrity`, in place
                  of the files they join, and any other bundle-shaped name is not served;
                  checked here against the bytes served and against what the shell links, so
                  a manifest from another build, or from one that left a file out, refuses
                  to start (optional, since 0.30.0; this shape since 0.31.0). Its
                  `:files`, `{logical {:path :integrity}}`, names single files served
                  `immutable` under a fingerprint, which `asset-path` answers (since 0.32.0)

  Unknown keys are the host's own business — all but the names above, `:assets`,
  `:stylesheets` and `:plugins` among them since 0.11.0, `:scripts` since 0.25.0. Inside the maps the base owns —
  `:session`, `:security` and its `:hsts`, `:i18n`, `:static` — an unknown key is
  refused, naming its path. Every failure of a required or malformed value is raised
  here, at construction."
  [config]
  (let [{:keys [routes coercion subject-fn login-path static error-layout i18n security csrf sessionless
                max-body-bytes assets stylesheets scripts asset-manifest]
         :as   config} (plugin/expand config)]
  (require-key! config :routes)
  (require-key! config :session)
  (when (contains? security :proxy?)
    (throw (ex-info (str "web-base: :security :proxy? took the first X-Forwarded-For entry, which the client"
                         " writes; say :proxy-hops 1 behind one proxy that appends (nginx, a cloud load"
                         " balancer), 2 behind a CDN and a load balancer")
                    {:config-key [:security :proxy?]})))
  (when-not (or (nil? (:proxy-hops security)) (pos-int? (:proxy-hops security)))
    (throw (ex-info "web-base: :security :proxy-hops must be a positive number of proxies"
                    {:config-key [:security :proxy-hops] :value (:proxy-hops security)})))
  (when-not (or (nil? max-body-bytes) (pos-int? max-body-bytes))
    (throw (ex-info "web-base: :max-body-bytes must be a positive number of bytes"
                    {:config-key [:max-body-bytes] :value max-body-bytes})))
  (refuse-unknown-keys! config)
  (validate-sessionless! sessionless)
  ;; Explicit nils — a config map assembled from an absent setting — must not
  ;; switch protection off or leave a function unbound.
  (let [subject-fn   (or subject-fn (constantly nil))
        csrf?        (not (false? csrf))
        render-error (error/renderer {:error-layout error-layout})
        ;; Outside the session, i18n and subject layers the host's error layout would
        ;; be handed a request it was never written for — no translations, no session —
        ;; and a layout that throws there has nothing left to catch it (and must not be
        ;; asked to render its own failure). The base's own page asks for nothing.
        bare-error   (error/renderer {})
        router       (build-router routes coercion login-path render-error)]
    (refuse-shadowing! router sessionless)
    (check-gates-wired! router)
    (check-login-path! router login-path)
    (check-assets! assets stylesheets router sessionless)
    (check-site-scripts! scripts)
    (check-static-readable! asset-manifest static)
    (assets/check-manifest! asset-manifest (partial resource-of (asset-roots assets static)) (shell/linked stylesheets scripts))
    (let [svgs          (svg-index asset-manifest (asset-roots assets static))
          body-limit    (or max-body-bytes security/default-max-body-bytes)
          multipart-for (multipart-spec router body-limit)
          ;; What answers before any route: a sessionless path's own renderer, else the
          ;; base's bare page.
          early-error   (sessionless-renderer sessionless bare-error)]
    (check-uploads-writable! router)
    ;; The router rides on the handler's metadata, where `reitit.ring/get-router` and
    ;; `path-for` look: every wrapper below is a new function, which would lose it.
    (-> (ring/ring-handler router (error/default-handler render-error))
        (cond-> csrf? (security/wrap-csrf render-error))
        (wrap-multipart multipart-for render-error)
        ;; Just inside i18n, outside multipart and CSRF: a body the limit refused for
        ;; its declared length is the host's 413 page, with the session, subject and
        ;; locale, and nothing that would read it or judge it runs (since 0.23.0).
        (security/wrap-declared-over render-error)
        (cond-> i18n (i18n/wrap i18n))
        ;; Just inside the params it judges, so nothing after it reads a param with a NUL.
        (refusing-nul bare-error)
        params/wrap-params
        ;; Inside the charset's 415, which makes sure the body's charset can be read here.
        (refusing-malformed-escapes bare-error)
        ;; Just outside the params it protects, inside the outer error boundary: assets
        ;; and sessionless routes never reach params, so a webhook keeps its own body. No
        ;; locale exists yet, so the page is the base's own, as the boundary's is here.
        (refusing-unknown-charset bare-error)
        ;; Just inside the session it reads, and outside everything else: a `:locale-fn`
        ;; and the error page of a refused upload or token see who is asking.
        (gate/wrap-subject subject-fn)
        (session/wrap (:session config))
        ;; The outer error boundary: what throws in the session store, params, i18n,
        ;; csrf or the subject function — a database that is down, above all — is the
        ;; base's rendered 500, not a raw exception at the adapter. Outside i18n, so it
        ;; renders without a negotiated locale.
        ((:wrap (error/middleware bare-error)))
        (->> (with-assets assets static (assets/served-paths asset-manifest) svgs (sessionless-handler sessionless bare-error) bare-error))
        ;; Outside the assets and the sessionless routes, so no path reads a body the
        ;; limit has not seen. A body read past it throws the 413 datum wherever it is
        ;; read, and the error boundary around the reader renders it. A declared length
        ;; past it is answered here only on a sessionless path; any other request goes
        ;; on with an empty body to `wrap-declared-over`.
        (security/wrap-body-limit #(or (:max-body-bytes (multipart-for %)) body-limit)
                                  (comp some? (sessionless-finder (or sessionless {})) :uri)
                                  early-error)
        ;; Outside everything that matches or decodes the path — the body limit asks the
        ;; router for a multipart route — and inside the proxy, the headers and the request
        ;; id, whose logged path tolerates what this refuses. A sessionless path answers in
        ;; its own format, with the client's address, as its 413 does.
        (refusing-undecodable early-error)
        (cond-> (:proxy-hops security) (security/wrap-proxy (:proxy-hops security)))
        (security/wrap-headers security)
        (log/wrap-request-id (logged-path router))
        (wrap-page-assets stylesheets scripts asset-manifest svgs)
        (with-meta {::r/router router}))))))

(def translator
  "`(translator i18n-config prefs)` → the translate function `:wb/tr` is, for words
  outside a request — a job's mail. `i18n-config` is `(:i18n (expand config))`."
  i18n/translator)

(def expand
  "`(expand config)` → the plain config its `:plugins` stand for, merged by the rules of
  `dev.arkaitz.web-base.plugin` — what `handler` builds from, to read at the REPL. A
  `:stylesheets` or `:scripts` that is not a vector of local paths is refused (since 0.31.0)."
  plugin/expand)

(defn- fields
  "The fields `param` reads. The methods CSRF lets through unchecked — GET, HEAD,
  OPTIONS — read Ring's `:params`, which for a browser is the query. Anything else reads
  its body over its query: Ring's `:params` lets the query win on a urlencoded form and
  the body win on a multipart one, so adding a file input to a form changed which value
  a handler saw. The query still fills in what the body lacks, which is where htmx puts a
  DELETE's fields."
  [request]
  (if (#{:get :head :options} (:request-method request))
    (:params request)
    (merge (:params request) (:form-params request) (:multipart-params request))))

(defn param
  "Field `k` — its name, a string, as the stack keys `:params` — when it is one string,
  and nil otherwise: absent, sent twice in the same part of the request (Ring reads that
  as a vector, whose printed form is no value of the field) or a file. On a GET, HEAD or
  OPTIONS the field is Ring's `:params` — the query, as a browser sends them; on any
  other method the body's, urlencoded or multipart alike, and the query's only when the
  body does not carry it (since 0.20.0). It never
  trims and never coerces. A multi-select reads `params`, every value as a vector.

  With `not-found` (since 0.19.0), an absent field answers `not-found` and every other
  shape answers as above, so a host tells \"not sent\" from \"sent wrong\" — an optional
  filter or quantity that defaults when absent and is refused when repeated — and picks
  the status itself."
  ([request k] (param request k nil))
  ([request k not-found]
   (let [fields (fields request)]
     (if (contains? fields k)
       (let [v (get fields k)] (when (string? v) v))
       not-found))))

(defn params
  "Field `k`'s values, always a vector of strings: `[]` when absent, one string for a
  field sent once, each in order for one sent several times — a multi-select, a list a
  script posts — with any file under that name left out (since 0.22.0). Read from where
  `param` reads: the query on a GET, HEAD or OPTIONS; the body on any other method, and
  the query only when the body does not carry the field."
  [request k]
  (let [v (get (fields request) k)]
    (cond (string? v)     [v]
          (sequential? v) (filterv string? v)
          :else           [])))

(defn- file-name
  "The last segment of the name a part was sent with — a browser on another system may
  send a whole path, `C:\\Users\\a\\photo.png` — or `file` when none is left, or when
  what is left is `.` or `..`, which a host joining it to a directory would read as one."
  [filename]
  (let [segment (last (remove str/blank? (str/split (str filename) #"[/\\]")))]
    (if (or (nil? segment) (#{"." ".."} segment)) "file" segment)))

(defn uploads
  "The files the multipart field `field` carries, as `{:filename :content-type :tempfile
  :size}`, one or several alike, on a route that declares `:wb/multipart`. A browser
  sends a part with no name for a file input left empty, which is no file and is left
  out; an empty file a person chose has its name, and is kept. The name is its last
  segment — nothing a `/` or `\\` separates, never `.` or `..` — and still the
  sender's: on Windows `C:x.png`, `a.txt:stream` or `CON` mean more than a name, so
  store a file under a key of your own, never under it. A part with no type is
  `application/octet-stream`. The
  temporary files die with the request: copy what you keep before you answer. Bounds of
  your own — a column's length — are yours to apply."
  [request field]
  (let [parts (get-in request [:multipart-params field])]
    (vec (for [{:keys [filename content-type tempfile size]} (if (map? parts) [parts] (filter map? parts))
               :when (and tempfile (file-part? filename))]
           {:filename     (file-name filename)
            :content-type (or (not-empty content-type) "application/octet-stream")
            :tempfile     tempfile
            :size         size}))))

(defn upload
  "The one file the multipart field `field` carries, as `uploads` answers it, or nil when
  it carries none or several (since 0.22.0): for a form with one file input, where a
  second file is a request the host refuses rather than one whose first it keeps."
  [request field]
  (let [files (uploads request field)]
    (when (= 1 (count files)) (first files))))

(def path-for
  "`(path-for source route-name)`, `(path-for source route-name params)`,
  `(path-for source route-name params query)` → the path of the route named
  `route-name`. `source` is a request the router answered, the handler `handler`
  returned, or a router; an unknown name or a missing path parameter is refused naming
  the route."
  paths/path-for)

(def redirect-for
  "`(redirect-for request path)`: a 303 for a navigation, an `HX-Redirect` for an htmx
  swap, uncached — how the gate sends a refused visitor away, for a host's own detour."
  gate/redirect-for)

(def ^:private link-navigation
  "What makes a link swap the page's `<main>` instead of loading the page. `hx-select`
  makes htmx 4 send `HX-Request-Type: full`, so the server renders the ordinary page —
  every layout, gate and error page as a navigation gets them — and htmx takes its
  `<main>` and its `<title>`. Without it the request is a fragment, and a route that
  answers a fragment of its own would land that fragment in `<main>`. htmx pushes the
  URL only for a boosted element unless told to. `show:top showTarget:body` brings the
  page's top into view, as a navigation does: htmx 4 reads `show` as top or bottom only,
  and the element it shows from `showTarget`."
  {:hx-target "main" :hx-select "main" :hx-swap "outerHTML show:top showTarget:body" :hx-push-url "true"})

(defn- link-decides?
  "Whether attribute `k` is one a caller of `link` may not give: the `href`, or anything
  htmx reads — `hx-action`, `hx-config`, `hx-vals` or `hx-status:…` each change where the
  link goes or how it swaps, and htmx reads `data-hx-` too. Hiccup renders a string key
  or a keyword in another case as an attribute of its own, so the name is compared as a
  browser compares it."
  [k]
  (let [n (.toLowerCase (name k) Locale/ROOT)]
    (or (= "href" n) (str/starts-with? n "hx-") (str/starts-with? n "data-hx-"))))

(defn asset-path
  "The path a page refers to the file served at `logical` by: under a release manifest
  that names it in `:files`, its fingerprinted path, served `immutable`; otherwise
  `logical` itself (since 0.32.0)."
  [request logical]
  (get (:wb/files request) logical logical))

(defn svg-href
  "`(svg-href request :icons.lucide/menu)` → where that SVG is drawn from: its group's file —
  `/wb/svg/icons.lucide.svg`, under its fingerprint in a release — and `#` its name (since
  0.33.0). A group under `icons` is a sprite of symbols, drawn by a `<use href>`; any other
  group a stack of views, drawn by an `<img src>` (since 0.34.0). The keyword's namespace is
  the group, the directory under `svg/` with dots for slashes; its name, the file's. Refused,
  naming it, when no such group or drawing is served: a page would draw nothing."
  [request k]
  (when-not (and (keyword? k) (namespace k))
    (throw (ex-info (str "web-base: an SVG is named :<group>/<name>, not " (pr-str k)) {:wb/svg k})))
  (let [group (namespace k)
        {:keys [path names]} (get-in request [:wb/svg group])]
    (cond (nil? path)
          (throw (ex-info (str "web-base: no SVG group " group " is served: its files go in svg/"
                               (str/replace group "." "/") "/ of the application's or a plugin's assets")
                          {:wb/svg k}))
          (not (contains? names (name k)))
          (throw (ex-info (str "web-base: SVG group " group " has no " (name k)
                               (when (contains? (:wb/files request) path) ", or a release's cut left it out"))
                          {:wb/svg k}))
          :else (str (asset-path request path) "#" (name k)))))

(defn link
  "`(link href attrs? & body)` → an `<a>` to a page of this application that swaps the
  current page's `<main>` for the target's and pushes its URL, so navigating repaints
  only what changes (since 0.24.0). The `href` stays: a new tab, a reload, a modified
  click or a browser without JavaScript navigate as with any link, and Back asks the
  server for the page again.

  `href` is a path on this origin — `\"/\"` or what `render/local-path?` accepts, as
  `path-for` answers — or the call is refused: an `hx-get` elsewhere is a dead link,
  never a navigation. `attrs` (`:class`, `:rel`, `:aria-current`…) are kept, except
  `href` and every htmx attribute, which are refused, naming none of the values: htmx
  reads `hx-action`, `hx-config` or `hx-vals` before `hx-get`. A link that needs its own
  htmx is an `[:a]` the host writes; one that opens elsewhere (`target`, `download`)
  is not a navigation of this page and has no business here.

  Not for what must load as a document: a download, the sign-in and sign-out links, a
  page of another site."
  [href & more]
  (when-not (or (= "/" href) (render/local-path? href))
    (throw (ex-info "web-base: link's href must be a path on this origin" {:wb/link :href})))
  (let [[attrs body] (if (map? (first more)) [(first more) (rest more)] [nil more])]
    (when (some link-decides? (keys attrs))
      (throw (ex-info "web-base: link's attrs may not give an href or an htmx attribute" {:wb/link :attrs})))
    (into [:a (merge attrs {:href href :hx-get href} link-navigation)] body)))

(def start
  "`(start handler {:port n})` → `{:server s :port n}`."
  server/start)

(def stop
  "Stops the handle returned by `start`."
  server/stop)
