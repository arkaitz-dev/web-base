(ns dev.arkaitz.web-base.manifest-test
  "`:asset-manifest`: a build's map from the path a host links to the path carrying its
  bytes' fingerprint. That path is served `immutable` under every root, any other
  fingerprinted name is not served, the shell links the fingerprinted path, and a manifest
  whose bytes are not the ones served refuses the boot. Every fingerprint below is a
  literal from `shasum -a 256`, never computed by the code under test."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is]]
            [dev.arkaitz.web-base :as wb]
            [dev.arkaitz.web-base.assets :as assets]
            [dev.arkaitz.web-base.shell :as shell]
            [ring.middleware.session.memory :as memory]
            [ring.mock.request :as mock])
  (:import [clojure.lang ExceptionInfo]
           [java.io ByteArrayOutputStream InputStream]
           [java.security MessageDigest]
           [java.util Arrays HexFormat]
           [java.util.zip GZIPInputStream]))

(def ^:private immutable "public, max-age=31536000, immutable")

(def ^:private M
  {"/wb/wb.css"       "/wb/wb.4a2f00352daf5149.css"
   "/h/fp/app.css"    "/h/fp/app.d190602d94f67ada.css"
   "/p/fp/app.css"    "/p/fp/app.d190602d94f67ada.css"
   "/fp/app.css"      "/fp/app.d190602d94f67ada.css"
   "/h/fp/lib.min.js" "/h/fp/lib.min.d74bda10c61b30e6.js"})

(defn- config [& {:as extra}]
  (merge {:routes  [["/files/:name" {:get (fn [r] {:status 200 :body (str "ROUTE " (-> r :path-params :name))})}]]
          :session {:store (memory/memory-store)}
          :csrf    false
          :assets  [{:path "/h/" :root "public"}]
          :plugins [{:wb.plugin/name :p :assets {:path "/p/" :root "public"}}]
          :static  {:root "public"}}
         extra))

(defn- delayed
  "A handler built on first use: a refused boot is then the red of the test that uses it,
  and the tests that do not — the fingerprint's — still name their own cause."
  [d]
  (fn [request] (@d request)))

(def ^:private app-m (delayed (delay (wb/handler (config :asset-manifest M)))))
(def ^:private app-0 (delayed (delay (wb/handler (config)))))

(defn- bytes-of [x]
  (cond (nil? x) nil
        (bytes? x) x
        (string? x) (.getBytes ^String x "UTF-8")
        :else (with-open [in (io/input-stream x) out (ByteArrayOutputStream.)]
                (io/copy in out) (.toByteArray out))))

(defn- text [x] (some-> (bytes-of x) (String. "UTF-8")))

(defn- sha16
  "The test's own SHA-256, so a fixture is checked without the code under test."
  [^bytes b]
  (subs (.formatHex (HexFormat/of) (.digest (MessageDigest/getInstance "SHA-256") b)) 0 16))

(defn- gunzip [^bytes b]
  (with-open [in (GZIPInputStream. (io/input-stream b)) out (ByteArrayOutputStream.)]
    (io/copy ^InputStream in out) (.toByteArray out)))

(defn- res [path] (bytes-of (io/resource path)))

(defn- boot
  "`::booted`, or the refusal's data and message; anything but an ExceptionInfo is the
  test's error, never a pass."
  [cfg]
  (try (wb/handler cfg) ::booted
       (catch ExceptionInfo e [(ex-data e) (ex-message e)])))

