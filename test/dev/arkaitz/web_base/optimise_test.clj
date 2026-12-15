(ns dev.arkaitz.web-base.optimise-test
  "The build step behind `:asset-manifest`: the minifier's exact output on its traps (its
  meaning is judged by real engines in css_checks_test), the gzip framing, the `brotli`
  program's every way of failing, and `optimise!` joining a page's stylesheets and scripts
  over a classpath of directories and a jar, whose bundles a handler then boots, serves and
  links. Fingerprints, integrities, lengths and trailers are literals from `shasum`,
  `openssl`, `gzip` and `brotli`, never from the code under test."
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.java.shell :as shell]
            [clojure.string :as str]
            [clojure.test :refer [deftest is use-fixtures]]
            [dev.arkaitz.web-base :as wb]
            [dev.arkaitz.web-base.assets :as assets]
            [dev.arkaitz.web-base.optimise :as optimise]
            [dev.arkaitz.web-base.shell :as wshell]
            [ring.middleware.session.memory :as memory]
            [ring.mock.request :as mock])
  (:import [clojure.lang ExceptionInfo]
           [java.io ByteArrayOutputStream File]
           [java.net URLClassLoader URL]
           [java.nio.file Files]
           [java.nio.file.attribute FileAttribute]
           [java.security MessageDigest]
           [java.util Arrays Base64 Random]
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
(def ^:private site "wbopt-site")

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
(def ^:private big-svg (str "<svg>" (apply str (for [i (range 60)] (str "<path d=\"M" i " 0h24\"/>"))) "</svg>"))
(def ^:private big-js (apply str (repeat 60 "/* c */  a : b ;}\n")))

(defn- fixture
  "A classpath of two directories and a jar under two roots — `/o/` and `/` — where each
  copy of a file differs, so a bundle's bytes say which root and which entry it was read
  from. `a.js` ends inside a line comment and without a `;`: joined to the next script by
  a newline alone it would call `f`, by a `;` alone the `;` would sit in the comment."
  []
  (let [base (temp-dir) out (io/file base "out") a (io/file base "dirA") b (io/file base "dirB")]
    (put! a (str root "/a.css") ".a { color : red ; }\n")
    (put! a (str root "/b.css") ".b { margin : 0 auto ; }\n")
    (put! a (str root "/a.js") "var a = f // tail")
    (put! a (str root "/b.js") "(function(){g()})()\n")
    (put! a (str root "/big.css") big-css)
    (put! a (str root "/big.js") big-js)
    (put! a (str root "/m.mjs") "export {}")
    (put! a (str root "/imports.css") ".x{}\n@import url(y.css);\n")
    (put! a (str root "/charset.css") "@charset \"utf-8\";\n.x{}\n")
    (put! a (str root "/namespace.css") ".x{}\n@namespace svg url(http://www.w3.org/2000/svg);\n")
    (put! a (str root "/shouts.css") ".x{}\n@IMPORT url(y.css);\n")
    (put! a (str root "/bom-charset.css") "\uFEFF@charset \"utf-8\";\n.x{}\n")
    (put! a (str root "/bom.css") "\uFEFF.bom { color : red ; }\n")
    (put! a (str root "/quotes.css") ".q::after{content:\"@import\"}\n/* @charset here is a comment */\n")
    (put! a (str site "/o/a.css") ".decoy-root{}")
    (put! a (str site "/o/b.js") "decoy()")
    (put! b (str root "/a.css") ".second-entry{}")
    (put! a (str root "/i/icons.svg") "<svg>A</svg>")
    (put! a (str root "/i/big.svg") big-svg)
    (put! a (str root "/noext") "x")
    (put! a (str site "/o/i/icons.svg") "<svg>DECOY</svg>")
    (put! b (str root "/i/icons.svg") "<svg>B</svg>")
    (let [jar (jar! (io/file base "lib.jar") [[(str root "/a.css") ".jar{}"] [(str root "/c.js") "c()\n"] [(str root "/i/jar.svg") "<svg>A</svg>"]])]
      {:base base :out out :a a :b b :jar jar})))

(def ^:private roots [{:path "/o/" :root root} {:path "/" :root site}])

(defn- listing [^File dir]
  (let [p (.toPath dir)]
    (set (for [^File f (file-seq dir) :when (.isFile f)] (str/replace (str (.relativize p (.toPath f))) File/separator "/")))))

(defn- read-bytes [^File f] (Files/readAllBytes (.toPath f)))

(def ^:private bundles-dir "dev/arkaitz/web_base/public")

(defn- bundle-text [^File out name] (slurp (io/file out bundles-dir name) :encoding "UTF-8"))

(deftest optimise-joins-the-members-in-order--a-stylesheet-minified--scripts-kept-apart--from-the-first-root-and-the-first-entry
  (let [{:keys [out a b jar]} (fixture)
        result (optimise/optimise! {:roots roots :classpath [a b jar] :out out :manifest "m.edn"
                                    :bundles {:css ["/o/a.css" "/o/b.css"] :js ["/o/a.js" "/o/b.js"]}})]
    (is (= {:css {:path "/wb/base-bda4ad8b.css" :integrity "sha256-vaSti96EhWqKDaNDiaoEFGZtaR8lUrJ1kR7yZ+zvLEQ=" :members ["/o/a.css" "/o/b.css"]}
            :js  {:path "/wb/base-abd842db.js" :integrity "sha256-q9hC25ShrzbleJAAC4M8kmjqC8jfQpM79M1biEHEAno=" :members ["/o/a.js" "/o/b.js"]}}
           result)
        "the manifest: each bundle's path and integrity — shasum's and openssl's — and what it joins")
    (is (= ".a{color:red}\n.b{margin:0 auto}" (bundle-text out "base-bda4ad8b.css"))
        "the stylesheets, each minified, in order, a newline apart, read from dirA under /o/: neither the / root's decoy nor dirB's copy")
    (is (= "var a = f // tail\n;\n(function(){g()})()\n" (bundle-text out "base-abd842db.js"))
        "the scripts as written, in order, kept apart by a ; on a line of its own")
    (is (= #{"m.edn" (str bundles-dir "/base-bda4ad8b.css") (str bundles-dir "/base-abd842db.js")} (listing out))
        "out holds the two bundles under the base's root and the manifest — no .gz or .br, which would be larger than these")
    (is (= result (edn/read-string (slurp (io/file out "m.edn")))) "the manifest, written as EDN where asked"))
  (let [{:keys [out a b jar]} (fixture)]
    (is (= ["/wb/base-d2c692bf.css" ".b{margin:0 auto}\n.a{color:red}"]
           (let [r (optimise/optimise! {:roots roots :classpath [a b jar] :out out :bundles {:css ["/o/b.css" "/o/a.css"] :js ["/o/b.js"]}})]
             [(get-in r [:css :path]) (bundle-text out "base-d2c692bf.css")]))
        "control: the members' order is the bundle's"))
  (doseq [[label opts want]
          [["the roots the other way round, so / comes first" {:roots (reverse roots)} ".decoy-root{}"]
           ["dirB before dirA" {:classpath :b-first} ".second-entry{}"]
           ["a copy in :out, which comes first" {:in-out ".out{}"} ".out{}"]]
          :let [{:keys [out a b jar]} (fixture)
                _ (when-let [t (:in-out opts)] (put! out (str root "/a.css") t))
                r (optimise/optimise! {:roots (:roots opts roots) :classpath (if (= :b-first (:classpath opts)) [b a jar] [a b jar])
                                       :out out :bundles {:css ["/o/a.css"] :js ["/o/b.js"]}})]]
    (is (= want (bundle-text out (subs (get-in r [:css :path]) 4))) (str "control, " label ": the stylesheet read is " want)))
  (let [{:keys [out a]} (fixture)]
    (optimise/optimise! {:roots roots :classpath [a] :out out :bundles {:css ["/o/big.css"] :js ["/o/big.js"]}})
    (is (= #{(str bundles-dir "/base-377289ea.css") (str bundles-dir "/base-377289ea.css.gz") (str bundles-dir "/base-377289ea.css.br")
             (str bundles-dir "/base-76243360.js") (str bundles-dir "/base-76243360.js.gz") (str bundles-dir "/base-76243360.js.br")}
           (listing out))
        "big bundles get a .gz and a .br; nothing else is written")
    (doseq [file ["base-377289ea.css" "base-76243360.js"]
            :let [dir (io/file out bundles-dir)
                  plain (read-bytes (io/file dir file))
                  gz (read-bytes (io/file dir (str file ".gz")))
                  br (read-bytes (io/file dir (str file ".br")))]]
      (is (and (< (alength gz) (alength plain)) (< (alength br) (alength plain))) (str file ": each variant is smaller"))
      (is (Arrays/equals plain ^bytes (second (run-with-stdin ["gzip" "-dc"] gz))) (str file ".gz decodes to it"))
      (is (Arrays/equals plain ^bytes (second (run-with-stdin ["brotli" "-dc"] br))) (str file ".br decodes to it")))))

(deftest optimise-bundles-each-script-without-its-comment-lines--and-whole-one-where-such-a-line-may-be-data--said-only-when-it-has-one
  (let [base (temp-dir) out (io/file base "out") a (io/file base "dirA")
        prose (str "// what this script does,\n  // indented, and a tab before the next\n\t// one\n\n"
                   "var x = 1; // a comment after code stays\n \t\n"
                   "var s = \"// in a string\";\n  if (x) { s = s + x }\n// the end\n")
        tpl   "var t = `\n// a line of the template, data\n`;\n// a comment\n"
        cont  "var c = \"one \\\n// two, the same string\";\n// a comment\n"
        tick  "var h = `a`; var g = 1 // after code"
        err   (java.io.StringWriter.)]
    (put! a (str root "/prose.js") prose)
    (put! a (str root "/tpl.js") tpl)
    (put! a (str root "/cont.js") cont)
    (put! a (str root "/tick.js") tick)
    (put! a (str root "/x.css") ".x{}")
    (is (= [4 2] (let [ls (str/split prose #"\n")] [(count (filter #(re-matches #"\s*//.*" %) ls)) (count (filter str/blank? ls))]))
        "witness: the member holds four comment lines and two blank ones, so a bundle without them has dropped something")
    (is (not-any? #(re-matches #"\s*(?://.*)?" %) (str/split tick #"\n"))
        "witness: tick.js, like htmx.min.js, holds a backtick and no line the rule would drop")
    (let [r (binding [*err* err]
              (optimise/optimise! {:roots [{:path "/o/" :root root}] :classpath [a] :out out
                                   :bundles {:css ["/o/x.css"] :js ["/o/prose.js" "/o/tpl.js" "/o/cont.js" "/o/tick.js"]}}))]
      (is (= (str "var x = 1; // a comment after code stays\nvar s = \"// in a string\";\n  if (x) { s = s + x }\n"
                  "\n;\n" tpl "\n;\n" cont "\n;\n" tick)
             (bundle-text out (subs (get-in r [:js :path]) 4)))
          (str "prose.js without its comment and blank lines, the rest of each line as written and in order; tpl.js and"
               " cont.js whole, since a line of theirs opening with // is data, and tick.js as written"))
      (is (= [(str "web-base optimise: /o/tpl.js is bundled with its comment lines: it holds a backtick or a line ending"
                   " in \\, where a line opening with // may be data")
              (str "web-base optimise: /o/cont.js is bundled with its comment lines: it holds a backtick or a line ending"
                   " in \\, where a line opening with // may be data")]
             (str/split-lines (str err)))
          (str "each member kept whole that holds a line the rule would drop is named on stderr, and no other:"
               " tick.js, with none, is joined as written and goes unsaid")))))

(defn- failure [f]
  (try (f) ::returned (catch ExceptionInfo e [(ex-message e) (ex-data e)])))

(def ^:private icons-a {:path "/o/i/icons.23750e3a.svg" :integrity "sha256-I3UOOkoi5VAStekDur5mTAmFZLILHOYJVNdk1vVZ2DU="})

(deftest optimise-writes-a-single-file-beside-itself-under-its-fingerprint--out-first--in-its-own-root
  (let [{:keys [out a b jar]} (fixture)
        result (optimise/optimise! {:roots roots :classpath [a b jar] :out out :manifest "m.edn"
                                    :bundles {:css ["/o/a.css"] :js ["/o/b.js"]} :files ["/o/i/icons.svg"]})]
    (is (= {"/o/i/icons.svg" icons-a} (:files result))
        "the manifest names the file by its fingerprinted path and integrity — shasum's and openssl's — read from dirA, the first entry")
    (is (= {:css {:path "/wb/base-018915ff.css" :integrity "sha256-AYkV/wUaXEz1i9pndN1veIXFHZVFTj4Ojce2rMK7bSc=" :members ["/o/a.css"]}}
           (select-keys result [:css]))
        "witness: the bundles beside it are written as without :files")
    (is (= #{"m.edn" (str bundles-dir "/base-018915ff.css") (str bundles-dir "/base-3b9dd9f6.js") (str root "/i/icons.23750e3a.svg")}
           (listing out))
        "the file is written under its own root, beside its logical path — not under the base's — with no .gz or .br, which would be larger")
    (is (= "<svg>A</svg>" (slurp (io/file out root "i/icons.23750e3a.svg"))) "its bytes are the source's")
    (is (= result (edn/read-string (slurp (io/file out "m.edn")))) "the manifest, written as EDN, holds it"))
  (let [{:keys [out a b jar]} (fixture)
        _ (put! out (str root "/i/icons.svg") "<svg>OUT</svg>")
        r (optimise/optimise! {:roots roots :classpath [a b jar] :out out :bundles {:css ["/o/a.css"] :js ["/o/b.js"]} :files ["/o/i/icons.svg"]})]
    (is (= {:path "/o/i/icons.e54530e1.svg" :integrity "sha256-5UUw4X6S9dQH/FvRV54/pdBaOfgl75GTzmA9F6UQEV4="} (get-in r [:files "/o/i/icons.svg"]))
        "a copy a step before wrote into :out wins over the classpath's: its fingerprint, its integrity")
    (is (= ["<svg>OUT</svg>" "<svg>OUT</svg>"] [(slurp (io/file out root "i/icons.e54530e1.svg")) (slurp (io/file out root "i/icons.svg"))])
        "the fingerprinted copy holds those bytes, and the logical one in :out is left as it was"))
  (let [{:keys [out a b jar]} (fixture)
        r (optimise/optimise! {:roots (reverse roots) :classpath [a b jar] :out out :bundles {:css ["/o/a.css"] :js ["/o/b.js"]} :files ["/o/i/icons.svg"]})
        path (get-in r [:files "/o/i/icons.svg" :path])]
    (is (= "<svg>DECOY</svg>" (slurp (io/file out site (subs path 1))))
        "control: with / first, the file is read from that root, as a member is — and written under it"))
  (let [{:keys [out a]} (fixture)]
    (optimise/optimise! {:roots roots :classpath [a] :out out :bundles {:css ["/o/a.css"] :js ["/o/b.js"]} :files ["/o/i/big.svg"]})
    (let [dir (io/file out root "i") plain (read-bytes (io/file dir "big.16a1a470.svg"))]
      (is (= #{"big.16a1a470.svg" "big.16a1a470.svg.gz" "big.16a1a470.svg.br"} (set (.list dir)))
          "a big file gets a .gz and a .br beside it, under the fingerprint shasum gives its bytes")
      (is (Arrays/equals plain ^bytes (second (run-with-stdin ["gzip" "-dc"] (read-bytes (io/file dir "big.16a1a470.svg.gz"))))) ".gz decodes to it")
      (is (Arrays/equals plain ^bytes (second (run-with-stdin ["brotli" "-dc"] (read-bytes (io/file dir "big.16a1a470.svg.br"))))) ".br decodes to it")))
  (let [{:keys [out a b jar]} (fixture)
        r (optimise/optimise! {:roots roots :classpath [a b jar] :out out :bundles {:css ["/o/a.css"] :js ["/o/b.js"]} :files ["/o/i/jar.svg"]})]
    (is (= [{:path "/o/i/jar.23750e3a.svg" :integrity (:integrity icons-a)} "<svg>A</svg>"]
           [(get-in r [:files "/o/i/jar.svg"]) (slurp (io/file out root "i/jar.23750e3a.svg"))])
        "a file only a jar holds — a kit's sprite — is read from it, as a member is"))
  (let [{:keys [out a]} (fixture)]
    (is (not (contains? (optimise/optimise! {:roots roots :classpath [a] :out out :bundles {:css ["/o/a.css"] :js ["/o/b.js"]}}) :files))
        "without :files the manifest has no :files")))

(deftest optimise-refuses-a-single-file-it-cannot-write--naming-why--and-writes-nothing-then
  (doseq [[files message]
          [[[] "web-base optimise: :files is a vector of the local paths of single files, each once and with an extension — []"]
           [["/o/i/icons.svg" "/o/i/icons.svg"] (str "web-base optimise: :files is a vector of the local paths of single files, each once and"
                                                     " with an extension — [\"/o/i/icons.svg\" \"/o/i/icons.svg\"]")]
           [["/o/noext"] "web-base optimise: :files is a vector of the local paths of single files, each once and with an extension — [\"/o/noext\"]"]
           [["/o/.svg"] "web-base optimise: :files is a vector of the local paths of single files, each once and with an extension — [\"/o/.svg\"]"]
           [["/o/a.b/c"] "web-base optimise: :files is a vector of the local paths of single files, each once and with an extension — [\"/o/a.b/c\"]"]
           [["o/i/icons.svg"] "web-base optimise: :files is a vector of the local paths of single files, each once and with an extension — [\"o/i/icons.svg\"]"]
           [["/o/absent.svg"] (str "web-base optimise: /o/absent.svg is not under " root " on the classpath")]
           [["/elsewhere/x.svg"] "web-base optimise: no root serves /elsewhere/x.svg"]]
          :let [{:keys [out a]} (fixture)
                r (failure #(optimise/optimise! {:roots [{:path "/o/" :root root}] :classpath [a] :out out :manifest "m.edn"
                                                 :bundles {:css ["/o/a.css"] :js ["/o/b.js"]} :files files}))]]
    (is (= message (first r)) (str (pr-str files) ": refused, naming why"))
    (is (= #{} (listing out)) (str (pr-str files) ": nothing written"))))

(deftest optimise-refuses-what-it-cannot-join--naming-why--and-writes-nothing-then
  (let [run (fn [bundles & [classpath-of]]
              (let [{:keys [out a b jar] :as f} (fixture)
                    r (failure #(optimise/optimise! {:roots roots :classpath ((or classpath-of (fn [f] [(:a f) (:b f) (:jar f)])) f)
                                                     :out out :manifest "m.edn" :bundles bundles}))]
                [r (listing out)]))
        good {:css ["/o/a.css"] :js ["/o/b.js"]}]
    (is (= #{"m.edn" (str bundles-dir "/base-018915ff.css") (str bundles-dir "/base-3b9dd9f6.js")} (second (run good)))
        "control: the same call with good bundles writes the two bundles and the manifest")
    (doseq [[label bundles message data]
            [["no bundles" nil "web-base optimise: :bundles is {:css [...] :js [...]}, the paths each bundle joins in order — nil" {:bundles nil}]
             ["one kind" {:css ["/o/a.css"]} "web-base optimise: :bundles is {:css [...] :js [...]}, the paths each bundle joins in order — {:css [\"/o/a.css\"]}" {:bundles {:css ["/o/a.css"]}}]
             ["a kind more" (assoc good :img ["/o/x.png"]) (str "web-base optimise: :bundles is {:css [...] :js [...]}, the paths each bundle joins in order — " (pr-str (assoc good :img ["/o/x.png"]))) {:bundles (assoc good :img ["/o/x.png"])}]
             ["none to join" (assoc good :css []) "web-base optimise: :bundles :css is a vector of local paths, each once — []" {:bundles (assoc good :css [])}]
             ["a list" (assoc good :js '("/o/b.js")) "web-base optimise: :bundles :js is a vector of local paths, each once — (\"/o/b.js\")" {:bundles (assoc good :js '("/o/b.js"))}]
             ["one twice" (assoc good :css ["/o/a.css" "/o/a.css"]) "web-base optimise: :bundles :css is a vector of local paths, each once — [\"/o/a.css\" \"/o/a.css\"]" {:bundles (assoc good :css ["/o/a.css" "/o/a.css"])}]
             ["a relative path" (assoc good :css ["o/a.css"]) "web-base optimise: :bundles :css is a vector of local paths, each once — [\"o/a.css\"]" {:bundles (assoc good :css ["o/a.css"])}]
             ["another origin's" (assoc good :js ["//cdn.example/x.js"]) "web-base optimise: :bundles :js is a vector of local paths, each once — [\"//cdn.example/x.js\"]" {:bundles (assoc good :js ["//cdn.example/x.js"])}]
             ["a member no file is" (assoc good :css ["/o/missing.css"]) (str "web-base optimise: /o/missing.css is not under " root " on the classpath") {:member "/o/missing.css"}]
             ["a script missing, after a stylesheet that is there" (assoc good :js ["/o/missing.js"]) (str "web-base optimise: /o/missing.js is not under " root " on the classpath") {:member "/o/missing.js"}]
             ["a script among the stylesheets" (assoc good :css ["/o/a.css" "/o/b.js"]) "web-base optimise: /o/b.js is in the css bundle, which joins .css files" {:member "/o/b.js"}]
             ["a module" (assoc good :js ["/o/m.mjs"]) "web-base optimise: /o/m.mjs is in the js bundle, which joins .js files" {:member "/o/m.mjs"}]
             ["a stylesheet that imports" (assoc good :css ["/o/a.css" "/o/imports.css"])
              "web-base optimise: /o/imports.css holds @import, which a browser honours only at the head of a stylesheet — inside the bundle it would be dropped" {:member "/o/imports.css"}]
             ["a stylesheet that declares its charset" (assoc good :css ["/o/charset.css"])
              "web-base optimise: /o/charset.css holds @charset, which a browser honours only at the head of a stylesheet — inside the bundle it would be dropped" {:member "/o/charset.css"}]
             ["a stylesheet that declares a namespace" (assoc good :css ["/o/namespace.css"])
              "web-base optimise: /o/namespace.css holds @namespace, which a browser honours only at the head of a stylesheet — inside the bundle it would be dropped" {:member "/o/namespace.css"}]
             ["a charset behind a byte-order mark" (assoc good :css ["/o/bom-charset.css"])
              "web-base optimise: /o/bom-charset.css holds @charset, which a browser honours only at the head of a stylesheet — inside the bundle it would be dropped" {:member "/o/bom-charset.css"}]
             ["one that imports in capitals" (assoc good :css ["/o/shouts.css"])
              "web-base optimise: /o/shouts.css holds @IMPORT, which a browser honours only at the head of a stylesheet — inside the bundle it would be dropped" {:member "/o/shouts.css"}]]
            :let [[r written] (run bundles)]]
      (is (= [message data] r) (str label ": refused, naming why"))
      (is (= #{} written) (str label ": and nothing written — not a manifest, not a bundle")))
    (let [{:keys [out a]} (fixture)]
      (optimise/optimise! {:roots roots :classpath [a] :out out :bundles {:css ["/o/a.css" "/o/bom.css"] :js ["/o/b.js"]}})
      (is (= ".a{color:red}\n.bom{color:red}" (bundle-text out "base-b4995145.css"))
          "a member's byte-order mark is dropped, so it cannot become part of the selector after it"))
    (is (= ::returned (first (run (assoc good :css ["/o/quotes.css"]))))
        "an @import in a string, or an @charset in a comment, is no rule: joined")
    (doseq [m ["/abs/m.edn" "../m.edn" "a/../../m.edn" "" "a/./m.edn"]]
      (is (= [(str "web-base optimise: :manifest is a path under :out — " (pr-str m)) {:manifest m}]
             (failure #(optimise/optimise! {:roots roots :classpath [(:a (fixture))] :out (io/file (temp-dir) "out") :manifest m :bundles good})))
          (str (pr-str m) ": a manifest path that is not under :out is refused")))
    (is (= ["web-base optimise: no root serves /x/a.css" {:member "/x/a.css"}]
           (failure #(optimise/optimise! {:roots [{:path "/o/" :root root}] :classpath [(:a (fixture))] :out (io/file (temp-dir) "out")
                                          :bundles (assoc good :css ["/x/a.css"])})))
        "a member under no root's path: refused, naming it"))
  (doseq [[r why] [[{:path "o/" :root root} ":path starts and ends with /"]
                   [{:path "/o" :root root} ":path starts and ends with /"]
                   [{:path "/o\\x/" :root root} ":path starts and ends with /"]
                   [{:path "/o/" :root (str root "/")} ":root is a classpath prefix with no / at its ends"]
                   [{:path "/o/" :root (str "../" root)} ":root is a classpath prefix with no / at its ends"]]
          :let [{:keys [out a]} (fixture)
                [m data] (failure #(optimise/optimise! {:roots [r] :classpath [a] :out out :bundles {:css ["/o/a.css"] :js ["/o/b.js"]}}))]]
    (is (and (= {:root r} data) (str/includes? (str m) why)) (str (pr-str r) ": refused before anything is read"))
    (is (= #{} (listing out)) (str (pr-str r) ": and nothing written")))
  (let [{:keys [out a b jar]} (fixture)
        [m data] (failure #(optimise/optimise! {:roots (conj roots {:path "/m/" :root "wbopt-misspelt"}) :classpath [a b jar] :out out
                                                :bundles {:css ["/o/a.css"] :js ["/o/b.js"]}}))]
    (is (= {:root {:path "/m/" :root "wbopt-misspelt"}} data) "a root with nothing anywhere is refused, as a misspelling")
    (is (str/starts-with? (str m) "web-base optimise: nothing under wbopt-misspelt on the classpath") (str m)))
  (let [base (temp-dir) out (io/file base "out") dir (io/file base "d")]
    (put! dir (str root "/a.css") ".a{}")
    (put! dir (str root "/a.js") "a()")
    (put! out "wbopt-gone/x.css" ".left{}")
    (is (= {:root {:path "/g/" :root "wbopt-gone"}}
           (second (failure #(optimise/optimise! {:roots [{:path "/o/" :root root} {:path "/g/" :root "wbopt-gone"}] :classpath [dir] :out out
                                                  :bundles {:css ["/o/a.css"] :js ["/o/a.js"]}}))))
        "a root that only a previous build's leftovers in :out hold is no root: refused as a misspelling"))
  (let [base (temp-dir) out (io/file base "out") bad (io/file base "bad.jar")]
    (spit bad "not a jar")
    (is (str/starts-with? (str (refusal #(optimise/optimise! {:roots [{:path "/o/" :root root}] :classpath [bad] :out out
                                                              :bundles {:css ["/o/a.css"] :js ["/o/b.js"]}})))
                          (str "web-base optimise: cannot read " bad))
        "a jar that is none is refused, naming it")))

(deftest optimise-refuses-a-name-that-would-leave-its-root--and-a-cycle-of-links
  (let [base (temp-dir) out (io/file base "out") bundles {:css ["/o/ok.css"] :js ["/o/ok.js"]}]
    (let [jar (jar! (io/file base "evil.jar") [[(str root "/ok.css") ".a{}"] [(str root "/ok.js") "a()"] [(str root "/../../escaped.css") ".e{}"]])
          e   (try (optimise/optimise! {:roots [{:path "/o/" :root root}] :classpath [jar] :out out :bundles bundles}) nil (catch ExceptionInfo e e))]
      (is (= (str root "/../../escaped.css") (last (str/split (str (:entry (ex-data e))) #"!"))) (str "a jar entry climbing out of its root is refused: " (ex-message e)))
      (is (= #{} (set (filter #(str/starts-with? % "escaped") (.list base)))) "and nothing was written outside :out")
      (is (= #{} (listing out)) "nor inside it"))
    (doseq [bad [(str root "/./x.css") (str root "//x.css") (str root "/a\\b.css")]
            :let [jar (jar! (io/file base (str "bad" (hash bad) ".jar")) [[(str root "/ok.css") ".a{}"] [(str root "/ok.js") "a()"] [bad ".e{}"]])
                  e   (try (optimise/optimise! {:roots [{:path "/o/" :root root}] :classpath [jar] :out out :bundles bundles}) nil (catch ExceptionInfo e e))]]
      (is (= bad (last (str/split (str (:entry (ex-data e))) #"!"))) (str (pr-str bad) " is no path under its root: refused"))))
  (let [base (temp-dir) dir (io/file base "d") out (io/file base "out")]
    (put! dir (str root "/a.css") ".a{}")
    (put! dir (str root "/a.js") "a()")
    (Files/createSymbolicLink (.toPath (io/file dir root "loop")) (.toPath (io/file dir root)) (make-array FileAttribute 0))
    (let [run (future (try (optimise/optimise! {:roots [{:path "/o/" :root root}] :classpath [dir] :out out
                                                :bundles {:css ["/o/a.css"] :js ["/o/a.js"]}})
                           ::returned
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
      (let [m (refusal #(optimise/optimise! {:roots [{:path "/o/" :root root}] :classpath [dir] :out out
                                             :bundles {:css ["/o/a.css"] :js ["/o/a.js"]}}))]
        (is (str/starts-with? (str m) (str "web-base optimise: cannot read " locked)) (str "an unreadable root is refused, naming it: " m)))
      (finally (.setReadable locked true false) (.setExecutable locked true false)))))

(deftest optimise-runs-the-brotli-it-is-given--within-the-deadline-it-is-given
  (let [{:keys [out a]} (fixture)
        dir  (temp-dir)
        log  (io/file dir "argv.log")
        real (str/trim (:out (shell/sh "sh" "-c" "command -v brotli")))
        wrap (script dir "my-brotli" (str "echo \"$@\" >> " log "\nexec " real " \"$@\""))]
    (optimise/optimise! {:roots roots :classpath [a] :out out :brotli wrap :bundles {:css ["/o/a.css"] :js ["/o/b.js"]}})
    (is (= 4 (count (str/split-lines (slurp log)))) "the :brotli program ran: an encode and a decode for each of the two bundles"))
  (let [{:keys [out a]} (fixture)
        dir  (temp-dir)
        slow (script dir "slow-brotli" "exec sleep 30")
        run  (future (refusal #(optimise/optimise! {:roots roots :classpath [a] :out out :bundles {:css ["/o/a.css"] :js ["/o/b.js"]}
                                                    :brotli slow :timeout-ms 2000})))]
    (is (= (str "web-base optimise: " slow " ran past 2000 ms and was killed") (deref run 20000 ::hung))
        "its :timeout-ms bounds each run")))

(defn- sri
  "The test's own Subresource Integrity of `b`: what a browser computes over the body it
  received."
  [^bytes b]
  (str "sha256-" (.encodeToString (Base64/getEncoder) (.digest (MessageDigest/getInstance "SHA-256") b))))

(deftest what-optimise-writes-boots-a-handler-that-serves-it-immutable-and-links-it-with-the-integrity-of-what-it-serves
  (let [{:keys [out a]} (fixture)
        sheets  ["/o/a.css"]
        scripts ["/o/a.js"]
        result  (optimise/optimise! {:roots [assets/base-root {:path "/o/" :root root}] :classpath [(io/file "resources") a] :out out
                                     :bundles (wshell/linked sheets scripts) :files ["/o/i/icons.svg"]})
        config  {:routes [["/" {:wb/layouts [wshell/page] :get (fn [_] {:status 200 :body [:p "home"]})}]]
                 :session {:store (memory/memory-store)} :csrf false
                 :assets [{:path "/o/" :root root}] :stylesheets sheets :scripts scripts :asset-manifest result}
        thread  (Thread/currentThread)
        before  (.getContextClassLoader thread)]
    (is (nil? (io/resource (str bundles-dir "/" (subs (get-in result [:css :path]) 4)))) "witness: the test's classpath holds no bundle of this build")
    (is (= [[:asset-manifest :css] true]
           (let [e (try (wb/handler config) nil (catch ExceptionInfo e e))]
             [(:config-key (ex-data e)) (str/ends-with? (str (ex-message e)) "no file the base serves is there")]))
        "control: without out/ on the classpath the manifest is refused")
    (.setContextClassLoader thread (URLClassLoader. (into-array URL (map #(.toURL (.toURI ^File %)) [out a])) before))
    (try
      (is (some? (io/resource (str bundles-dir "/" (subs (get-in result [:css :path]) 4)))) "witness: out/ is now on the classpath")
      (let [app  (wb/handler config)
            get* (fn [path & [ae]] (app (cond-> (mock/request :get path) ae (mock/header "Accept-Encoding" ae))))
            page (str (:body (get* "/")))]
        (doseq [k [:css :js]
                :let [{:keys [path integrity]} (get result k)
                      r (get* path)
                      body (.readAllBytes (io/input-stream (:body r)))
                      file (read-bytes (io/file out bundles-dir (subs path 4)))]]
          (is (= [200 "public, max-age=31536000, immutable"] [(:status r) (get-in r [:headers "Cache-Control"])]) (str path ": served immutable"))
          (is (Arrays/equals ^bytes file ^bytes body) (str path ": the bytes optimise! wrote"))
          (is (= integrity (sri body)) (str path ": its integrity in the manifest is that of the bytes served, by the test's own digest"))
          (is (str/includes? page (str "integrity=\"" (sri body) "\"")) (str path ": and the page links it with that integrity")))
        (let [css (String. ^bytes (read-bytes (io/file out bundles-dir (subs (get-in result [:css :path]) 4))) "UTF-8")
              js  (String. ^bytes (read-bytes (io/file out bundles-dir (subs (get-in result [:js :path]) 4))) "UTF-8")]
          (is (and (str/includes? css ".wb-main") (str/ends-with? css "\n.a{color:red}"))
              "witness: the stylesheet bundle is the base's sheet, then the host's, minified")
          (is (and (str/includes? js "htmx") (str/includes? js "\n;\nvar a = f // tail")) "witness: the script bundle holds htmx, nav.js, then the host's"))
        (let [{:keys [path integrity]} (get-in result [:files "/o/i/icons.svg"])
              r    (get* path)
              body (.readAllBytes (io/input-stream (:body r)))]
          (is (= ["/o/i/icons.23750e3a.svg" [200 "public, max-age=31536000, immutable"]] [path [(:status r) (get-in r [:headers "Cache-Control"])]])
              "the single file optimise! wrote boots and is served immutable at the path its manifest names")
          (is (= ["<svg>A</svg>" integrity] [(String. ^bytes body "UTF-8") (sri body)])
              "its bytes are the source's, and its integrity in the manifest that of the bytes served, by the test's own digest"))
        (let [br (get* (get-in result [:js :path]) "br")]
          (is (= ["br" true] [(get-in br [:headers "Content-Encoding"])
                              (Arrays/equals ^bytes (read-bytes (io/file out bundles-dir (subs (get-in result [:js :path]) 4)))
                                             ^bytes (second (run-with-stdin ["brotli" "-dc"] (.readAllBytes (io/input-stream (:body br))))))])
              "and its .br decodes to the same bytes"))
        (is (= [[:asset-manifest :css] true]
               (let [e (try (wb/handler (update config :stylesheets conj "/o/b.css")) nil (catch ExceptionInfo e e))]
                 [(:config-key (ex-data e)) (str/includes? (str (ex-message e)) "a build that does not match this config")]))
            "control: the same manifest under a config that links one stylesheet more is refused"))
      (finally (.setContextClassLoader thread before)))))
