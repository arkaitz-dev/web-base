(ns dev.arkaitz.web-base.svg
  "SVG by directory (since 0.33.0). Every file under `svg/` of an asset root — the
  host's `public/svg/`, a plugin's `<root>/svg/` — belongs to the group its directory
  names: `svg/icons/lucide/menu.svg` is `menu` of group `icons.lucide`, which a page
  draws as `:icons.lucide/menu`. Each group is served as one file at `/wb/svg/<group>.svg`:
  a group of icons as a sprite, a `<symbol>` per file, which a page draws with a `<use>`; any
  other group as a stack of views (since 0.34.0), each file an `<svg>` of its own placed
  corner to corner with the others, under the `<view>` its name frames, which a page draws with an `<img>` — WebKit
  resolves no id of a symbol through a `<use>` of another file, so a gradient, pattern, clip
  or mask drawn that way is lost there.

  A group under `icons` (`icons`, `icons.lucide`) holds icons: they draw with shapes
  alone and have no colour of their own — every `fill`, `stroke` and `color` is `none` or
  `currentColor` — so an icon takes the colour of the text it sits in. Any other group
  keeps the colours its files give, gradients, clips, masks and patterns included.

  A file is read as XML with no DTD and no external entity, and admitted only if it is
  drawing: an `<svg>` root with a `viewBox` (or a numeric `width` and `height` to make
  one from) around the elements and attributes listed below. Nothing that runs, styles
  or reaches outside the file is admitted: no `<script>`, `<foreignObject>`, `<style>` or
  `style`, no event attribute, no reference but `#id` to an id of the same file. An
  editor's metadata, titles and descriptions, comments, attributes in another namespace
  and accessibility attributes are dropped: what a drawing means is said by the page that
  draws it. What a drawing repeats — the target of a `<use>`, or a pattern, mask or clip
  a `url(#id)` names — repeats nothing in turn, so no file multiplies itself; and
  `clip-path` and `mask` are `none` or `url(#id)`. Every id is rewritten `<name>--<id>`, and every reference to it,
  so two files of a group never answer to one id — a name has no `--`, so a rewritten id
  is never a symbol's or a view's. A viewBox is four numbers below a billion, of nine
  decimals at most, its width and height above zero; a drawing of colours loses its
  `overflow`. Each drawing is written on one line, attributes sorted, nothing between
  elements: the sprite is minified by construction.

  A group's files merge across roots; one name drawn differently in two roots is refused
  naming both. A group in a jar is found through the jar's directory entries, which
  tools.build writes; a jar without them hides its groups, and the first page that draws
  from one is refused saying no such group is served. A `LICENSE` beside a group's files is written at the head of its
  sprite, as a comment, once per distinct text."
  (:require [clojure.java.io :as io]
            [clojure.string :as str])
  (:import [java.io ByteArrayInputStream ByteArrayOutputStream File IOException InputStream]
           [java.net JarURLConnection URL]
           [java.nio.charset StandardCharsets]
           [java.nio.file FileVisitOption Files LinkOption Path]
           [java.util Locale]
           [java.util.jar JarEntry JarFile]
           [javax.xml XMLConstants]
           [javax.xml.stream XMLInputFactory XMLStreamConstants XMLStreamException XMLStreamReader]))

(def ^:private svg-ns "http://www.w3.org/2000/svg")
(def ^:private xlink-ns "http://www.w3.org/1999/xlink")

(def max-file-bytes
  "The largest file a group admits. Declared policy, not derived: Lucide's largest icon
  is 4 KB and a detailed flag tens of KB; a file past this is refused rather than read
  into every sprite."
  (* 1024 1024))

(def ^:private max-depth
  "The deepest nesting a file may reach. Declared policy: drawings nest a handful of
  groups; the bound keeps a hostile file from exhausting the stack of the reader."
  32)

