(ns dev.arkaitz.web-base.scripts-test
  "A page whose script calls the server (since 0.22.0): `security/csrf-meta`, the token
  where a script reads it and the header to send it in; and the config's `:scripts`, the
  only scripts a page loads since 0.31.0, refused unless each is a local path. Every
  literal was measured once through the stack and typed here, never built from the vars
  it checks."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [dev.arkaitz.web-base :as wb]
            [dev.arkaitz.web-base.render :as render]
            [dev.arkaitz.web-base.security :as security]
            [dev.arkaitz.web-base.session :as session]
            [dev.arkaitz.web-base.shell :as shell]
            [dev.arkaitz.web-base.testing :as testing]
            [ring.mock.request :as mock])
  (:import [clojure.lang ExceptionInfo]))

(def ^:private KEY "AAAAAAAAAAAAAAAAAAAAAA==")
(def ^:private HEAD-START "<head><meta charset=\"utf-8\"><meta content=\"width=device-width, initial-scale=1\" name=\"viewport\">")
(def ^:private CSS "<link href=\"/wb/wb.css\" rel=\"stylesheet\">")
(def ^:private CSP "script-src 'nonce-{nonce}'")

(defn- nonce-of [response]
  (second (re-find #"^script-src 'nonce-([A-Za-z0-9+/]{22}==)'$" (str (get-in response [:headers "Content-Security-Policy"])))))

(defn- sign-in [app]
  (let [login (app (mock/header (mock/request :post "/login") "Sec-Fetch-Site" "same-origin"))]
    (is (= 303 (:status login)) "witness: the sign-in passed CSRF and redirected")
    (is (seq (testing/cookies login)) "witness: and set the session cookie")
    login))

(def ^:private login-route
  ["/login" {:post (fn [_] (session/rotate {:status 303 :headers {"Location" "/"} :body ""} {:user "ann"}))}])

;; --- csrf-meta -------------------------------------------------------------------------

(deftest csrf-meta-is-the-literal-meta-a-script-reads--only-for-a-session-that-holds-a-token--and-reading-it-marks-it-used
  (let [stored (fn [flag] {::security/csrf-stored true :anti-forgery-token "T<&\"" ::security/csrf-used flag})]
    (is (= "T<&\"" (security/csrf-token (stored (volatile! false)))) "witness: csrf-token itself answers this request")
    (is (= [:meta {:name "csrf-token" :content "T<&\"" :data-header "X-CSRF-Token"}] (security/csrf-meta (stored (volatile! false))))
        "the meta: its name, the session's token, and the header to send it in")
    (is (= "<meta content=\"T&lt;&amp;&quot;\" data-header=\"X-CSRF-Token\" name=\"csrf-token\">"
           (render/html (security/csrf-meta (stored (volatile! false)))))
        "as a page carries it, escaped")
    (is (= ["csrf-token" "csrf-token"] [security/csrf-meta-name (:name (second (security/csrf-meta (stored (volatile! false)))))])
        "csrf-meta-name is the name the meta carries")
    (let [flag (volatile! false)]
      (security/csrf-meta (stored flag))
      (is (true? @flag) "reading the meta marks the token used, as a form does"))
    (let [flag (volatile! false)]
      (is (nil? (security/csrf-meta {:anti-forgery-token "T" ::security/csrf-used flag}))
          "an anonymous request carrying the library's token answers no meta — never one with an empty content")
      (is (false? @flag) "and marks nothing"))
    (is (nil? (security/csrf-meta {})) "a request with no token at all: nothing")
    (is (= "F" (:content (second (security/csrf-meta {::security/csrf-fresh (volatile! "F") :anti-forgery-token "F"}))))
        "a rotation minting a token: the minted one")))

(deftest the-meta-carries-the-token-csrf-accepts-under-the-header-it-names--marks-it-used--and-an-anonymous-visitor-gets-none
  (let [app    (wb/handler {:routes   [["/meta" {:wb/layouts [shell/page]
                                                 :get  (fn [r] {:status 200 :body [:p "x"] :wb/slots {:head (security/csrf-meta r)}})
                                                 :post (fn [_] {:status 200 :body [:p "posted"]})}]
                                       ["/plain" {:wb/layouts [shell/page] :get (fn [_] {:status 200 :body [:p "x"]})}]
                                       login-route]
                           :session  {:key KEY}
                           :security {:csp CSP}})
        login  (sign-in app)
        in     (app (testing/with-cookies (mock/request :get "/meta") login))
        [_ content header] (re-find #"<meta content=\"([^\"]+)\" data-header=\"([^\"]+)\" name=\"csrf-token\">" (str (:body in)))
        post   (fn [& headers] (let [r (reduce (fn [q [k v]] (mock/header q k v))
                                                (testing/with-cookies (mock/request :post "/meta") login) (partition 2 headers))
                                     out (app (mock/header r "Accept" "text/plain"))]
                                 [(:status out) (:body out)]))]
    (is (= 200 (:status in)) "witness: the signed-in page was served")
    (is (and (string? content) (re-matches #"[A-Za-z0-9+/]{80}" content)) "witness: the meta rendered, carrying an 80-character token")
    (is (= "X-CSRF-Token" header) "the header it names is the one the shell's htmx sends")
    (is (str/includes? (:body in) (str "<script defer nonce=\"" (nonce-of in) "\" src=\"/wb/htmx.min.js\"></script>"
                                       "<script defer nonce=\"" (nonce-of in) "\" src=\"/wb/nav.js\"></script>"
                                       "<meta content=\"" content "\" data-header=\"X-CSRF-Token\" name=\"csrf-token\"></head>"))
        "the meta sits in the head, after the base's scripts")
    (is (= [200 "<!DOCTYPE html>\n<html>"] (update (post header content) 1 #(subs % 0 22)))
        "the meta's token, sent under the meta's header, is accepted")
    (is (= 403 (first (post))) "without it: refused")
    (is (= 403 (first (post header "nope"))) "a wrong token: refused")
    (is (= content (testing/csrf-token in)) "reading it marked the token used: the shell sends the same one from <body>")
    (let [plain (app (testing/with-cookies (mock/request :get "/plain") login))]
      (is (= [nil nil] [(testing/csrf-token plain) (re-find #"csrf-token" (:body plain))])
          "control: the same visitor on a page that reads no token gets none — the meta is what read it")
      (is (= ["no-store" "no-store"] [(get-in in [:headers "Cache-Control"]) (get-in plain [:headers "Cache-Control"])])
          "both pages are uncached, as every page of a session is: the meta adds nothing there, and takes nothing away"))
    (let [anon (app (mock/request :get "/meta"))]
      (is (str/ends-with? (:body anon) "</head><body><main class=\"wb-main\" tabindex=\"-1\"><p>x</p></main></body></html>")
          "witness: the anonymous page rendered, its body bare")
      (is (= [false false nil []] [(str/includes? (:body anon) "csrf-token") (str/includes? (:body anon) "data-header")
                                    (get-in anon [:headers "Cache-Control"]) (testing/header-values (:headers anon) "Set-Cookie")])
          "an anonymous visitor gets no meta, and the page stays cacheable and session-free"))))

;; --- scripts ---------------------------------------------------------------------------

(def ^:private hostile
  [["a relative path" ["app.js"]]
   ["another origin's" ["//evil.example/x.js"]]
   ["a backslash first" ["/\\evil.example/x.js"]]
   ["a backslash inside" ["/a\\b.js"]]
   ["a tab" ["/\t/evil.example/x.js"]]
   ["a space first" ["/ a.js"]]
   ["a space inside" ["/a b.js"]]
   ["a scheme" ["https://evil.example/x.js"]]
   ["a keyword inside" [:x]]
   ["one string, not a vector" "/app.js"]
   ["a map" {:src "/a.js"}]
   ["a set, whose order is no order" #{"/a.js"}]
   ["a control character first" ["/\u0001a.js"]]
   ["a control character inside" ["/a\u0001b.js"]]
   ["a delete" ["/a\u007Fb.js"]]])

(deftest a-config-script-that-is-not-a-local-path-is-refused-when-the-handler-is-built--naming-the-key-and-the-value
  (let [hi    (fn [_] {:status 200 :body [:p "x"]})
        built (fn [scripts] (try (wb/handler {:routes [["/" {:wb/layouts [shell/page] :get hi}]] :session {:key KEY}
                                              :security {:csp CSP} :scripts scripts})
                                 (catch ExceptionInfo e [(ex-message e) (ex-data e)])))]
    (is (= [true false false false] (mapv render/local-path? ["/a/x.js" "//a" "/\\a" nil])) "the predicate, on its edges")
    (is (= 15 (count hostile)) "the hostile list keeps its fifteen cases: shrinking it is a change to this test, seen here")
    (let [r ((built ["/ok.js"]) (mock/request :get "/"))]
      (is (string? (nonce-of r)) "witness: the CSP header carries a nonce")
      (is (str/includes? (:body r) (str "<script defer nonce=\"" (nonce-of r) "\" src=\"/ok.js\"></script>"))
          "control: a local path builds and is linked under the nonce"))
    (is (fn? (built '("/l.js"))) "control: any sequence of local paths builds, a list too")
    (doseq [[label bad] hostile]
      (testing label
        (is (= [(str "web-base: :scripts is a vector of local paths, each starting with one / and holding no backslash,"
                     " space or control character — never another origin's")
                {:config-key [:scripts] :value bad}]
               (built bad))
            "wb/handler refuses it, naming the key and the value")
        (is (= [(str "web-base: :scripts is a vector of local paths, each starting with one / and holding no backslash,"
                     " space or control character — never another origin's")
                {:config-key [:scripts] :value bad}]
               (try (wb/handler {:routes [["/" {:get (fn [_] {:status 200 :body "x"})}]] :session {:key KEY} :scripts bad
                                 :plugins [{:wb.plugin/name :p :assets {:path "/p/" :root "public"} :scripts ["/p/p.js"]}]})
                    (catch ExceptionInfo e [(ex-message e) (ex-data e)])))
            "and so it does beside a plugin's scripts, which are merged only after the check: the value as the host wrote it")))))

(deftest wb-router-and-wb-expand-refuse-a-config-path-that-is-not-local-too--as-the-handler-does
  (let [refusal (fn [k v] [(str "web-base: " k " is a vector of local paths, each starting with one / and holding no backslash,"
                                " space or control character — never another origin's")
                           {:config-key [(keyword (subs k 1))] :value v}])
        thrown  (fn [f] (try (f) ::built (catch ExceptionInfo e [(ex-message e) (ex-data e)])))
        routes  [["/" {:get (fn [_] {:status 200 :body "x"})}]]]
    (is (= ::built (thrown #(wb/router {:routes routes :scripts ["/ok.js"] :stylesheets ["/ok.css"]})))
        "control: local paths build a router")
    (doseq [[k v] [[":scripts" #{"/x.js"}] [":scripts" "/x.js"] [":stylesheets" #{"/x.css"}] [":stylesheets" ["//evil.example/x.css"]]]]
      (is (= (refusal k v) (thrown #(wb/router {:routes routes (keyword (subs k 1)) v}))) (str "wb/router refuses " k " " (pr-str v)))
      (is (= (refusal k v) (thrown #(wb/expand {:routes routes (keyword (subs k 1)) v}))) (str "wb/expand refuses " k " " (pr-str v))))))
