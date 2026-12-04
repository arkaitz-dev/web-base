(ns dev.arkaitz.web-base.plugin-scripts-test
  "A plugin's `:scripts`, and the config's (since 0.25.0): local paths under the plugin's
  own asset root, loaded by the shell on every page after the base's scripts, under the
  response's CSP nonce, each once — the only scripts a page loads (since 0.31.0), so a
  whole-page htmx GET gets what a navigation gets. Every literal was measured once
  through the stack and typed here."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [dev.arkaitz.web-base :as wb]
            [dev.arkaitz.web-base.plugin :as plugin]
            [dev.arkaitz.web-base.shell :as shell]
            [ring.mock.request :as mock])
  (:import [clojure.lang ExceptionInfo]))

(def ^:private KEY "AAAAAAAAAAAAAAAAAAAAAA==")
(def ^:private CSP "script-src 'nonce-{nonce}'")

(defn- attempt
  "`[message data]` of what `f` throws, or ::built."
  [f]
  (try (f) ::built (catch ExceptionInfo e [(ex-message e) (ex-data e)])))

(defn- nonce-of [response]
  (second (re-find #"^script-src 'nonce-([A-Za-z0-9+/]{22}==)'$" (str (get-in response [:headers "Content-Security-Policy"])))))

(defn- head-of [response]
  (second (re-find #"<head>(.*)</head>" (str (:body response)))))

(def ^:private plugins
  [{:wb.plugin/name :a :assets {:path "/a/" :root "public"} :scripts ["/a/1.js" "/a/2.js"]}
   {:wb.plugin/name :b :assets {:path "/b/" :root "public"} :scripts ["/b/1.js"]}])

(def ^:private app
  (wb/handler {:routes       [["" {:wb/layouts [shell/page]}
                               ["/" {:get (fn [_] {:status 200 :body [:p "hi"]})}]]]
               :session      {:key KEY}
               :security     {:csp CSP}
               :error-layout shell/page
               :scripts      ["/host.js"]
               :plugins      plugins}))


(defn- tags [nonce srcs]
  (apply str (for [src srcs] (str "<script defer nonce=\"" nonce "\" src=\"" src "\"></script>"))))

;; --- refusals ------------------------------------------------------------------------

(deftest a-plugin-script-is-a-plain-path-under-its-own-asset-root--refused-naming-the-plugin-and-the-path
  (let [ok  {:wb.plugin/name :a :assets {:path "/a/" :root "x"}}
        exp #(attempt (fn [] (plugin/expand {:routes [] :plugins [(assoc ok :scripts %)]})))]
    (is (= ::built (exp ["/a/x.js" "/a/.x.js" "/a/..x.js" "/a/x/y.js?v=1"]))
        "control: paths under the root, dots inside a name, build")
    (doseq [[label scripts message]
            [["outside its root" ["/b/x.js"] "web-base: plugin :a lists script \"/b/x.js\" outside its own :assets path \"/a/\""]
             ["another origin's" ["//evil.example/a/x.js"]
              "web-base: plugin :a lists script \"//evil.example/a/x.js\" outside its own :assets path \"/a/\""]
             ["not a string" [:x] "web-base: plugin :a lists script :x outside its own :assets path \"/a/\""]
             ["a set, whose order is no order" #{"/a/x.js"}
              "web-base: plugin :a lists its scripts as a vector of paths, in the order they load, not as #{\"/a/x.js\"}"]
             ["one string, not a vector" "/a/x.js"
              "web-base: plugin :a lists its scripts as a vector of paths, in the order they load, not as \"/a/x.js\""]
             ["a space" ["/a/x y.js"]
              (str "web-base: plugin :a lists script \"/a/x y.js\", which is not a plain path under \"/a/\":"
                   " no backslash, space, control character or dot segment")]
             ["a backslash, which a browser reads as a slash" ["/a/\\x.js"]
              (str "web-base: plugin :a lists script \"/a/\\\\x.js\", which is not a plain path under \"/a/\":"
                   " no backslash, space, control character or dot segment")]
             ["a climb out of the root" ["/a/../x.js"]
              (str "web-base: plugin :a lists script \"/a/../x.js\", which is not a plain path under \"/a/\":"
                   " no backslash, space, control character or dot segment")]
             ["a percent-encoded climb, which a browser resolves too" ["/a/%2E%2e/x.js"]
              (str "web-base: plugin :a lists script \"/a/%2E%2e/x.js\", which is not a plain path under \"/a/\":"
                   " no backslash, space, control character or dot segment")]
             ["a single dot segment" ["/a/./x.js"]
              (str "web-base: plugin :a lists script \"/a/./x.js\", which is not a plain path under \"/a/\":"
                   " no backslash, space, control character or dot segment")]]]
      (is (= [message {:config-key [:plugins 0 :scripts]}] (exp scripts)) (str "refused: " label)))
    (is (= ["web-base: plugin :a lists script \"/a/x.js\" outside its own :assets path nil" {:config-key [:plugins 0 :scripts]}]
           (attempt #(plugin/expand {:routes [] :plugins [{:wb.plugin/name :a :scripts ["/a/x.js"]}]})))
        "refused: a plugin with no asset root")))

(deftest the-handler-refuses-config-scripts-that-are-not-local-or-are-given-twice
  (let [app #(attempt (fn [] (wb/handler (merge {:routes [["/" {:get (fn [_] {:status 200 :body "x"})}]] :session {:key KEY}} %))))]
    (is (= ::built (app {:scripts ["/host.js"]})) "control: a local path builds")
    (is (= [(str "web-base: :scripts is a vector of local paths, each starting with one / and holding no backslash,"
                 " space or control character — never another origin's")
            {:config-key [:scripts] :value ["//evil.example/x.js"]}]
           (app {:scripts ["//evil.example/x.js"]}))
        "another origin's")
    (is (= ["web-base: script /a/x.js is given twice" {:config-key [:scripts "/a/x.js"]}]
           (app {:scripts ["/a/x.js"] :plugins [{:wb.plugin/name :a :assets {:path "/a/" :root "public"} :scripts ["/a/x.js"]}]}))
        "the same script from a plugin and the host")))

;; --- the shell -----------------------------------------------------------------------

(deftest expand-merges-scripts-in-plugin-order-then-the-hosts
  (is (= ["/a/1.js" "/a/2.js" "/b/1.js" "/host.js"]
         (:scripts (plugin/expand {:routes [] :scripts ["/host.js"] :plugins plugins})))))

(defn- script-tags [response] (apply str (re-seq #"<script[^>]*></script>" (str (:body response)))))

(deftest every-shell-page-loads-the-site-scripts-after-the-bases--the-plugins-then-the-hosts--under-its-nonce--each-once--on-an-error-page-too
  (let [r (app (mock/request :get "/"))
        n (nonce-of r)]
    (is (= 200 (:status r)) "witness: the page was served")
    (is (string? n) "witness: the response carries a CSP nonce")
    (is (= (str "<meta charset=\"utf-8\"><meta content=\"width=device-width, initial-scale=1\" name=\"viewport\">"
                "<link href=\"/wb/wb.css\" rel=\"stylesheet\">"
                (tags n ["/wb/htmx.min.js" "/wb/nav.js" "/a/1.js" "/a/2.js" "/b/1.js" "/host.js"]))
           (head-of r))
        "the head: the base's scripts, the plugins' in order, the host's, each under the nonce")
    (is (= 6 (count (re-seq #"nonce=\"" (:body r)))) "no nonce anywhere but on those six scripts"))
  (let [r (app (mock/request :get "/nope"))]
    (is (= 404 (:status r)) "witness: an error page")
    (is (string? (nonce-of r)) "witness: the error page carries a CSP nonce")
    (is (= (tags (nonce-of r) ["/wb/htmx.min.js" "/wb/nav.js" "/a/1.js" "/a/2.js" "/b/1.js" "/host.js"]) (script-tags r))
        "the error page drawn with the shell loads exactly the same scripts"))
  (let [again (wb/handler {:routes [["/" {:wb/layouts [shell/page] :get (fn [_] {:status 200 :body [:p "hi"]})}]]
                           :session {:key KEY} :security {:csp CSP} :scripts ["/wb/nav.js" "/host.js"]})
        r     (again (mock/request :get "/"))]
    (is (string? (nonce-of r)) "witness: the CSP header carries a nonce")
    (is (= (tags (nonce-of r) ["/wb/htmx.min.js" "/wb/nav.js" "/host.js"]) (script-tags r))
        "a config script that is also the base's is linked once, at the base's place")))

(defn- nonce-free
  "The response as a test compares it: what differs per request read as N — its CSP nonce,
  in the body and in the CSP header, and its request id."
  [r]
  (let [n (nonce-of r)]
    [(:status r)
     (-> (:headers r) (update "Content-Security-Policy" #(str/replace % n "N")) (assoc "X-Request-Id" "N"))
     (str/replace (:body r) n "N")]))

(deftest a-followed-link-to-a-page-with-site-scripts-gets-what-a-navigation-gets--and-a-fragment-request-gets-no-head
  (let [plain (app (mock/request :get "/"))
        link  (app (reduce-kv mock/header (mock/request :get "/") {"HX-Request" "true" "HX-Request-Type" "full" "HX-Target" "main"}))
        frag  (app (reduce-kv mock/header (mock/request :get "/") {"HX-Request" "true" "HX-Request-Type" "partial"}))]
    (is (every? #(and (string? (nonce-of %)) (string? (get-in % [:headers "X-Request-Id"]))) [plain link]) "witness: both pages carry a CSP nonce and a request id, the two things normalised")
    (is (str/includes? (:body link) "src=\"/a/1.js\"") "witness: the page loads a plugin's script")
    (is (= [200 "<p>hi</p>"] [(:status frag) (:body frag)])
        "control: a fragment request is answered without head or scripts, so these headers reach the stack and change its answer")
    (is (= (nonce-free plain) (nonce-free link))
        "a followed link — a whole-page htmx GET into <main> — gets the navigation's status, headers and document, its nonce and request id aside")))

(deftest a-route-or-a-slot-still-naming-scripts-of-its-own-builds--and-its-page-loads-what-a-plain-page-loads
  ;; Both keys went in 0.31.0 and neither is refused, as the CHANGELOG says: a host that
  ;; upgrades without moving them boots, and its page is the plain one.
  (let [page  (fn [slots] (fn [_] {:status 200 :body [:p "hi"] :wb/slots slots}))
        mk    (fn [route] (wb/handler {:routes [route] :session {:key KEY} :security {:csp CSP}}))
        plain (mk ["/" {:wb/layouts [shell/page] :get (page nil)}])
        stale (mk ["/" {:wb/layouts [shell/page] :wb/scripts ["/x.js"] :get (page {:scripts ["/y.js"]})}])
        link  #(reduce-kv mock/header (mock/request :get "/") {"HX-Request" "true" "HX-Request-Type" "full" "HX-Target" "main"})]
    (is (fn? stale) "witness: a route carrying :wb/scripts builds")
    (is (= (nonce-free (plain (mock/request :get "/"))) (nonce-free (stale (mock/request :get "/"))))
        "a navigation to it gets the plain page: neither /x.js nor /y.js is linked")
    (is (= (nonce-free (plain (link))) (nonce-free (stale (link))))
        "and so does a followed link: no HX-Redirect, the document")))
