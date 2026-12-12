(ns dev.arkaitz.web-base.readme-test
  "README.md's install lines name the versions this library really is: its own, the one
  build.clj releases; a sibling's, the one deps.edn declares. Releases of three libraries
  went out in 2026-12 with a README one version behind, because nothing held it there.

  An install line is `dev.arkaitz/<lib> {:mvn/version \"<v>\"}`, any run of whitespace
  between the two, as a deps.edn aligns it. build.clj and deps.edn are read as forms,
  never evaluated."
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.test :refer [deftest is]])
  (:import (java.io PushbackReader)))

(def ^:private this-lib 'dev.arkaitz/web-base)

(defn- build-version
  "The string of build.clj's `(def version \"…\")`, or nil."
  []
  (with-open [r (PushbackReader. (io/reader "build.clj"))]
    (binding [*read-eval* false]
      (loop []
        (let [form (read {:eof ::eof} r)]
          (cond (= ::eof form) nil
                (and (seq? form) (= 'def (first form)) (= 'version (second form))) (nth form 2)
                :else (recur)))))))

(defn- declared-versions
  "Every version deps.edn declares for each dev.arkaitz library, wherever it appears:
  {lib #{version …}}."
  []
  (->> (tree-seq coll? seq (edn/read-string (slurp "deps.edn")))
       (filter #(and (map-entry? %)
                     (symbol? (key %))
                     (= "dev.arkaitz" (namespace (key %)))
                     (map? (val %))
                     (:mvn/version (val %))))
       (reduce (fn [acc [lib coord]] (update acc lib (fnil conj #{}) (:mvn/version coord))) {})))

(defn- install-lines
  "Every install line of README.md: [{:line n :lib sym :version v}]."
  []
  (->> (line-seq (io/reader "README.md"))
       (map-indexed (fn [i text]
                      (for [[_ lib version] (re-seq #"dev\.arkaitz/([a-z-]+)\s+\{:mvn/version \"([^\"]+)\"" text)]
                        {:line (inc i) :lib (symbol "dev.arkaitz" lib) :version version})))
       (apply concat)
       vec))

(deftest the-readme-names-this-library
  (is (some #(= this-lib (:lib %)) (install-lines))
      (str "README.md names no install line for " this-lib)))

(deftest every-install-line-names-the-version-it-really-is
  (let [own      (build-version)
        declared (declared-versions)
        lines    (install-lines)]
    (is (string? own) "witness: build.clj declares (def version \"…\")")
    (is (seq lines) "witness: README.md has install lines to check")
    (doseq [{:keys [line lib version]} lines]
      (if (= this-lib lib)
        (is (= own version)
            (str "README.md:" line " names " lib " " version ", but build.clj releases " own))
        (is (= #{version} (get declared lib))
            (str "README.md:" line " names " lib " " version ", but deps.edn declares "
                 (if-let [vs (get declared lib)] (pr-str vs) "no version of it")))))))