(deftest the-fixtures-carry-the-bytes-their-names-claim--and-the-stale-ones-do-not
  (doseq [[path want] [["public/fp/app.d190602d94f67ada.css" "d190602d94f67ada"]
                       ["public/fp/app.93e6799b7625a66a.css" "93e6799b7625a66a"]
                       ["public/fp/gzbad.90c0441738e36796.css" "90c0441738e36796"]
                       ["public/fp/gzjunk.90c0441738e36796.css" "90c0441738e36796"]
                       ["public/fp/lib.min.d74bda10c61b30e6.js" "d74bda10c61b30e6"]
                       ["public/fp/route.0e9bbb75c3bf711c.js" "0e9bbb75c3bf711c"]
                       ["public/fp/slot.c2a08254da236896.js" "c2a08254da236896"]
                       ["dev/arkaitz/web_base/public/wb.4a2f00352daf5149.css" "4a2f00352daf5149"]
                       ["dev/arkaitz/web_base/public/htmx.min.afeb0b56590b41ba.js" "afeb0b56590b41ba"]
                       ["dev/arkaitz/web_base/public/nav.27dc4e8b5891e171.js" "27dc4e8b5891e171"]
                       ["dev/arkaitz/web_base/public/wb.e9e550aca7ff283e.css" "e9e550aca7ff283e"]
                       ;; The two that must NOT match their names.
                       ["public/fp/drift.5fd4bf184d494844.css" "ba77250dd2303765"]
                       ["public/wb/wb.4a2f00352daf5149.css" "0d62a25f480804aa"]]]
    (is (some? (io/resource path)) (str "witness: fixture " path " is on the classpath"))
    (is (= want (some-> (res path) sha16))
        (str "fixture " path ": its bytes hash to " want " — the fixture changed (editor newline), not the code")))
  (is (= "FP-CURRENT\n" (text (gunzip (res "public/fp/app.d190602d94f67ada.css.gz")))) "the honest .gz decodes to its file")
  (is (= "GZ-HONEZT\n" (text (gunzip (res "public/fp/gzbad.90c0441738e36796.css.gz"))))
      "gzbad's .gz decodes to OTHER bytes of the SAME length, so only a byte comparison refuses it")
  (is (thrown? java.io.IOException (gunzip (res "public/fp/gzjunk.90c0441738e36796.css.gz"))) "gzjunk's .gz is no gzip")
  (is (= 3 (count (set (map (comp count res) ["public/fp/app.d190602d94f67ada.css" "public/fp/app.d190602d94f67ada.css.gz"
                                               "public/fp/app.d190602d94f67ada.css.br"]))))
      "identity, .gz and .br of the value have three lengths, so the body says which was served"))

(deftest fingerprint-is-the-first-16-hex-of-sha-256--and-logical-path-strips-it-only-before-the-last-extension
  (is (= "ba7816bf8f01cfea" (assets/fingerprint (.getBytes "abc" "UTF-8"))) "fingerprint of \"abc\": the NIST vector's first 16 hex")
  (is (= "e3b0c44298fc1c14" (assets/fingerprint (byte-array 0))) "fingerprint of nothing: the NIST vector's first 16 hex")
  (is (= "d190602d94f67ada" (assets/fingerprint (.getBytes "FP-CURRENT\n" "UTF-8"))) "fingerprint of a fixture: shasum's")
  (doseq [[path want] [["/ui/htmx.min.0123456789abcdef.js" "/ui/htmx.min.js"]
                       ["/ui/kit.0123456789abcdef.css" "/ui/kit.css"]
                       ["/ui/htmx.0123456789abcdef.min.js" nil]
                       ["/ui/kit.0123456789ABCDEF.css" nil]
                       ["/ui/kit.0123456789abcde.css" nil]
                       ["/ui/kit.0123456789abcdef0.css" nil]
                       ["/ui.0123456789abcdef.d/kit.css" nil]
                       ["/ui/kit.0123456789abcdef" nil]
                       ["/ui/kit.css" nil]
                       ["/ui/kit.0123456789abcdef.css.gz" nil]]]
    (is (= want (assets/logical-path path)) (str "logical-path " path))))

(defn- seen [r]
  (let [h (:headers r)]
    {:status (:status r) :cc (get h "Cache-Control") :encoding (get h "Content-Encoding") :vary (get h "Vary")
     :type (get h "Content-Type") :length (get h "Content-Length") :lm (get h "Last-Modified")
     :cookie (get h "Set-Cookie") :body (bytes-of (:body r))}))

