(ns dev.arkaitz.web-base.svg-checks-test
  "What a browser drew of the SVG groups svg.clj writes, held to the bytes it drew from.
  test/browser/svg-check.mjs runs `clojure -M:svg-probe` in real engines and
  test/resources/svg-checks.edn records each check; this holds that every check the script
  declares was recorded and passed, and that svg.clj, the check and the probe are still the
  bytes they ran against — a change to any reds here until the checks run again, since no JVM
  test can see whether an engine paints a gradient through an image of a view."
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is]])
  (:import (java.security MessageDigest)))

(def ^:private record (edn/read-string (slurp (io/resource "svg-checks.edn"))))

(def ^:private files
  {"svg.clj"       "src/dev/arkaitz/web_base/svg.clj"
   "svg-check.mjs" "test/browser/svg-check.mjs"
   "svg_probe.clj" "test/dev/arkaitz/web_base/svg_probe.clj"})

(defn- sha256 [path]
  (let [d (.digest (MessageDigest/getInstance "SHA-256") (.readAllBytes (io/input-stream (io/file path))))]
    (apply str (map #(format "%02x" (bit-and % 0xff)) d))))

(deftest the-svg-checks-were-run-against-these-bytes
  (is (= (set (keys files)) (set (keys (:files record)))) "witness: the record names the files it was run against")
  (doseq [[f path] files]
    (is (= (get-in record [:files f]) (sha256 path))
        (str f " changed since the svg checks ran: run test/browser/svg-check.mjs and regenerate svg-checks.edn"))))

(defn- declared-checks
  "The names svg-check.mjs gives its checks, read from its source: every `check(` takes a
  literal name, which the parity witness below holds."
  [src]
  (map #(str/replace (second %) "\\'" "'") (re-seq #"(?:check\(|checks\[)'((?:[^'\\]|\\.)*)'" src)))

(deftest every-recorded-svg-check-passed
  (let [runs (:runs record)
        src  (slurp (get files "svg-check.mjs"))
        names    (declared-checks src)
        declared (set names)]
    (is (= (count names) (count declared)) "witness: no two checks share a name, which would record one over the other")
    (is (= (count (re-seq #"\bcheck\s*\(" src)) (count (re-seq #"\bcheck\('" src)))
        "witness: every check( in svg-check.mjs names its check with a literal, so the declared set is whole")
    (is (= #{"chromium" "webkit"} (set (map :engine runs))) "witness: both engines were run")
    (doseq [{:keys [engine checks]} runs]
      (is (= declared (set (keys checks))) (str engine " recorded exactly the checks svg-check.mjs declares"))
      (is (= [] (sort (keep (fn [[check pass]] (when-not (true? pass) check)) checks)))
          (str "checks that failed in " engine)))))
