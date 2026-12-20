(ns dev.arkaitz.web-base.optimise
  "The build step behind `:asset-manifest` (since 0.30.0): run by a host's `build.clj`
  before its uberjar, never at run time. It joins the stylesheets a page links into one
  file and its scripts into another (since 0.31.0), in the order the shell links them — a
  stylesheet minified first — each named by its bytes under the base's `/wb/`, with a `.gz`
  and a `.br` beside it when they are smaller, and returns the manifest naming the two,
  written as EDN when asked.

  It reads each root through `:classpath` in order, the first entry holding a file
  winning, as the JVM would serve it; so a step that rewrites a library's file first —
  writes it into `:out`, which comes first — is joined in its rewritten form. Run it on a
  clean `:out`: a bundle a previous build left there is never served, but it is shipped."
  (:require [clojure.java.io :as io]
            [clojure.pprint :as pprint]
            [clojure.string :as str]
            [dev.arkaitz.web-base.assets :as assets]
            [dev.arkaitz.web-base.render :as render]
            [dev.arkaitz.web-base.svg :as svg])
  (:import [java.io ByteArrayOutputStream File IOException]
           [java.net URL URLClassLoader]
           [java.nio.file FileVisitOption LinkOption]
           [java.util Locale]
           [java.nio.file Files]
           [java.util Arrays]
           [java.util.concurrent TimeUnit]
           [java.util.jar JarFile JarEntry]
           [java.util.zip CRC32 Deflater GZIPInputStream]))

;; --- CSS minification -----------------------------------------------------------------

