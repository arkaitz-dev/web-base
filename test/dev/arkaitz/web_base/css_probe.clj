(ns dev.arkaitz.web-base.css-probe
  "Writes what `test/browser/css-check.mjs` compares: every sheet of the minifier's corpus
  (`test/resources/minify/`) and the base's own `wb.css`, each as `minify-css` makes it.
  `clojure -M:css-probe <dir>` writes `<dir>/<name>.min` and an index; the check reads the
  originals from the repository."
  (:require [clojure.java.io :as io]
            [dev.arkaitz.web-base.optimise :as optimise]))

(def sheets
  "Name → the repository file it is read from, the corpus first."
  (into (sorted-map)
        (concat (for [^java.io.File f (.listFiles (io/file "test/resources/minify"))
                      :when (.endsWith (.getName f) ".css")]
                  [(.getName f) (str "test/resources/minify/" (.getName f))])
                [["wb.css" "resources/dev/arkaitz/web_base/public/wb.css"]])))

(defn -main
  "Writes each minified sheet and `<dir>/index.txt`, one `name original minified` line each."
  [dir]
  (let [lines (for [[name path] sheets
                    :let [out (io/file dir (str name ".min"))]]
                (do (io/make-parents out)
                    (spit out (optimise/minify-css (slurp path :encoding "UTF-8")) :encoding "UTF-8")
                    (str name " " path " " out)))]
    (spit (io/file dir "index.txt") (apply str (map #(str % "\n") (doall lines))))
    (println (count lines) "sheets written to" dir)))
