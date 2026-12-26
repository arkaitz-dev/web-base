(ns dev.arkaitz.web-base.charset-test
  "A body in a charset the JVM cannot decode is the client's 415, never the base's 500.
  Until 0.32.3 Ring's params and multipart decoding threw on one, and the base answered
  its own 500 and logged the stack at ERROR (measured 2026-12-18, ring-core 1.15.5). And
  an escape Ring cannot decode is the client's 400: until 0.32.4 Ring dropped its pair in
  silence and ran the route on the rest (measured 2026-12-19, ring-codec 1.3.0). And a NUL
  character is a 400 since 0.37.0: PostgreSQL stores none in a text, so one that reached a
  statement was a 500 in every host (measured 2026-12-26).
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

(defn- with-query
  "`r` carrying `query` as its raw query string: ring-mock refuses a path whose query holds
  a malformed escape, which is the very request these rows send."
  [r query]
  (assoc r :query-string query))

(defn- raw
  "A `method` request to `path` whose body is `bytes` as given, typed by `content-type`,
  with a Content-Length unless `:length? false`."
  [method path content-type ^bytes bytes & {:keys [length?] :or {length? true}}]
  (cond-> (assoc (mock/request method path) :body (java.io.ByteArrayInputStream. bytes))
    true    (assoc-in [:headers "content-type"] content-type)
    length? (assoc-in [:headers "content-length"] (str (alength bytes)))
    length? (assoc :content-length (alength bytes))))

(defn- utf-16be ^bytes [^String s] (.getBytes s "UTF-16BE"))

(deftest a-query-or-urlencoded-body-holding-a-percent-not-followed-by-two-hex-digits-is-the-bases-bare-400--no-route-runs--and-every-other-request-reaches-its-route-with-every-pair-and-its-body-intact
  (let [ran  (atom []) seen (atom ::never)
        ;; The params sorted, so a row pins every pair and nothing else; and the body the
        ;; route reads, so a guard that read it and handed on nothing is seen.
        echo (fn [k] (fn [r] (swap! ran conj k)
                       {:status 200 :body (pr-str [(into (sorted-map) (:params r)) (some-> (:body r) slurp)])}))
        app  (wb/handler {:routes         [["/f" {:get (echo :f) :post (echo :f)}]
                                           ["/m" {:wb/multipart {:max-file-size 12} :post (echo :m)}]
                                           ["/boom" {:get (fn [_] (throw (IllegalStateException. "x")))}]]
                          :session        {:key KEY}
                          :csrf           false
                          :max-body-bytes 64
                          :error-layout   (fn [{:keys [content error]}] (reset! seen error) [:main "HOST" content])
                          :i18n           {:dict {:en {:hi "Hello"}} :default-locale :en}
                          :sessionless    {"/sl" (fn [_] (swap! ran conj :sl) {:status 200 :headers {} :body "sl"})}})
        see    (partial observe app ran seen)
        served (fn [method path params body]
                 [200 (pr-str [params body]) [(if (= path "/m") :m :f)] ::never (access (str method " " path " 200 <n>ms"))])
        bare   (fn [method path] [400 (page 400 (frag 400)) [] ::never (access (str method " " path " 400 <n>ms"))])
        get-q  (fn [query] (with-query (request :get "/f" nil nil) query))
        post   (fn [body] (request :post "/f" U body))]
    ;; Witnesses first: each rules out one other cause of the invariant's red.
    (let [[status _ _ _ log] (see (mock/request :get "/boom"))]
      (is (= [500 [[:error "java.lang.IllegalStateException"] [:info nil]]] [status (mapv #(subvec % 0 2) log)])
          "witness: the log capture is live and records an ERROR — so 'no ERROR' below is not vacuous"))
    (is (= (served "GET" "/f" {"a" "A" "b" "x"} nil) (see (get-q "a=%41&b=x")))
        "witness: a query of the refused rows' shape, every escape whole, is served with every pair — so a 400 below is the escape's")
    (is (= (served "POST" "/f" {"a" "A" "b" "x"} "") (see (post "a=%41&b=x")))
        "witness: the same as an urlencoded body is served with every pair — the body params read is the one the client sent")
    (is (= (served "POST" "/f" {"a" "1" "b" "two words" "c" "é" "d" "" "e" "" "q" "1"} "")
           (see (with-query (post "a=1&b=two+words&c=%C3%A9&d=&e") "q=1")))
        "witness: a body the guard read reaches params whole — every pair, a plus as a space, a two-byte escape, an empty value and a bare key; one missing means the guard handed on less than it read")
    (is (= (served "POST" "/f" {"a" "1" "b" "2"} "") (see (raw :post "/f" U (.getBytes "a=1&b=2" "ISO-8859-1") :length? false)))
        "witness: a body with no Content-Length is read to its end and handed on whole")
    ;; Escapes Ring decodes are not this refusal, whatever they decode to (the user's
    ;; decision, 2026-12-19: bytes that are no text arrive as U+FFFD, as before).
    (doseq [[label r expected]
            [["a lone UTF-8 lead byte, in the query" (get-q "a=%C3") (served "GET" "/f" {"a" "\uFFFD"} nil)]
             ["a lone UTF-8 lead byte, in the body" (post "a=%C3") (served "POST" "/f" {"a" "\uFFFD"} "")]
             ["bytes that are no UTF-8, and a control character" (post "a=%FF&b=%01+c") (served "POST" "/f" {"a" "\uFFFD" "b" "\u0001 c"} "")]
             ["an escaped percent" (get-q "a=%25zz") (served "GET" "/f" {"a" "%zz"} nil)]
             ["lower-case hex digits" (get-q "a=%e9&b=%4a") (served "GET" "/f" {"a" "\uFFFD" "b" "J"} nil)]
             ["an ISO-8859-1 body: an escape and a raw byte" (request :post "/f" (str U "; charset=ISO-8859-1") "a=%E9&b=\u00e9&c=1")
              (served "POST" "/f" {"a" "é" "b" "é" "c" "1"} "")]
             ;; Ring reads a UTF-16BE body as UTF-16BE text and then %41 as a lone byte of
             ;; that charset; read as UTF-8 or ISO-8859-1 it would be NULs and a refusal.
             ["a UTF-16BE body, read in its own charset" (raw :post "/f" (str U "; charset=UTF-16BE") (utf-16be "a=%41&b=x"))
              (served "POST" "/f" {"a" "\uFFFD" "b" "x"} "")]
             ["an empty body" (post "") (served "POST" "/f" {} "")]
             ;; ring-mock builds this, as a host's own tests do: a form type and no body.
             ["a form type with no body at all" (request :post "/f" U nil) (served "POST" "/f" {} nil)]
             ["an empty query" (get-q "") (served "GET" "/f" {} nil)]
             ["a JSON body holding one, read by the route as sent" (request :post "/f" "application/json" "{\"a\":\"%zz\"}")
              (served "POST" "/f" {} "{\"a\":\"%zz\"}")]
             ["a text body holding one" (request :post "/f" "text/plain" "a=%zz") (served "POST" "/f" {} "a=%zz")]
             ["a multipart field holding one: parts are not percent-decoded" (request :post "/m" MP (multipart [["a" "%zz"]]))
              (served "POST" "/m" {"a" "%zz"} "")]]]
      (is (= expected (see r))
          (str label ": served with every pair as Ring decodes it. A 400 means the guard refused what Ring reads"
               " (the pattern over-matching, or the body read in another charset than Ring's); fewer pairs, or a"
               " body other than the one sent, means the guard consumed it and did not hand it on")))
    (doseq [[label r expected]
            [["a sessionless route" (with-query (request :get "/sl" nil nil) "a=%zz") [200 "sl" [:sl]]]
             ["a sessionless route's form body" (request :post "/sl" U "a=%zz") [200 "sl" [:sl]]]
             ["a base asset" (with-query (request :get "/wb/htmx.min.js" nil nil) "a=%zz") [200 [] []]]]]
      (is (= expected (let [[s b r'] (see r)] [s (if (string? b) b []) r']))
          (str label ": never reaches params, so never this refusal — a 400 means the guard sits outside the split")))
    ;; The invariant: Ring would drop the pair, so nothing runs.
    ;; Beside the measured forms, one just past each edge of the three hex ranges (`/` and
    ;; `:` around 0-9, `@` and `G` around A-F, a backtick and `g` around a-f), in each of
    ;; the two digit positions: Ring drops every one, so a class widened by one character,
    ;; in either position, must red.
    (doseq [form ["a=%zz&b=x" "b=x&a=%zz" "%zz=1" "b%=1" "a=%" "%" "a=%4" "a=%2" "a=%4g" "a=%u0041" "a=%%41" "a=%41%"
                  "a=%/1&b=x" "a=%1:&b=x" "a=%@1&b=x" "a=%G1&b=x" "a=%`1&b=x" "a=%1g&b=x"
                  "a=%1/&b=x" "a=%:1&b=x" "a=%1@&b=x" "a=%1G&b=x" "a=%1`&b=x" "a=%g1&b=x"
                  ;; A sign, which a hex parser like Integer/parseInt accepts and Ring does not.
                  "a=%+f&b=x" "a=%-f&b=x"]
            [where r method path] [["in the query" (get-q form) "GET" "/f"]
                                   ["in an urlencoded body" (post form) "POST" "/f"]]]
      (is (= (bare method path) (see r))
          (str (pr-str form) " " where ": the base's bare 400, no route run, only the access line logged. A 200 with"
               " fewer pairs than sent means Ring dropped the pair (the guard absent, or blind to this form or"
               " position); a 500 with an :error entry means the read or the charset threw; HOST or a datum in `seen`"
               " means the host's renderer; a 413 or 415 means the order moved")))
    (doseq [[label r method path]
            [["an ISO-8859-1 body" (request :post "/f" (str U "; charset=ISO-8859-1") "a=%E9&b=%zz") "POST" "/f"]
             ;; Read as UTF-16BE text, the body holds a `%` and `zz`; read as bytes, NULs.
             ["a UTF-16BE body" (raw :post "/f" (str U "; charset=UTF-16BE") (utf-16be "a=%zz&b=x")) "POST" "/f"]
             ["a body with no Content-Length" (raw :post "/f" U (.getBytes "a=%zz" "ISO-8859-1") :length? false) "POST" "/f"]
             ["a body whose escape lies 52 bytes in" (post (str "b=" (apply str (repeat 50 "x")) "&a=%zz")) "POST" "/f"]
             ;; Digits that are no ASCII: the query only, since a body here is ISO-8859-1 bytes.
             ["fullwidth digits in the query" (get-q "a=%４１&b=x") "GET" "/f"]
             ["a malformed query beside a whole form body" (with-query (post "a=1") "q=%zz") "POST" "/f"]
             ["a malformed body beside a whole query" (with-query (post "a=%zz&b=x") "q=1") "POST" "/f"]
             ["a query beside a JSON body" (with-query (request :post "/f" "application/json" "{}") "a=%zz") "POST" "/f"]
             ["a query beside a declared multipart body" (with-query (request :post "/m" MP (multipart [["a" "1"]])) "a=%zz")
              "POST" "/m"]]]
      (is (= (bare method path) (see r))
          (str label ": the base's bare 400 — a 200 with fewer pairs means Ring dropped what the guard did not see")))
    ;; Order: the charset's 415 is decided first, and the body limit before the read.
    (is (= [415 (page 415 (frag 415)) [] ::never (access "POST /f 415 <n>ms")]
           (see (request :post "/f" (str U "; charset=nope-zz") "a=%zz")))
        "an unknown charset and a malformed escape: the charset's 415 — a 400 means this guard runs before the 415 and read the body in a charset it could not have")
    (is (= [415 (page 415 (frag 415)) [] ::never (access "GET /f 415 <n>ms")]
           (see (with-query (request :get "/f" (str U "; charset=nope-zz") nil) "a=%zz")))
        "an unknown charset and a malformed query: the charset's 415")
    (let [long-body (str "a=%zz" (apply str (repeat 100 "x")))]
      (is (= [413 (str "<!DOCTYPE html>\n<main>HOST" (frag 413) "</main>") [] {:status 413 :wb/limit :body} (access "POST /f 413 <n>ms")]
             (see (post long-body)))
          "a body declared past the limit: the host's 413, as before — the limit emptied it before this guard read it")
      (is (= [413 (page 413 (frag 413)) [] ::never (access "POST /f 413 <n>ms")]
             (see (raw :post "/f" U (.getBytes long-body "ISO-8859-1") :length? false)))
          "a body past the limit with no Content-Length: the 413 the limit throws from the guard's read, answered by the outer boundary with only the access line — a 500 or an ERROR means the read swallowed or rewrapped the limit's datum"))))

(deftest a-nul-in-a-name-or-a-value-of-the-query-or-of-an-urlencoded-body-is-the-bases-bare-400--no-route-runs--and-nothing-but-a-decoded-nul-is-refused
  (let [ran  (atom []) seen (atom ::never) asked (atom [])
        echo (fn [k] (fn [r] (swap! ran conj k)
                       {:status 200 :body (pr-str [(into (sorted-map) (:params r)) (some-> (:body r) slurp)])}))
        app  (wb/handler {:routes         [["/f" {:get (echo :f) :post (echo :f)}]
                                           ["/m" {:wb/multipart {:max-file-size 12} :post (echo :m)}]
                                           ["/boom" {:get (fn [_] (throw (IllegalStateException. "x")))}]]
                          :session        {:key KEY}
                          :csrf           false
                          :max-body-bytes 64
                          :error-layout   (fn [{:keys [content error]}] (reset! seen error) [:main "HOST" content])
                          :i18n           {:dict {:en {:hi "Hello"}} :default-locale :en
                                            :locale-fn (fn [r] (swap! asked conj (:params r)) nil)}
                          :sessionless    {"/sl" (fn [_] (swap! ran conj :sl) {:status 200 :headers {} :body "sl"})}})
        see    (partial observe app ran seen)
        served (fn [method params body]
                 [200 (pr-str [params body]) [:f] ::never (access (str method " /f 200 <n>ms"))])
        bare   (fn [status method path] [status (page status (frag status)) [] ::never (access (str method " " path " " status " <n>ms"))])
        get-q  (fn [query] (with-query (request :get "/f" nil nil) query))
        post   (fn [body] (request :post "/f" U body))
        wide   (fn [s] (raw :post "/f" (str U "; charset=UTF-16BE") (utf-16be s)))
        long-body (str "a=%00" (apply str (repeat 100 "x")))]
    (let [[status _ _ _ log] (see (mock/request :get "/boom"))]
      (is (= [500 [[:error "java.lang.IllegalStateException"] [:info nil]]] [status (mapv #(subvec % 0 2) log)])
          "witness: the log capture is live and records an ERROR — so 'no ERROR' below is not vacuous"))
    ;; Served rows first: each is a refused row's twin, one character away from it, or a
    ;; NUL that is not a decoded parameter's. A 400 here means something wider is judged.
    (doseq [[label r expected]
            [["the character after NUL, a tab and a line break, in the query" (get-q "a%01=%01%09%0A&a=1") (served "GET" {"a" "1" "a\u0001" "\u0001\t\n"} nil)]
             ["the same in a form" (post "a%01=%01%09%0A&a=1") (served "POST" {"a" "1" "a\u0001" "\u0001\t\n"} "")]
             ["an escaped %00, which decodes to three characters" (get-q "a=%2500") (served "GET" {"a" "%00"} nil)]
             ["a UTF-16BE body, NULs in its bytes and none in its text" (wide "a=1&b=x") (served "POST" {"a" "1" "b" "x"} "")]
             ["a UTF-16BE body whose %00 is half of an A" (wide "a=%00%41") (served "POST" {"a" "A"} "")]
             ["a query decoded as UTF-16BE, whose %00 is half of an A" (with-query (request :get "/f" (str U "; charset=UTF-16BE") nil) "a=%00%41")
              (served "GET" {"a" "A"} nil)]
             ["a JSON body, which its route reads" (request :post "/f" "application/json" "{\"a\":\"\u0000\"}")
              (served "POST" {} "{\"a\":\"\u0000\"}")]
             ["a sessionless route's query" (with-query (request :get "/sl" nil nil) "a=%00") [200 "sl" [:sl] ::never (access "GET /sl 200 <n>ms")]]
             ["a sessionless route's form" (request :post "/sl" U "a=%00") [200 "sl" [:sl] ::never (access "POST /sl 200 <n>ms")]]]]
      (is (= expected (see r)) (str label ": served as sent")))
    (is (= 200 (first (see (with-query (request :get "/wb/htmx.min.js" nil nil) "a=%00")))) "a base asset's query: never read, never refused")
    (doseq [[label r method path]
            [["a value, in the query" (get-q "a=%00") "GET" "/f"]
             ["a name, in the query" (get-q "%00=1") "GET" "/f"]
             ["mid-value, in the query" (get-q "b=1&a=x%00y") "GET" "/f"]
             ["a repeated field's second value, in the query" (get-q "a=1&a=%00") "GET" "/f"]
             ["a repeated field's first value, in the query" (get-q "a=%00&a=1") "GET" "/f"]
             ["a value, in a form" (post "a=%00") "POST" "/f"]
             ["a name, in a form" (post "x%00=1") "POST" "/f"]
             ["a repeated field's second value, in a form" (post "a=1&a=%00") "POST" "/f"]
             ["a raw NUL byte, in a form" (post "a=x\u0000y") "POST" "/f"]
             ["a UTF-16BE form" (wide "a=%00%00") "POST" "/f"]
             ;; Ring's :params shows a route the query's value under a name both carry.
             ["a form's value the query hides" (with-query (post "a=%00") "a=1") "POST" "/f"]
             ["a query's value beside the form's" (with-query (post "a=1") "a=%00") "POST" "/f"]
             ["a query beside a JSON body" (with-query (request :post "/f" "application/json" "{}") "a=%00") "POST" "/f"]
             ["a query beside a declared multipart body" (with-query (request :post "/m" MP (multipart [["a" "1"]])) "a=%00") "POST" "/m"]
             ["a query beside a body past the limit" (with-query (post long-body) "a=%00") "POST" "/f"]]]
      (is (= (bare 400 method path) (see r))
          (str label ": the base's bare 400, no route run, only the access line. A 200 shows the NUL reaching the route"
               " (the guard absent, or blind to this place); HOST or a datum in `seen` means the host's renderer")))
    ;; The host's own code that reads the params before any route does.
    (reset! asked [])
    (see (get-q "a=%01"))
    (is (= [{"a" "\u0001"}] @asked) "witness: the host's :locale-fn is asked, and reads the params")
    (see (get-q "a=%00"))
    (is (= [{"a" "\u0001"}] @asked) "and is not asked with a NUL in them: a second entry means the refusal comes after it")
    (doseq [[label r method] [["a form" (request :post "/f" (str U "; charset=nope-zz") "a=%00") "POST"]
                              ["a query" (with-query (request :get "/f" (str U "; charset=nope-zz") nil) "a=%00") "GET"]]]
      (is (= (bare 415 method "/f") (see r)) (str label " in an unknown charset: the 415, decided before anything is decoded")))
    (is (= [413 (str "<!DOCTYPE html>\n<main>HOST" (frag 413) "</main>") [] {:status 413 :wb/limit :body} (access "POST /f 413 <n>ms")]
           (see (post long-body)))
        "a body declared past the limit: the host's 413 as before, its text never read")))

(defn- parts
  "A multipart body over boundary B, each part its header lines after `form-data; ` and its
  content, written as given: for a header no helper would let a test write."
  [& heads-and-contents]
  (str (str/join (for [[head content] (partition 2 heads-and-contents)]
                   (str "--B\r\nContent-Disposition: form-data; " head "\r\n\r\n" content "\r\n")))
       "--B--\r\n"))

(deftest a-nul-in-a-declared-multipart-bodys-field-or-in-a-files-name-or-type-is-the-hosts-400--its-files-deleted--and-a-files-content-is-never-judged
  (let [ran      (atom []) seen (atom ::never) created (atom nil)
        original @#'wb/request-store
        app-with (fn [csrf?]
                   (wb/handler {:routes       [["/m" {:wb/multipart {:max-file-size 12}
                                                      :post (fn [r] (swap! ran conj :m)
                                                              {:status 200 :body (pr-str (update-vals (:multipart-params r)
                                                                                                      #(if (map? %) (dissoc % :tempfile) %)))})}]
                                                ["/nm" {:post (fn [r] (swap! ran conj :nm) {:status 200 :body (pr-str (:params r))})}]]
                                :session      {:key KEY}
                                :csrf         csrf?
                                :i18n         {:dict {:en {:hi "Hello"} :es {:hi "Hola"}} :default-locale :en :locales [:en :es]}
                                :error-layout (fn [{:keys [content request error]}]
                                                (reset! seen error)
                                                [:main [:h1 ((:wb/tr request) [:hi])] content])}))
        app      (app-with false)
        send     (fn [app path ct body] (observe app ran seen (request :post path ct body :language "es")))
        host     (fn [status] [status (str "<!DOCTYPE html>\n<main><h1>Hola</h1>" (frag status) "</main>") [] {:status status}
                               (access (str "POST /m " status " <n>ms"))])
        ok       (fn [params] [200 (pr-str params) [:m] ::never (access "POST /m 200 <n>ms")])]
    (with-redefs-fn {#'wb/request-store (fn [files max-files] (reset! created files) (original files max-files))}
      (fn []
        (is (= (ok {"a" "%00" "b" "\u0001"}) (send app "/m" MP (parts "name=\"a\"" "%00" "name=\"b\"" "\u0001")))
            "witness: the same route and shape is served, a part's text not percent-decoded, another control character kept")
        (is (= (ok {"f" {:filename "a.txt" :content-type "text/plain" :size 3}})
               (send app "/m" MP (parts "name=\"f\"; filename=\"a.txt\"\r\nContent-Type: text/plain" "\u0000\u0000\u0000")))
            "a file whose content is NULs, as any binary's may be: served, its content never judged")
        (is (= [200 "{}" [:nm]] (subvec (send app "/nm" MP (parts "name=\"a\"" "\u0000")) 0 3))
            "a route that declared no :wb/multipart parses nothing, so nothing is refused")
        (doseq [[label body]
                [["a field's value" (parts "name=\"a\"" "x\u0000y")]
                 ["a field's name" (parts "name=\"a\u0000b\"" "x")]
                 ["a repeated field's second value" (parts "name=\"a\"" "1" "name=\"a\"" "\u0000")]
                 ["a file's type" (parts "name=\"f\"; filename=\"a.txt\"\r\nContent-Type: text/\u0000plain" "x")]
                 ["the type of one of two files under a name" (parts "name=\"f\"; filename=\"a.txt\"" "x"
                                                                     "name=\"f\"; filename=\"b.txt\"\r\nContent-Type: text/\u0000plain" "x")]
                 ;; The parser throws on these itself, whatever the check after it does.
                 ["a file's name" (parts "name=\"f\"; filename=\"a\u0000.txt\"" "x")]
                 ["a file's name, percent-encoded as RFC 5987 has it" (parts "name=\"f\"; filename*=UTF-8''a%00.txt" "x")]
                 ["a file's name, encoded as RFC 2047 has it" (parts "name=\"f\"; filename=\"=?UTF-8?Q?a=00b?=\"" "x")]
                 ;; Half of a surrogate pair, which UTF-32 decodes to and no path can hold.
                 ["a file's name that is no text, without a NUL" (parts "name=\"f\"; filename*=UTF-32BE''%00%00%D8%00" "x")]]]
          (is (= (host 400) (send app "/m" MP body))
              (str label ": the host's 400 page in Spanish, datum exactly {:status 400}, the route not run. A 500 with an"
                   " InvalidPathException is the parser's own refusal uncaught; a 413 means it was folded into the size"
                   " refusal; a 200 shows the NUL reaching the route; a page without 'Hola' is the bare one")))
        (is (= (host 400) (send app "/m" MP (parts "name=\"f\"; filename=\"a.txt\"" "x" "name=\"a\"" "\u0000")))
            "a whole file, then a field with a NUL: the 400")
        (is (= [false] (mapv #(.exists ^java.io.File %) @@created)) "and the one file written before the refusal is gone")
        (is (= (host 413) (send app "/m" MP (parts "name=\"a\"" "\u0000 longer than twelve bytes")))
            "a field past the size, a NUL in it: the parser's 413, which comes first")
        (is (= (host 415) (send app "/m" MP (parts "name=\"a\"\r\nContent-Type: text/plain; charset=nope-zz" "\u0000")))
            "a part in an unknown charset, a NUL in it: the 415, since it was never decoded")
        (is (= 403 (first (send (app-with true) "/m" MP (parts "name=\"a\"" "x")))) "witness: with CSRF on, this request is a 403")
        (is (= (host 400) (send (app-with true) "/m" MP (parts "name=\"a\"" "\u0000")))
            "with CSRF on: the 400, since the token would be read from what is refused")))
    ;; Under a locale that cannot write a name the parser throws on it too, whatever the
    ;; client sent: the server's fault, never a 400. This JVM's writes every one, so the
    ;; exception it would throw is thrown here.
    (with-redefs-fn {#'wb/request-store (fn [_ _] (throw (java.nio.file.InvalidPathException. "caf\u00e9" "Malformed input")))}
      (fn []
        (let [[status _ ran* seen* log] (send app "/m" MP (parts "name=\"a\"" "x"))]
          (is (= [500 [] {:status 500} [[:error "java.nio.file.InvalidPathException"] [:info nil]]]
                 [status ran* seen* (mapv #(subvec % 0 2) log)])
              "a name refused for another reason than a NUL stays the server's 500, its exception logged"))))))
