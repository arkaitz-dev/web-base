(ns dev.arkaitz.web-base.optimise-test
  "The build step behind `:asset-manifest`: the minifier's exact output on its traps (its
  meaning is judged by real engines in css_checks_test), the gzip framing, the `brotli`
  program's every way of failing, and `optimise!` over a classpath of directories and a jar
  whose output a handler then boots and serves. Fingerprints, lengths and trailers are
  literals from `shasum`, `gzip` and `brotli`, never from the code under test."
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.java.shell :as shell]
            [clojure.string :as str]
            [clojure.test :refer [deftest is use-fixtures]]
            [dev.arkaitz.web-base :as wb]
            [dev.arkaitz.web-base.optimise :as optimise]
            [ring.middleware.session.memory :as memory]
            [ring.mock.request :as mock])
  (:import [clojure.lang ExceptionInfo]
           [java.io ByteArrayOutputStream File]
           [java.net URLClassLoader URL]
           [java.nio.file Files]
           [java.nio.file.attribute FileAttribute]
           [java.util Arrays Random]
           [java.util.concurrent TimeUnit]
           [java.util.jar JarEntry JarOutputStream]
           [java.util.zip GZIPInputStream]))

;; --- the minifier's exact output ---------------------------------------------------------

(deftest minify-css-writes-each-trap-as-its-docstring-says
  (doseq [[label input expected]
          [["a custom property's block is kept with a space before its colon" "a{--x : { a : b ; }}" "a{--x:{ a : b ; }}"]
           ["and behind a kept comment" "a{/*! k */--x:{ a : b ; }}" "a{/*! k */--x:{ a : b ; }}"]
           ["a rule nested after a name starting with -- is a rule, not a custom property"
            "a{ --foo .b:hover { color : red } c : d }" "a{--foo .b:hover{color:red}c:d}"]
           ["spaces and the last semicolon" "a { color : red ; }" "a{color:red}"]
           ["a descendant pseudo-class keeps its space" ".a :hover { x: 1 }" ".a :hover{x:1}"]
           ["a prelude keeps its colons; calc keeps its spaces"
            "@media screen and (min-width : 100px) { .a , .b { margin: calc( 1px  -  -2px ) ; } }"
            "@media screen and (min-width : 100px){.a,.b{margin:calc( 1px - -2px )}}"]
           ["a hex escape keeps the space that ends it" ".\\31  .b{}" ".\\31  .b{}"]
           ["an escaped colon is no colon" ".sm\\:flex :hover{}" ".sm\\:flex :hover{}"]
           ["a /*! comment stays" "/*! keep */ a { b : c }" "/*! keep */ a{b:c}"]
           ["a comment between two words stays as /**/" "a{margin:1px/* c */2px}" "a{margin:1px/**/2px}"]
           ["a comment between a word and ( stays as /**/" "@media screen and/**/(min-width:1px){a{b:c}}"
            "@media screen and/**/(min-width:1px){a{b:c}}"]
           ["an unclosed string ends at its line" "a{content:\"abc\n;color:red}\nb{color:blue}"
            "a{content:\"abc\n;color:red}b{color:blue}"]
           ["empty semicolons go" "a{color:red ! important;;;}" "a{color:red ! important}"]
           ["a custom property's value keeps its spaces" ":root{ --x :  a   b ; }" ":root{--x:a   b}"]
           ["a value holding var() keeps its spaces" "a{margin: var( --x , 0px ) ;}" "a{margin:var( --x , 0px )}"]
           ["a nested prelude and a trailing declaration" "a{ & :focus , &:hover { color : blue } color : red }"
            "a{& :focus,&:hover{color:blue}color:red}"]
           ["a semicolon inside parentheses ends nothing" "a{b:f(x;y) ; c : d}" "a{b:f(x;y);c:d}"]
           ["an unquoted url passes whole" "a{background:URL( x y.png ) no-repeat}" "a{background:URL( x y.png ) no-repeat}"]
           ["an escaped quote does not end a string" "a{content:\"a\\\" ; b\"}" "a{content:\"a\\\" ; b\"}"]
           ["a /* inside an unquoted url opens no comment" "a{background:url(img/*.png)} b{c:d}" "a{background:url(img/*.png)}b{c:d}"]
           ["only the colon of the declaration is tightened, not one after a ; in parentheses" "a{b:f(x; c : d)}" "a{b:f(x;c : d)}"]
           ["a line continuation in a string ends at CRLF as at LF" "a{content:\"x\\\r\n  y  z\"}b{content:\"  q  \"}"
            "a{content:\"x\\\n  y  z\"}b{content:\"  q  \"}"]
           ["a hex escape ends at a CRLF, which is one newline" ".\\31\r\na{color:red}" ".\\31\na{color:red}"]
           ["a CR alone ends an unclosed string" "a{content:\"abc\r;color:red}\rb{color:blue}" "a{content:\"abc\n;color:red}b{color:blue}"]
           ["a form feed is a newline" "a{b:c}\fd{e:f}" "a{b:c}d{e:f}"]
           ["a block in a custom property's value is kept as written" "a{--x: { a : b ; }}" "a{--x:{ a : b ; }}"]
           ["a semicolon in a custom property's block stays" "a{--x:{a;}} b { c : d }" "a{--x:{a;}}b{c:d}"]
           ["VAR( is var( in any case" "a{margin: VAR( --x , 0px ) ;}" "a{margin:VAR( --x , 0px )}"]
           ["URL( is url( in any case" "a{background:URL(img/*.png)} b{c:d}" "a{background:URL(img/*.png)}b{c:d}"]
           ["an unmatched ) does not stop the cutting" "a{b:c)}d{e : f}" "a{b:c)}d{e:f}"]
           ["a six-digit escape keeps the space that ends it, and the next" ".\\000031  .b{}" ".\\000031  .b{}"]
           ["a quoted string passes whole" "a{content:\"a  ;  } /* b */\"}" "a{content:\"a  ;  } /* b */\"}"]
           ["the ends are trimmed" "  a{b:c}  \n" "a{b:c}"]
           ["an unclosed comment ends the sheet" "a{b:c}/* x" "a{b:c}"]]]
    (is (= expected (optimise/minify-css input)) (str "minify-css: " label))))

