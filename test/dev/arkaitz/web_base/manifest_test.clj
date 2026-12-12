(ns dev.arkaitz.web-base.manifest-test
  "`:asset-manifest` (since 0.31.0): a release build's two bundles — every stylesheet a page
  links joined in one, every script in another — each with its path, its integrity and the
  paths it joins. The bundles are served `immutable`, any other bundle-shaped name is not
  served, the shell links the two with their integrity in place of the files, and a
  manifest whose bytes, integrity or members are not this config's refuses the boot. Every
  fingerprint and integrity below is a literal from `shasum -a 256` and `openssl dgst
  -sha256 -binary | base64`, run outside the JVM, never computed by the code under test."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [dev.arkaitz.web-base :as wb]
            [dev.arkaitz.web-base.assets :as assets]
            [dev.arkaitz.web-base.shell :as shell]
            [ring.middleware.session.memory :as memory]
            [ring.mock.request :as mock])
  (:import [clojure.lang ExceptionInfo]
           [java.io ByteArrayOutputStream InputStream]
           [java.security MessageDigest]
           [java.util Arrays Base64 HexFormat]
           [java.util.zip GZIPInputStream]))

(def ^:private immutable "public, max-age=31536000, immutable")

(def ^:private css-int "sha256-XO0S52av2DFC2n/HSZQB69qZfMXY5Wq0YEBxp3psONw=")
(def ^:private js-int "sha256-GHfPj1jeJx0777eRqyorjraKCfJY4uoIbaYMwr47rR4=")

(def ^:private M0
  "The manifest of the base's own linked files: wb.css; htmx and nav.js."
  {:css {:path "/wb/base-5ced12e7.css" :integrity css-int :members ["/wb/wb.css"]}
   :js  {:path "/wb/base-1877cf8f.js" :integrity js-int :members ["/wb/htmx.min.js" "/wb/nav.js"]}})

(defn- config [& {:as extra}]
  (merge {:routes  [["/files/:name" {:get (fn [r] {:status 200 :body (str "ROUTE " (-> r :path-params :name))})}]]
          :session {:store (memory/memory-store)}
          :csrf    false
          :plugins [{:wb.plugin/name :p :assets {:path "/p/" :root "public"}}]
          :static  {:root "public"}}
         extra))

(defn- delayed
  "A handler built on first use: a refused boot is then the red of the test that uses it,
  and the tests that do not still name their own cause."
  [d]
  (fn [request] (@d request)))

(def ^:private app-m (delayed (delay (wb/handler (config :asset-manifest M0)))))
(def ^:private app-0 (delayed (delay (wb/handler (config)))))

(defn- bytes-of [x]
  (cond (nil? x) nil
        (bytes? x) x
        (string? x) (.getBytes ^String x "UTF-8")
        :else (with-open [in (io/input-stream x) out (ByteArrayOutputStream.)]
                (io/copy in out) (.toByteArray out))))

(defn- text [x] (some-> (bytes-of x) (String. "UTF-8")))

(defn- digest ^bytes [^bytes b] (.digest (MessageDigest/getInstance "SHA-256") b))

(defn- sha8
  "The test's own SHA-256, so a fixture is checked without the code under test."
  [^bytes b]
  (subs (.formatHex (HexFormat/of) (digest b)) 0 8))

(defn- gunzip [^bytes b]
  (with-open [in (GZIPInputStream. (io/input-stream b)) out (ByteArrayOutputStream.)]
    (io/copy ^InputStream in out) (.toByteArray out)))

(def ^:private dir "dev/arkaitz/web_base/public/")

(defn- res [name] (bytes-of (io/resource (str dir name))))

(defn- boot
  "`::booted`, or the refusal's data and message; anything but an ExceptionInfo is the
  test's error, never a pass."
  [cfg]
  (try (wb/handler cfg) ::booted
       (catch ExceptionInfo e [(ex-data e) (ex-message e)])))

