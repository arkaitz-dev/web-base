(ns dev.arkaitz.web-base.charset-test
  "A body in a charset the JVM cannot decode is the client's 415, never the base's 500.
  Until 0.32.3 Ring's params and multipart decoding threw on one, and the base answered
  its own 500 and logged the stack at ERROR (measured 2026-12-18, ring-core 1.15.5).
  Every row is one request through the assembled handler, observed as its status, its
  body, which route ran, what the host's error layout was handed, and the WHOLE log."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is]]
            [clojure.tools.logging.test :as lt]
            [dev.arkaitz.web-base :as wb]
            [ring.mock.request :as mock]))

(def ^:private KEY "AAECAwQFBgcICQoLDA0ODw==")

(defn- frag [status]
  (str "<div class=\"wb-error\" data-status=\"" status "\"><strong class=\"wb-error-status\">" status "</strong></div>"))

(defn- page
  "The base's bare error page: no host layout, no locale."
  [status body]
  (str "<!DOCTYPE html>\n<html>"
       "<head><meta charset=\"utf-8\"><meta content=\"width=device-width, initial-scale=1\" name=\"viewport\">"
       "<title>" status "</title></head><body>" body "</body></html>"))

(defn- request
  "A `method` request to `path` whose body is `body`'s ISO-8859-1 bytes (nil: no body at
  all), typed by the Content-Type HEADER alone — what Ring's charset reader reads."
  [method path content-type body & {:keys [language]}]
  (let [bytes (some-> ^String body (.getBytes "ISO-8859-1"))]
    (cond-> (assoc (mock/request method path) :body nil)
      content-type (assoc-in [:headers "content-type"] content-type)
      bytes        (assoc :body (java.io.ByteArrayInputStream. bytes))
      bytes        (assoc-in [:headers "content-length"] (str (alength ^bytes bytes)))
      bytes        (assoc :content-length (alength ^bytes bytes))
      language     (assoc-in [:headers "accept-language"] language))))