(defn- hex-digit? [c] (or (Character/isDigit (char c)) (<= (int \a) (int (Character/toLowerCase (char c))) (int \f))))
(defn- css-space? [c] (contains? #{\space \tab \newline} c))

(defn- lex
  "`css` as tokens `[kind text]`: `:string` (quotes and escapes kept), `:url` (an
  unquoted `url(…)` kept whole), `:comment`, `:space`, `:punct` (`{ } ; : , ( )`) and
  `:text`, a run of anything else with its escapes — `\\:` is text, never a colon, and
  the one space ending a hex escape stays with it."
  [^String css]
  (let [n (count css)]
    (loop [i 0 out (transient [])]
      (if (>= i n)
        (persistent! out)
        (let [c (.charAt css i)]
          (cond
            (and (= c \/) (< (inc i) n) (= \* (.charAt css (inc i))))
            (let [end (str/index-of css "*/" (+ i 2))
                  j   (if end (+ end 2) n)]
              (recur (long j) (conj! out [:comment (subs css i j)])))

            (or (= c \") (= c \'))
            (let [j (loop [j (inc i)]
                      (cond (>= j n) n
                            (= \\ (.charAt css j)) (recur (min n (+ j 2)))
                            (= c (.charAt css j)) (inc j)
                            (= \newline (.charAt css j)) j
                            :else (recur (inc j))))]
              ;; A newline ends a string unclosed — a bad string, which a parser recovers
              ;; from at that line. The newline stays as it is: joined to the next line as a
              ;; space, and dropped beside a `;`, the string would run to the end of the sheet.
              (if (and (< j n) (= \newline (.charAt css j)))
                (recur (long (inc j)) (-> out (conj! [:string (subs css i j)]) (conj! [:text "\n"])))
                (recur (long j) (conj! out [:string (subs css i j)]))))

            (and (= (Character/toLowerCase c) \u) (<= (+ i 4) n)
                 (.equalsIgnoreCase "url(" (subs css i (+ i 4)))
                 (let [k (loop [k (+ i 4)] (if (and (< k n) (css-space? (.charAt css k))) (recur (inc k)) k))]
                   (and (< k n) (not (#{\" \'} (.charAt css k))))))
            (let [close (str/index-of css ")" (+ i 4))
                  j     (if close (inc close) n)]
              (recur (long j) (conj! out [:url (subs css i j)])))

            (css-space? c)
            (let [j (loop [j i] (if (and (< j n) (css-space? (.charAt css j))) (recur (inc j)) j))]
              (recur (long j) (conj! out [:space (subs css i j)])))

            (#{\{ \} \; \: \, \( \)} c)
            (recur (inc i) (conj! out [:punct (str c)]))

            :else
            (let [j (loop [j i]
                      (if (>= j n)
                        j
                        (let [d (.charAt css j)]
                          (cond
                            (= d \\)
                            (if (and (< (inc j) n) (hex-digit? (.charAt css (inc j))))
                              (let [h (loop [h (inc j)] (if (and (< h n) (< (- h j) 7) (hex-digit? (.charAt css h))) (recur (inc h)) h))]
                                (recur (long (if (and (< h n) (css-space? (.charAt css h))) (inc h) h))))
                              (recur (long (min n (+ j 2)))))
                            (or (css-space? d) (#{\" \' \{ \} \; \: \, \( \)} d)
                                (and (= d \/) (< (inc j) n) (= \* (.charAt css (inc j)))))
                            j
                            (and (> j i) (= (Character/toLowerCase d) \u) (<= (+ j 4) n)
                                 (.equalsIgnoreCase "url(" (subs css j (+ j 4))))
                            j
                            :else (recur (inc j))))))]
              (recur (long j) (conj! out [:text (subs css i j)])))))))))

(defn- kept-comment? [[kind text]] (and (= kind :comment) (str/starts-with? text "/*!")))

(defn- without-comments
  "Comments dropped, but `/*! … */` kept; a comment between two pieces of text that would
  otherwise run together — or between a word and a `(`, which would make it a function —
  stays as an empty `/**/`, which keeps them two tokens."
  [tokens]
  (let [v (vec tokens)]
    (into [] (keep-indexed
              (fn [i [kind :as t]]
                (cond (not= kind :comment) t
                      (kept-comment? t) t
                      (and (#{:text :string :url} (first (get v (dec i))))
                           (let [next (get v (inc i))]
                             (or (#{:text :string :url} (first next)) (= [:punct "("] next)))) [:text "/**/"]
                      :else nil)))
          v)))

(defn- join-spaces
  "Runs of spaces as one, and none at the ends."
  [tokens]
  (->> tokens
       (partition-by #(= :space (first %)))
       (mapcat #(if (= :space (ffirst %)) [[:space " "]] %))
       (drop-while #(= :space (first %)))
       reverse (drop-while #(= :space (first %))) reverse
       vec))

(def ^:private tight #{"{" "}" ";" ","})

(defn- drop-spaces-by
  "No space beside a token in `tight`."
  [tokens]
  (let [v (vec tokens)]
    (into [] (keep-indexed
              (fn [i [kind :as t]]
                (when-not (and (= kind :space)
                               (or (tight (second (get v (dec i)))) (tight (second (get v (inc i))))
                                   (nil? (get v (dec i))) (nil? (get v (inc i)))))
                  t)))
          v)))

(defn- custom-property-value?
  "Whether `tokens`, a statement so far, is a custom property's name and colon: a `{`
  after it opens a block inside its value, not a rule."
  [tokens]
  (let [[[kind text] & more] (drop-while #(#{:space :comment} (first %)) tokens)]
    (and (= kind :text) (str/starts-with? text "--")
         (= [:punct ":"] (first (drop-while #(= :space (first %)) more))))))

(defn- statements
  "`tokens` cut after every `{`, `;` and `}` outside parentheses and outside a block in a
  custom property's value: preludes, declarations and block ends, each ending with its
  terminator."
  [tokens]
  (loop [[t & more :as ts] tokens depth 0 braces 0 current [] out []]
    (if (empty? ts)
      (cond-> out (seq current) (conj current))
      (let [p       (when (= :punct (first t)) (second t))
            depth   (case p "(" (inc depth) ")" (max 0 (dec depth)) depth)
            braces' (long (cond (and (= p "{") (or (pos? braces) (and (zero? depth) (custom-property-value? current)))) (inc braces)
                          (and (= p "}") (pos? braces)) (dec braces)
                          :else braces))
            current (conj current t)]
        (if (and (zero? depth) (zero? braces) (zero? braces') (#{"{" ";" "}"} p))
          (recur more depth braces' [] (conj out current))
          (recur more depth braces' current out))))))

(defn- declaration-tight
  "A statement that ends a declaration — by `;` or `}` — without the spaces around its
  first colon outside parentheses: `color : red;` → `color:red;`. A prelude, ended by
  `{`, keeps them, since `a :hover` and `a:hover` are different selectors."
  [statement]
  (if (= "{" (second (peek statement)))
    statement
    (let [colon (first (keep-indexed (fn [i [kind text]] (when (and (= kind :punct) (= text ":")) i))
                                     (take-while #(not= [:punct "("] %) statement)))]
      (if-not colon
        statement
        (let [before (subvec statement 0 colon)
              after  (subvec statement (inc colon))
              trim-end   (fn [ts] (vec (reverse (drop-while #(= :space (first %)) (reverse ts)))))
              trim-start (fn [ts] (vec (drop-while #(= :space (first %)) ts)))]
          (into (conj (trim-end before) [:punct ":"]) (trim-start after)))))))

(defn- trim-spaces
  "`tokens` without spaces at either end."
  [tokens]
  (->> tokens (drop-while #(= :space (first %))) reverse (drop-while #(= :space (first %))) reverse vec))

(defn- first-colon
  "Where a declaration's colon is: the first outside parentheses, or nil."
  [tokens]
  (first (keep-indexed (fn [i [kind text]] (when (and (= kind :punct) (= text ":")) i))
                       (take-while #(not= [:punct "("] %) tokens))))

(defn- kept-as-written?
  "Whether an engine keeps this declaration's value as the text it was written in — a
  custom property's, or one holding `var()`, which is parsed only once substituted — so
  that its spaces are part of what a script reads back and are left as they are."
  [tokens colon]
  (or (str/starts-with? (str (second (first (remove #(#{:space :comment} (first %)) (subvec tokens 0 colon))))) "--")
      (some (fn [[[kind text] after]]
              (and (= kind :text) (str/ends-with? (.toLowerCase ^String text Locale/ROOT) "var") (= [:punct "("] after)))
            (partition 2 1 tokens))))

(defn- minify-statement
  "One statement as `minify-css` writes it: a prelude or a declaration with its runs of
  space as one, none beside `{ } ; ,` nor around a declaration's colon — except a value
  `kept-as-written?`, which is only trimmed."
  [statement]
  (let [end        (peek statement)
        terminated (#{[:punct "{"] [:punct ";"] [:punct "}"]} end)
        body       (trim-spaces (if terminated (pop statement) statement))
        colon      (when-not (= end [:punct "{"]) (first-colon body))]
    (if (and colon (kept-as-written? body colon))
      ;; One token, so no pass after this one reaches inside the value.
      (cond-> [[:text (apply str (map second (-> (join-spaces (subvec body 0 colon)) (conj [:punct ":"])
                                                  (into (trim-spaces (subvec body (inc colon)))))))]]
        terminated (conj end))
      (declaration-tight (cond-> (drop-spaces-by (join-spaces body)) terminated (conj end))))))

(defn- without-last-semicolon
  "No `;` right before a `}`, nor an empty `;` after another."
  [tokens]
  (let [v (vec tokens)]
    (into [] (keep-indexed
              (fn [i t]
                (when-not (and (= t [:punct ";"])
                               (let [nxt (second (get v (inc i)))]
                                 (or (= nxt "}") (= nxt ";"))))
                  t)))
          v)))

(defn minify-css
  "`css` without its comments (a `/*! … */` stays), its runs of whitespace as one space,
  none beside `{ } ; ,` nor around a declaration's colon, and no `;` before a `}`.
  Strings, unquoted `url(…)` and escapes pass untouched, and every other space stays: in
  `calc(1px + 2px)` or `@media screen and (…)` it is part of the meaning. A custom
  property's value, or one holding `var()`, keeps its spaces: an engine keeps it as text.
  Judged by real engines against a corpus of traps (test/browser/css-check.mjs); CSS
  that is not valid is minified as its own errors allow — an unclosed string still ends
  at its line."
  ^String [^String css]
  ;; As a parser reads it: CRLF, CR and FF are each one newline, so an escape or a string
  ;; ends where the engine's would.
  (->> (lex (str/replace css #"\r\n|\r|\f" "\n"))
       without-comments
       statements
       (mapcat minify-statement)
       without-last-semicolon
       (map second)
       (apply str)))

;; --- Compression ----------------------------------------------------------------------

(defn gzip-bytes
  "`bytes` as gzip at the highest compression, with no name and no time in the header, so
  the same bytes always compress the same."
  ^bytes [^bytes bytes]
  (let [deflater (Deflater. Deflater/BEST_COMPRESSION true)
        out      (ByteArrayOutputStream.)
        buf      (byte-array 8192)
        crc      (doto (CRC32.) (.update bytes))
        le32     (fn [^long v] (doseq [s [0 8 16 24]] (.write out (int (bit-and (bit-shift-right v s) 0xff)))))]
    (try
      (.write out (byte-array (map unchecked-byte [0x1f 0x8b 8 0 0 0 0 0 2 0xff])))
      (.setInput deflater bytes)
      (.finish deflater)
      (loop [] (when-not (.finished deflater)
                 (.write out buf 0 (.deflate deflater buf))
                 (recur)))
      (le32 (.getValue crc))
      (le32 (bit-and (alength bytes) 0xffffffff))
      (.toByteArray out)
      (finally (.end deflater)))))

(defn- gunzip ^bytes [^bytes b]
  (with-open [in (GZIPInputStream. (io/input-stream b)) out (ByteArrayOutputStream.)]
    (io/copy in out) (.toByteArray out)))

(def default-timeout-ms
  "How long one `brotli` run may take before it is killed: the largest asset of the set
  compresses in well under a second, so a run still going after this has hung."
  60000)

(defn- exec!
  "Runs `command` with stdout to `out-file`, within `timeout-ms`; throws naming the command
  when it cannot start, outlives its deadline (it is killed), or exits other than 0."
  [command ^File out-file timeout-ms]
  (let [err (File/createTempFile "wb-optimise" ".err")]
    (try
      (let [^Process process (try (-> (ProcessBuilder. ^java.util.List command)
                             (.redirectOutput out-file)
                             (.redirectError err)
                             (.start))
                         (catch IOException e
                           (throw (ex-info (str "web-base optimise: cannot run " (first command)
                                                " — a release build needs brotli on the PATH or :brotli naming it: "
                                                (.getMessage e))
                                           {:command command} e))))]
        (when-not (.waitFor process timeout-ms TimeUnit/MILLISECONDS)
          (.destroyForcibly process)
          (throw (ex-info (str "web-base optimise: " (first command) " ran past " timeout-ms " ms and was killed")
                          {:command command})))
        (when-not (zero? (.exitValue process))
          (throw (ex-info (str "web-base optimise: " (str/join " " command) " exited " (.exitValue process) ": "
                               (str/trim (slurp err)))
                          {:command command}))))
      (finally (.delete err)))))

(defn brotli-bytes
  "`bytes` through the `brotli` program at quality 11, decoded back by the same program
  and refused unless they come back whole."
  ^bytes [brotli ^bytes bytes timeout-ms]
  (let [made (atom [])
        temp (fn [ext] (let [f (File/createTempFile "wb-optimise" ext)] (swap! made conj f) f))]
    (try
      (let [^File in (temp ".in") ^File br (temp ".br") ^File dec (temp ".dec")]
      (with-open [o (io/output-stream in)] (.write o bytes))
      (exec! [brotli "-q" "11" "-c" (str in)] br timeout-ms)
      (exec! [brotli "-d" "-c" (str br)] dec timeout-ms)
      (let [encoded (Files/readAllBytes (.toPath br))]
        (when-not (Arrays/equals bytes (Files/readAllBytes (.toPath dec)))
          (throw (ex-info (str "web-base optimise: " brotli " does not give back the bytes it compressed") {})))
        encoded))
      (finally (run! #(.delete ^File %) @made)))))

;; --- Reading the roots ----------------------------------------------------------------

(defn- asset? [rel] (boolean (re-find #"\.(css|js)$" rel)))

(defn- checked-rel
  "`rel`, a path under a root, refused when a segment of it would leave that root or
  `:out` — `..`, `.`, an empty one — or it holds a backslash."
  [rel where]
  (when (or (str/includes? rel "\\") (some #{"" "." ".."} (str/split rel #"/" -1)))
    (throw (ex-info (str "web-base optimise: " where " names " (pr-str rel) ", which is no path under its root")
                    {:entry where :rel rel})))
  rel)

(defn- files-under
  "`{rel bytes}` of the files under `root` in one classpath entry, a directory or a jar,
  whose path under it `wanted?` takes."
  [^File entry ^String root wanted?]
  (cond
    (.isDirectory entry)
    (let [dir (io/file entry root)
          base (.toPath dir)]
      (if-not (.isDirectory dir)
        {}
        ;; Links are followed, and a cycle of them is refused rather than walked forever.
        (try
          (with-open [paths (Files/walk base (into-array FileVisitOption [FileVisitOption/FOLLOW_LINKS]))]
            (into {} (for [^java.nio.file.Path f (iterator-seq (.iterator paths))
                           :when (Files/isRegularFile f (make-array LinkOption 0))
                           :let [rel (str/replace (str (.relativize base f)) File/separator "/")]
                           :when (wanted? rel)]
                       [(checked-rel rel (str entry)) (Files/readAllBytes f)])))
          (catch java.io.UncheckedIOException e
            (throw (ex-info (str "web-base optimise: cannot read " dir ": " (.getMessage e)) {:entry (str entry)} e)))
          (catch IOException e
            (throw (ex-info (str "web-base optimise: cannot read " dir ": " (.getMessage e)) {:entry (str entry)} e))))))

    (and (.isFile entry) (str/ends-with? (.getName entry) ".jar"))
    (with-open [^JarFile jar (try (JarFile. entry)
                         (catch IOException e
                           (throw (ex-info (str "web-base optimise: cannot read " entry ": " (.getMessage e)) {:entry (str entry)} e))))]
      (let [prefix (str root "/")]
        (into {} (for [^JarEntry e (enumeration-seq (.entries jar))
                       :let [name (.getName e)]
                       :when (and (not (.isDirectory e)) (str/starts-with? name prefix))
                       :let [rel (subs name (count prefix))]
                       :when (wanted? rel)]
                   [(checked-rel rel (str entry "!" name)) (with-open [in (.getInputStream jar e)] (.readAllBytes in))]))))

    :else {}))

(defn- files-of
  "`{rel bytes}` under `root` across `classpath` whose path under it `wanted?` takes —
  the stylesheets and scripts unless told — the first entry holding a path winning."
  ([classpath root] (files-of classpath root asset?))
  ([classpath root wanted?]
   (reduce (fn [acc entry] (merge (files-under (io/file entry) root wanted?) acc)) {} classpath)))

(defn- root-present?
  "Whether any entry of `classpath` holds anything under `root` — a stylesheet or not."
  [classpath ^String root]
  (some (fn [^File entry]
          (cond (.isDirectory entry) (.isDirectory (io/file entry root))
                (and (.isFile entry) (str/ends-with? (.getName entry) ".jar"))
                (with-open [jar (JarFile. entry)]
                  (let [prefix (str root "/")]
                    (boolean (some #(str/starts-with? (.getName ^JarEntry %) prefix) (enumeration-seq (.entries jar))))))
                :else false))
        classpath))

;; --- The step -------------------------------------------------------------------------

(defn- write! [^File f ^bytes b]
  (io/make-parents f)
  (with-open [o (io/output-stream f)] (.write o b)))

(defn- check-bundles!
  "Refuses `bundles` unless it is `{:css [...] :js [...]}`, each a vector of local paths,
  none twice."
  [bundles]
  (when-not (and (map? bundles) (= #{:css :js} (set (keys bundles))))
    (throw (ex-info (str "web-base optimise: :bundles is {:css [...] :js [...]}, the paths each bundle joins in order — "
                         (pr-str bundles))
                    {:bundles bundles})))
  (doseq [[k paths] bundles]
    (when-not (and (vector? paths) (seq paths) (every? render/local-path? paths) (apply distinct? paths))
      (throw (ex-info (str "web-base optimise: :bundles " k " is a vector of local paths, each once — " (pr-str paths))
                      {:bundles bundles})))))

(defn- check-files!
  "Refuses `files` unless it is nil or a vector of local paths, each once, each a file with
  an extension for its fingerprint to stand before."
  [files]
  (when-not (or (nil? files)
                (and (vector? files) (seq files) (apply distinct? files)
                     (every? #(and (render/local-path? %) (assets/file-path % "0")) files)))
    (throw (ex-info (str "web-base optimise: :files is a vector of the local paths of single files, each once and"
                         " with an extension — " (pr-str files))
                    {:files files}))))

(defn- check-svg!
  "Refuses `svg` unless it is nil or `{:keep #{:<group>/<name> …}}`."
  [svg]
  (when-not (or (nil? svg)
                (and (map? svg) (= #{:keep} (set (keys svg))) (set? (:keep svg))
                     (every? #(and (keyword? %) (namespace %)) (:keep svg))))
    (throw (ex-info (str "web-base optimise: :svg is {:keep #{:<group>/<name> …}}, the SVGs the release draws — " (pr-str svg))
                    {:svg svg}))))

(defn- sprites
  "`[[logical bytes] …]`: the sprite of each group `keep` names, at `/wb/svg/<group>.svg`,
  holding only the names `keep` gives it, the groups read from `svg/` under `roots` through
  `entries`. A kept SVG no group draws is refused: misspelt, or its file gone."
  [roots entries keep]
  (with-open [loader (URLClassLoader. ^"[Ljava.net.URL;" (into-array URL (map #(.toURL (.toURI ^File %)) entries)) nil)]
    (let [groups (svg/groups roots loader)]
      (doseq [k (sort keep)]
        (when-not (get-in groups [(namespace k) :symbols (name k)])
          (throw (ex-info (str "web-base optimise: :svg :keep names " k ", which no file draws — it would be svg/"
                               (str/replace (namespace k) "." "/") "/" (name k) ".svg under a root")
                          {:svg k}))))
      (doall (for [[group ks] (sort-by key (group-by namespace keep))]
               [(str (:path assets/base-root) "svg/" group ".svg")
                (.getBytes ^String (svg/sprite (get groups group) (set (map name ks))) "UTF-8")])))))

(defn- written!
  "Writes `bytes` to `file`, with its `.gz` and `.br` beside it when each is the smaller,
  the gzip read back first: what a build serves precompressed must decode to the file."
  [^File file ^bytes bytes path brotli timeout-ms]
  (write! file bytes)
  (let [gz (gzip-bytes bytes)]
    (when-not (Arrays/equals bytes (gunzip gz))
      (throw (ex-info (str "web-base optimise: the gzip of " path " does not decode to it") {})))
    (when (< (alength gz) (alength bytes)) (write! (io/file (str file ".gz")) gz)))
  (let [br (brotli-bytes brotli bytes timeout-ms)]
    (when (< (alength br) (alength bytes)) (write! (io/file (str file ".br")) br))))

(defn- placed-rule
  "The first `@import`, `@charset` or `@namespace` of stylesheet `css`, or nil. Each is
  honoured only at the head of a stylesheet, so inside a joined one the browser drops it
  without a word. One spelt with an escape (`@\\69mport`) is not seen."
  [css]
  (some (fn [[kind text]] (when (= :text kind) (re-matches #"(?i)@(?:import|charset|namespace)" text))) (lex css)))

(defn- script-member
  "Script `text`, the member at `path`, as a release carries it: without the lines that are
  only a comment or blank — the rule uikit-base's cut applies to its own script — so a
  source keeps its prose and a release does not ship it. Every other line is kept as
  written, in order, one newline apart, so no statement runs into another; a comment after
  code stays, since telling it from a `//` inside a string takes a reader of the syntax.
  A line opening with `//` is data inside a template literal or a string a backslash
  carries over the line, which this rule cannot see: a member holding a backtick, or a
  line ending in a backslash, is kept whole, and when it holds a line the rule would have
  dropped the build says so on stderr — a member with none, as htmx's, goes unsaid."
  [path ^String text]
  (let [lines     (str/split text #"\n")
        droppable #(re-matches #"\s*(?://[^\n]*)?" %)]
    (if (or (str/includes? text "`") (re-find #"(?m)\\\r?$" text))
      (do (when (some droppable lines)
            (binding [*out* *err*]
              (println (str "web-base optimise: " path " is bundled with its comment lines: it holds a backtick or a line"
                            " ending in \\, where a line opening with // may be data"))))
          text)
      (let [kept (remove droppable lines)]
        (cond-> (str/join "\n" kept)
          (and (seq kept) (str/ends-with? text "\n")) (str "\n"))))))

(defn- joined
  "The bytes of bundle `kind`: each of `paths`, read where `member-bytes` finds it — a
  stylesheet minified, a script without its comment lines (`script-member`) — in order,
  a stylesheet after a newline, a script after `;` on a line of its own, so a script that
  ends without one, or inside a line comment, cannot run into the next. A member's leading byte-order mark is dropped: inside the bundle it
  would be part of whatever follows it. A member is refused when its extension is not its
  kind's, and a stylesheet that holds a rule only the head of a sheet may hold."
  ^bytes [kind paths member-bytes]
  (let [ext   (str "." (assets/kinds kind))
        texts (for [p paths]
                (do (when-not (str/ends-with? p ext)
                      (throw (ex-info (str "web-base optimise: " p " is in the " (name kind) " bundle, which joins " ext " files")
                                      {:member p})))
                    (let [text (str/replace-first (String. ^bytes (member-bytes p) "UTF-8") #"^\uFEFF" "")]
                      (if (= :css kind)
                        (do (when-let [rule (placed-rule text)]
                              (throw (ex-info (str "web-base optimise: " p " holds " rule ", which a browser honours only at the"
                                                   " head of a stylesheet — inside the bundle it would be dropped")
                                              {:member p})))
                            (minify-css text))
                        (script-member p text)))))]
    (.getBytes ^String (str/join (if (= :css kind) "\n" "\n;\n") (doall texts)) "UTF-8")))

(defn optimise!
  "Joins the paths `:bundles` names — `{:css [...] :js [...]}`, in the order the shell
  links them (`shell/linked`) — into one stylesheet and one script, each read under the
  first of `:roots` (`[{:path \"/ui/\" :root \"classpath/prefix\"}]`, the base's own
  being `assets/base-root`) whose path it starts with, through `:classpath` (directories
  and jars, `:out` first); writes them into `:out` under the base's root, and answers the
  manifest. `:files` (since 0.32.0), a vector of local paths, writes each of those single
  files beside itself under a fingerprint — `/ui/icons.svg` as `/ui/icons.<8 hex>.svg`,
  with its `.gz` and `.br` — and names it in the manifest's `:files`; a page refers to it
  through `wb/asset-path`. `:svg` (since 0.33.0), `{:keep #{:icons.lucide/menu …}}`, writes
  the sprite of each group it names cut to the SVGs it names, read from `svg/` under the
  base's root and each of `:roots` through `:classpath` alone — never from `:out`, where a
  build writes sprites, and from a jar only when it lists its directories — as a
  single file at `/wb/svg/<group>.svg`, which `wb/svg-href` refers to; a group it names
  nothing of is left out. `:manifest`, a path under `:out`, also writes it there as EDN. `:brotli` names
  the program (\"brotli\" by default), `:timeout-ms` bounds each run of it.

  Before answering it reads back what it wrote — each bundle's bytes against its name and
  integrity, a `.gz` decoded — as the base reads a manifest at boot."
  [{:keys [roots classpath out bundles files svg manifest brotli timeout-ms]
    :or   {brotli "brotli" timeout-ms default-timeout-ms}}]
  (doseq [{:keys [path root] :as r} roots]
    (when-not (and (string? path) (re-matches #"/(?:[^/\\]+/)*" path))
      (throw (ex-info (str "web-base optimise: a root's :path starts and ends with / — " (pr-str r)) {:root r})))
    (when-not (and (string? root) (re-matches #"[^/\\]+(?:/[^/\\]+)*" root) (not-any? #{"." ".."} (str/split root #"/")))
      (throw (ex-info (str "web-base optimise: a root's :root is a classpath prefix with no / at its ends — " (pr-str r)) {:root r}))))
  (check-bundles! bundles)
  (check-files! files)
  (check-svg! svg)
  (when-not (or (nil? manifest) (and (string? manifest) (seq manifest) (not (str/starts-with? manifest "/"))
                                     (not-any? #{"" "." ".."} (str/split manifest #"[/\\]" -1))))
    (throw (ex-info (str "web-base optimise: :manifest is a path under :out — " (pr-str manifest)) {:manifest manifest})))
  (let [out     (io/file out)
        entries (cons out (remove #(= (.getCanonicalFile (io/file %)) (.getCanonicalFile out)) (map io/file classpath)))
        sources (into {} (for [{:keys [root]} roots] [root (files-of entries root)]))
        ;; A root may hold no stylesheet or script — images alone, fonts — but one with
        ;; nothing at all is misspelt.
        _       (doseq [{:keys [root] :as r} roots]
                  ;; Not in :out alone: what a previous build left there is no source.
                  (when-not (root-present? (rest entries) root)
                    (throw (ex-info (str "web-base optimise: nothing under " root " on the classpath — a misspelt root")
                                    {:root r}))))
        root-of (fn [p]
                  (or (first (filter #(str/starts-with? p (:path %)) roots))
                      (throw (ex-info (str "web-base optimise: no root serves " p) {:member p}))))
        member-bytes (fn [p]
                       (let [{:keys [path root]} (root-of p)]
                         (or (get-in sources [root (subs p (count path))])
                             (throw (ex-info (str "web-base optimise: " p " is not under " root " on the classpath") {:member p})))))
        ;; :out first, as for the members: a step run before this one — a kit's cut —
        ;; writes there the file it means.
        file-bytes (fn [p]
                     (let [{:keys [path root]} (root-of p)
                           rel (subs p (count path))]
                       (or (get (files-of entries root #{rel}) rel)
                           (throw (ex-info (str "web-base optimise: " p " is not under " root " on the classpath") {:file p})))))
        base    (:root assets/base-root)
        ;; Both joined before either is written: a member refused leaves nothing behind.
        prepared (doall (for [[kind paths] (sort-by key bundles)
                              :let [^bytes final (joined kind paths member-bytes)]]
                          [kind paths final]))
        drawn    (when svg (sprites (cons assets/base-root roots) (rest entries) (:keep svg)))
        ;; Before the singles are read, so the refusal names the clash and not the file.
        _        (when-let [p (some (set (map first drawn)) files)]
                   (throw (ex-info (str "web-base optimise: " p " is in :files and is the sprite :svg writes there") {:file p})))
        singles  (doall (for [p files] [p (file-bytes p)]))
        result  (into (sorted-map)
                      (for [[kind paths ^bytes final] prepared
                            :let [path  (assets/bundle-path kind (assets/fingerprint final))
                                  rel   (subs path (count (:path assets/base-root)))
                                  file  (io/file out base rel)]]
                        (do (written! file final path brotli timeout-ms)
                            [kind {:path path :integrity (assets/integrity final) :members paths}])))
        placed  (concat (for [[p b] singles] [p b (root-of p)])
                        (for [[p b] drawn] [p b assets/base-root]))
        result  (cond-> result
                  (seq placed)
                  (assoc :files (into (sorted-map)
                                      (for [[p ^bytes b {:keys [root] at :path}] placed
                                            :let [path (assets/file-path p (assets/fingerprint b))]]
                                        (do (written! (io/file out root (subs path (count at))) b path brotli timeout-ms)
                                            [p {:path path :integrity (assets/integrity b)}])))))
        resource-of (fn [uri]
                      (some (fn [{:keys [path root]}]
                              (when (str/starts-with? uri path)
                                (let [f (io/file out root (subs uri (count path)))]
                                  (when (.isFile f) (io/as-url f)))))
                            (cons assets/base-root roots)))]
    (assets/check-manifest! result resource-of bundles)
    (when manifest
      (let [^String edn (with-out-str (pprint/pprint result))]
        (write! (io/file out manifest) (.getBytes edn "UTF-8"))))
    result))
