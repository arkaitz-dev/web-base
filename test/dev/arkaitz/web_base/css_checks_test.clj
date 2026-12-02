(ns dev.arkaitz.web-base.css-checks-test
  "Whether `minify-css` keeps a stylesheet's meaning is judged by real engines:
  test/browser/css-check.mjs parses every sheet of the corpus (test/resources/minify/) and
  the base's wb.css as written and as minified, in WebKit and Chromium, and compares the
  trees of rules each builds; test/resources/css-checks.edn records what it saw. This holds
  the record to the bytes: the sheets, the minifier's output for each as it is now, the
  check and the probe — a change to any reds here until the checks run again."
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is]]
            [dev.arkaitz.web-base.css-probe :as probe]
            [dev.arkaitz.web-base.optimise :as optimise])
  (:import (java.security MessageDigest)))

(def ^:private record (edn/read-string (slurp (io/file "test/resources/css-checks.edn"))))

(defn- sha256 [^bytes b]
  (let [d (.digest (MessageDigest/getInstance "SHA-256") b)]
    (apply str (map #(format "%02x" (bit-and % 0xff)) d))))

(defn- file-sha [path] (sha256 (.readAllBytes (io/input-stream (io/file path)))))

(deftest the-css-checks-were-run-against-these-bytes
  (is (= {"css-check.mjs" (file-sha "test/browser/css-check.mjs")
          "css_probe.clj" (file-sha "test/dev/arkaitz/web_base/css_probe.clj")}
         (:files record))
      "css-check.mjs or the probe changed since the checks ran: run test/browser/css-check.mjs and regenerate css-checks.edn")
  (is (< 10 (count probe/sheets)) "witness: the probe reads the whole corpus and wb.css")
  (doseq [{:keys [engine sheets]} (:runs record)]
    (is (= (set (keys probe/sheets)) (set (keys sheets)))
        (str engine ": every sheet of the corpus was checked, and no sheet the corpus no longer has"))
    (doseq [[name path] probe/sheets
            :let [original (slurp path :encoding "UTF-8")
                  minified (optimise/minify-css original)]]
      (is (= (get-in sheets [name :original]) (file-sha path))
          (str name " changed since the css checks ran (" engine "): run them again"))
      (is (= (get-in sheets [name :minified]) (sha256 (.getBytes minified "UTF-8")))
          (str "minify-css writes " name " otherwise than the engines judged (" engine "): run the css checks again"))
      (is (not= (file-sha path) (sha256 (.getBytes minified "UTF-8")))
          (str "witness: " name "'s minified form differs from it, so the check compared two different texts")))))

(defn- declared-controls
  "The names css-check.mjs gives its controls, read from its source."
  [src]
  (map second (re-seq #"(?m)^\s*'([^']+)': \[" src)))

(defn- trap-selectors
  "The `.tN` classes a corpus sheet names outside its comments — what an engine that
  dropped no rule finds among the selectors it parsed."
  [path]
  ;; A `/*` inside a string or an unquoted url() opens no comment: `url(img/*.png)`.
  (->> (str/replace (slurp path :encoding "UTF-8")
                    #"(?s)\"(?:\\.|[^\"\\])*\"|'(?:\\.|[^'\\])*'|(?i:url)\([^)\"']*\)|/\*.*?\*/"
                    #(if (str/starts-with? % "/*") "" %))
       (re-seq #"\.(t\d+)") (map second) set))

(deftest every-sheet-parsed-the-same-in-both-engines--and-the-comparison-can-fail
  (let [runs     (:runs record)
        controls (declared-controls (slurp "test/browser/css-check.mjs"))]
    (is (= #{"chromium" "webkit"} (set (map :engine runs))) "witness: both engines were run")
    (is (= 9 (count controls) (count (set controls))) "witness: the check declares its nine controls, each by its own name")
    (doseq [{:keys [engine sheets] recorded :controls} runs]
      (is (= [] (sort (keep (fn [[name {:keys [equal]}]] (when-not (true? equal) name)) sheets)))
          (str "sheets " engine " parsed differently after minify-css"))
      (is (= (zipmap controls (repeat false)) recorded)
          (str "every hand-damaged control was told apart by " engine " — the comparison can fail"))
      (doseq [[name path] probe/sheets :when (str/starts-with? path "test/resources/minify/")]
        (is (= (trap-selectors path) (set (get-in sheets [name :selectors])))
            (str engine " kept every rule of " name ": an engine that dropped a trap would compare it equal to nothing"))))))