(defn- GET [app path & headers]
  (seen (app (reduce (fn [r [k v]] (mock/header r k v)) (mock/request :get path) (partition 2 headers)))))

(deftest a-manifest-path-is-immutable-under-every-root--in-every-coding--on-its-304--and-its-logical-path-is-still-no-cache
  (let [plain (res "public/fp/app.d190602d94f67ada.css")
        gz    (res "public/fp/app.d190602d94f67ada.css.gz")
        br    (res "public/fp/app.d190602d94f67ada.css.br")]
    (doseq [root ["/h/fp/" "/p/fp/" "/fp/"]
            :let [v (str root "app.d190602d94f67ada.css")
                  first* (GET app-m v)]]
      (is (= [200 immutable nil "Accept-Encoding" "text/css" nil] ((juxt :status :cc :encoding :vary :type :cookie) first*))
          (str v ": identity, immutable, no session"))
      (is (Arrays/equals ^bytes plain ^bytes (:body first*)) (str v ": the value's own bytes"))
      (doseq [[ae want b] [["gzip" "gzip" gz] ["br" "br" br]]
              :let [s (GET app-m v "Accept-Encoding" ae)]]
        (is (= [200 immutable want "Accept-Encoding" "text/css" (str (count b))] ((juxt :status :cc :encoding :vary :type :length) s))
            (str v ", Accept-Encoding " ae ": a manifest path is served immutable, with the negotiated variant"))
        (is (Arrays/equals ^bytes b ^bytes (:body s)) (str v ", " ae ": the variant's bytes")))
      (is (some? (:lm first*)) (str "witness: " v " carries a Last-Modified"))
      (let [again (GET app-m v "If-Modified-Since" (:lm first*))]
        (is (= [304 immutable (:lm first*)] ((juxt :status :cc :lm) again)) (str v ": its own date is a 304, still immutable")))
      (is (= [200 immutable] ((juxt :status :cc) (GET app-m v "If-Modified-Since" "Fri, 01 Jan 2100 00:00:00 GMT")))
          (str v ": another date is the file, immutable"))
      (is (= [200 immutable] ((juxt :status :cc) (seen (app-m (mock/request :head v))))) (str "HEAD " v ": immutable"))
      (let [k (GET app-m (str root "app.css"))]
        (is (= [200 "no-cache" nil nil "FP-LOGICAL\n"] ((juxt :status :cc :encoding :vary (comp text :body)) k))
            (str root "app.css: the logical path is served as before, no-cache"))))
    (let [w (GET app-m "/wb/wb.4a2f00352daf5149.css")]
      (is (= [200 immutable nil "WB-FP-CSS\n"] ((juxt :status :cc :vary (comp text :body)) w))
          "/wb/'s value: immutable, the base's own bytes and not the :static shadow's"))
    (is (= [200 "no-cache" true] ((juxt :status :cc #(str/starts-with? (text (:body %)) "/* web-base")) (GET app-m "/wb/wb.css")))
        "/wb/wb.css: the logical path, no-cache")))

(deftest a-fingerprint-shaped-name-the-manifest-does-not-carry-is-not-served--though-the-file-is-there--and-a-route-of-that-shape-still-answers
  (doseq [[path body] [["/h/fp/app.93e6799b7625a66a.css" "FP-OLD-BUILD\n"] ["/p/fp/app.93e6799b7625a66a.css" "FP-OLD-BUILD\n"]
                       ["/fp/app.93e6799b7625a66a.css" "FP-OLD-BUILD\n"] ["/wb/wb.e9e550aca7ff283e.css" "WB-OLD-BUILD\n"]]]
    (is (= [200 "no-cache" body] ((juxt :status :cc (comp text :body)) (GET app-0 path)))
        (str "witness (no manifest): " path " is on the classpath and served no-cache, as before"))
    (let [s (GET app-m path)]
      (is (= [404 "no-store" false] ((juxt :status :cc #(str/includes? (str (text (:body %))) "OLD-BUILD")) s))
          (str path ": a previous build's file is not an asset once a manifest is configured"))))
  (doseq [path ["/h/fp/app%2E93e6799b7625a66a.css" "/h/fp/app%2e93e6799b7625a66a.css" "/h/fp/app.93e6799b7625a66%61.css"
                "/fp/app%2E93e6799b7625a66a.css"]]
    (is (= [200 "FP-OLD-BUILD\n"] ((juxt :status (comp text :body)) (GET app-0 path)))
        (str "witness (no manifest): " path " decodes to the leftover file, which the resource handler serves"))
    (is (= 404 (:status (GET app-m path)))
        (str path ": a percent-encoded spelling of a previous build's name is not served either")))
  (is (= [200 immutable "FP-CURRENT\n"] ((juxt :status :cc (comp text :body)) (GET app-m "/h/fp/app%2Ed190602d94f67ada.css")))
      "a percent-encoded spelling of the manifest's path is that path: served, immutable")
  (let [only-h (wb/handler (config :asset-manifest {"/h/fp/app.css" "/h/fp/app.d190602d94f67ada.css"}))]
    (is (= 200 (:status (GET only-h "/h/fp/app.d190602d94f67ada.css"))) "witness: the listed path is served")
    (is (= 404 (:status (GET only-h "/p/fp/app.d190602d94f67ada.css")))
        "the same file name under another root is not the manifest's path"))
  (is (= [200 "ROUTE report.0123456789abcdef.pdf"] ((juxt :status (comp text :body)) (GET app-m "/files/report.0123456789abcdef.pdf")))
      "a route of that shape still answers: the asset layer declines, it does not answer 404")
  (is (= [200 "no-cache"] ((juxt :status :cc) (GET app-m "/h/host.txt"))) "an unshaped, unlisted file is served as before")
  (let [empty-m (wb/handler (config :asset-manifest {}))]
    (is (= [200 "no-cache" "FP-OLD-BUILD\n"] ((juxt :status :cc (comp text :body)) (GET empty-m "/h/fp/app.93e6799b7625a66a.css")))
        "an empty manifest is no manifest")))

(deftest immutable-is-put-only-on-the-file-found--never-on-what-answers-for-a-missing-one
  (let [served #{"/x/a.0123456789abcdef.css"}
        layer  (fn [status] (#'wb/fingerprinted (constantly {:status status :headers {} :body ""}) served))
        cc     (fn [status] (get-in ((layer status) (mock/request :get "/x/a.0123456789abcdef.css")) [:headers "Cache-Control"]))]
    (is (= [immutable immutable] [(cc 200) (cc 304)]) "witness: the file found, or its 304, is immutable")
    (is (= [nil nil nil nil] [(cc 404) (cc 500) (cc 206) (cc 301)])
        "a not-found handler's 404 for a manifest path, a failure, a part or a redirect is never kept a year")))

(defn- refused [k fragment]
  [{:config-key [:asset-manifest k]} (str "web-base: :asset-manifest " (pr-str k) " " fragment)])

(defn- refusal-of
  "The refusal as `refused` spells it: data, and the message cut to the expected length."
  [result expected]
  (if (vector? result)
    [(first result) (subs (second result) 0 (min (count (second result)) (count (second expected))))]
    result))

(deftest the-handler-refuses-a-manifest-that-is-not-one--naming-the-entry--and-the-same-config-without-the-fault-boots
  (is (= ::booted (boot (config :asset-manifest M))) "witness: the good manifest boots, so each refusal below is its own fault")
  (is (= ::booted (boot (config :asset-manifest {"/h/fp/lib.min.js" "/h/fp/lib.min.d74bda10c61b30e6.js"})))
      "witness: a value with two dots before its fingerprint boots")
  (doseq [not-a-map [["/a"] [] false "/a"]]
    (is (= [{:config-key [:asset-manifest]} "web-base: :asset-manifest is a map from a served path to its fingerprinted path"]
           (boot (config :asset-manifest not-a-map)))
        (str (pr-str not-a-map) ": not a map, even an empty or false one")))
  (let [two (array-map "/h/fp/b-ghost.css" "/h/fp/b-ghost.d190602d94f67ada.css" "/h/fp/a-ghost.css" "/h/fp/a-ghost.d190602d94f67ada.css")
        expected (refused "/h/fp/a-ghost.css" "names no file the base serves")]
    (is (= expected (refusal-of (boot (config :asset-manifest two)) expected))
        "with two faults, the first in printed order is named, whatever order the map holds them in"))
  (is (= [{:config-key [:static :loader]} "web-base: :asset-manifest cannot be checked against a :static with :loader — the base reads the files of its :root"]
         (boot (config :asset-manifest M :static {:root "public" :loader (.getContextClassLoader (Thread/currentThread))})))
      "a :static with a :loader is refused beside a manifest: the base could not read what it serves")
  (is (= [{:config-key [:static :paths]} "web-base: :asset-manifest cannot be checked against a :static with :paths — the base reads the files of its :root"]
         (boot (config :asset-manifest M :static {:root "public" :paths {}})))
      "a :static with :paths is refused beside a manifest")
  (is (= ::booted (boot (config :static {:root "public" :paths {}})))
      "witness: the same :static without a manifest boots, as before")
  (is (= ::booted (boot (config :asset-manifest {} :static {:root "public" :paths {}})))
      "an empty manifest beside :paths boots: there is nothing to check")
  (is (= [{:config-key [:asset-manifest]} "web-base: :asset-manifest is a map from a served path to its fingerprinted path"]
         (boot (config :asset-manifest ["/a"] :static {:root "public" :paths {}})))
      "a manifest that is no map is refused as such, before the :static it sits beside")
  (doseq [[label m k fragment]
          [["a keyword key among strings" {:a "/x" "/h/fp/app.css" "/h/fp/app.d190602d94f67ada.css"} :a "→ \"/x\": both are local paths"]
           ["a keyword value" {"/h/fp/app.css" :x} "/h/fp/app.css" "→ :x: both are local paths"]
           ["another origin's value" {"/h/fp/app.css" "//evil.test/app.d190602d94f67ada.css"} "/h/fp/app.css" "→ \"//evil.test/app.d190602d94f67ada.css\": both are local paths"]
           ["a relative key" {"h/fp/app.css" "/h/fp/app.d190602d94f67ada.css"} "h/fp/app.css" "→ \"/h/fp/app.d190602d94f67ada.css\": both are local paths"]
           ["a fingerprinted key" {"/h/fp/app.d190602d94f67ada.css" "/h/fp/app.d190602d94f67ada.0123456789abcdef.css"}
            "/h/fp/app.d190602d94f67ada.css" "carries a fingerprint itself"]
           ["a value with no fingerprint" {"/h/fp/app.css" "/h/fp/app.css"} "/h/fp/app.css" "→ /h/fp/app.css: the fingerprinted path is the same path"]
           ["a fingerprint before the first extension" {"/h/fp/lib.min.js" "/h/fp/lib.d74bda10c61b30e6.min.js"} "/h/fp/lib.min.js" "→ /h/fp/lib.d74bda10c61b30e6.min.js: the fingerprinted path is the same path"]
           ["a value under another root" {"/h/fp/app.css" "/p/fp/app.d190602d94f67ada.css"} "/h/fp/app.css" "→ /p/fp/app.d190602d94f67ada.css: the fingerprinted path is the same path"]
           ["a value of another file" {"/h/fp/drift.css" "/h/fp/app.d190602d94f67ada.css"} "/h/fp/drift.css" "→ /h/fp/app.d190602d94f67ada.css: the fingerprinted path is the same path"]
           ["an uppercase fingerprint" {"/h/fp/app.css" "/h/fp/app.D190602D94F67ADA.css"} "/h/fp/app.css" "→ /h/fp/app.D190602D94F67ADA.css: the fingerprinted path is the same path"]
           ["a key with no file" {"/h/fp/ghost.css" "/h/fp/ghost.d190602d94f67ada.css"} "/h/fp/ghost.css" "names no file the base serves"]
           ["a value with no file" {"/h/fp/app.css" "/h/fp/app.0123456789abcdef.css"} "/h/fp/app.css" "→ /h/fp/app.0123456789abcdef.css: no file the base serves is there"]
           ["a key under no root" {"/nowhere/app.css" "/nowhere/app.d190602d94f67ada.css"} "/nowhere/app.css" "names no file the base serves"]
           ["a percent-encoded key" {"/h/fp/a%20b.css" "/h/fp/app.d190602d94f67ada.css"} "/h/fp/a%20b.css" "→ /h/fp/app.d190602d94f67ada.css: no percent-encoding"]
           ["a percent-encoded value" {"/h/fp/app.css" "/h/fp/app%2Ed190602d94f67ada.css"} "/h/fp/app.css" "→ /h/fp/app%2Ed190602d94f67ada.css: no percent-encoding"]
           ["a value that cannot be read" {"/h/fp/dir.css" "/h/fp/dir.0123456789abcdef.css"} "/h/fp/dir.css" "/h/fp/dir.0123456789abcdef.css cannot be read: "]
           ["a key that climbs" {"/h/fp/../fp/app.css" "/h/fp/../fp/app.d190602d94f67ada.css"} "/h/fp/../fp/app.css" "names no file the base serves"]]
          :let [expected (refused k fragment)]]
    (is (= expected (refusal-of (boot (config :asset-manifest m)) expected))
        (str label ": refused naming [:asset-manifest " (pr-str k) "] and why"))))

(deftest a-manifest-from-another-build-refuses-the-boot--the-bytes-are-re-hashed--through-the-root-that-serves-them--and-a-gz-that-lies-too
  (is (= ::booted (boot (config :asset-manifest M)))
      "witness: M boots — its value has an honest .gz and a .br the JDK cannot decode, which is not refused")
  (doseq [root ["/h/fp/" "/p/fp/" "/fp/"]
          [stem value fragment] [["drift" "drift.5fd4bf184d494844.css" ": the bytes there fingerprint as ba77250dd2303765 — a manifest from another build"]
                                 ["gzbad" "gzbad.90c0441738e36796.css" ": its .gz decodes to other bytes"]
                                 ["gzjunk" "gzjunk.90c0441738e36796.css" ": has a .gz that does not decode: "]]
          :let [k (str root stem ".css") v (str root value)
                expected (if (= stem "gzjunk")
                           (refused k (subs fragment 2))
                           (refused k (str "→ " v fragment)))]]
    (is (= expected (refusal-of (boot (config :asset-manifest {k v})) expected))
        (str k " → " v ": refused, naming the entry and the bytes")))
  (is (= ::booted (boot (config :static {:root "public/fp"} :asset-manifest {"/app.css" "/app.d190602d94f67ada.css"})))
      ":static's own :root is where the bytes are read, as they are served")
  (is (= [200 immutable "FP-CURRENT\n"]
         ((juxt :status :cc (comp text :body))
          (GET (wb/handler (config :static {:root "public/fp"} :asset-manifest {"/app.css" "/app.d190602d94f67ada.css"})) "/app.d190602d94f67ada.css")))
      "and served from there, immutable")
  (is (= ::booted (boot (config :static {} :asset-manifest {"/fp/app.css" "/fp/app.d190602d94f67ada.css"})))
      "a :static with no :root reads public, reitit's default, as it serves")
  (let [expected (refused "/fp/app.css" "names no file the base serves")]
    (is (= expected (refusal-of (boot (-> (config :asset-manifest {"/fp/app.css" "/fp/app.d190602d94f67ada.css"}) (dissoc :static))) expected))
        "without :static nothing is served at /, so an entry there is refused"))
  (is (= ::booted (boot (config :asset-manifest {"/wb/wb.css" "/wb/wb.4a2f00352daf5149.css"})))
      "the /wb/ value is re-hashed from the base's root, which serves it, not from the :static shadow beside it"))

(defn- hrefs [html] (mapv second (re-seq #"<link[^>]* href=\"([^\"]+)\"" html)))
(defn- srcs [html] (mapv second (re-seq #"<script[^>]* src=\"([^\"]+)\"" html)))

(def ^:private shell-manifest
  (merge M {"/wb/htmx.min.js" "/wb/htmx.min.afeb0b56590b41ba.js"
            "/wb/nav.js"      "/wb/nav.27dc4e8b5891e171.js"
            "/h/fp/route.js"  "/h/fp/route.0e9bbb75c3bf711c.js"
            "/h/fp/slot.js"   "/h/fp/slot.c2a08254da236896.js"}))

(defn- shell-config [& {:as extra}]
  (merge (config)
         {:routes      [["/page" {:wb/scripts ["/h/fp/route.js" "/h/route-plain.js"]
                                  :get (fn [r] {:status 200 :headers {"Content-Type" "text/html; charset=utf-8"}
                                                :body (str "<!DOCTYPE html>"
                                                           (dev.arkaitz.web-base.render/html
                                                            (shell/page {:request r :content [:p "x"]
                                                                         :scripts ["/h/fp/slot.js" "/h/slot-plain.js"]})))})}]]
          :stylesheets ["/h/fp/app.css" "/h/host.css"]
          :scripts     ["/h/fp/lib.min.js" "/h/plain.js"]
          :plugins     [{:wb.plugin/name :p :assets {:path "/p/" :root "public"} :stylesheets ["/p/fp/app.css"]}]
          :error-layout (fn [slots] (shell/page slots))}
         extra))

(deftest the-shell-links-every-stylesheet-and-script-at-its-manifest-path--and-any-other-at-its-own--on-an-error-page-too
  (let [with    (wb/handler (shell-config :asset-manifest shell-manifest))
        without (wb/handler (shell-config))
        page    (text (:body (with (mock/request :get "/page"))))
        plain   (text (:body (without (mock/request :get "/page"))))]
    (is (= ["/wb/wb.css" "/p/fp/app.css" "/h/fp/app.css" "/h/host.css"] (hrefs plain))
        "control (no manifest): stylesheets in order — the base's, the plugins', the host's — at their own paths")
    (is (= ["/wb/htmx.min.js" "/wb/nav.js" "/h/fp/lib.min.js" "/h/plain.js" "/h/fp/route.js" "/h/route-plain.js" "/h/fp/slot.js" "/h/slot-plain.js"]
           (srcs plain))
        "control (no manifest): scripts in order at their own paths")
    (is (= ["/wb/wb.4a2f00352daf5149.css" "/p/fp/app.d190602d94f67ada.css" "/h/fp/app.d190602d94f67ada.css" "/h/host.css"] (hrefs page))
        "stylesheets, in order: each at its manifest path when it has one, at its own otherwise")
    (is (= ["/wb/htmx.min.afeb0b56590b41ba.js" "/wb/nav.27dc4e8b5891e171.js" "/h/fp/lib.min.d74bda10c61b30e6.js" "/h/plain.js"
            "/h/fp/route.0e9bbb75c3bf711c.js" "/h/route-plain.js" "/h/fp/slot.c2a08254da236896.js" "/h/slot-plain.js"]
           (srcs page))
        "scripts — the base's, the config's, the route's, the slot's — each at its manifest path when it has one")
    (doseq [p (concat (hrefs page) (srcs page)) :when (contains? (set (vals shell-manifest)) p)]
      (is (= [200 immutable] ((juxt :status :cc) (GET with p))) (str p ": what the shell links is what the asset layer serves, immutable")))
    (is (= [] (hrefs (text (:body ((wb/handler (dissoc (shell-config :asset-manifest shell-manifest) :error-layout))
                                    (mock/request :get "/nope"))))))
        "witness: the default error page links nothing, which is why this host has an error layout")
    (let [e (with (mock/request :get "/nope"))]
      (is (= [404 "/wb/wb.4a2f00352daf5149.css"] [(:status e) (first (hrefs (text (:body e))))])
          "an error page drawn by the shell links the manifest's paths too"))))