(defn- observe
  "`[status body ran seen log]` for one request: the route keys that ran, the datum the
  host's error layout was handed (::never if none), and every log entry as
  `[level throwable-class message]`, durations normalised."
  [app ran seen r]
  (reset! ran []) (reset! seen ::never)
  (lt/with-log
    (let [resp (try (app r) (catch Throwable t {:status :escaped :body (.getName (class t))}))]
      [(:status resp) (:body resp) @ran @seen
       (mapv (juxt :level #(some-> % :throwable class .getName) #(str/replace (str (:message %)) #"\d+ms$" "<n>ms"))
             (lt/the-log))])))

(defn- access [line] [[:info nil line]])

(def ^:private U "application/x-www-form-urlencoded")

(deftest a-request-in-a-charset-the-jvm-cannot-decode--with-a-urlencoded-body-or-any-query-string--is-the-bases-bare-415--no-route-runs-nothing-is-logged-as-an-error--a-form-body-judged-as-ring-reads-it--a-query-by-being-non-empty
  (let [ran  (atom []) seen (atom ::never)
        echo (fn [k] (fn [r] (swap! ran conj k) {:status 200 :body (pr-str (:params r))}))
        app  (wb/handler {:routes         [["/f" {:get (echo :f) :post (echo :f)}]
                                           ["/boom" {:get (fn [_] (throw (IllegalStateException. "x")))}]]
                          :session        {:key KEY}
                          :csrf           false
                          :max-body-bytes 64
                          ;; A host page that does not translate: outside i18n a translating
                          ;; one would throw, and a renderer mutant would read as a 500.
                          :error-layout   (fn [{:keys [content error]}] (reset! seen error) [:main "HOST" content])
                          :i18n           {:dict {:en {:hi "Hello"}} :default-locale :en}
                          :sessionless    {"/sl" (fn [_] (swap! ran conj :sl) {:status 200 :headers {} :body "sl"})}})
        see  (partial observe app ran seen)
        bare (fn [method] [415 (page 415 (frag 415)) [] ::never (access (str method " /f 415 <n>ms"))])]
    ;; Witnesses first: each rules out one other cause of the invariant's red.
    (let [[status _ _ _ log] (see (mock/request :get "/boom"))]
      (is (= [500 [[:error "java.lang.IllegalStateException"] [:info nil]]] [status (mapv #(subvec % 0 2) log)])
          "witness: the log capture is live and records an ERROR with its throwable — so 'no ERROR' below is not vacuous"))
    (is (= [200 "{\"a\" \"é\"}" [:f] ::never (access "POST /f 200 <n>ms")] (see (request :post "/f" U "a=%C3%A9")))
        "witness: the same route, type and body shape as the refused rows, with no charset, is served — so 'no route ran' below is the charset's doing")
    (is (= [200 "{\"a\" \"é\"}" [:f]] (subvec (see (request :post "/f" (str U "; charset=ISO-8859-1") "a=%E9")) 0 3))
        "witness: a charset the JVM has is honoured — %E9 read as ISO-8859-1 is é, so the header's charset is what the stack reads")
    (is (= [200 "{\"a\" \"A\", \"b\" \"x\"}" [:f] ::never (access "GET /f 200 <n>ms")] (see (request :get "/f?a=%41&b=x" nil nil)))
        "witness: the query the refused rows carry, with no charset, is served whole — so a 415 below is the charset's, and a route that ran on fewer pairs dropped them")
    (is (= [200 "{\"a\" \"A\", \"b\" \"x\"}" [:f]] (subvec (see (request :get "/f?a=%41&b=x" (str U "; charset=ISO-8859-1") nil)) 0 3))
        "witness: the same query under a charset the JVM has is served whole — naming a charset is not what is refused")
    (doseq [[label ct] [["a trailing quote Ring strips" (str U "; charset=utf-8\"")]
                        ["a name Ring's reader does not take" (str U "; charset=@@")]
                        ["an empty charset" (str U "; charset=")]]]
      (is (= [200 "{\"a\" \"1\"}" [:f]] (subvec (see (request :post "/f" ct "a=1")) 0 3))
          (str label ": decoded as UTF-8 and served — the guard reads the charset as Ring does, not by its own spelling")))
    (doseq [[label ct] [["a type Ring does not take as a form (case)" "Application/X-WWW-Form-Urlencoded; charset=nope-zz"]
                        ["not a form at all" "application/json; charset=nope-zz"]]]
      (is (= [200 "{}" [:f]] (subvec (see (request :post "/f" ct "a=1")) 0 3))
          (str label ": Ring decodes nothing, so nothing is refused")))
    (is (= [200 "{}" [:f]] (subvec (see (request :post "/f" (str U "; charset=nope-zz") nil)) 0 3))
        "no body at all: Ring reads nothing, so nothing is refused")
    (let [r (request :get "/f?" (str U "; charset=nope-zz") nil)]
      (is (= "" (:query-string r)) "precondition: the row below carries an empty query string, not none")
      (is (= [200 "{}" [:f] ::never (access "GET /f 200 <n>ms")] (see r))
          "an empty query string is no query: nothing is refused"))
    (is (= [200 "{}" [:f] ::never (access "GET /f 200 <n>ms")] (see (request :get "/f" "text/plain; charset=nope-zz" nil)))
        "neither a query nor a form body: Ring decodes nothing in that charset, so nothing is refused")
    (is (= [200 "sl" [:sl] ::never (access "POST /sl 200 <n>ms")] (see (request :post "/sl" (str U "; charset=nope-zz") "a=1")))
        "a sessionless path never reaches params, and keeps its own body: its handler runs")
    (is (= 200 (first (see (request :get "/wb/htmx.min.js" (str U "; charset=nope-zz") "a=1"))))
        "an asset never reaches params: served")
    (is (= [200 "sl" [:sl] ::never (access "GET /sl 200 <n>ms")] (see (request :get "/sl?a=%41" (str U "; charset=nope-zz") nil)))
        "a sessionless path with a query never reaches params: its handler runs")
    (is (= 200 (first (see (request :get "/wb/htmx.min.js?a=%41" (str U "; charset=nope-zz") nil))))
        "an asset with a query never reaches params: served")
    ;; The invariant.
    (doseq [[label method r] [["an unknown charset" "POST" (request :post "/f" (str U "; charset=nope-zz") "a=1")]
                              ["an illegal charset name" "POST" (request :post "/f" (str U "; charset=\"a b\"") "a=1")]
                              ["an empty body" "POST" (request :post "/f" (str U "; charset=nope-zz") "")]
                              ["a GET with a form body" "GET" (request :get "/f" (str U "; charset=nope-zz") "a=1")]
                              ["a type Ring takes as a form by its prefix" "POST"
                               (request :post "/f" (str U "X; charset=nope-zz") "a=1")]
                              ;; Past the body limit too: the guard sits outside the 413, and
                              ;; Ring would have thrown on the emptied body all the same.
                              ["a body declared past the limit" "POST"
                               (request :post "/f" (str U "; charset=nope-zz") (apply str (repeat 100 "a")))]
                              ;; A query Ring decodes in that charset, under any type: Ring
                              ;; dropped every pair it could not decode and ran the route on the rest.
                              ["a query with an escape" "GET" (request :get "/f?a=%41&b=x" (str U "; charset=nope-zz") nil)]
                              ["a query of plain pairs, refused whole" "GET" (request :get "/f?b=x" (str U "; charset=nope-zz") nil)]
                              ["a query with a plus" "GET" (request :get "/f?a+b=1" (str U "; charset=nope-zz") nil)]
                              ["a query key with no value" "GET" (request :get "/f?flag" (str U "; charset=nope-zz") nil)]
                              ;; Declared policy, not Ring's loss: any non-empty query is refused
                              ;; whole, even one Ring decodes nothing from.
                              ["a query of separators only" "GET" (request :get "/f?&" "text/plain; charset=nope-zz" nil)]
                              ["a query under a type that is no form" "GET" (request :get "/f?a=%41" "text/plain; charset=nope-zz" nil)]
                              ["a query under an illegal charset name" "GET" (request :get "/f?a=%41" (str U "; charset=\"a b\"") nil)]
                              ["a query beside a body that is no form" "POST" (request :post "/f?b=x" "application/json; charset=nope-zz" "a=1")]]]
      (is (= (bare method) (see r))
          (str label ": the base's bare 415, no route run, only the access line logged. A 500 with an :error entry"
               " means Ring threw (the guard absent, inside params, or blind to an illegal name); a 200 with `ran` [:f] and"
               " fewer pairs than sent means Ring dropped what it could not decode (the guard blind to the query); HOST or a datum in"
               " `seen` means the host's page answered where the bare one must; a route in `ran` means it let it through")))
    (is (= [415 "415" []] (subvec (see (assoc-in (request :post "/f" (str U "; charset=nope-zz") "a=1") [:headers "accept"] "text/plain")) 0 3))
        "the same refusal asked for as text is the plain status, as every bare page is")))

(defn- multipart
  "A multipart body over boundary B: each part `[name value part-content-type]`, the
  part's own Content-Type line written only when given. Values are ISO-8859-1 bytes, so
  \"\\u00e9\" is the single byte E9."
  [parts]
  (str (str/join (for [[n v ct] parts]
                   (str "--B\r\nContent-Disposition: form-data; name=\"" n "\"\r\n"
                        (when ct (str "Content-Type: " ct "\r\n")) "\r\n" v "\r\n")))
       "--B--\r\n"))

(def ^:private MP "multipart/form-data; boundary=B")

(deftest a-declared-multipart-body-with-a-charset-the-base-cannot-read--in-the-header-in-a-part-or-in-_charset_--is-the-hosts-415-page-in-the-negotiated-language--and-an-undeclared-route-parses-nothing
  (let [ran  (atom []) seen (atom ::never)
        echo (fn [k] (fn [r] (swap! ran conj k) {:status 200 :body (pr-str (:params r))}))
        app  (wb/handler {:routes       [["/m" {:wb/multipart {:max-file-size 12} :post (echo :m)}]
                                         ["/nm" {:post (echo :nm)}]
                                         ["/boom" {:get (fn [_] (throw (IllegalStateException. "x")))}]]
                          :session      {:key KEY}
                          :csrf         false
                          :i18n         {:dict {:en {:hi "Hello"} :es {:hi "Hola"}} :default-locale :en :locales [:en :es]}
                          :error-layout (fn [{:keys [content request error]}]
                                          (reset! seen error)
                                          [:main [:h1 ((:wb/tr request) [:hi])] content])})
        see  (partial observe app ran seen)
        send (fn [path ct parts] (see (request :post path ct (multipart parts) :language "es")))
        host (fn [status] (str "<!DOCTYPE html>\n<main><h1>Hola</h1>" (frag status) "</main>"))]
    (let [[status _ _ _ log] (see (mock/request :get "/boom"))]
      (is (= [500 [[:error "java.lang.IllegalStateException"] [:info nil]]] [status (mapv #(subvec % 0 2) log)])
          "witness: the log capture is live and records an ERROR — so 'no ERROR' below is not vacuous"))
    (is (= [413 (host 413) [] {:status 413}] (subvec (send "/m" MP [["a" "longer than twelve bytes"]]) 0 4))
        "witness: the host's own error page answers this route in Spanish for another refusal — so a page without 'Hola' below names the renderer, not the locale")
    (is (= [200 "{\"a\" \"1\"}" [:m] ::never (access "POST /m 200 <n>ms")] (send "/m" MP [["a" "1"]]))
        "witness: the same route and body shape with no charset is parsed and served")
    (is (= [200 "{\"a\" \"é\"}" [:m]] (subvec (send "/m" MP [["a" "\u00e9" "text/plain; charset=ISO-8859-1"]]) 0 3))
        "witness: a part's own charset is read — the byte E9 as ISO-8859-1 is é")
    (is (= [200 "{\"_charset_\" \"ISO-8859-1\", \"a\" \"é\"}" [:m]]
           (subvec (send "/m" MP [["_charset_" "ISO-8859-1"] ["a" "\u00e9"]]) 0 3))
        "witness: an html5 _charset_ field is read — the byte E9 as ISO-8859-1 is é")
    ;; ISO-2022-CN is one the JVM decodes and cannot encode: judging the header by encoding
    ;; it threw an UnsupportedOperationException, a 500 (measured 2026-12-18).
    (doseq [cs ["windows-1252" "Shift_JIS" "ISO-2022-CN"]]
      (is (= [200 "{\"a\" \"1\"}" [:m] ::never (access "POST /m 200 <n>ms")] (send "/m" (str MP "; charset=" cs) [["a" "1"]]))
          (str "witness: a header charset the JVM has and that reads ASCII as ASCII (" cs ") is parsed and served"
               " — so the non-ASCII rows below are refused for that, not for naming a charset at all")))
    (is (= [200 "{}" [:nm] ::never (access "POST /nm 200 <n>ms")]
           (send "/nm" MP [["a" "1" "text/plain; charset=nope-zz"]]))
        "a route that declared no :wb/multipart parses nothing, so nothing is refused")
    (let [bytes  (.getBytes "--B\r\nContent-Disposition: form-data; name=\"a\"\r\n\r\n1" "ISO-8859-1")
          reader (java.io.ByteArrayInputStream. bytes)
          cut    (proxy [java.io.InputStream] []
                   (read ([] (let [b (.read reader)] (if (neg? b) (throw (java.io.IOException. "reset")) b)))
                         ([bs off len] (let [n (.read reader bs off len)] (if (neg? n) (throw (java.io.IOException. "reset")) n)))))
          [status _ ran* seen* log] (see (-> (request :post "/m" MP nil :language "es")
                                             (assoc :body cut :content-length 200)
                                             (assoc-in [:headers "content-length"] "200")))]
      ;; DELIBERATE: a 500. The body's reader threw a plain IOException, which Jetty did not
      ;; mark as the client's, so it may be the server's own I/O and stays its 500. A client
      ;; that hangs up through Jetty is the 400 server_test pins. Here so that a catch-all in
      ;; wrap-multipart, which would call it a 415, reds — and so would `lost!` marking every
      ;; IOException as the client's.
      (is (= [500 [] {:status 500} [[:error "java.io.IOException"] [:info nil]]]
             [status ran* seen* (mapv #(subvec % 0 2) log)])
          "a failure that is not a charset's keeps its own answer: an IOException from the body that Jetty did not mark as the client's is the server's 500 with its exception logged, never folded into the charset's 415"))
    (doseq [[label ct parts] [["the header's charset, unknown" (str MP "; charset=nope-zz") [["a" "1"]]]
                              ["the header's charset, an illegal name" (str MP "; charset=\"a b\"") [["a" "1"]]]
                              ["a part's own charset" MP [["a" "1" "text/plain; charset=nope-zz"]]]
                              ["an html5 _charset_ field" MP [["_charset_" "nope-zz"] ["a" "1"]]]
                              ;; Charsets the JVM has, in which the parser cannot find where a
                              ;; part's headers end: an IllegalStateException and a 500 before.
                              ["the header's charset, UTF-16" (str MP "; charset=UTF-16") [["a" "1"]]]
                              ["the header's charset, EBCDIC" (str MP "; charset=IBM037") [["a" "1"]]]]]
      (is (= [415 (host 415) [] {:status 415} (access "POST /m 415 <n>ms")] (send "/m" ct parts))
          (str label ": the host's 415 page in Spanish, datum exactly {:status 415}, the route not run, only the"
               " access line logged. A 500 with an :error entry names the exception wrap-multipart does not catch;"
               " a 413 means the failure was folded into the size refusal; a page without 'Hola' is the bare one")))
    (is (= [415 (page 415 (frag 415)) [] ::never (access "POST /m 415 <n>ms")]
           (see (request :post "/m?b=x" (str MP "; charset=nope-zz") (multipart [["a" "1"]]) :language "es")))
        (str "a declared multipart body with a query, its header's charset unknown: the base's bare 415, refused"
             " for the query before the parse could answer the host's — no route run, only the access line"))))

(deftest declared-multipart-part-headers-that-do-not-decode-back-to-their-line-ends-are-a-body-the-parser-cannot-read--the-hosts-bare-413--never-a-500
  (let [ran  (atom []) seen (atom ::never)
        app  (wb/handler {:routes       [["/m" {:wb/multipart {:max-file-size 100}
                                                :post (fn [r] (swap! ran conj :m) {:status 200 :body (pr-str (:params r))})}]]
                          :session      {:key KEY}
                          :csrf         false
                          :error-layout (fn [{:keys [content error]}] (reset! seen error) [:main "HOST" content])})
        ;; A lead byte just before the CRLF that ends a part's header: the multibyte decoder
        ;; reads the CR into its sequence, so the decoded headers have no line end left.
        send (fn [cs lead]
               (let [body (str "--B\r\nContent-Disposition: form-data; name=\"a\"" (when lead (char lead))
                               "\r\n\r\n1\r\n--B--\r\n")]
                 (observe app ran seen (request :post "/m" (str MP "; charset=" cs) body))))]
    (is (= [200 "{\"a\" \"1\"}" [:m] ::never (access "POST /m 200 <n>ms")] (send "EUC-JP" nil))
        "witness: EUC-JP, an ASCII-compatible charset, parses a well-formed body — so the refusals below are the lead byte's, not the charset's")
    (doseq [[cs lead] [["EUC-JP" 0x8F] ["Big5-HKSCS" 0x88]]]
      (is (= [413 "<!DOCTYPE html>\n<main>HOST<div class=\"wb-error\" data-status=\"413\"><strong class=\"wb-error-status\">413</strong></div></main>"
              [] {:status 413} (access "POST /m 413 <n>ms")]
             (send cs lead))
          (str cs " with a lead byte before the header's CRLF: the host's 413 naming no bound, as any body the parser"
               " cannot read, the route not run, only the access line. A 500 with an IllegalStateException entry"
               " means wrap-multipart does not catch the parser's refusal of the headers")))))