(deftest the-fixtures-carry-the-bytes-their-names-claim--and-the-liars-do-not
  (doseq [[name want] [["base-5ced12e7.css" "5ced12e7"] ["base-1877cf8f.js" "1877cf8f"] ["base-3812080f.css" "3812080f"]
                       ["base-90c04417.css" "90c04417"] ["base-5b7fd3ff.js" "5b7fd3ff"]
                       ;; The one that must NOT match its name.
                       ["base-0badc0de.css" "6c21f6a7"]]]
    (is (some? (io/resource (str dir name))) (str "witness: fixture " name " is on the classpath"))
    (is (= want (some-> (res name) sha8))
        (str "fixture " name ": its bytes hash to " want " — the fixture changed (editor newline), not the code")))
  (is (= "BUNDLE-CSS-CURRENT\n" (text (gunzip (res "base-5ced12e7.css.gz")))) "the honest .gz decodes to its file")
  (is (= "GZ-HONEZT\n" (text (gunzip (res "base-90c04417.css.gz"))))
      "the lying .gz decodes to OTHER bytes of the SAME length, so only a byte comparison refuses it")
  (is (thrown? java.io.IOException (gunzip (res "base-5b7fd3ff.js.gz"))) "the junk .gz is no gzip")
  (is (= 3 (count (set (map (comp count res) ["base-5ced12e7.css" "base-5ced12e7.css.gz" "base-5ced12e7.css.br"]))))
      "identity, .gz and .br of the CSS bundle have three lengths, so the body says which was served"))

(deftest fingerprint-and-integrity-match-vectors-computed-outside-the-jvm--and-the-bundle-shape-is-exactly-its-own
  (doseq [[in fp integrity] [["abc" "ba7816bf" "sha256-ungWv48Bz+pBQUDeXa4iI7ADYaOWF3qctBD/YfIAFa0="]
                             ["" "e3b0c442" "sha256-47DEQpj8HBSa+/TImW+5JCeuQeRkm5NMpJWZG3hSuFU="]
                             ["wb-3" "0267f8f4" "sha256-Amf49My3mMX+lQ6h3CKXrNErlG2JVgt5GsZqzCSeezI="]]
          :let [b (.getBytes ^String in "UTF-8")]]
    (is (= fp (assets/fingerprint b)) (str "fingerprint of " (pr-str in) ": shasum's first 8 hex"))
    (is (= integrity (assets/integrity b)) (str "integrity of " (pr-str in) ": openssl's, standard base64 with padding")))
  (is (= ["/wb/base-5ced12e7.css" "/wb/base-1877cf8f.js"] [(assets/bundle-path :css "5ced12e7") (assets/bundle-path :js "1877cf8f")])
      "a bundle's path, by kind")
  (doseq [[path want] [["/wb/base-0267f8f4.js" true] ["/wb/base-0267f8f4.css" true]
                       ["/wb/base-0267F8F4.js" false] ["/wb/base-0267f8f.js" false] ["/wb/base-0267f8f40.js" false]
                       ["/wb/base-0267f8f4.mjs" false] ["/x/wb/base-0267f8f4.js" false] ["/wb/x/base-0267f8f4.js" false]
                       ["/wb/base-0267f8f4.js\n" false] [nil false] ["/wb/base-0267f8f4.css.gz" false] ["/wb/wb.css" false]]]
    (is (= want (assets/bundle-path? path)) (str "bundle-path? " (pr-str path)))))

(defn- refused [k message]
  [{:config-key [:asset-manifest k]} (str "web-base: :asset-manifest " (pr-str k) " " message)])

(defn- prefix-of
  "The refusal as `expected` spells it: data, and the message cut to the expected length —
  for a message whose tail is the JDK's."
  [result expected]
  (if (vector? result)
    [(first result) (subs (second result) 0 (min (count (second result)) (count (second expected))))]
    result))