;; --- gzip ---------------------------------------------------------------------------------

(defn- gunzip-jdk [^bytes b]
  (with-open [in (GZIPInputStream. (io/input-stream b)) out (ByteArrayOutputStream.)]
    (io/copy in out) (.toByteArray out)))

(defn- run-with-stdin
  "`[exit stdout-bytes]` of `command` fed `input`, bounded: a run past 30 s is a failure."
  [command ^bytes input]
  (let [p (.start (ProcessBuilder. ^java.util.List command))]
    (with-open [o (.getOutputStream p)] (.write o input))
    (let [out (future (.readAllBytes (.getInputStream p)))]
      (if (.waitFor p 30 TimeUnit/SECONDS)
        [(.exitValue p) (deref out 5000 nil)]
        (do (.destroyForcibly p) [::hung nil])))))

(defn- hex [^bytes b] (apply str (map #(format "%02x" (bit-and % 0xff)) b)))

(deftest gzip-bytes-is-a-gzip-any-decoder-reads-back--with-no-time-and-no-name
  (let [random (let [b (byte-array 100000)] (.nextBytes (Random. 42) b) b)
        zeros  (byte-array 100000)]
    (doseq [[label ^bytes input] [["empty" (byte-array 0)] ["abc" (.getBytes "abc" "US-ASCII")]
                                  ["100 kB of noise" random] ["100 kB of zeros" zeros]]
            :let [gz (optimise/gzip-bytes input)]]
      ;; RFC 1952: ID1 ID2, CM=8 deflate, FLG=0 (no name, no comment), MTIME=0, XFL=2, OS=255.
      (is (= "1f8b08000000000002ff" (hex (Arrays/copyOfRange gz 0 10)))
          (str label ": the header carries no time and no name"))
      (is (Arrays/equals input ^bytes (gunzip-jdk gz)) (str label ": the JDK reads it back"))
      (let [[exit out] (run-with-stdin ["gzip" "-dc"] gz)]
        (is (and (= 0 exit) (Arrays/equals input ^bytes out)) (str label ": gzip -dc reads it back (exit " exit ")"))))
    (is (= "c241243503000000" (hex (let [gz (optimise/gzip-bytes (.getBytes "abc" "US-ASCII"))] (Arrays/copyOfRange gz (- (alength gz) 8) (alength gz)))))
        "abc's trailer — CRC-32 and length — is gzip's own")
    (is (= 20 (alength (optimise/gzip-bytes (byte-array 0)))) "empty: header, an empty block and the trailer")
    (is (< (alength (optimise/gzip-bytes zeros)) 1024) "100 kB of zeros compress: the deflater ran past its 8 kB buffer, compressing")))

;; --- brotli -------------------------------------------------------------------------------

(def ^:private temp-dirs (atom []))

(defn- temp-dir []
  (let [d (.toFile (Files/createTempDirectory "wbopt-test" (make-array FileAttribute 0)))]
    (swap! temp-dirs conj d)
    d))

(defn- delete-tree!
  "Deletes `dir`, one of this namespace's own temporary directories, without following a
  link out of it."
  [^File dir]
  (when (.exists dir)
    (with-open [paths (Files/walk (.toPath dir) (make-array java.nio.file.FileVisitOption 0))]
      (doseq [^java.nio.file.Path p (reverse (iterator-seq (.iterator paths)))]
        (Files/deleteIfExists p)))))

(use-fixtures :once (fn [tests] (try (tests) (finally (run! delete-tree! @temp-dirs) (reset! temp-dirs [])))))

(defn- script
  "An executable shell script in `dir`, for the fakes that stand in for brotli."
  [^File dir name body]
  (let [f (io/file dir name)]
    (spit f (str "#!/bin/sh\n" body "\n"))
    (.setExecutable f true)
    (str f)))

(defn- our-temp-files []
  (set (filter #(str/starts-with? % "wb-optimise") (.list (io/file (System/getProperty "java.io.tmpdir"))))))

(defn- refusal [f]
  (try (f) ::returned (catch ExceptionInfo e (ex-message e))))

(deftest brotli-bytes-returns-what-brotli-decodes--with-quality-11
  (let [dir   (temp-dir)
        log   (io/file dir "argv.log")
        real  (str/trim (:out (shell/sh "sh" "-c" "command -v brotli")))
        wrap  (script dir "brotli-wrap" (str "echo \"$@\" >> " log "\nexec " real " \"$@\""))
        input (.getBytes (apply str (repeat 2000 "aaaa bbbb cccc ")) "US-ASCII")
        before (our-temp-files)
        br    (optimise/brotli-bytes wrap input optimise/default-timeout-ms)]
    (is (seq real) "witness: brotli is on the PATH — a release build needs it, so its absence is a red")
    (let [[exit out] (run-with-stdin [real "-dc"] br)]
      (is (and (= 0 exit) (Arrays/equals input ^bytes out)) "the test's own brotli -dc reads the returned bytes back"))
    (is (< (alength br) (alength input)) "witness: the returned bytes are the compressed ones, not the input")
    (let [[enc dec] (str/split-lines (slurp log))]
      (is (re-matches #"-q 11 -c \S+" enc) (str "encoded at quality 11 to stdout: " enc))
      (is (re-matches #"-d -c \S+" dec) (str "then decoded by the same program: " dec)))
    (is (= before (our-temp-files)) "its temporary files are gone")))

(deftest brotli-bytes-refuses-naming-the-program-and-why
  (let [dir    (temp-dir)
        input  (.getBytes "abc" "US-ASCII")
        before (our-temp-files)
        missing (str (io/file dir "no-such-brotli"))
        failing (script dir "failing" "echo boom >&2; exit 3")
        no-decode (script dir "no-decode" "case \"$1\" in -d) echo nope >&2; exit 4;; *) printf x;; esac")
        liar   (script dir "liar" "case \"$1\" in -d) printf other;; *) printf x;; esac")]
    (is (str/starts-with? (str (refusal #(optimise/brotli-bytes missing input 5000)))
                          (str "web-base optimise: cannot run " missing " — a release build needs brotli on the PATH or :brotli naming it: "))
        "a program that is not there is named, with what a release needs")
    (let [m (str (refusal #(optimise/brotli-bytes failing input 5000)))]
      (is (and (str/starts-with? m (str "web-base optimise: " failing " -q 11 -c ")) (str/ends-with? m " exited 3: boom"))
          (str "an encoder that fails is named with its exit and its stderr: " m)))
    (let [m (str (refusal #(optimise/brotli-bytes no-decode input 5000)))]
      (is (and (str/starts-with? m (str "web-base optimise: " no-decode " -d -c ")) (str/ends-with? m " exited 4: nope"))
          (str "a decoder that fails is named too: " m)))
    (is (= (str "web-base optimise: " liar " does not give back the bytes it compressed")
           (refusal #(optimise/brotli-bytes liar input 5000)))
        "a program whose round trip loses the bytes is refused")
    (is (= before (our-temp-files)) "every refusal leaves no temporary file behind")))

(deftest brotli-bytes-bounds-the-decode-too
  (let [dir  (temp-dir)
        slow (script dir "slow-decoder" "case \"$1\" in -d) exec sleep 30;; *) printf x;; esac")
        run  (future (refusal #(optimise/brotli-bytes slow (.getBytes "abc" "US-ASCII") 2000)))]
    (is (= (str "web-base optimise: " slow " ran past 2000 ms and was killed") (deref run 20000 ::hung))
        "a decode past the deadline is refused as an encode is")))

(deftest fingerprinted-path-puts-the-fingerprint-before-the-last-extension
  (doseq [[path want] [["/ui/kit.css" "/ui/kit.0123456789abcdef.css"] ["/wb/htmx.min.js" "/wb/htmx.min.0123456789abcdef.js"]
                       ["kit.css" "kit.0123456789abcdef.css"] ["/a.b/c.css" "/a.b/c.0123456789abcdef.css"]
                       ["/a/b" nil] ["/a.b/c" nil]]]
    (is (= want (dev.arkaitz.web-base.assets/fingerprinted-path path "0123456789abcdef")) (str "fingerprinted-path " path))))

(deftest brotli-bytes-kills-a-run-past-its-deadline
  (let [dir  (temp-dir)
        pidf (io/file dir "pid")
        slow (script dir "slow" (str "echo $$ > " pidf "\nexec sleep 30"))
        ;; DELIBERATE: 3 s, not a tight bound — the check is that the run is killed and
        ;; named, and under load sh may take hundreds of ms just to write its pid.
        run  (future (refusal #(optimise/brotli-bytes slow (.getBytes "abc" "US-ASCII") 3000)))
        m    (deref run 20000 ::hung)]
    (is (not= ::hung m) "the call returned within its own bound")
    (is (.isFile pidf) "witness: the slow program started")
    (is (= (str "web-base optimise: " slow " ran past 3000 ms and was killed") m) "a run past its deadline is refused, naming it")
    (let [pid   (parse-long (str/trim (slurp pidf)))
          alive #(.orElse (.map (java.lang.ProcessHandle/of pid) (reify java.util.function.Function (apply [_ h] (.isAlive ^java.lang.ProcessHandle h)))) false)
          gone  (loop [n 0] (cond (not (alive)) true (< n 50) (do (Thread/sleep 20) (recur (inc n))) :else false))]
      (is gone "and it was killed, not left running"))))

;; --- optimise! ----------------------------------------------------------------------------

(def ^:private root "wbopt-fixture")

(defn- put! [^File base rel ^String text]
  (let [f (io/file base rel)] (io/make-parents f) (spit f text :encoding "UTF-8") f))

(defn- jar! [^File f entries]
  (with-open [j (JarOutputStream. (io/output-stream f))]
    (doseq [[name ^String text] entries]
      (.putNextEntry j (JarEntry. ^String name))
      (.write j (.getBytes text "UTF-8"))
      (.closeEntry j)))
  f)

(def ^:private big-css (apply str (repeat 60 "/* note */\n.big-n { color : red ; margin : 0 auto ; }\n")))
(def ^:private big-css-min (apply str (repeat 60 ".big-n{color:red;margin:0 auto}")))
(def ^:private big-js (apply str (repeat 60 "/* c */  a : b ;}\n")))

(defn- fixture
  "A classpath of `out`, two directories and a jar, each copy of a file different so its
  fingerprint says which entry it was read from."
  []
  (let [base (temp-dir) out (io/file base "out") a (io/file base "dirA") b (io/file base "dirB")]
    (put! out (str root "/x.css") ".out { color : red }\n")
    (put! out (str root "/old.0123456789abcdef.css") ".stale{}")
    (put! a (str root "/x.css") ".a { color : red }\n")
    (put! a (str root "/y.css") ".ya { color : red }\n")
    (put! a (str root "/big.css") big-css)
    (put! a (str root "/tiny.js") "x()")
    (put! a (str root "/empty.js") "")
    (doseq [skipped ["old.0123456789abcdef.css" "x.css.gz" "x.css.br" "x.css.map" "m.mjs" "readme.txt"]]
      (put! a (str root "/" skipped) "skipped"))
    (put! b (str root "/x.css") ".b { color : red }\n")
    (put! b (str root "/y.css") ".yb { color : red }\n")
    (put! b (str root "/w.css") ".wb { color : red }\n")
    (put! b (str root "/big.js") big-js)
    (let [jar (jar! (io/file base "lib.jar")
                    [[(str root "/x.css") ".j { color : red }\n"] [(str root "/y.css") ".yj { color : red }\n"]
                     [(str root "/w.css") ".wj { color : red }\n"] [(str root "/sub/z.js") "z()\n"]
                     [(str root "x/leak.css") ".leak{}"]])]
      {:base base :out out :a a :b b :jar jar})))

(defn- listing [^File dir]
  (let [p (.toPath dir)]
    (set (for [^File f (file-seq dir) :when (.isFile f)] (str/replace (str (.relativize p (.toPath f))) File/separator "/")))))

(def ^:private expected-manifest
  {"/o/big.css"    "/o/big.377289eac963bdf3.css"
   "/o/big.js"     "/o/big.76243360a18907e5.js"
   "/o/empty.js"   "/o/empty.e3b0c44298fc1c14.js"
   "/o/sub/z.js"   "/o/sub/z.2fede5b89ba14e7f.js"
   "/o/tiny.js"    "/o/tiny.0fa2064bc54cbc2a.js"
   "/o/w.css"      "/o/w.45ae278b54cf1178.css"
   "/o/x.css"      "/o/x.41a5dd951daab624.css"
   "/o/y.css"      "/o/y.d991d73a7a7e4b9b.css"})

(defn- read-bytes [^File f] (Files/readAllBytes (.toPath f)))

(deftest optimise-writes-each-file-once-fingerprinted--from-the-first-entry-that-holds-it
  (let [{:keys [out a b jar]} (fixture)
        result (optimise/optimise! {:roots [{:path "/o/" :root root}] :classpath [a b jar] :out out
                                    :manifest "asset-manifest.edn"})]
    (is (= expected-manifest result) "the manifest: every stylesheet and script, under the fingerprint of the bytes written")
    (is (= (sort (keys expected-manifest)) (keys result)) "in sorted order")
    (is (= result (edn/read-string (slurp (io/file out "asset-manifest.edn")))) "written as EDN where asked")
    (is (= #{"asset-manifest.edn"
             "wbopt-fixture/x.css" "wbopt-fixture/old.0123456789abcdef.css"
             "wbopt-fixture/x.41a5dd951daab624.css" "wbopt-fixture/y.d991d73a7a7e4b9b.css" "wbopt-fixture/w.45ae278b54cf1178.css"
             "wbopt-fixture/sub/z.2fede5b89ba14e7f.js" "wbopt-fixture/tiny.0fa2064bc54cbc2a.js" "wbopt-fixture/empty.e3b0c44298fc1c14.js"
             "wbopt-fixture/big.377289eac963bdf3.css" "wbopt-fixture/big.377289eac963bdf3.css.gz" "wbopt-fixture/big.377289eac963bdf3.css.br"
             "wbopt-fixture/big.76243360a18907e5.js" "wbopt-fixture/big.76243360a18907e5.js.gz" "wbopt-fixture/big.76243360a18907e5.js.br"}
           (listing out))
        "out holds what it held and what was written: variants only where smaller, nothing for a skipped or leaked file")
    (let [dir (io/file out root)]
      (is (= ".out{color:red}" (slurp (io/file dir "x.41a5dd951daab624.css"))) "x.css read from out first, minified")
      (is (= big-css-min (slurp (io/file dir "big.377289eac963bdf3.css"))) "a stylesheet is written minified")
      (is (= big-js (slurp (io/file dir "big.76243360a18907e5.js"))) "a script is written as it is")
      (doseq [file ["big.377289eac963bdf3.css" "big.76243360a18907e5.js"]
              :let [plain (read-bytes (io/file dir file))
                    gz (read-bytes (io/file dir (str file ".gz")))
                    br (read-bytes (io/file dir (str file ".br")))]]
        (is (and (< (alength gz) (alength plain)) (< (alength br) (alength plain))) (str file ": each variant is smaller"))
        (is (Arrays/equals plain ^bytes (second (run-with-stdin ["gzip" "-dc"] gz))) (str file ".gz decodes to it"))
        (is (Arrays/equals plain ^bytes (second (run-with-stdin ["brotli" "-dc"] br))) (str file ".br decodes to it"))))
    (let [reordered (optimise/optimise! {:roots [{:path "/o/" :root root}] :classpath [b a jar] :out (io/file (temp-dir) "out")})]
      (is (= ["/o/x.8184e6d0adb2d57a.css" "/o/y.acd13099f63323d5.css"] [(get reordered "/o/x.css") (get reordered "/o/y.css")])
          "control: with dirB first, x.css and y.css are dirB's — the order decides, not the names"))))

(deftest optimise-refuses-what-the-boot-would-refuse--and-writes-no-manifest-then
  (let [{:keys [out a]} (fixture)]
    (io/make-parents (io/file out root "x"))
    (with-open [o (io/output-stream (io/file out root "tiny.0fa2064bc54cbc2a.js.gz"))] (.write o (optimise/gzip-bytes (.getBytes "other" "UTF-8"))))
    (let [e (try (optimise/optimise! {:roots [{:path "/o/" :root root}] :classpath [a] :out out :manifest "m.edn"}) nil
                 (catch ExceptionInfo e e))]
      (is (= {:config-key [:asset-manifest "/o/tiny.js"]} (ex-data e)) "a stale .gz a previous build left is refused, naming the entry")
      (is (str/ends-with? (str (ex-message e)) "its .gz decodes to other bytes") (str (ex-message e)))
      (is (not (.exists (io/file out "m.edn"))) "and no manifest is written to ship")))
  (let [{:keys [out a]} (fixture)]
    (put! a (str root "/a%b.css") ".p{}")
    (let [e (try (optimise/optimise! {:roots [{:path "/o/" :root root}] :classpath [a] :out out}) nil (catch ExceptionInfo e e))]
      (is (= {:config-key [:asset-manifest "/o/a%b.css"]} (ex-data e)) "a percent sign in a name is refused")))
  (doseq [[r why] [[{:path "o/" :root root} ":path starts and ends with /"]
                   [{:path "/o" :root root} ":path starts and ends with /"]
                   [{:path "/o/" :root (str root "/")} ":root is a classpath prefix with no / at its ends"]
                   [{:path "/o/" :root (str "../" root)} ":root is a classpath prefix with no / at its ends"]]
          :let [{:keys [out a]} (fixture)
                e (try (optimise/optimise! {:roots [r] :classpath [a] :out out}) nil (catch ExceptionInfo e e))]]
    (is (and (= {:root r} (ex-data e)) (str/includes? (str (ex-message e)) why)) (str (pr-str r) ": refused before anything is read"))
    (is (= #{(str root "/x.css") (str root "/old.0123456789abcdef.css")} (listing out)) (str (pr-str r) ": and nothing written")))
  (let [{:keys [out a b jar]} (fixture)
        e (try (optimise/optimise! {:roots [{:path "/o/" :root root} {:path "/m/" :root "wbopt-misspelt"}] :classpath [a b jar] :out out})
               nil (catch ExceptionInfo e e))]
    (is (= {:root {:path "/m/" :root "wbopt-misspelt"}} (ex-data e)) "a root with no stylesheet or script anywhere is refused, as a misspelling")
    (is (str/starts-with? (str (ex-message e)) "web-base optimise: nothing under wbopt-misspelt on the classpath") (str (ex-message e))))
  (let [{:keys [out a]} (fixture)]
    (put! a "wbopt-images/logo.svg" "<svg/>")
    (is (= {} (optimise/optimise! {:roots [{:path "/img/" :root "wbopt-images"}] :classpath [a] :out out}))
        "a root holding no stylesheet or script — images alone — is no misspelling: nothing to optimise, nothing refused"))
  (let [base (temp-dir) out (io/file base "out")
        jar  (jar! (io/file base "img.jar") [["wbopt-images/logo.svg" "<svg/>"] ["wbopt-imagesx/a.css" ".a{}"]])]
    (is (= {} (optimise/optimise! {:roots [{:path "/img/" :root "wbopt-images"}] :classpath [jar] :out out}))
        "nor is one a jar holds images under")
    (is (= {:root {:path "/i/" :root "wbopt-image"}}
           (ex-data (try (optimise/optimise! {:roots [{:path "/i/" :root "wbopt-image"}] :classpath [jar] :out out}) nil (catch ExceptionInfo e e))))
        "a root that is only the start of a jar's directory name is not there"))
  (let [base (temp-dir) out (io/file base "out") dir (io/file base "d")]
    (put! dir "wbopt-file" "a file, not a directory")
    (put! out "wbopt-gone/x.0123456789abcdef.css" ".left{}")
    (doseq [r ["wbopt-file" "wbopt-gone"]]
      (is (= {:root {:path "/r/" :root r}}
             (ex-data (try (optimise/optimise! {:roots [{:path "/r/" :root r}] :classpath [dir] :out out}) nil (catch ExceptionInfo e e))))
          (str r ": a file by the root's name, or a previous build's leftovers in :out alone, is no root"))))
  (let [base (temp-dir) out (io/file base "out") bad (io/file base "bad.jar")]
    (spit bad "not a jar")
    (is (str/starts-with? (str (refusal #(optimise/optimise! {:roots [{:path "/o/" :root root}] :classpath [bad] :out out})))
                          (str "web-base optimise: cannot read " bad))
        "a jar that is none is refused, naming it"))
  (let [{:keys [out a]} (fixture)
        e (try (optimise/optimise! {:roots [{:path "/o\\x/" :root root}] :classpath [a] :out out}) nil (catch ExceptionInfo e e))]
    (is (= {:root {:path "/o\\x/" :root root}} (ex-data e)) "a backslash in :path is refused")))

(deftest optimise-refuses-a-name-that-would-leave-its-root--and-a-cycle-of-links
  (let [base (temp-dir) out (io/file base "out") outside (io/file base "escaped.css")]
    (io/make-parents (io/file out root "x"))
    (let [jar (jar! (io/file base "evil.jar") [[(str root "/ok.css") ".a{}"] [(str root "/../../escaped.css") ".e{}"]])
          e   (try (optimise/optimise! {:roots [{:path "/o/" :root root}] :classpath [jar] :out out}) nil (catch ExceptionInfo e e))]
      (is (= (str root "/../../escaped.css") (last (str/split (str (:entry (ex-data e))) #"!"))) (str "a jar entry climbing out of its root is refused: " (ex-message e)))
      (is (= #{} (set (filter #(str/starts-with? % "escaped") (.list base)))) "and nothing was written outside :out")
      (is (= #{} (listing out)) "nor inside it"))
    (doseq [bad [(str root "/./x.css") (str root "//x.css") (str root "/a\\b.css")]
            :let [jar (jar! (io/file base (str "bad" (hash bad) ".jar")) [[(str root "/ok.css") ".a{}"] [bad ".e{}"]])
                  e   (try (optimise/optimise! {:roots [{:path "/o/" :root root}] :classpath [jar] :out out}) nil (catch ExceptionInfo e e))]]
      (is (= bad (last (str/split (str (:entry (ex-data e))) #"!"))) (str (pr-str bad) " is no path under its root: refused"))))
  (let [base (temp-dir) dir (io/file base "d") out (io/file base "out")]
    (put! dir (str root "/a.css") ".a{}")
    (Files/createSymbolicLink (.toPath (io/file dir root "loop")) (.toPath (io/file dir root)) (make-array FileAttribute 0))
    (let [run (future (try (optimise/optimise! {:roots [{:path "/o/" :root root}] :classpath [dir] :out out}) ::returned
                           (catch ExceptionInfo e (ex-message e))))
          m   (deref run 30000 ::hung)]
      (is (not= ::hung m) "a cycle of links is not walked forever")
      (is (str/starts-with? (str m) "web-base optimise: cannot read ") (str "it is refused, naming the directory: " m)))))

(deftest optimise-names-a-root-it-cannot-read
  (let [base (temp-dir) dir (io/file base "d") out (io/file base "out") locked (io/file dir root)]
    (put! dir (str root "/a.css") ".a{}")
    (.setReadable locked false false)
    (.setExecutable locked false false)
    (is (not (Files/isReadable (.toPath locked))) "witness: the directory is unreadable to this user — as root it never is, and this test says nothing")
    (try
      (let [m (refusal #(optimise/optimise! {:roots [{:path "/o/" :root root}] :classpath [dir] :out out}))]
        (is (str/starts-with? (str m) (str "web-base optimise: cannot read " locked)) (str "an unreadable root is refused, naming it: " m)))
      (finally (.setReadable locked true false) (.setExecutable locked true false)))))

(deftest optimise-runs-the-brotli-it-is-given--within-the-deadline-it-is-given
  (let [{:keys [out a]} (fixture)
        dir  (temp-dir)
        log  (io/file dir "argv.log")
        real (str/trim (:out (shell/sh "sh" "-c" "command -v brotli")))
        wrap (script dir "my-brotli" (str "echo \"$@\" >> " log "\nexec " real " \"$@\""))]
    (optimise/optimise! {:roots [{:path "/o/" :root root}] :classpath [a] :out out :brotli wrap})
    (is (= 10 (count (str/split-lines (slurp log)))) "the :brotli program ran: an encode and a decode for each of a's five files"))
  (let [{:keys [out a]} (fixture)
        dir  (temp-dir)
        slow (script dir "slow-brotli" "exec sleep 30")
        run  (future (refusal #(optimise/optimise! {:roots [{:path "/o/" :root root}] :classpath [a] :out out
                                                    :brotli slow :timeout-ms 2000})))]
    (is (= (str "web-base optimise: " slow " ran past 2000 ms and was killed") (deref run 20000 ::hung))
        "its :timeout-ms bounds each run")))

(deftest optimise-writes-what-a-handler-then-boots-and-serves-immutable
  (let [{:keys [out a b jar]} (fixture)
        result (optimise/optimise! {:roots [{:path "/o/" :root root}] :classpath [a b jar] :out out})
        config {:routes [["/" {:get (fn [_] {:status 200 :body "home"})}]]
                :session {:store (memory/memory-store)} :csrf false
                :assets [{:path "/o/" :root root}] :asset-manifest result}
        thread (Thread/currentThread)
        before (.getContextClassLoader thread)]
    (is (nil? (io/resource (str root "/big.css"))) "witness: the test's classpath holds no fixture, so what boots below read out/")
    (is (= [:asset-manifest "/o/big.css"] (:config-key (ex-data (try (wb/handler config) nil (catch ExceptionInfo e e)))))
        "control: without out/ on the classpath the manifest is refused")
    (.setContextClassLoader thread (URLClassLoader. (into-array URL (map #(.toURL (.toURI ^File %)) [out a b jar])) before))
    (try
      (is (some? (io/resource (str root "/big.377289eac963bdf3.css"))) "witness: out/ is now on the classpath")
      (let [app (wb/handler config)
            r   (app (mock/request :get "/o/big.377289eac963bdf3.css"))
            br  (app (mock/header (mock/request :get "/o/big.377289eac963bdf3.css") "Accept-Encoding" "br"))]
        (is (= [200 "public, max-age=31536000, immutable" big-css-min]
               [(:status r) (get-in r [:headers "Cache-Control"]) (slurp (:body r))])
            "the handler boots on what optimise! wrote and serves it immutable")
        (is (= ["br" true] [(get-in br [:headers "Content-Encoding"])
                            (Arrays/equals (.getBytes ^String big-css-min "UTF-8")
                                           ^bytes (second (run-with-stdin ["brotli" "-dc"] (.readAllBytes (io/input-stream (:body br))))))])
            "and its .br, which decodes to the same bytes"))
      (finally (.setContextClassLoader thread before)))))