(def ^:private segment #"[a-z0-9]+(?:-[a-z0-9]+)*")

(def ^:private fingerprint-shape
  "What a release puts between a group and `.svg`: `assets/fingerprint`'s eight digits."
  #"[0-9a-f]{8}")

(def ^:private icon-elements
  #{"path" "circle" "ellipse" "rect" "line" "polyline" "polygon" "g"})

(def ^:private elements
  "What a file of any other group may draw with."
  (into icon-elements #{"defs" "linearGradient" "radialGradient" "stop" "clipPath" "mask" "pattern" "use"}))

(def ^:private dropped-elements
  "Read past, with all they hold: an editor's or an author's notes, never drawn."
  #{"title" "desc" "metadata"})

(def ^:private attributes
  "The attributes a drawing is made of: geometry, paint servers' own, presentation."
  #{"d" "x" "y" "x1" "y1" "x2" "y2" "cx" "cy" "r" "rx" "ry" "fx" "fy" "fr" "width" "height"
    "points" "transform" "offset" "pathLength" "viewBox" "preserveAspectRatio"
    "gradientUnits" "gradientTransform" "spreadMethod" "patternUnits" "patternContentUnits"
    "patternTransform" "clipPathUnits" "maskUnits" "maskContentUnits"
    "fill" "fill-opacity" "fill-rule" "stroke" "stroke-width" "stroke-linecap" "stroke-linejoin"
    "stroke-miterlimit" "stroke-dasharray" "stroke-dashoffset" "stroke-opacity" "opacity"
    "clip-path" "clip-rule" "mask" "stop-color" "stop-opacity" "color" "display" "visibility"
    "vector-effect" "shape-rendering" "paint-order" "overflow" "id" "href"})

(def ^:private dropped-attributes
  "Read past: they draw nothing, and `class` would let a page's or an editor's names in.
  `role` and `focusable` (and every `aria-*`) say what a drawing means, which is the
  page's to say where it draws it."
  #{"class" "version" "baseProfile" "xml:space" "enable-background" "role" "focusable"})

(def ^:private root-attributes
  "What the root `<svg>` passes on to its symbol."
  #{"viewBox" "preserveAspectRatio" "fill" "fill-opacity" "fill-rule" "stroke" "stroke-width"
    "stroke-linecap" "stroke-linejoin" "stroke-miterlimit" "stroke-dasharray" "stroke-dashoffset"
    "stroke-opacity" "opacity" "color" "shape-rendering" "overflow" "clip-rule" "paint-order"
    "visibility" "display" "vector-effect"})

(def ^:private root-consumed
  "What the root gives that its symbol carries otherwise: a size the viewBox stands for, a
  position a symbol has none of, and an id the symbol's name replaces."
  #{"width" "height" "x" "y" "id"})

(def ^:private painted
  "The attributes that give a colour: an icon's are `none` or `currentColor`."
  #{"fill" "stroke" "color" "stop-color"})

(def ^:private id-shape #"[A-Za-z_][A-Za-z0-9_.-]*")
(def ^:private url-ref #"\s*url\(\s*#([^\s)]+)\s*\)\s*")

(def ^:private reference-only
  "Attributes whose value can name an image to fetch, which a drawing here never does: each
  is `none` or `url(#id)`."
  #{"clip-path" "mask"})

(def ^:private repeating
  "What a `url(#id)` repeats a drawing through: these hold content, a gradient none."
  #{"pattern" "mask" "clipPath"})

(def ^:private not-xml-1-0
  "A character XML 1.0 has no place for. An XML 1.1 file may carry one by reference, and
  written into a sprite it would make the whole sprite unreadable."
  #"[^\t\n\r\x{20}-\x{D7FF}\x{E000}-\x{FFFD}\x{10000}-\x{10FFFF}]")

(defn- refuse [where message]
  (throw (ex-info (str "web-base svg: " where " " message) {:wb/svg where})))

(defn icon-group?
  "Whether `group` holds icons: `icons`, or a group under it."
  [group]
  (or (= "icons" group) (str/starts-with? group "icons.")))

(defn located
  "`[group name]` of the file at `relative` — its path under `svg/`, `icons/lucide/menu.svg`
  — or the refusal naming `where`: every directory a group's segment, the file a name, all
  lowercase words joined by single hyphens, and no group ending in what reads as a
  fingerprint: `/wb/svg/photos.20261221.svg` would be `svg/photos/20261221/` in development
  and `svg/photos/` in a release, and a page that says it cannot be read back."
  [where relative]
  (let [parts (str/split relative #"/")
        dirs  (butlast parts)
        file  (last parts)
        name  (second (re-matches #"(.+)\.svg" file))]
    (when (empty? dirs)
      (refuse where "is not in a group: a file under svg/ sits in a directory, which names its group"))
    (when-not (and name (every? #(re-matches segment %) (conj (vec dirs) name)))
      (refuse where (str "is not named a group/name.svg of lowercase words joined by single hyphens: " relative)))
    (when (and (next dirs) (re-matches fingerprint-shape (last dirs)))
      (refuse where (str "is in a directory named by eight hexadecimal digits, " (last dirs)
                         ", which reads as a release's fingerprint: name it otherwise, 2026-12-21 say")))
    [(str/join "." dirs) name]))

(defn- reader ^XMLStreamReader [^bytes bytes]
  ;; The JDK's own reader, never one a host's classpath brings: these properties, and the
  ;; events read below (CDATA as text among them), are measured on it.
  (let [f (XMLInputFactory/newDefaultFactory)]
    (.setProperty f XMLInputFactory/SUPPORT_DTD false)
    (.setProperty f XMLInputFactory/IS_SUPPORTING_EXTERNAL_ENTITIES false)
    (.setProperty f XMLInputFactory/IS_NAMESPACE_AWARE true)
    (.setProperty f XMLInputFactory/IS_REPLACING_ENTITY_REFERENCES false)
    (.createXMLStreamReader f (ByteArrayInputStream. bytes))))

(defn- attr-name
  "The name attribute `i` of `r` goes by here, nil for one read past, or the refusal."
  [where ^XMLStreamReader r i]
  (let [ns    (.getAttributeNamespace r (int i))
        local (.getAttributeLocalName r (int i))]
    (cond (and (= xlink-ns ns) (= "href" local)) "href"
          (= XMLConstants/XML_NS_URI ns) (when-not (dropped-attributes (str "xml:" local))
                                           (refuse where (str "gives xml:" local)))
          (seq ns) nil
          (dropped-attributes local) nil
          (str/starts-with? (.toLowerCase ^String local Locale/ROOT) "on") (refuse where (str "gives an event attribute: " local))
          (= "style" local) (refuse where "gives a style attribute: its colours belong in presentation attributes")
          (or (str/starts-with? local "data-") (str/starts-with? local "aria-")) nil
          (attributes local) local
          :else (refuse where (str "gives an attribute a drawing here is not made of: " local)))))

(defn- skip-subtree!
  "Reads `r` past the end of the element it stands on, whatever that element holds."
  [^XMLStreamReader r]
  (loop [depth 1]
    (when (pos? depth)
      (let [ev (.next r)]
        (recur (condp = ev
                 XMLStreamConstants/START_ELEMENT (inc depth)
                 XMLStreamConstants/END_ELEMENT (dec depth)
                 depth))))))

(defn- element-of
  "The element `r` stands on, read whole as `[tag attrs children]`, or nil for one read
  past with all it holds — another namespace's, or a note; `depth` its nesting."
  [where ^XMLStreamReader r depth]
  (when (> depth max-depth)
    (refuse where (str "nests deeper than " max-depth " elements")))
  (let [ns  (.getNamespaceURI r)
        tag (.getLocalName r)]
    (cond
      (and (= 0 depth) (not (and (= svg-ns ns) (= "svg" tag))))
      (refuse where "is not an <svg> in the SVG namespace")

      (or (not= svg-ns ns) (dropped-elements tag))
      (do (skip-subtree! r) nil)

      (= "style" tag)
      (refuse where "draws with a <style>: its colours belong in presentation attributes, fill=\"…\" on each element")

      (and (pos? depth) (not (elements tag)))
      (refuse where (str "draws with a <" tag ">, which is not admitted"))

      :else
      (let [attrs (reduce (fn [acc i]
                            (if-let [k (attr-name where r i)]
                              (if (contains? acc k)
                                (refuse where (str "gives <" tag "> " k " twice"))
                                (assoc acc k (.getAttributeValue r (int i))))
                              acc))
                          {} (range (.getAttributeCount r)))]
        (loop [children []]
          (let [ev (.next r)]
            (condp = ev
              XMLStreamConstants/START_ELEMENT
              (recur (if-let [c (element-of where r (inc depth))] (conj children c) children))
              XMLStreamConstants/END_ELEMENT
              [tag attrs children]
              XMLStreamConstants/CHARACTERS
              (let [text (str/trim (.getText r))]
                (when (seq text)
                  (refuse where (str "has text inside <" tag ">: " (pr-str (subs text 0 (min 40 (count text)))))))
                (recur children))
              XMLStreamConstants/ENTITY_REFERENCE
              (refuse where "refers to an entity")
              (recur children))))))))

(defn- parsed
  "The root element of `bytes`, `[\"svg\" attrs children]`, or the refusal naming `where`."
  [where ^bytes bytes]
  (when (> (alength bytes) max-file-bytes)
    (refuse where (str "is " (alength bytes) " bytes, more than the " max-file-bytes " a file may be")))
  (try
    (let [r (reader bytes)]
      (loop []
        (let [ev (.next r)]
          (condp = ev
            XMLStreamConstants/DTD (refuse where "declares a DOCTYPE, which is never read: delete that line")
            XMLStreamConstants/START_ELEMENT
            (let [root (element-of where r 0)]
              ;; Read to the end: the parser refuses whatever follows the root, which a
              ;; file that stopped here would let through unread.
              (while (not= XMLStreamConstants/END_DOCUMENT (.next r)))
              root)
            XMLStreamConstants/END_DOCUMENT (refuse where "holds no element")
            (recur)))))
    (catch XMLStreamException e
      (refuse where (str "is not well-formed XML: " (.getMessage e))))))

(defn- walk
  "Every element under and including `el`, depth first."
  [el]
  (tree-seq (comp seq #(nth % 2)) #(nth % 2) el))

(defn- reference
  "The id attribute `k` with `value` refers to, nil when it refers to none, or the
  refusal: a reference is `#id` (an `href`) or `url(#id)`, never outside the file."
  [where tag k ^String value]
  (cond (= "href" k) (or (second (re-matches #"#(.+)" value))
                         (refuse where (str "gives <" tag "> an href outside the file: " (pr-str value))))
        (str/includes? (.toLowerCase value Locale/ROOT) "url(")
        (or (second (re-matches url-ref value))
            (refuse where (str "gives <" tag "> " k " a url other than url(#id): " (pr-str value))))))

(defn- checked
  "`root` with every id admitted and every reference to one of them: ids unique and of an
  id's shape, references to ids the file has. An icon refers to nothing, draws with shapes
  alone, and paints only `none` and `currentColor`. The root's own id is no target: the
  symbol carries its name instead."
  [where group [_ root-attrs children :as root]]
  (let [inner (mapcat walk children)
        ids (keep #(get (second %) "id") inner)
        icon? (icon-group? group)]
    (when-let [twice (first (for [[id c] (frequencies ids) :when (< 1 c)] id))]
      (refuse where (str "gives id " (pr-str twice) " twice")))
    (when-let [bad (first (remove #(re-matches id-shape %) ids))]
      (refuse where (str "gives an id that is not an id's shape: " (pr-str bad))))
    (when icon?
      (when-let [tag (first (remove icon-elements (map first inner)))]
        (refuse where (str "is an icon and draws with a <" tag ">: an icon draws with shapes alone"))))
    (doseq [[tag attrs] (cons ["svg" (dissoc root-attrs "id")] inner)
            [k v] attrs]
      (when (str/includes? v "\\")
        (refuse where (str "gives <" tag "> " k " a backslash, which a stylesheet reads as an escape: " (pr-str v))))
      (when (re-find #"['\"]" v)
        (refuse where (str "gives <" tag "> " k " a quotation mark, which a drawing's values never hold: " (pr-str v))))
      (when (re-find not-xml-1-0 v)
        (refuse where (str "gives <" tag "> " k " a character XML 1.0 has no place for")))
      (when (and (reference-only k) (not (or (= "none" (str/trim v)) (re-matches url-ref v))))
        (refuse where (str "gives <" tag "> " k " " (pr-str v) ": it is none or url(#id)")))
      (when icon?
        (when (and (painted k) (not (#{"none" "currentcolor"} (.toLowerCase ^String (str/trim v) Locale/ROOT))))
          (refuse where (str "is an icon and gives " k "=" (pr-str v) ": an icon has no colour of its own, only none or currentColor"))))
      (when-let [id (reference where tag k v)]
        (when icon?
          (refuse where (str "is an icon and refers to #" id ": an icon draws with shapes alone")))
        (when-not (some #{id} ids)
          (refuse where (str "refers to #" id ", which it does not define")))))
    (let [by-id (into {} (keep (fn [[_ attrs :as el]] (when-let [id (get attrs "id")] [id el]))) inner)
          repeats (fn [[tag attrs]]
                    (for [[k v] attrs
                          :let [id (reference where tag k v)]
                          :when (and id (or (= "use" tag) (repeating (first (by-id id)))))]
                      id))]
      (doseq [id (distinct (mapcat repeats inner))
              :when (some (comp seq repeats) (walk (by-id id)))]
        (refuse where (str "repeats #" id ", which repeats a drawing in turn: a repetition of a repetition multiplies itself"))))
    (when-let [k (first (remove (into root-attributes root-consumed) (keys root-attrs)))]
      (refuse where (str "gives its <svg> " k ", which its symbol does not carry: put it on a <g> around the drawing")))
    root))

(defn- escaped [^String s]
  (-> s (str/replace "&" "&amp;") (str/replace "<" "&lt;") (str/replace ">" "&gt;") (str/replace "\"" "&quot;")))

(defn- renamed
  "Attribute `k` = `v` with each id of the file rewritten `<name>--<id>`."
  [name k v]
  (let [prefixed #(str name "--" %)]
    (cond (= "id" k) (prefixed v)
          (= "href" k) (str "#" (prefixed (subs v 1)))
          (re-matches url-ref v) (str "url(#" (prefixed (second (re-matches url-ref v))) ")")
          (and (painted k) (= "currentcolor" (.toLowerCase ^String (str/trim v) Locale/ROOT))) "currentColor"
          :else v)))

(defn- one-line
  "`v` with each tab, line feed and carriage return a space: what a drawing's numbers are
  separated by either way, and what keeps a symbol on one line."
  [^String v]
  (str/replace v #"[\t\n\r]" " "))

(defn- written [name [tag attrs children]]
  (let [as (apply str (for [[k v] (sort attrs)] (str " " k "=\"" (escaped (one-line (renamed name k v))) "\"")))]
    (if (seq children)
      (str "<" tag as ">" (apply str (map #(written name %) children)) "</" tag ">")
      (str "<" tag as "/>"))))

;; An exponent of four digits at most: BigDecimal refuses one past an int, with an exception
;; that would name neither the file nor the cause, and `bounded?` refuses anything near that.
(def ^:private number #"[+-]?(?:[0-9]+(?:\.[0-9]*)?|\.[0-9]+)(?:[eE][+-]?[0-9]{1,4})?")

(defn- bounded?
  "Whether `n` is below a billion either way and has nine decimals at most: a sprite writes
  a viewBox's numbers out in full, and `1e999999999` written out would be a billion digits."
  [^java.math.BigDecimal n]
  (and (< (.abs n) 1000000000M) (<= (.scale (.stripTrailingZeros n)) 9)))

(defn- view-box-numbers
  "The four numbers of `vb`, a viewBox, or nil unless it is four numbers, each `bounded?`,
  whose last two — its width and height — are above zero."
  [^String vb]
  (let [parts (remove str/blank? (str/split (str/trim vb) #"[\s,]+"))]
    (when (and (= 4 (count parts)) (every? #(re-matches number %) parts))
      (let [ns (mapv #(bigdec %) parts)]
        (when (and (every? bounded? ns) (every? pos? (subvec ns 2))) ns)))))

(defn- plain [^java.math.BigDecimal n]
  (.toPlainString (.stripTrailingZeros n)))

(defn- view-box
  "The viewBox of a file's root `attrs`, made from its width and height when it has none,
  written back as its four numbers in their plainest spelling — `1.` or `1e1` is a number
  here and may not be one to an engine's SVG parser — or the refusal naming `where`."
  [where attrs]
  (let [vb (or (get attrs "viewBox")
               (let [num #(when % (second (re-matches #"\s*([0-9]+(?:\.[0-9]+)?)(?:px)?\s*" %)))
                     w (num (get attrs "width")) h (num (get attrs "height"))]
                 (if (and w h)
                   (str "0 0 " w " " h)
                   (refuse where "has neither a viewBox nor a numeric width and height to make one from"))))]
    (if-let [ns (view-box-numbers vb)]
      (str/join " " (map plain ns))
      (refuse where (str "has a viewBox that is not four numbers below a billion, of nine decimals at most, with a width and a height above zero: \"" (one-line vb) "\"")))))

(defn symbol-of
  "What file `bytes`, `name` of `group`, becomes in its sprite — one line — or the refusal
  naming `where`: in a group of icons a `<symbol id=name>`, which a page draws with a
  `<use>`; in any other group an `<svg>` of its own, which the sprite places at an offset
  under a `<view id=name>`, for a page to draw with an `<img>` (see `sprite`)."
  [where group name ^bytes bytes]
  (let [[_ attrs children] (checked where group (parsed where bytes))
        icons? (icon-group? group)
        root (cond-> (-> (select-keys attrs root-attributes)
                         (assoc "viewBox" (view-box where attrs)))
               icons? (assoc "id" name)
               ;; SVG fills black by default: an icon whose file says nothing fills in the
               ;; text's colour instead, since an icon has no colour of its own.
               (and icons? (not (contains? attrs "fill"))) (assoc "fill" "currentColor")
               ;; A drawing of colours stands beside others in one image: drawn past its
               ;; viewBox it would paint inside its neighbour's view.
               (not icons?) (dissoc "overflow"))
        tag (if icons? "symbol" "svg")]
    (when (empty? children)
      (refuse where "draws nothing"))
    (str "<" tag (apply str (for [[k v] (sort root)]
                              (str " " k "=\"" (escaped (one-line (if (= "id" k) v (renamed name k v)))) "\"")))
         ">" (apply str (map #(written name %) children)) "</" tag ">")))

(defn- comment-safe
  "`text` as the body of an XML comment: a space for every character XML 1.0 has no place
  for — a licence's page break among them — and a space after every hyphen another
  follows, so no two meet, whatever run of them the text holds."
  [^String text]
  (-> (str/trim text) (str/replace not-xml-1-0 " ") (str/replace #"-(?=-)" "- ")))

(def ^:private max-stack-span
  "The most units a stack of views may span, across or down: declared, from a measurement
  (2026-12-20, WebKit 26.0 and Chromium 145) in which a drawing placed 20000001 units along was
  drawn exactly and one placed 40000001 along was drawn blank in both, with no error — the
  engines place it in single precision. Half the last span measured exact."
  10000000M)

(defn- size-of
  "The width and height of `drawing`, as its root's viewBox gives them."
  [drawing]
  (subvec (view-box-numbers (second (re-find #"^<svg[^>]* viewBox=\"([^\"]+)\"" drawing))) 2))

(defn- stacked
  "`drawings`, `[[name drawing] …]` of a group of colours, placed corner to corner down a
  diagonal one unit apart, each under the `<view>` that frames it and carries its
  `preserveAspectRatio`: an `<img>` of `<sprite>#<name>` draws that drawing alone, its own ids
  resolved inside the image. A view frames and does not clip, so an image of another shape
  shows the stack beside its view; down a diagonal no drawing shares a row or a column with
  another, and what shows there is empty. Measured 2026-12-20: a `<use>` of another file draws
  no gradient or pattern in WebKit and ignores a clip or a mask there, where an image of a view
  draws them all, in WebKit and Chromium; and in a row, an image wider than its drawing showed
  its neighbours in both."
  [drawings]
  (loop [[[n d] & more] drawings x 0M y 0M lines []]
    (if-not n
      [lines (when (seq lines) (str "0 0 " (plain (- x 1M)) " " (plain (- y 1M))))]
      (let [root (re-find #"^<svg[^>]*>" d)
            [w h] (size-of root)
            fit (second (re-find #" preserveAspectRatio=\"([^\"]+)\"" root))
            placed (str "<svg height=\"" (plain h) "\" width=\"" (plain w) "\" x=\"" (plain x) "\" y=\"" (plain y) "\"" (subs d 4))]
        (recur more (+ x w 1M) (+ y h 1M)
               (conj lines (str "<view id=\"" n "\"" (when fit (str " preserveAspectRatio=\"" fit "\""))
                                " viewBox=\"" (plain x) " " (plain y) " " (plain w) " " (plain h) "\"/>" placed)))))))

(defn sprite
  "The sprite of `group` — `{:symbols {name drawing} :licenses [text …]}` — with only the
  names of `kept` when given: an `<svg>` line, each licence as a comment, a line per drawing
  in name order, the closing tag. A group of icons is a `<symbol>` a line, for a `<use>`; any
  other group a `<view>` and its drawing a line, placed down a diagonal, for an `<img>`."
  ([group] (sprite group nil))
  ([{:keys [symbols licenses]} kept]
   (let [chosen (for [[n s] (sort-by key symbols) :when (or (nil? kept) (contains? kept n))] [n s])
         views? (some #(str/starts-with? (val %) "<svg") symbols)
         [lines box] (if views? (stacked chosen) [(map second chosen) nil])]
     (str "<svg xmlns=\"" svg-ns "\"" (when box (str " viewBox=\"" box "\"")) ">\n"
          (apply str (for [l licenses] (str "<!-- " (comment-safe l) " -->\n")))
          (apply str (for [line lines] (str line "\n")))
          "</svg>\n"))))

(defn names-in
  "The names of the drawings of `sprite-text`, a sprite this namespace wrote: its symbols'
  ids, or its views'."
  [sprite-text]
  ;; A licence is a comment, and its text may hold a line that reads like a drawing.
  (set (map second (re-seq #"(?m)^<(?:symbol|view)[^>]* id=\"([^\"]+)\"" (str/replace sprite-text #"(?s)<!--.*?-->" "")))))

;; --- finding the files ---------------------------------------------------------------

(defn- hidden?
  "Whether `rel` is, or lies under, a name that starts with a dot: a `.git` or an editor's
  file is never a drawing."
  [^String rel]
  (boolean (some #(str/starts-with? % ".") (str/split rel #"/"))))

(defn- read-all
  "The bytes `open` gives, read to the end within `max-file-bytes`, or the refusal naming
  `where` — a file that cannot be read among them."
  ^bytes [open where]
  (try
    (with-open [^InputStream in (open) out (ByteArrayOutputStream.)]
      (let [buf (byte-array 8192)]
        (loop [total 0]
          (let [n (.read in buf)]
            (if (neg? n)
              (.toByteArray out)
              (let [total (+ total n)]
                (when (> total max-file-bytes)
                  (refuse where (str "is more than the " max-file-bytes " bytes a file may be")))
                (.write out buf 0 n)
                (recur total)))))))
    (catch IOException e
      (refuse where (str "cannot be read: " (.getMessage e))))))

(defn- dir-files
  "`[relative bytes-fn where]` of every file under directory `dir`, hidden ones left
  unread. A symbolic link is refused: one that loops would make groups out of its own
  path."
  [^File dir where-prefix]
  (let [base (.toPath dir)]
    (try
     (with-open [paths (Files/walk base (make-array FileVisitOption 0))]
      (doall
        (for [^Path p (iterator-seq (.iterator paths))
              :let [rel (str/replace (str (.relativize base p)) File/separator "/")
                    where (str where-prefix rel)]
              :when (not (hidden? rel))
              :when (or (Files/isSymbolicLink p)
                        (Files/isRegularFile p (make-array LinkOption 0)))]
          (if (Files/isSymbolicLink p)
            (refuse where "is a symbolic link: svg/ holds its files themselves")
            [rel #(read-all (fn [] (io/input-stream (.toFile p))) where) where]))))
     ;; A directory that cannot be listed surfaces mid-walk, unchecked.
     (catch java.io.UncheckedIOException e
       (refuse where-prefix (str "cannot be listed: " (.getMessage (.getCause e)))))
     (catch IOException e
       (refuse where-prefix (str "cannot be listed: " (.getMessage e)))))))

(defn- jar-files
  "`[relative bytes where]` of every file of the jar `url` names under its entry, hidden
  ones left unread."
  [^URL url where-prefix]
  (try
    (let [^JarURLConnection conn (.openConnection url)]
      (.setUseCaches conn false)
      (with-open [^JarFile jar (.getJarFile conn)]
        (let [prefix (str (.getEntryName conn) (when-not (str/ends-with? (.getEntryName conn) "/") "/"))]
          (doall
            (for [^JarEntry e (enumeration-seq (.entries jar))
                  :let [n (.getName e)]
                  :when (and (str/starts-with? n prefix) (not (.isDirectory e)))
                  :let [rel (subs n (count prefix))]
                  :when (not (hidden? rel))]
              (let [where (str where-prefix rel)
                    bytes (read-all #(.getInputStream jar e) where)]
                [rel (constantly bytes) where]))))))
    (catch IOException e
      (refuse (str url) (str "cannot be read: " (.getMessage e))))))

(defn- root-files
  "`[relative bytes-fn where]` of every file under `<root>/svg/` on the classpath, wherever
  it is: a directory, or a jar."
  [^ClassLoader loader root]
  (let [dir (str root "/svg")
        urls (try (enumeration-seq (.getResources loader dir))
                  (catch IOException e (refuse dir (str "cannot be listed: " (.getMessage e)))))]
    (mapcat (fn [^URL url]
              (let [where (str/replace (str url "/") #"/+$" "/")]
                (case (.getProtocol url)
                  "file" (dir-files (io/file url) where)
                  "jar"  (jar-files url where)
                  (refuse (str url) "is where svg/ is, and the base reads svg/ only from a directory or a jar"))))
            urls)))

(defn groups
  "Every group under `svg/` of `roots` (`[{:path :root}]`, as the base serves them):
  `{group {:symbols {name symbol} :licenses [text …]}}`. Refuses a file that is not
  admitted, one name drawn differently in two places, a symbolic link, a file that cannot
  be read, and a file that is neither an `.svg`, a `LICENSE` nor hidden. Read through
  `loader`, the thread's context class loader unless given: a build names its classpath."
  ([roots] (groups roots (or (.getContextClassLoader (Thread/currentThread)) (clojure.lang.RT/baseLoader))))
  ([roots ^ClassLoader loader]
   (let [found (for [{:keys [root]} roots
                     [rel bytes-fn where] (root-files loader root)]
                 {:rel rel :bytes-fn bytes-fn :where where :file (last (str/split rel #"/"))})]
     (let [result
      (reduce
       (fn [acc {:keys [rel bytes-fn where file]}]
         (cond
           (= "LICENSE" file)
           (let [dirs (butlast (str/split rel #"/"))]
             (when (empty? dirs) (refuse where "is a LICENSE in no group"))
             (let [group (str/join "." dirs)
                   text (String. ^bytes (bytes-fn) StandardCharsets/UTF_8)]
               (update-in acc [group :licenses] #(if (some #{text} %) % (conj (vec %) text)))))

           (str/ends-with? file ".svg")
           (let [[group name] (located where rel)
                 bytes (bytes-fn)
                 symbol (symbol-of where group name bytes)]
             (if-let [[seen-where seen] (get-in acc [group ::seen name])]
               (if (= seen symbol)
                 acc
                 (refuse where (str "and " seen-where " are both " group "/" name ", with different drawings")))
               (-> acc
                   (assoc-in [group :symbols name] symbol)
                   (assoc-in [group ::seen name] [where symbol]))))

           :else (refuse where "is neither an .svg nor a LICENSE: svg/ holds drawings")))
       {} found)]
     ;; ::seen is bookkeeping; a group with no drawing — a LICENSE alone — is no group.
     (doseq [[g {:keys [symbols]}] result
             :when (and (seq symbols) (not (icon-group? g)))
             :let [sizes (map size-of (vals symbols))
                   span (- (max (reduce + (map #(inc (first %)) sizes)) (reduce + (map #(inc (second %)) sizes))) 1M)]
             :when (> span max-stack-span)]
       (refuse (str "group " g) (str "spans " (.toPlainString (.stripTrailingZeros ^BigDecimal span)) " units corner to corner, more than the "
                                     max-stack-span " an engine draws a drawing exactly within: give its largest drawings a smaller viewBox")))
     (into {} (for [[g v] result :when (seq (:symbols v))] [g (dissoc v ::seen)]))))))