(deftest the-boot-refuses-a-manifest-with-one-fault--naming-it--and-the-same-manifest-without-it-boots
  (is (= ::booted (boot (config :asset-manifest M0))) "control: M0 boots, so each refusal below is its own fault")
  (is (= ::booted (boot (config :asset-manifest nil))) "control: no manifest boots")
  (doseq [bad [{} (dissoc M0 :js) (assoc M0 :x 1) [] "m" false]]
    (is (= [{:config-key [:asset-manifest]} (str "web-base: :asset-manifest is a map of :css and :js, each {:path :integrity :members},"
                                                 " and maybe :files, {logical {:path :integrity}}")]
           (boot (config :asset-manifest bad)))
        (str (pr-str bad) ": not the two bundles")))
  (doseq [[label m k message]
          [["an entry with a key more" (assoc-in M0 [:css :size] 1) :css "is a map of :path, :integrity and :members, and nothing else"]
           ["an entry without :members" (update M0 :js dissoc :members) :js "is a map of :path, :integrity and :members, and nothing else"]
           ["an entry that is no map" (assoc M0 :css "/wb/base-5ced12e7.css") :css "is a map of :path, :integrity and :members, and nothing else"]
           ["an entry that is a list, which destructuring would read as pairs" (assoc M0 :js '(1)) :js
            "is a map of :path, :integrity and :members, and nothing else"]
           ["the script bundle as the stylesheet" (assoc M0 :css (assoc (:js M0) :members ["/wb/wb.css"])) :css
            ":path \"/wb/base-1877cf8f.js\" is not a bundle's: /wb/base-<8 hex>.css"]
           ["the stylesheet bundle as the script" (assoc M0 :js (assoc (:css M0) :members ["/wb/htmx.min.js" "/wb/nav.js"])) :js
            ":path \"/wb/base-5ced12e7.css\" is not a bundle's: /wb/base-<8 hex>.js"]
           ["a logical path" (assoc-in M0 [:css :path] "/wb/wb.css") :css ":path \"/wb/wb.css\" is not a bundle's: /wb/base-<8 hex>.css"]
           ["no path" (assoc-in M0 [:js :path] nil) :js ":path nil is not a bundle's: /wb/base-<8 hex>.js"]
           ["members as a list" (assoc-in M0 [:css :members] '("/wb/wb.css")) :css
            ":members (\"/wb/wb.css\") is a vector of the paths the bundle joins"]
           ["a member that is no path" (assoc-in M0 [:js :members] [42]) :js ":members [42] is a vector of the paths the bundle joins"]
           ["the scripts out of order" (assoc-in M0 [:js :members] ["/wb/nav.js" "/wb/htmx.min.js"]) :js
            "joins [\"/wb/nav.js\" \"/wb/htmx.min.js\"] where the shell links [\"/wb/htmx.min.js\" \"/wb/nav.js\"] — a build that does not match this config"]
           ["a stylesheet more" (assoc-in M0 [:css :members] ["/wb/wb.css" "/p/x.css"]) :css
            "joins [\"/wb/wb.css\" \"/p/x.css\"] where the shell links [\"/wb/wb.css\"] — a build that does not match this config"]
           ["a script fewer" (assoc-in M0 [:js :members] ["/wb/htmx.min.js"]) :js
            "joins [\"/wb/htmx.min.js\"] where the shell links [\"/wb/htmx.min.js\" \"/wb/nav.js\"] — a build that does not match this config"]
           ["no file there" (assoc-in M0 [:css :path] "/wb/base-00000000.css") :css "→ /wb/base-00000000.css: no file the base serves is there"]
           ["a name its bytes do not carry"
            (assoc M0 :css {:path "/wb/base-0badc0de.css" :integrity "sha256-bCH2pxYHP0GnbASnlVyjs5XcENInn2PekMJ+T2Rq+bI=" :members ["/wb/wb.css"]})
            :css "→ /wb/base-0badc0de.css: the bytes there fingerprint as 6c21f6a7 — a manifest from another build"]
           ["another file's integrity" (assoc-in M0 [:css :integrity] "sha256-ungWv48Bz+pBQUDeXa4iI7ADYaOWF3qctBD/YfIAFa0=") :css
            "→ /wb/base-5ced12e7.css: its :integrity is not that of the bytes there"]
           ["the script's integrity in hex" (assoc-in M0 [:js :integrity] "1877cf8f") :js
            "→ /wb/base-1877cf8f.js: its :integrity is not that of the bytes there"]
           ["no integrity" (assoc-in M0 [:js :integrity] nil) :js "→ /wb/base-1877cf8f.js: its :integrity is not that of the bytes there"]
           ["a .gz that decodes to other bytes"
            (assoc M0 :css {:path "/wb/base-90c04417.css" :integrity "sha256-kMBEFzjjZ5ZgUzmv7lbrkABAjrq7T+NQz5IVqWtTls4=" :members ["/wb/wb.css"]})
            :css "→ /wb/base-90c04417.css: its .gz decodes to other bytes"]]]
    (is (= (refused k message) (boot (config :asset-manifest m))) (str label ": refused naming " k " and why")))
  (let [expected (refused :js "has a .gz that does not decode: ")]
    (is (= expected (prefix-of (boot (config :asset-manifest (assoc M0 :js {:path "/wb/base-5b7fd3ff.js" :members ["/wb/htmx.min.js" "/wb/nav.js"]
                                                                             :integrity "sha256-W3/T/zumowVitM/9gw4z3LktO5EDrcxFknEMxTgbXb8="})))
                               expected))
        "a .gz that is no gzip: refused, the rest of the message the JDK's"))
  (let [expected (refused :css "/wb/base-0000d1e0.css cannot be read: ")]
    (is (= expected (prefix-of (boot (config :asset-manifest (assoc-in M0 [:css :path] "/wb/base-0000d1e0.css"))) expected))
        "a directory where the bundle should be: refused, it cannot be read"))
  (is (= [{:config-key [:static :loader]} "web-base: :asset-manifest cannot be checked against a :static with :loader — the base reads the files of its :root"]
         (boot (config :asset-manifest M0 :static {:root "public" :loader (.getContextClassLoader (Thread/currentThread))})))
      "a :static with a :loader is refused beside a manifest: the base could not read what it serves")
  (is (= ::booted (boot (config :static {:root "public" :loader (.getContextClassLoader (Thread/currentThread))})))
      "control: the same :static without a manifest boots"))

(deftest a-manifest-built-for-other-plugins-refuses-the-boot--naming-the-kind--and-one-built-for-them-boots
  (let [plugin {:wb.plugin/name :q :assets {:path "/q/" :root "public"} :stylesheets ["/q/x.css"] :scripts ["/q/x.js"]}
        built  (-> M0 (assoc-in [:css :members] ["/wb/wb.css" "/q/x.css"]) (assoc-in [:js :members] ["/wb/htmx.min.js" "/wb/nav.js" "/q/x.js"]))]
    (is (= ::booted (boot (config :asset-manifest built :plugins [plugin]))) "control: a manifest joining the plugin's files boots beside it")
    (is (= (refused :css "joins [\"/wb/wb.css\"] where the shell links [\"/wb/wb.css\" \"/q/x.css\"] — a build that does not match this config")
           (boot (config :asset-manifest M0 :plugins [plugin])))
        "a plugin added since the build: refused, naming the stylesheet bundle first")
    (is (= (refused :js "joins [\"/wb/htmx.min.js\" \"/wb/nav.js\"] where the shell links [\"/wb/htmx.min.js\" \"/wb/nav.js\" \"/q/x.js\"] — a build that does not match this config")
           (boot (config :asset-manifest (assoc M0 :css (:css built)) :plugins [plugin])))
        "and the script bundle when only that one is stale")
    (is (= (refused :css "joins [\"/wb/wb.css\" \"/q/x.css\"] where the shell links [\"/wb/wb.css\"] — a build that does not match this config")
           (boot (config :asset-manifest built)))
        "a plugin removed since the build: refused too")
    (is (= (refused :js "joins [\"/wb/htmx.min.js\" \"/wb/nav.js\"] where the shell links [\"/wb/htmx.min.js\" \"/wb/nav.js\" \"/h.js\"] — a build that does not match this config")
           (boot (config :asset-manifest M0 :scripts ["/h.js"])))
        "the host's own script, added since the build")))

(def ^:private sprite-int "sha256-y61LyhvyhuJVjqv0sXsRfeKz456HnE+QiOW0EEsDBJg=")
(def ^:private liar-int "sha256-vTmwqnP9o4tIM8ACTcT30cTd+v3YAft16WihdD0Xf3A=")

(def ^:private MF
  "M0 with one single file: the host's /sprite.svg, served under its fingerprint."
  (assoc M0 :files {"/sprite.svg" {:path "/sprite.cbad4bca.svg" :integrity sprite-int}}))

(defn- pub [name] (bytes-of (io/resource (str "public/" name))))

(deftest the-single-file-fixtures-carry-the-bytes-their-names-claim--and-the-liar-does-not
  (doseq [[name want] [["sprite.cbad4bca.svg" "cbad4bca"] ["sprite.bd39b0aa.svg" "bd39b0aa"] ["sprite.fcbe381b.svg" "fcbe381b"]
                       ["sprite.fd3547b7.svg" "fd3547b7"] ["sprite.svg" "8f753513"]
                       ;; The one that must NOT match its name.
                       ["sprite.0badc0de.svg" "bd39b0aa"]]]
    (is (some? (io/resource (str "public/" name))) (str "witness: fixture " name " is on the classpath"))
    (is (= want (some-> (pub name) sha8)) (str "fixture " name ": its bytes hash to " want " — the fixture changed, not the code")))
  (is (= "SPRITE-CURRENT\n" (text (gunzip (pub "sprite.cbad4bca.svg.gz")))) "the honest .gz decodes to its file")
  (is (= ["SPRITE-GZLIE\n" "SPRITE-GZLIZ\n"] [(text (pub "sprite.fcbe381b.svg")) (text (gunzip (pub "sprite.fcbe381b.svg.gz")))])
      "the lying .gz decodes to OTHER bytes of the SAME length, so only a byte comparison refuses it")
  (is (thrown? java.io.IOException (gunzip (pub "sprite.fd3547b7.svg.gz"))) "the junk .gz is no gzip")
  (is (not= (text (pub "sprite.svg")) (text (pub "sprite.cbad4bca.svg")))
      "the logical file differs from its fingerprinted copy, so a body says which one answered"))

(defn- refused-file [logical message]
  [{:config-key [:asset-manifest :files logical]} (str "web-base: :asset-manifest :files " (pr-str logical) " " message)])

(deftest the-boot-refuses-a-single-file-with-one-fault--naming-it--and-the-same-manifest-without-it-boots
  (is (= ::booted (boot (config :asset-manifest MF))) "control: MF boots, so each refusal below is its own fault")
  (is (= ::booted (boot (config :asset-manifest M0))) "control: a manifest without :files boots")
  (doseq [bad [{} nil [] "f"]]
    (is (= [{:config-key [:asset-manifest :files]}
            "web-base: :asset-manifest :files is a map of each single file's logical path to {:path :integrity}"]
           (boot (config :asset-manifest (assoc M0 :files bad))))
        (str ":files " (pr-str bad) ": refused as a whole")))
  (let [entry (get-in MF [:files "/sprite.svg"])
        with  (fn [logical e] (assoc M0 :files {logical e}))]
    (doseq [logical ["/sprite" "sprite.svg" "//x/s.svg" :k "/.svg" "/a.b/c"]]
      (is (= (refused-file logical "is no local path of a file with an extension") (boot (config :asset-manifest (with logical entry))))
          (str "logical " (pr-str logical) ": refused, naming it")))
    (doseq [[label e] [["a key more" (assoc entry :members [])] ["no integrity" (dissoc entry :integrity)]
                       ["no map" "/sprite.cbad4bca.svg"] ["a list" '(1)]]]
      (is (= (refused-file "/sprite.svg" "is a map of :path and :integrity, and nothing else") (boot (config :asset-manifest (with "/sprite.svg" e))))
          (str "an entry with " label ": refused")))
    (doseq [path ["/sprite-cbad4bca.svg" "/x/sprite.cbad4bca.svg" "/sprite.CBAD4BCA.svg" "/sprite.cbad4bc.svg"
                  "/sprite.cbad4bca.png" "/sprite.svg" 42 nil]]
      (is (= (refused-file "/sprite.svg" (str ":path " (pr-str path) " is not /sprite.svg named by a fingerprint: /sprite.<8 hex>.svg"))
             (boot (config :asset-manifest (with "/sprite.svg" (assoc entry :path path)))))
          (str ":path " (pr-str path) ": not the logical file's fingerprinted name")))
    (doseq [[label e message]
            [["a name its bytes do not carry" {:path "/sprite.0badc0de.svg" :integrity liar-int}
              "→ /sprite.0badc0de.svg: the bytes there fingerprint as bd39b0aa — a manifest from another build"]
             ["no file there" (assoc entry :path "/sprite.00000000.svg") "→ /sprite.00000000.svg: no file the base serves is there"]
             ["another file's integrity" (assoc entry :integrity liar-int) "→ /sprite.cbad4bca.svg: its :integrity is not that of the bytes there"]
             ["a .gz that decodes to other bytes" {:path "/sprite.fcbe381b.svg" :integrity "sha256-/L44G5bnwfBxrhxi735qtfNh3kna+0qc/xJ/rjXrjXg="}
              "→ /sprite.fcbe381b.svg: its .gz decodes to other bytes"]]]
      (is (= (refused-file "/sprite.svg" message) (boot (config :asset-manifest (with "/sprite.svg" e)))) (str label ": refused, naming why")))
    (let [expected (refused-file "/sprite.svg" "has a .gz that does not decode: ")]
      (is (= expected (prefix-of (boot (config :asset-manifest (with "/sprite.svg" {:path "/sprite.fd3547b7.svg"
                                                                                     :integrity "sha256-/TVHtw4kWOL1RBcvR1oq1gMdip8RvSCVLsh4SFkdVew="})))
                                 expected))
          "a .gz that is no gzip: refused, the rest of the message the JDK's")))
  (is (= [{:config-key [:asset-manifest]} (str "web-base: :asset-manifest is a map of :css and :js, each {:path :integrity :members},"
                                               " and maybe :files, {logical {:path :integrity}}")]
         (boot (config :asset-manifest (assoc MF :fonts {}))))
      "a key beside :files that the base does not know: refused as a whole"))

(defn- seen [r]
  (let [h (:headers r)]
    {:status (:status r) :cc (get h "Cache-Control") :encoding (get h "Content-Encoding") :vary (get h "Vary")
     :type (get h "Content-Type") :lm (get h "Last-Modified") :cookie (get h "Set-Cookie") :body (bytes-of (:body r))}))

(defn- GET [app path & headers]
  (seen (app (reduce (fn [r [k v]] (mock/header r k v)) (mock/request :get path) (partition 2 headers)))))

(deftest a-bundle-of-the-manifest-is-immutable--in-every-coding--on-its-304--and-nothing-else-is
  (let [css (GET app-m "/wb/base-5ced12e7.css")]
    (is (= [200 immutable nil "Accept-Encoding" "text/css" nil "BUNDLE-CSS-CURRENT\n"]
           ((juxt :status :cc :encoding :vary :type :cookie (comp text :body)) css))
        "the stylesheet bundle: identity, immutable, no session")
    (doseq [[ae want file] [["br" "br" "base-5ced12e7.css.br"] ["gzip" "gzip" "base-5ced12e7.css.gz"]]
            :let [s (GET app-m "/wb/base-5ced12e7.css" "Accept-Encoding" ae)]]
      (is (= [200 immutable want "Accept-Encoding" "text/css"] ((juxt :status :cc :encoding :vary :type) s))
          (str "Accept-Encoding " ae ": the variant, immutable"))
      (is (Arrays/equals ^bytes (res file) ^bytes (:body s)) (str ae ": the variant's own bytes")))
    (is (some? (:lm css)) "witness: the bundle carries a Last-Modified")
    (is (= [304 immutable] ((juxt :status :cc) (GET app-m "/wb/base-5ced12e7.css" "If-Modified-Since" (:lm css))))
        "its own date: a 304, still immutable"))
  (is (= [200 immutable nil "BUNDLE-JS-CURRENT\n"] ((juxt :status :cc :vary (comp text :body)) (GET app-m "/wb/base-1877cf8f.js")))
      "the script bundle, which has no coded sibling: immutable, no Vary")
  (is (= [200 immutable "BUNDLE-JS-CURRENT\n"] ((juxt :status :cc (comp text :body)) (GET app-m "/wb/base-1877cf8f%2ejs")))
      "a percent-encoded spelling of a bundle's path is that path")
  (doseq [path ["/wb/base-3812080f.css" "/wb/base-3812080f%2ecss"]]
    (is (= [200 "no-cache" "BUNDLE-CSS-STALE\n"] ((juxt :status :cc (comp text :body)) (GET app-0 path)))
        (str "control (no manifest): " path " is on the classpath and served no-cache"))
    (let [s (GET app-m path)]
      (is (= [404 false] [(:status s) (str/includes? (str (text (:body s))) "BUNDLE-CSS-STALE")])
          (str path ": a bundle a previous build left is not served once a manifest names others"))))
  (doseq [path ["/wb//base-3812080f.css" "/wb/./base-3812080f.css" "/wb/base-3812080f.css/" "/wb/BASE-3812080F.CSS"]]
    (let [s (GET app-m path)]
      (is (= [404 false] [(:status s) (str/includes? (str (text (:body s))) "BUNDLE-CSS-STALE")])
          (str path ": another spelling a resource handler may resolve to that file is not served either"))))
  (is (= [200 "no-cache" "STATIC-STALE\n"] ((juxt :status :cc (comp text :body)) (GET app-0 "/wb/base-aaaaaaaa.css")))
      "control (no manifest): a bundle-shaped file under the host's :static root, which answers /wb/ paths the base's root does not hold")
  (is (= 404 (:status (GET app-m "/wb/base-aaaaaaaa.css")))
      "with a manifest it is not served from there either: every root the base serves is guarded, not the base's alone")
  (is (= [200 "no-cache"] ((juxt :status :cc) (GET app-0 "/wb/base-5ced12e7.css")))
      "without a manifest a bundle-shaped file is an ordinary file: immutable comes from the manifest, not the name")
  (is (= [200 "no-cache" true] ((juxt :status :cc #(str/starts-with? (text (:body %)) "/* web-base")) (GET app-m "/wb/wb.css")))
      "a member's own path is still served, no-cache")
  (is (= [200 "ROUTE base-00000000.css"] ((juxt :status (comp text :body)) (GET app-m "/files/base-00000000.css")))
      "a route answers a bundle-like name outside /wb/: the shape is the base's alone"))

(def ^:private app-f (delayed (delay (wb/handler (config :asset-manifest MF)))))

(deftest a-single-file-of-the-manifest-is-immutable--in-identity-and-gzip--on-its-304--and-nothing-else-is
  (let [svg (GET app-f "/sprite.cbad4bca.svg")]
    (is (= [200 immutable nil "Accept-Encoding" "image/svg+xml" nil "SPRITE-CURRENT\n"]
           ((juxt :status :cc :encoding :vary :type :cookie (comp text :body)) svg))
        "the file the manifest names: its bytes, immutable, no session")
    (let [gz (GET app-f "/sprite.cbad4bca.svg" "Accept-Encoding" "gzip")]
      (is (= [200 immutable "gzip" "Accept-Encoding" "image/svg+xml"] ((juxt :status :cc :encoding :vary :type) gz)) "gzip: the variant, immutable")
      (is (Arrays/equals ^bytes (pub "sprite.cbad4bca.svg.gz") ^bytes (:body gz)) "gzip: the variant's own bytes"))
    (is (some? (:lm svg)) "witness: the file carries a Last-Modified")
    (is (= [304 immutable] ((juxt :status :cc) (GET app-f "/sprite.cbad4bca.svg" "If-Modified-Since" (:lm svg)))) "its own date: a 304, still immutable"))
  (is (= [200 "no-cache" "SPRITE-LOGICAL\n"] ((juxt :status :cc (comp text :body)) (GET app-f "/sprite.svg")))
      "the logical path is still served, no-cache")
  (is (= [200 "no-cache" "SPRITE-LIAR\n"] ((juxt :status :cc (comp text :body)) (GET app-f "/sprite.bd39b0aa.svg")))
      "a fingerprint-shaped file the manifest does not name is an ordinary file: served, no-cache — a decision, unlike a stale bundle")
  (doseq [[label app] [["no manifest" app-0] ["a manifest without :files" app-m]]]
    (is (= [200 "no-cache" "SPRITE-CURRENT\n"] ((juxt :status :cc (comp text :body)) (GET app "/sprite.cbad4bca.svg")))
        (str "control, " label ": the same file is no-cache — immutable comes from the entry, not the name")))
  (is (= [200 immutable] ((juxt :status :cc) (GET app-f "/wb/base-5ced12e7.css"))) "beside :files the bundles are still immutable")
  (is (= 404 (:status (GET app-f "/wb/base-3812080f.css"))) "and a stale bundle still unserved"))

(deftest a-request-carries-wb-files--and-asset-path-answers-the-served-path--or-the-logical-one
  (let [mk   (fn [manifest]
               (wb/handler (config :asset-manifest manifest
                                   :routes [["/where" {:get (fn [r] {:status 200
                                                                     :body (pr-str [(:wb/files r) (wb/asset-path r "/sprite.svg")
                                                                                    (wb/asset-path r "/other.svg") (contains? r :wb/files)
                                                                                    (some-> (:wb/bundles r) keys set)
                                                                                    (some->> (:wb/bundles r) vals (map (comp set keys)) set)])})}]])))
        seen (fn [app] (read-string (text (:body (app (mock/request :get "/where"))))))]
    (let [[files sprite other has? bundle-kinds bundle-keys] (seen (mk MF))]
      (is (= {"/sprite.svg" "/sprite.cbad4bca.svg"} files) "the request carries each single file's logical path and served path")
      (is (= ["/sprite.cbad4bca.svg" "/other.svg" true] [sprite other has?])
          "asset-path answers the served path for a named file, the logical path for any other")
      (is (= [#{:css :js} #{#{:path :integrity}}] [bundle-kinds bundle-keys]) "the bundles the request carries are still the two, path and integrity alone")
      (let [r (GET app-f sprite)]
        (is (= [200 immutable "SPRITE-CURRENT\n"] ((juxt :status :cc (comp text :body)) r))
            "what asset-path tells a page is what is served immutable")))
    (doseq [[label manifest] [["a manifest without :files" M0] ["no manifest" nil]]]
      (is (= [nil "/sprite.svg" "/other.svg" false] (subvec (seen (mk manifest)) 0 4))
          (str label ": no :wb/files, and asset-path answers the logical path"))))
  (let [app (wb/handler (config :asset-manifest MF
                                :error-layout (fn [{:keys [request content]}]
                                                [:main [:p#sprite (wb/asset-path request "/sprite.svg")] content])))
        r   (app (mock/request :get "/no-such-page"))]
    (is (= 404 (:status r)) "witness: the path answers the error page")
    (is (str/includes? (text (:body r)) "<p id=\"sprite\">/sprite.cbad4bca.svg</p>")
        "an error page's layout is told the served path too"))
  (is (= "/x.svg" (wb/asset-path {} "/x.svg")) "a request with nothing of the base's: the logical path"))

(deftest immutable-is-put-only-on-the-file-found--never-on-what-answers-for-a-missing-one
  (let [served #{"/wb/base-5ced12e7.css"}
        layer  (fn [status] (#'wb/bundles-only (constantly {:status status :headers {} :body ""}) served))
        cc     (fn [status] (get-in ((layer status) (mock/request :get "/wb/base-5ced12e7.css")) [:headers "Cache-Control"]))]
    (is (= [immutable immutable] [(cc 200) (cc 304)]) "witness: the file found, or its 304, is immutable")
    (is (= [nil nil nil nil] [(cc 404) (cc 500) (cc 206) (cc 301)])
        "a not-found handler's 404 for a bundle, a failure, a part or a redirect is never kept a year")))

(deftest linked-is-what-a-page-links--the-bases-first--each-once
  (is (= {:css ["/wb/wb.css" "/a.css" "/b.css"] :js ["/wb/htmx.min.js" "/wb/nav.js" "/a.js"]}
         (shell/linked ["/a.css" "/b.css"] ["/a.js"]))
      "the base's stylesheet, then the config's; htmx and nav.js, then the config's scripts")
  (is (= {:css ["/wb/wb.css" "/a.css"] :js ["/wb/htmx.min.js" "/wb/nav.js" "/a.js"]}
         (shell/linked ["/wb/wb.css" "/a.css"] ["/wb/nav.js" "/a.js"]))
      "a config naming a file the base links already: linked once, at the base's place — as the build joins it, which refuses one twice")
  (is (= {:css ["/wb/wb.css"] :js ["/wb/htmx.min.js" "/wb/nav.js"]} (shell/linked nil nil)) "nothing of the config's: the base's alone"))

(defn- asset-tags [html] (vec (re-seq #"<link[^>]*>|<script[^>]*></script>" (str html))))

(defn- nonce-of [response]
  (second (re-find #"script-src 'nonce-([A-Za-z0-9+/]{22}==)'" (str (get-in response [:headers "Content-Security-Policy"])))))

(deftest the-shell-links-the-two-bundles-and-nothing-else--with-integrity-and-the-nonce--and-each-file-without-a-manifest
  (let [plugin  {:wb.plugin/name :q :assets {:path "/q/" :root "public"} :stylesheets ["/q/x.css"] :scripts ["/q/x.js"]}
        built   (-> M0 (assoc-in [:css :members] ["/wb/wb.css" "/q/x.css"]) (assoc-in [:js :members] ["/wb/htmx.min.js" "/wb/nav.js" "/q/x.js"]))
        seen-rq (atom nil)
        mk      (fn [& extra] (wb/handler (apply config :plugins [plugin] :security {:csp "script-src 'nonce-{nonce}'"} :error-layout shell/page
                                                 :routes [["/page" {:wb/layouts [shell/page] :get (fn [r] (reset! seen-rq r) {:status 200 :body [:p "x"]})}]
                                                          ["/boom" {:wb/layouts [shell/page] :get (fn [_] (throw (ex-info "boom" {})))}]]
                                                 extra)))
        with    (mk :asset-manifest built)
        without (mk)
        bundled (fn [r] [(str "<link href=\"/wb/base-5ced12e7.css\" integrity=\"" css-int "\" rel=\"stylesheet\">")
                         (str "<script defer integrity=\"" js-int "\" nonce=\"" (nonce-of r) "\" src=\"/wb/base-1877cf8f.js\"></script>")])]
    (let [a (with (mock/request :get "/page")) b (with (mock/request :get "/page"))]
      (is (every? string? [(nonce-of a) (nonce-of b)]) "witness: each response's CSP header carries a nonce")
      (is (not= (nonce-of a) (nonce-of b)) "witness: and the nonce is the response's own")
      (is (= (bundled a) (asset-tags (:body a))) "a page links the two bundles, each with its integrity, the script under the nonce — and nothing else")
      (is (= {:css {:path "/wb/base-5ced12e7.css" :integrity css-int} :js {:path "/wb/base-1877cf8f.js" :integrity js-int}}
             (:wb/bundles @seen-rq))
          "the request carries the bundles' paths and integrity, not what they join"))
    (doseq [path ["/nowhere" "/boom"]
            :let [r (with (mock/request :get path))]]
      (is (= [(if (= path "/boom") 500 404) (bundled r)] [(:status r) (asset-tags (:body r))])
          (str path ": an error page drawn with the shell links the bundles too")))
    (is (= [] (asset-tags (:body ((wb/handler (dissoc (config :asset-manifest M0) :error-layout)) (mock/request :get "/nowhere")))))
        "control: the base's own error page links nothing, which is why this host's error layout is the shell")
    (let [r (without (mock/request :get "/page")) n (nonce-of r)]
      (is (= ["<link href=\"/wb/wb.css\" rel=\"stylesheet\">" "<link href=\"/q/x.css\" rel=\"stylesheet\">"
              (str "<script defer nonce=\"" n "\" src=\"/wb/htmx.min.js\"></script>")
              (str "<script defer nonce=\"" n "\" src=\"/wb/nav.js\"></script>")
              (str "<script defer nonce=\"" n "\" src=\"/q/x.js\"></script>")]
             (asset-tags (:body r)))
          "without a manifest: each file the shell links, without integrity")
      (is (not (contains? @seen-rq :wb/bundles)) "and the request carries no bundles"))))
