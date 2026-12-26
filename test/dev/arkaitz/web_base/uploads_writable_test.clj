(ns dev.arkaitz.web-base.uploads-writable-test
  "An application whose routes take files refuses to start when the JVM's temporary
  directory cannot be written, naming the route and the directory, rather than answer a 500
  to whoever sends the first file. The JVM reads `java.io.tmpdir` once, so each directory
  is given to a JVM of its own, which builds the handler and prints what it saw."
  (:require [clojure.edn :as edn]
            [clojure.java.shell :as shell]
            [clojure.string :as str]
            [clojure.test :refer [deftest is]])
  (:import [java.io File]
           [java.nio.file Files]
           [java.nio.file.attribute FileAttribute PosixFilePermissions]))

(def ^:private child
  "What each JVM does: whether it can make a file there, and write it, by itself; then what
  `wb/handler` answers with a route that takes files and without one; and, where it
  started, one file sent through the application."
  '(do
     (require '[dev.arkaitz.web-base :as wb] '[dev.arkaitz.web-base.testing :as wt])
     (let [dir      (java.io.File. (System/getProperty "java.io.tmpdir"))
           able     (fn [] (try (let [f (java.io.File/createTempFile "control" nil)]
                                  (try (with-open [o (java.io.FileOutputStream. f)] (.write o 1)) :written
                                       (catch java.io.IOException _ :made)
                                       (finally (.delete f))))
                                (catch java.io.IOException _ :neither)))
           received (atom nil)
           upload   ["/request" {:wb/multipart {:max-file-size 9}
                                 :post (fn [r] (let [{:keys [^java.io.File tempfile]} (wb/upload r "f")]
                                                 (reset! received {:content (slurp tempfile) :in (.getParent tempfile)})
                                                 {:status 200 :body "ok"}))}]
           start    (fn [& routes]
                      (try (wb/handler {:session {:key "AAECAwQFBgcICQoLDA0ODw=="} :routes (into [["/" {:get (fn [_] {:status 200 :body "home"})}]] routes)})
                           (catch clojure.lang.ExceptionInfo e
                             {:message (ex-message e) :data (ex-data e) :cause (some-> (ex-cause e) ex-message)
                              :cause-class (some-> (ex-cause e) class .getName)})))
           with     (start upload)
           files    (vec (.list dir))
           sent     (when (fn? with) (:status (:response (wt/visit (wt/browser with) :post "/request" {} {:files [["f" {:filename "a.txt" :content-type "text/plain" :bytes (.getBytes "abc")}]]}))))
           without  (start)]
       (prn {:able     (able)
             :with     (if (fn? with) :started with)
             :files    files
             :sent     sent
             :received @received
             :left     (vec (.list dir))
             :without  (if (fn? without) (:status (:response (wt/visit (wt/browser without) :get "/"))) without)})
       (shutdown-agents))))

(defn- seen-in
  "What `child` printed in a JVM whose temporary directory is `dir`; with `:no-bytes? true`,
  one that may make files and write nothing in them, as on a full disk."
  [^File dir & {:keys [no-bytes?]}]
  (let [java   [(str (System/getProperty "java.home") "/bin/java") "-XX:-UsePerfData" (str "-Djava.io.tmpdir=" dir)
                "-cp" (System/getProperty "java.class.path") "clojure.main" "-e" (pr-str child)]
        answer (deref (future (apply shell/sh (if no-bytes? (into ["/bin/sh" "-c" "ulimit -f 0; exec \"$@\"" "sh"] java) java)))
                      120000 {:exit ::timeout})]
    (if (= 0 (:exit answer))
      (edn/read-string (last (str/split-lines (:out answer))))
      {:child-failed answer})))

(defn- temp-dir ^File [] (.toFile (Files/createTempDirectory "wb-writable-test" (make-array FileAttribute 0))))

(defn- refusal [dir cause]
  {:message     (str "web-base: route /request takes files (:wb/multipart) and the temporary directory, " dir
                     ", cannot be written: " cause ". Give the process one it can write, or name another with -Djava.io.tmpdir=<dir>")
   :data        {:config-key [:routes "/request" :wb/multipart]}
   :cause       cause})

(deftest a-route-that-takes-files-refuses-the-start-over-a-temporary-directory-it-cannot-write--and-only-then
  (let [root     (temp-dir)
        missing  (File. root "missing")
        a-file   (doto (File. root "a-file") (spit ""))
        locked   (doto (File. root "locked") .mkdir)
        unfilled (doto (File. root "unfilled") .mkdir)
        writable (doto (File. root "writable") .mkdir)]
    (try
      (Files/setPosixFilePermissions (.toPath locked) (PosixFilePermissions/fromString "r-xr-xr-x"))
      (let [asked {:missing  (future (seen-in missing))
                   :a-file   (future (seen-in a-file))
                   :locked   (future (seen-in locked))
                   :unfilled (future (seen-in unfilled :no-bytes? true))
                   :writable (future (seen-in writable))}
            seen  (update-vals asked deref)]
        (doseq [[k v] seen] (is (nil? (:child-failed v)) (str "witness: the JVM over the " (name k) " directory ran to its end")))
        (is (= {:missing :neither :a-file :neither :locked :neither :unfilled :made :writable :written} (update-vals seen :able))
            "witness: what each JVM can do in its directory by itself; root writes in a locked one, so run this as anybody else")
        (doseq [[k dir class] [[:missing missing "java.io.IOException"] [:a-file a-file "java.io.IOException"]
                               [:locked locked "java.io.IOException"] [:unfilled unfilled "java.io.IOException"]]
                :let [{:keys [with without]} (seen k) cause (:cause with)]]
          (is (not (str/blank? cause)) (str (name k) ": the system's own reason is the exception's cause"))
          (is (= (assoc (refusal dir cause) :cause-class class) with) (str (name k) ": refused, naming the route, the directory and the reason"))
          (is (= 200 without) (str (name k) ": an application no route of which takes files starts and answers there")))
        (is (= [] (:files (seen :unfilled))) "the file that could not be written is not left behind")
        (is (= {:with :started :files [] :sent 200 :received {:content "abc" :in (str writable)} :left [] :without 200}
               (dissoc (seen :writable) :able))
            "over a directory it can write: started, nothing left there by the start, and a file sent is read from it and gone"))
      (finally
        (Files/setPosixFilePermissions (.toPath locked) (PosixFilePermissions/fromString "rwxr-xr-x"))
        (doseq [^File f (reverse (file-seq root))] (.delete f))))))
