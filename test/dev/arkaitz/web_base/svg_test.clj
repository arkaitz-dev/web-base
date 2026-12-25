(ns dev.arkaitz.web-base.svg-test
  "SVG by directory (since 0.33.0): files under `svg/<group>/` of an asset root, admitted only
  as drawing, a group's sprite at `/wb/svg/<group>.svg`, `wb/svg-href`. Every expected symbol
  and sprite below is written by hand, never produced by the code under test. Fixtures live
  in temporary directories and jars on a class loader of their own, installed around each
  use, so no other test serves them."
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.java.shell :as shell]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [dev.arkaitz.web-base :as wb]
            [dev.arkaitz.web-base.assets :as assets]
            [dev.arkaitz.web-base.optimise :as optimise]
            [dev.arkaitz.web-base.shell :as wshell]
            [dev.arkaitz.web-base.svg :as svg]
            [ring.middleware.session.memory :as memory]
            [ring.mock.request :as mock])
  (:import [clojure.lang ExceptionInfo]
           [java.io ByteArrayInputStream File FileOutputStream]
           [java.net URL URLClassLoader]
           [java.nio.file Files LinkOption]
           [java.nio.file.attribute PosixFilePermissions]
           [java.security MessageDigest]
           [java.util Arrays Base64 HexFormat]
           [java.nio.file.attribute FileAttribute PosixFilePermission]
           [java.util.jar JarEntry JarOutputStream]
           [javax.xml.parsers DocumentBuilderFactory]))

;; --- fixtures ----------------------------------------------------------------------------

(defn- temp-dir ^File []
  (.toFile (Files/createTempDirectory "svgfx" (make-array FileAttribute 0))))

(defn- dir-root
  "A directory holding `files` (`{relative text}`)."
  ^File [files]
  (let [d (temp-dir)]
    (doseq [[rel text] files]
      (let [f (io/file d rel)]
        (io/make-parents f)
        (spit f text :encoding "UTF-8")))
    d))

(defn- jar-root
  "A jar holding `files`, with an entry for every directory when `dirs?`, as tools.build
  writes one."
  ^File [files dirs?]
  (let [jar (File/createTempFile "svgfx" ".jar")]
    (with-open [out (JarOutputStream. (FileOutputStream. jar))]
      (when dirs?
        (doseq [d (sort (distinct (for [rel (keys files)
                                        n (range 1 (count (str/split rel #"/")))]
                                    (str (str/join "/" (take n (str/split rel #"/"))) "/"))))]
          (.putNextEntry out (JarEntry. ^String d))
          (.closeEntry out)))
      (doseq [[rel ^String text] files]
        (.putNextEntry out (JarEntry. ^String rel))
        (.write out (.getBytes text "UTF-8"))
        (.closeEntry out)))
    jar))

(defn- with-loader
  "`(f)` with `roots` (directories and jars) on the context class loader, restored after."
  [roots f]
  (let [t (Thread/currentThread)
        before (.getContextClassLoader t)]
    (.setContextClassLoader t (URLClassLoader. (into-array URL (map #(.toURL (.toURI ^File %)) roots)) before))
    (try (f) (finally (.setContextClassLoader t before)))))

(defn- refusal
  "The message of the refusal `(f)` throws, or ::admitted."
  [f]
  (try (f) ::admitted (catch ExceptionInfo e (ex-message e))))

(defn- doc [& body]
  (str "<svg xmlns=\"http://www.w3.org/2000/svg\" viewBox=\"0 0 10 10\">" (apply str body) "</svg>"))

(defn- sym [group ^String xml]
  (svg/symbol-of "W" group "n" (.getBytes xml "UTF-8")))

(defn- well-formed?
  "Whether `text` parses as XML, by the JDK's DOM parser — not the reader under test."
  [^String text]
  (try (.parse (.newDocumentBuilder (DocumentBuilderFactory/newInstance)) (ByteArrayInputStream. (.getBytes text "UTF-8")))
       true
       (catch Exception _ false)))

;; --- what a file may be ------------------------------------------------------------------

(def ^:private path "<path d=\"M0 0h1\"/>")

(def ^:private refused-everywhere
  "`[label xml cause]`: each the admitted file with one thing changed, refused in any group."
  [["a <script>"           (doc path "<script>x()</script>")                  "draws with a <script>, which is not admitted"]
   ["a <foreignObject>"    (doc path "<foreignObject/>")                      "draws with a <foreignObject>, which is not admitted"]
   ["a <style>"            (doc path "<style>path{fill:red}</style>")         "draws with a <style>: its colours belong in presentation attributes"]
   ["an <image>"           (doc path "<image href=\"#a\"/>")                  "draws with a <image>, which is not admitted"]
   ["an <animate>"         (doc path "<animate/>")                            "draws with a <animate>, which is not admitted"]
   ["an <a>"               (doc "<a>" path "</a>")                            "draws with a <a>, which is not admitted"]
   ["a style attribute"    (doc "<path d=\"M0 0\" style=\"fill:red\"/>")      "gives a style attribute"]
   ["onclick"              (doc "<path d=\"M0 0\" onclick=\"x()\"/>")         "gives an event attribute: onclick"]
   ["ONLOAD in capitals"   (doc "<path d=\"M0 0\" ONLOAD=\"x()\"/>")          "gives an event attribute: ONLOAD"]
   ["xml:base"             (doc "<path d=\"M0 0\" xml:base=\"http://x/\"/>")  "gives xml:base"]
   ["an unknown attribute" (doc "<path d=\"M0 0\" filter=\"none\"/>")         "gives an attribute a drawing here is not made of: filter"]
   ["a DOCTYPE"            (str "<!DOCTYPE svg PUBLIC \"-//W3C//DTD SVG 1.1//EN\" \"http://www.w3.org/Graphics/SVG/1.1/DTD/svg11.dtd\">" (doc path))
                           "declares a DOCTYPE, which is never read"]
   ["an external entity"   (str "<!DOCTYPE svg [<!ENTITY x SYSTEM \"file:///etc/passwd\">]>" (doc "<path d=\"&x;\"/>"))
                           "declares a DOCTYPE, which is never read"]
   ["an undeclared entity" (doc "<path d=\"M0 0\"/>&nope;")                   "refers to an entity"]
   ["XML 1.1's control character" (str "<?xml version=\"1.1\"?>" (doc "<path d=\"M0 0&#x1;\"/>")) "gives <path> d a character XML 1.0 has no place for"]
   ["a quotation mark"     (doc "<path d=\"M0 0\" fill=\"url('#a')\"/>")    "gives <path> fill a quotation mark"]
   ["a backslash"          (doc "<path d=\"M0 0\" fill=\"\\75rl(http://x/#p)\"/>") "a backslash, which a stylesheet reads as an escape"]
   ["text"                 (doc path "hello")                                 "has text inside <svg>: \"hello\""]
   ["character data"       (doc path "<![CDATA[x]]>")                         "has text inside <svg>: \"x\""]
   ["a root not <svg>"     "<g xmlns=\"http://www.w3.org/2000/svg\"><path d=\"M0 0\"/></g>" "is not an <svg> in the SVG namespace"]
   ["another namespace"    "<svg xmlns=\"urn:other\" viewBox=\"0 0 1 1\"><path d=\"M0 0\"/></svg>" "is not an <svg> in the SVG namespace"]
   ["no viewBox"           "<svg xmlns=\"http://www.w3.org/2000/svg\" width=\"100%\" height=\"10\"><path d=\"M0 0\"/></svg>"
                           "has neither a viewBox nor a numeric width and height to make one from"]
   ["nothing drawn"        (doc "<title>t</title>")                           "draws nothing"]
   ["a viewBox zero wide"  (str "<svg xmlns=\"http://www.w3.org/2000/svg\" viewBox=\"0 0 0 10\">" path "</svg>") "has a viewBox that is not four numbers below a billion"]
   ["a viewBox below zero" (str "<svg xmlns=\"http://www.w3.org/2000/svg\" viewBox=\"0 0 10 -1\">" path "</svg>") "has a viewBox that is not four numbers below a billion"]
   ["a viewBox of three"   (str "<svg xmlns=\"http://www.w3.org/2000/svg\" viewBox=\"0 0 10\">" path "</svg>") "has a viewBox that is not four numbers below a billion"]
   ["a viewBox of words"   (str "<svg xmlns=\"http://www.w3.org/2000/svg\" viewBox=\"0 0 ten 10\">" path "</svg>") "has a viewBox that is not four numbers below a billion"]
   ["a viewBox of a billion" (str "<svg xmlns=\"http://www.w3.org/2000/svg\" viewBox=\"0 0 1e9 1\">" path "</svg>") "has a viewBox that is not four numbers below a billion"]
   ["an origin of a billion" (str "<svg xmlns=\"http://www.w3.org/2000/svg\" viewBox=\"-1e9 0 1 1\">" path "</svg>") "has a viewBox that is not four numbers below a billion"]
   ["a viewBox of five"    (str "<svg xmlns=\"http://www.w3.org/2000/svg\" viewBox=\"0 0 10 10 5\">" path "</svg>") "has a viewBox that is not four numbers below a billion"]
   ["a viewBox with a unit" (str "<svg xmlns=\"http://www.w3.org/2000/svg\" viewBox=\"0 0 10px 10\">" path "</svg>") "has a viewBox that is not four numbers below a billion"]
   ["an exponent past an int" (str "<svg xmlns=\"http://www.w3.org/2000/svg\" viewBox=\"0 0 1e99999999999 1\">" path "</svg>") "has a viewBox that is not four numbers below a billion"]
   ["a negative exponent past an int" (str "<svg xmlns=\"http://www.w3.org/2000/svg\" viewBox=\"0 0 1e-99999999999 1\">" path "</svg>") "has a viewBox that is not four numbers below a billion"]
   ["a viewBox of ten decimals" (str "<svg xmlns=\"http://www.w3.org/2000/svg\" viewBox=\"0 0 1.0000000001 1\">" path "</svg>") "has a viewBox that is not four numbers below a billion, of nine decimals at most"]
   ["an element after it"  (str (doc path) "<script/>")                      "is not well-formed XML"]
   ["not well-formed"      (doc "<path d=\"M0 0\">")                          "is not well-formed XML"]
   ["too deep"             (doc (apply str (repeat 32 "<g>")) path (apply str (repeat 32 "</g>"))) "nests deeper than 32 elements"]])

(def ^:private refused-outside-icons
  "`[label xml cause]` refused in a group of colours: references that leave the file."
  [["href and xlink:href"  (doc "<defs><rect id=\"r\" width=\"1\" height=\"1\"/></defs><use xmlns:xlink=\"http://www.w3.org/1999/xlink\" href=\"#r\" xlink:href=\"#r\"/>")
                           "gives <use> href twice"]
   ["an href to a file"    (doc "<use href=\"other.svg#x\"/>")                "gives <use> an href outside the file: \"other.svg#x\""]
   ["an href to a site"    (doc "<use href=\"http://evil.test/x.svg#a\"/>")   "gives <use> an href outside the file"]
   ["url() to a site"      (doc "<path d=\"M0 0\" fill=\"url(http://evil.test/#a)\"/>") "gives <path> fill a url other than url(#id)"]
   ["URL() in capitals"    (doc "<defs><linearGradient id=\"a\"/></defs><path d=\"M0 0\" fill=\"URL(#a)\"/>") "gives <path> fill a url other than url(#id)"]
   ["url() and a fallback" (doc "<defs><linearGradient id=\"a\"/></defs><path d=\"M0 0\" fill=\"url(#a) red\"/>") "gives <path> fill a url other than url(#id)"]
   ["a mask that is an image" (doc "<path d=\"M0 0\" mask=\"linear-gradient(red,blue)\"/>") "gives <path> mask \"linear-gradient(red,blue)\": it is none or url(#id)"]
   ["a <use> of a <use>"   (doc "<defs><g id=\"a\">" path "</g><g id=\"b\"><use href=\"#a\"/><use href=\"#a\"/></g></defs><use href=\"#b\"/>")
                           "repeats #b, which repeats a drawing in turn"]
   ["a mask of a mask"     (doc "<defs><mask id=\"m1\">" path "</mask><mask id=\"m2\"><rect width=\"1\" height=\"1\" mask=\"url(#m1)\"/></mask></defs>"
                                "<rect width=\"1\" height=\"1\" mask=\"url(#m2)\"/>")
                           "repeats #m2, which repeats a drawing in turn"]
   ["a pattern of a <use>" (doc "<defs><g id=\"a\">" path "</g><pattern id=\"p\" width=\"1\" height=\"1\"><use href=\"#a\"/></pattern></defs>"
                                "<rect width=\"1\" height=\"1\" fill=\"url(#p)\"/>")
                           "repeats #p, which repeats a drawing in turn"]
   ["a clip on the root"   (str "<svg xmlns=\"http://www.w3.org/2000/svg\" viewBox=\"0 0 1 1\" clip-path=\"url(#c)\"><defs><clipPath id=\"c\"><rect width=\"1\" height=\"1\"/></clipPath></defs>" path "</svg>")
                           "gives its <svg> clip-path, which its symbol does not carry: put it on a <g>"]
   ["an id not defined"    (doc "<path d=\"M0 0\" fill=\"url(#nope)\"/>")     "refers to #nope, which it does not define"]
   ["an id twice"          (doc "<defs><rect id=\"a\"/><rect id=\"a\"/></defs>" path) "gives id \"a\" twice"]
   ["an id of no id's shape" (doc "<defs><rect id=\"1a\"/></defs>" path)       "gives an id that is not an id's shape: \"1a\""]])

(def ^:private refused-in-icons
  "`[label xml cause]` a group of colours admits and a group of icons refuses."
  [["a black fill"         (doc "<path d=\"M0 0\" fill=\"#000\"/>")           "is an icon and gives fill=\"#000\": an icon has no colour of its own"]
   ["a red stroke"         (doc "<path d=\"M0 0\" stroke=\"red\"/>")          "is an icon and gives stroke=\"red\""]
   ["a color"              (doc "<path d=\"M0 0\" color=\"blue\"/>")          "is an icon and gives color=\"blue\""]
   ["a colour on the root" "<svg xmlns=\"http://www.w3.org/2000/svg\" viewBox=\"0 0 1 1\" fill=\"#fff\"><path d=\"M0 0\"/></svg>"
                           "is an icon and gives fill=\"#fff\""]
   ["a gradient"           (doc "<defs><linearGradient id=\"a\"><stop offset=\"0\" stop-color=\"#f00\"/></linearGradient></defs><path d=\"M0 0\" fill=\"url(#a)\"/>")
                           "is an icon and draws with a <defs>: an icon draws with shapes alone"]
   ["a <use>"              (doc "<g id=\"a\">" path "</g><use href=\"#a\"/>")  "is an icon and draws with a <use>"]
   ["a bare <defs>"        (doc "<defs><path d=\"M0 0\"/></defs>")            "is an icon and draws with a <defs>"]
   ["a bare <clipPath>"    (doc path "<clipPath><rect/></clipPath>")          "is an icon and draws with a <clipPath>"]
   ["a reference"          (doc "<g id=\"a\">" path "</g><path d=\"M0 0\" clip-path=\"url(#a)\"/>") "is an icon and refers to #a"]])

(deftest a-file-that-is-not-drawing-is-refused-naming-the-file-and-the-cause
  (testing "witnesses: the file every row changes is admitted in both kinds of group, and so are the limits"
    (is (not= ::admitted (refusal #(sym "flags" "<svg"))) "witness: the reader refuses at all")
    (is (str/starts-with? (sym "flags" (doc path)) "<svg") "the plain file is admitted in a group of colours")
    (is (str/starts-with? (sym "icons" (doc path)) "<symbol") "and in a group of icons")
    (is (str/starts-with? (sym "flags" (doc (apply str (repeat 31 "<g>")) path (apply str (repeat 31 "</g>")))) "<svg")
        "a drawing 32 elements deep is admitted")
    (let [base (doc path)
          pad  (- svg/max-file-bytes (count (.getBytes ^String base "UTF-8")) (count "<!---->"))
          exact (str "<!--" (apply str (repeat pad "x")) "-->" base)]
      (is (= svg/max-file-bytes (count (.getBytes ^String exact "UTF-8"))) "witness: the padded file is exactly the limit")
      (is (str/starts-with? (sym "flags" exact) "<svg") "a file of exactly the limit is admitted")
      (is (= "web-base svg: W is 1048577 bytes, more than the 1048576 a file may be" (refusal #(sym "flags" (str " " exact))))
          "and one byte more is refused"))
    (doseq [vb ["0,0,1e2,.5" "0 0 1e-0002 1E0008" "-1 -2 999999999 1" "0 0 1.000000001 1" " 0  0\t3 2 "]]
      (is (str/starts-with? (sym "flags" (str "<svg xmlns=\"http://www.w3.org/2000/svg\" viewBox=\"" vb "\">" path "</svg>")) "<svg")
          (str "viewBox " (pr-str vb) ", commas, exponents, a sign, nine decimals and just under a billion, is admitted")))
    (is (= ["<svg viewBox=\"0 0 1 1\"><path d=\"M0 0h1\"/></svg>" "<symbol fill=\"currentColor\" id=\"n\" viewBox=\"-5 0.5 100 2\"><path d=\"M0 0h1\"/></symbol>"]
           [(sym "flags" (str "<svg xmlns=\"http://www.w3.org/2000/svg\" viewBox=\"-0 0e-9 1. 1.e0\">" path "</svg>"))
            (sym "icons" (str "<svg xmlns=\"http://www.w3.org/2000/svg\" viewBox=\" -5.0,+.50 1E2\t2.000 \">" path "</svg>"))])
        "a viewBox is written back in the plainest spelling of its numbers, which every engine reads, in either kind of group")
    (is (str/starts-with? (sym "flags" (doc "<defs><linearGradient id=\"a\"><stop offset=\"0\" stop-color=\"#f00\"/></linearGradient></defs><path d=\"M0 0\" fill=\"url(#a)\"/>")) "<svg")
        "a group of colours admits a gradient by an id of its own"))
  (doseq [[label xml cause] refused-everywhere
          group ["flags" "icons.lucide"]]
    (let [got (refusal #(sym group xml))]
      (is (and (str/starts-with? (str got) "web-base svg: W ") (str/includes? (str got) cause))
          (str group ", " label ": refused for " (pr-str cause) ", got " (pr-str got)))))
  (doseq [[label xml cause] refused-outside-icons]
    (let [got (refusal #(sym "flags" xml))]
      (is (str/includes? (str got) cause) (str "flags, " label ": refused for " (pr-str cause) ", got " (pr-str got)))))
  (doseq [[label xml cause] refused-in-icons]
    (is (= ::admitted (refusal #(sym "flags" xml))) (str "witness: flags, " label ": a group of colours admits the row, so the icon rule alone refuses it"))
    (let [got (refusal #(sym "icons" xml))]
      (is (str/includes? (str got) cause) (str "icons, " label ": refused for " (pr-str cause) ", got " (pr-str got)))))
  (is (= :wb/svg (some-> (try (sym "flags" (doc "<script/>")) nil (catch ExceptionInfo e e)) ex-data keys first))
      "a refusal carries :wb/svg"))

;; --- what a symbol is --------------------------------------------------------------------

(def ^:private colours-file
  (str "<svg xmlns=\"http://www.w3.org/2000/svg\" xmlns:xlink=\"http://www.w3.org/1999/xlink\" xmlns:x=\"urn:x\""
       " id=\"root\" class=\"c\" width=\"24px\" height=\"24\" x:foo=\"1\">\n"
       "  <title>Flag</title><metadata><x:m/></metadata><x:thing/>\n"
       "  <defs><linearGradient id=\"g\"><stop offset=\"0\" stop-color=\"#f00\"/></linearGradient>"
       "<clipPath id=\"c\"><rect width=\"5\" height=\"5\"/></clipPath><rect id=\"r\" width=\"1\" height=\"1\"/></defs>\n"
       "  <rect width=\"24\" height=\"24\" fill=\"url(#g)\" clip-path=\"url( #c )\" data-x=\"1\"/>\n"
       "  <use href=\"#r\"/><use xlink:href=\"#r\" fill=\"CURRENTCOLOR\"/>\n"
       "  <path d=\"M0 0&#10;L1 1&#13;L2 2&#9;Z\" fill=\"#a&amp;&lt;&gt;\"/>\n"
       "</svg>\n"))

(deftest ids-are-rewritten-with-every-reference-notes-are-dropped-and-a-symbol-is-one-line
  (is (every? #(str/includes? colours-file %) ["id=\"g\"" "url(#g)" "url( #c )" "href=\"#r\"" "xlink:href=\"#r\"" "&#10;" "&#13;" "&#9;"])
      "witness: the file has an id of each kind and every form of reference, and a line feed, a return and a tab in a value")
  (is (= (str "<svg viewBox=\"0 0 24 24\">"
              "<defs><linearGradient id=\"n--g\"><stop offset=\"0\" stop-color=\"#f00\"/></linearGradient>"
              "<clipPath id=\"n--c\"><rect height=\"5\" width=\"5\"/></clipPath><rect height=\"1\" id=\"n--r\" width=\"1\"/></defs>"
              "<rect clip-path=\"url(#n--c)\" fill=\"url(#n--g)\" height=\"24\" width=\"24\"/>"
              "<use href=\"#n--r\"/><use fill=\"currentColor\" href=\"#n--r\"/>"
              "<path d=\"M0 0 L1 1 L2 2 Z\" fill=\"#a&amp;&lt;&gt;\"/>"
              "</svg>")
         (sym "flags" colours-file))
      "a drawing of colours is an <svg> of its own, named by the view its sprite gives it; every id is n--id, every reference follows it, the notes, the class, data and other namespaces are gone, attributes sorted and escaped, the value's line feed, return and tab each a space")
  (let [m (svg/symbol-of "W" "flags" "m" (.getBytes ^String colours-file "UTF-8"))]
    (is (every? #(str/includes? m %) ["id=\"m--g\"" "url(#m--g)" "href=\"#m--r\""]) "another name, another prefix"))
  (is (= (str "<symbol fill=\"none\" id=\"x\" stroke=\"currentColor\" stroke-linecap=\"round\" stroke-linejoin=\"round\""
              " stroke-width=\"2\" viewBox=\"0 0 24 24\"><path d=\"M18 6 6 18\"/><path d=\"m6 6 12 12\"/></symbol>")
         (svg/symbol-of "W" "icons.lucide" "x"
                        (.getBytes (str "<!-- @license lucide-static v1.91.0 - ISC -->\n<svg\n  class=\"lucide lucide-x\"\n"
                                        "  xmlns=\"http://www.w3.org/2000/svg\"\n  width=\"24\"\n  height=\"24\"\n  viewBox=\"0 0 24 24\"\n"
                                        "  fill=\"none\"\n  stroke=\"currentColor\"\n  stroke-width=\"2\"\n  stroke-linecap=\"round\"\n"
                                        "  stroke-linejoin=\"round\"\n>\n  <path d=\"M18 6 6 18\" />\n  <path d=\"m6 6 12 12\" />\n</svg>\n")
                                   "UTF-8")))
      "a Lucide file as Lucide ships it: its root's paint is the symbol's")
  (is (= "<symbol fill=\"currentColor\" id=\"n\" viewBox=\"0 0 10 10\"><path d=\"M0 0h1\"/></symbol>" (sym "icons" (doc path)))
      "an icon that names no fill fills in the text's colour, not SVG's black")
  (is (= "<svg viewBox=\"0 0 10 10\"><path d=\"M0 0h1\"/></svg>" (sym "flags" (doc path)))
      "while a drawing of colours keeps SVG's own default"))

(def ^:private lucide-root
  "What every Lucide icon's root becomes, before its name and its shapes."
  " stroke=\"currentColor\" stroke-linecap=\"round\" stroke-linejoin=\"round\" stroke-width=\"2\" viewBox=\"0 0 24 24\">")

(def ^:private lucide-shapes
  "The shapes of the icons uikit-base draws, as lucide-static 1.91.0 ships them (sha512
  pinned in uikit-base's build/icons.edn), written here by hand from the files."
  {"chevron-left"   "<path d=\"m15 18-6-6 6-6\"/>"
   "chevron-right"  "<path d=\"m9 18 6-6-6-6\"/>"
   "circle-check"   "<circle cx=\"12\" cy=\"12\" r=\"10\"/><path d=\"m16 9-5.5 5.5L8 12\"/>"
   "circle-x"       "<circle cx=\"12\" cy=\"12\" r=\"10\"/><path d=\"m15 9-6 6\"/><path d=\"m9 9 6 6\"/>"
   "info"           "<circle cx=\"12\" cy=\"12\" r=\"10\"/><path d=\"M12 16v-4\"/><path d=\"M12 8h.01\"/>"
   "menu"           "<path d=\"M4 5h16\"/><path d=\"M4 12h16\"/><path d=\"M4 19h16\"/>"
   "star"           (str "<path d=\"M11.525 2.295a.53.53 0 0 1 .95 0l2.31 4.679a2.12 2.12 0 0 0 1.595 1.16l5.166.756a.53.53 0 0 1 "
                         ".294.904l-3.736 3.638a2.12 2.12 0 0 0-.611 1.878l.882 5.14a.53.53 0 0 1-.771.56l-4.618-2.428a2.12 2.12 0 0 "
                         "0-1.973 0L6.396 21.01a.53.53 0 0 1-.77-.56l.881-5.139a2.12 2.12 0 0 0-.611-1.879L2.16 9.795a.53.53 0 0 1 "
                         ".294-.906l5.165-.755a2.12 2.12 0 0 0 1.597-1.16z\"/>")
   "triangle-alert" "<path d=\"m21.73 18-8-14a2 2 0 0 0-3.48 0l-8 14A2 2 0 0 0 4 21h16a2 2 0 0 0 1.73-3\"/><path d=\"M12 9v4\"/><path d=\"M12 17h.01\"/>"
   "x"              "<path d=\"M18 6 6 18\"/><path d=\"m6 6 12 12\"/>"})

(def ^:private rich-file
  "A drawing of colours as an editor exports one: every element and the attributes beside
  the ones above that real flags and illustrations use, and the root's notes."
  (str "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n"
       "<svg xmlns=\"http://www.w3.org/2000/svg\" version=\"1.1\" xml:space=\"preserve\" role=\"img\" aria-label=\"A flag\""
       " focusable=\"false\" overflow=\"visible\" viewBox=\"0 0 30 20\" preserveAspectRatio=\"xMidYMid\" fill-rule=\"evenodd\">"
       "<defs><radialGradient id=\"r\" cx=\"5\" cy=\"5\" r=\"5\" gradientUnits=\"userSpaceOnUse\"><stop offset=\"1\" stop-color=\"#00f\" stop-opacity=\".5\"/></radialGradient>"
       "<pattern id=\"p\" width=\"2\" height=\"2\" patternUnits=\"userSpaceOnUse\"><rect width=\"1\" height=\"1\" fill=\"#000\"/></pattern>"
       "<mask id=\"m\"><rect width=\"30\" height=\"20\" fill=\"#fff\"/></mask></defs>"
       "<g transform=\"translate(1 1)\" mask=\"url(#m)\" aria-hidden=\"true\">"
       "<circle cx=\"5\" cy=\"5\" r=\"4\" fill=\"url(#r)\"/><ellipse cx=\"15\" cy=\"5\" rx=\"3\" ry=\"2\" fill-opacity=\".8\"/>"
       "<line x1=\"0\" y1=\"10\" x2=\"30\" y2=\"10\" stroke=\"#c60b1e\"/><polyline points=\"0,0 1,1\" fill=\"none\" stroke=\"#000\"/>"
       "<polygon points=\"0,0 2,0 1,2\" fill=\"url(#p)\" clip-path=\"none\"/></g></svg>"))

(deftest real-drawings-are-admitted-as-they-ship
  (doseq [[name shapes] lucide-shapes
          :let [file (io/resource (str "dev/arkaitz/web_base/svg-fixtures/lucide/" name ".svg"))]]
    (is (some? file) (str "witness: the fixture " name ".svg is on the classpath"))
    (is (= (str "<symbol fill=\"none\" id=\"" name "\"" lucide-root shapes "</symbol>")
           (svg/symbol-of "W" "icons.lucide" name (.readAllBytes (io/input-stream file))))
        (str name ": the Lucide icon is admitted as an icon, its root's paint kept and its shapes as they are")))
  (is (= (str "<svg fill-rule=\"evenodd\" preserveAspectRatio=\"xMidYMid\" viewBox=\"0 0 30 20\">"
              "<defs><radialGradient cx=\"5\" cy=\"5\" gradientUnits=\"userSpaceOnUse\" id=\"n--r\" r=\"5\"><stop offset=\"1\" stop-color=\"#00f\" stop-opacity=\".5\"/></radialGradient>"
              "<pattern height=\"2\" id=\"n--p\" patternUnits=\"userSpaceOnUse\" width=\"2\"><rect fill=\"#000\" height=\"1\" width=\"1\"/></pattern>"
              "<mask id=\"n--m\"><rect fill=\"#fff\" height=\"20\" width=\"30\"/></mask></defs>"
              "<g mask=\"url(#n--m)\" transform=\"translate(1 1)\">"
              "<circle cx=\"5\" cy=\"5\" fill=\"url(#n--r)\" r=\"4\"/><ellipse cx=\"15\" cy=\"5\" fill-opacity=\".8\" rx=\"3\" ry=\"2\"/>"
              "<line stroke=\"#c60b1e\" x1=\"0\" x2=\"30\" y1=\"10\" y2=\"10\"/><polyline fill=\"none\" points=\"0,0 1,1\" stroke=\"#000\"/>"
              "<polygon clip-path=\"none\" fill=\"url(#n--p)\" points=\"0,0 2,0 1,2\"/></g></svg>")
         (sym "flags" rich-file))
      "an editor's drawing of colours is admitted whole: its notes and what it means dropped, its root's paint kept, its overflow dropped so it never paints past its view")
  (is (str/starts-with? (sym "flags" (doc "<defs><g id=\"a\">" path "</g></defs><use href=\"#a\"/><use href=\"#a\"/>")) "<svg")
      "a <use> of what repeats nothing is admitted, as often as a drawing wants")
  (is (str/starts-with? (sym "flags" (doc "<defs><linearGradient id=\"g\"/><mask id=\"m\"><rect width=\"1\" height=\"1\" fill=\"url(#g)\"/></mask></defs>"
                                         "<rect width=\"1\" height=\"1\" mask=\"url(#m)\"/>")) "<svg")
      "and a mask painted with a gradient, which holds nothing to repeat")
  (is (= "<svg clip-rule=\"evenodd\" fill-rule=\"evenodd\" viewBox=\"0 0 10 10\"><path d=\"M0 0h1\"/></svg>"
         (sym "flags" "<svg xmlns=\"http://www.w3.org/2000/svg\" viewBox=\"0 0 10 10\" fill-rule=\"evenodd\" clip-rule=\"evenodd\"><path d=\"M0 0h1\"/></svg>"))
      "a root's clip-rule is its symbol's, as its fill-rule"))

;; --- a group of colours is a stack of views -------------------------------------------

(deftest a-group-of-colours-is-a-stack-of-views-one-unit-apart-each-framing-its-drawing
  (let [drawn #(svg/symbol-of "W" "scenes" %1 (.getBytes ^String %2 "UTF-8"))
        group {:symbols {"c" (drawn "c" "<svg xmlns=\"http://www.w3.org/2000/svg\" width=\"2.5\" height=\"4\" preserveAspectRatio=\"none\"><rect width=\"1\" height=\"1\" fill=\"#00f\"/></svg>")
                         "a" (drawn "a" "<svg xmlns=\"http://www.w3.org/2000/svg\" viewBox=\"0 0 3 2\"><rect width=\"3\" height=\"2\" fill=\"#f00\"/></svg>")
                         "b" (drawn "b" (str "<svg xmlns=\"http://www.w3.org/2000/svg\" viewBox=\"-5 -5 10 10\" overflow=\"visible\">"
                                             "<defs><linearGradient id=\"g\"><stop offset=\"0\" stop-color=\"#0f0\"/></linearGradient></defs>"
                                             "<circle r=\"5\" fill=\"url(#g)\"/></svg>"))}
               :licenses ["CC0\n<view id=\"ghost\" viewBox=\"0 0 1 1\"/>"]}
        a "<svg viewBox=\"0 0 3 2\"><rect fill=\"#f00\" height=\"2\" width=\"3\"/></svg>"
        stack (svg/sprite group)]
    (is (= a (get-in group [:symbols "a"])) "witness: a drawing of colours is an <svg> of its own, with no name and no place yet")
    (is (= (str "<svg xmlns=\"http://www.w3.org/2000/svg\" viewBox=\"0 0 17.5 18\">\n"
                "<!-- CC0\n<view id=\"ghost\" viewBox=\"0 0 1 1\"/> -->\n"
                "<view id=\"a\" viewBox=\"0 0 3 2\"/><svg height=\"2\" width=\"3\" x=\"0\" y=\"0\" viewBox=\"0 0 3 2\"><rect fill=\"#f00\" height=\"2\" width=\"3\"/></svg>\n"
                "<view id=\"b\" viewBox=\"4 3 10 10\"/><svg height=\"10\" width=\"10\" x=\"4\" y=\"3\" viewBox=\"-5 -5 10 10\">"
                "<defs><linearGradient id=\"b--g\"><stop offset=\"0\" stop-color=\"#0f0\"/></linearGradient></defs><circle fill=\"url(#b--g)\" r=\"5\"/></svg>\n"
                "<view id=\"c\" preserveAspectRatio=\"none\" viewBox=\"15 14 2.5 4\"/><svg height=\"4\" width=\"2.5\" x=\"15\" y=\"14\" preserveAspectRatio=\"none\" viewBox=\"0 0 2.5 4\"><rect fill=\"#00f\" height=\"1\" width=\"1\"/></svg>\n"
                "</svg>\n")
           stack)
        (str "in name order, each drawing where the ones before it end plus one, across and down, as wide and tall as its viewBox, "
             "its own viewBox kept whatever its origin; its view frames exactly that place and carries its fit; the whole as wide "
             "and as tall as the diagonal"))
    (is (well-formed? stack) "and it is XML, as a browser must read it")
    (is (= #{"a" "b" "c"} (svg/names-in stack)) "its names read back from its views, never from a line of its licence")
    (is (= (str "<svg xmlns=\"http://www.w3.org/2000/svg\" viewBox=\"0 0 6.5 7\">\n<!-- CC0\n<view id=\"ghost\" viewBox=\"0 0 1 1\"/> -->\n"
                "<view id=\"a\" viewBox=\"0 0 3 2\"/><svg height=\"2\" width=\"3\" x=\"0\" y=\"0\" viewBox=\"0 0 3 2\"><rect fill=\"#f00\" height=\"2\" width=\"3\"/></svg>\n"
                "<view id=\"c\" preserveAspectRatio=\"none\" viewBox=\"4 3 2.5 4\"/><svg height=\"4\" width=\"2.5\" x=\"4\" y=\"3\" preserveAspectRatio=\"none\" viewBox=\"0 0 2.5 4\"><rect fill=\"#00f\" height=\"1\" width=\"1\"/></svg>\n"
                "</svg>\n")
           (svg/sprite group #{"a" "c"}))
        "a cut stacks only what it keeps, closing the gap the drawing left out leaves")
    (is (= #{"a" "c"} (svg/names-in (svg/sprite group #{"a" "c"}))) "and reads back as what it kept")
    (is (= "<svg xmlns=\"http://www.w3.org/2000/svg\">\n<!-- CC0\n<view id=\"ghost\" viewBox=\"0 0 1 1\"/> -->\n</svg>\n" (svg/sprite group #{})) "a cut of nothing is an empty sprite")
    (is (= #{} (svg/names-in (svg/sprite group #{}))) "whose licence names nothing it draws")
    (is (= #{"n"} (svg/names-in (svg/sprite {:symbols {"n" (sym "icons" (doc path))}}))) "a group of icons still reads back from its symbols"))
  (let [flag #(str "<svg xmlns=\"http://www.w3.org/2000/svg\" viewBox=\"0 0 " %1 " " %2 "\">" path "</svg>")
        span (fn [w] (dir-root {"svgfx-w/svg/flags/big.svg" (flag w 1) "svgfx-w/svg/flags/dot.svg" (flag 1 1)
                                "svgfx-w/svg/icons/x/big.svg" (flag 99999999 1) "svgfx-w/svg/icons/x/dot.svg" (flag 1 1)}))]
    (with-loader [(span 9999998)]
      (fn [] (is (= #{"big" "dot"} (set (keys (:symbols (get (svg/groups [{:root "svgfx-w"}]) "flags")))))
                 "a stack spanning 9999998 + 1 + 1 = 10000000 units, the most an engine was measured to draw exactly within with margin, is admitted; a group of icons is no stack and spans nothing")))
    (with-loader [(span 9999999)]
      (fn [] (is (= "web-base svg: group flags spans 10000001 units corner to corner, more than the 10000000 an engine draws a drawing exactly within: give its largest drawings a smaller viewBox"
                    (refusal #(svg/groups [{:root "svgfx-w"}])))
                 "one unit more is refused, naming the group: past it a small drawing beside a huge one is drawn blank, with no error")))
    (with-loader [(dir-root {"svgfx-t/svg/flags/big.svg" (flag 1 9999999) "svgfx-t/svg/flags/dot.svg" (flag 1 1)})]
      (fn [] (is (= "web-base svg: group flags spans 10000001 units corner to corner, more than the 10000000 an engine draws a drawing exactly within: give its largest drawings a smaller viewBox"
                    (refusal #(svg/groups [{:root "svgfx-t"}])))
                 "and so is a stack that spans down rather than across")))))

;; --- groups across roots -----------------------------------------------------------------

(def ^:private menu-a (doc "<path d=\"M1 1h8\"/>"))
(def ^:private menu-a-spaced (str "<svg  xmlns=\"http://www.w3.org/2000/svg\"\n viewBox=\"0 0 10 10\" >\n  <path  d=\"M1 1h8\" />\n</svg>\n"))
(def ^:private menu-other (doc "<path d=\"M1 5h8\"/>"))
(def ^:private es (doc "<rect width=\"10\" height=\"5\" fill=\"#c60b1e\"/>"))
(def ^:private license "MIT License ----- x---")

(deftest groups-merge-across-roots-and-refuse-one-name-drawn-two-ways
  (let [a (dir-root {"svgfx-a/svg/icons/lucide/menu.svg" menu-a
                     "svgfx-a/svg/icons/lucide/LICENSE" license
                     "svgfx-a/svg/flags/es.svg" es
                     "svgfx-a/svg/.DS_Store" "junk"
                     "svgfx-a/svg/only-a-licence/LICENSE" "L"})
        b (jar-root {"svgfx-b/svg/icons/lucide/menu.svg" menu-a-spaced
                     "svgfx-b/svg/icons/lucide/arrow.svg" (doc "<path d=\"M1 1 9 9\"/>")
                     "svgfx-b/svg/icons/lucide/LICENSE" license} true)
        roots [{:root "svgfx-a"} {:root "svgfx-b"}]]
    (with-loader [a b]
      (fn []
        (is (= ["jar"] (map #(.getProtocol ^URL %) (enumeration-seq (.getResources (.getContextClassLoader (Thread/currentThread)) "svgfx-b/svg"))))
            "witness: root b is found in a jar")
        (let [gs (svg/groups roots)
              icons (get gs "icons.lucide")
              sprite (svg/sprite icons)]
          (is (= #{"icons.lucide" "flags"} (set (keys gs))) "a group per directory with drawings; a licence alone is none, a hidden file nothing")
          (is (= #{"arrow" "menu"} (set (keys (:symbols icons)))) "a group's files from a directory and a jar together; one drawing written two ways is one")
          (is (= [license] (:licenses icons)) "one licence text, though both roots carry it")
          (is (= (str "<svg xmlns=\"http://www.w3.org/2000/svg\">\n"
                      "<!-- MIT License - - - - - x- - - -->\n"
                      "<symbol fill=\"currentColor\" id=\"arrow\" viewBox=\"0 0 10 10\"><path d=\"M1 1 9 9\"/></symbol>\n"
                      "<symbol fill=\"currentColor\" id=\"menu\" viewBox=\"0 0 10 10\"><path d=\"M1 1h8\"/></symbol>\n"
                      "</svg>\n")
                 sprite)
              "the sprite: the licence as a comment no two hyphens meet in, a symbol a line in name order, not in the order the roots were read")
          (is (well-formed? sprite) "and it is XML, as a browser must read it")
          (is (= #{"arrow" "menu"} (svg/names-in sprite)) "its names read back from the text")
          (is (= (str "<svg xmlns=\"http://www.w3.org/2000/svg\">\n<!-- MIT License - - - - - x- - - -->\n"
                      "<symbol fill=\"currentColor\" id=\"arrow\" viewBox=\"0 0 10 10\"><path d=\"M1 1 9 9\"/></symbol>\n</svg>\n")
                 (svg/sprite icons #{"arrow"}))
              "a sprite cut to the names kept"))))
    (let [c (jar-root {"svgfx-c/svg/icons/lucide/menu.svg" menu-other "svgfx-c/svg/icons/lucide/LICENSE" "other"} true)]
      (with-loader [a c]
        (fn []
          (let [got (refusal #(svg/groups [{:root "svgfx-a"} {:root "svgfx-c"}]))]
            (is (and (str/includes? (str got) "svgfx-c/svg/icons/lucide/menu.svg")
                     (str/includes? (str got) "svgfx-a/svg/icons/lucide/menu.svg")
                     (str/includes? (str got) "are both icons.lucide/menu, with different drawings"))
                (str "one name drawn two ways is refused naming both places, got " (pr-str got))))
          (is (= [license] (:licenses (get (svg/groups [{:root "svgfx-a"}]) "icons.lucide"))) "witness: a's own licence")
          (is (= #{"menu"} (set (keys (:symbols (get (svg/groups [{:root "svgfx-c"}]) "icons.lucide"))))) "witness: c alone is admitted"))))
    (let [d (jar-root {"svgfx-d/svg/icons/lucide/x.svg" (doc path) "svgfx-d/svg/icons/lucide/LICENSE" "other"} true)]
      (with-loader [a d]
        (fn [] (is (= [license "other"] (:licenses (get (svg/groups [{:root "svgfx-a"} {:root "svgfx-d"}]) "icons.lucide")))
                   "two licence texts are both written"))))
    (is (= (str "<svg xmlns=\"http://www.w3.org/2000/svg\">\n<!-- GPL page two end -->\n</svg>\n")
           (svg/sprite {:symbols {} :licenses ["GPL\fpage two\u0001end"]}))
        "a licence's page break and any character XML 1.0 has no place for is a space")
    (is (well-formed? (svg/sprite {:symbols {} :licenses ["GPL\fpage two\u0001end"]})) "so the sprite stays XML")
    (let [j (jar-root {"svgfx-j/svg/flags/es.svg" es "svgfx-j/svg/flags/.big" (apply str (repeat (inc svg/max-file-bytes) "x"))
                       "svgfx-j/svg/flags/.git/HEAD" "ref: x"} true)]
      (with-loader [j]
        (fn [] (is (= #{"es"} (set (keys (:symbols (get (svg/groups [{:root "svgfx-j"}]) "flags")))))
                   "a hidden file in a jar is never read, however large, nor what a hidden directory holds"))))
    (let [h (dir-root {"svgfx-h2/svg/flags/es.svg" es "svgfx-h2/svg/flags/.git/HEAD" "ref: x" "svgfx-h2/svg/.github/a.svg" (doc "<script/>")})]
      (with-loader [h]
        (fn [] (is (= #{"flags"} (set (keys (svg/groups [{:root "svgfx-h2"}]))))
                   "in a directory, what a hidden directory holds is never read"))))
    (let [l (dir-root {"svgfx-l/svg/flags/es.svg" es})]
      (Files/createSymbolicLink (.toPath (io/file l "svgfx-l/svg/flags/loop")) (.toPath (io/file l "svgfx-l/svg")) (make-array FileAttribute 0))
      (with-loader [l]
        (fn [] (let [got (refusal #(svg/groups [{:root "svgfx-l"}]))]
                 (is (str/includes? (str got) "svg/flags/loop is a symbolic link") (str "a symbolic link is refused, got " (pr-str got)))))))
    (let [u (dir-root {"svgfx-u/svg/flags/es.svg" es})
          f (.toPath (io/file u "svgfx-u/svg/flags/es.svg"))]
      (Files/setPosixFilePermissions f #{})
      (is (not (Files/isReadable f)) "witness: the file cannot be read by this process")
      (with-loader [u]
        (fn [] (let [got (refusal #(svg/groups [{:root "svgfx-u"}]))]
                 (is (str/includes? (str got) "svg/flags/es.svg cannot be read") (str "a file that cannot be read is refused naming it, got " (pr-str got))))))
      (Files/setPosixFilePermissions f #{PosixFilePermission/OWNER_READ PosixFilePermission/OWNER_WRITE}))
    (let [u (dir-root {"svgfx-v/svg/flags/es.svg" es "svgfx-v/svg/icons/x/x.svg" (doc path)})
          d (.toPath (io/file u "svgfx-v/svg/icons/x"))]
      (Files/setPosixFilePermissions d #{})
      (with-loader [u]
        (fn [] (let [got (refusal #(svg/groups [{:root "svgfx-v"}]))]
                 (is (str/includes? (str got) "svgfx-v/svg/ cannot be listed") (str "a directory that cannot be listed is refused naming the root, got " (pr-str got))))))
      (Files/setPosixFilePermissions d #{PosixFilePermission/OWNER_READ PosixFilePermission/OWNER_WRITE PosixFilePermission/OWNER_EXECUTE}))
    (let [e (jar-root {"svgfx-e/svg/icons/lucide/x.svg" (doc path)} false)]
      (with-loader [e]
        (fn [] (is (= {} (svg/groups [{:root "svgfx-e"}]))
                   "a jar without directory entries hides its groups, as the docstring says: the first page drawing one is refused"))))
    (doseq [[label files cause] [["a file neither svg nor licence" {"svgfx-f/svg/flags/notes.txt" "x"} "svg/flags/notes.txt is neither an .svg nor a LICENSE"]
                                 ["a file in no group" {"svgfx-f/svg/top.svg" (doc path)} "svg/top.svg is not in a group"]
                                 ["a name in capitals" {"svgfx-f/svg/Icons/Menu.svg" (doc path)} "is not named a group/name.svg of lowercase words"]
                                 ["a refused drawing" {"svgfx-f/svg/flags/x.svg" (doc "<script/>")} "svg/flags/x.svg draws with a <script>"]]]
      (let [f (dir-root files)]
        (with-loader [f]
          (fn [] (let [got (refusal #(svg/groups [{:root "svgfx-f"}]))]
                   (is (str/includes? (str got) cause) (str label ": refused for " (pr-str cause) ", got " (pr-str got))))))))))

(deftest a-group-whose-last-directory-reads-as-a-fingerprint-is-refused
  ;; Development serves svg/photos/20261221/ at /wb/svg/photos.20261221.svg, which is how a
  ;; release serves svg/photos/ under a fingerprint. Each file sits alone in a root of its
  ;; own, so no refusal hides another.
  (let [read-one (fn [file]
                   (with-loader [(dir-root {(str "svgfx-h/svg/" file) (doc path)})]
                     (fn [] (try (update-vals (svg/groups [{:root "svgfx-h"}]) #(set (keys (:symbols %))))
                                 (catch ExceptionInfo e (ex-message e))))))
        real     (assets/fingerprint (.getBytes "any bytes" "UTF-8"))]
    (doseq [[label file digits] [["a date under a group of colours" "photos/20261221/x.svg" "20261221"]
                                 ["a date under icons" "icons/20261221/x.svg" "20261221"]
                                 ["letters alone" "photos/deadbeef/x.svg" "deadbeef"]
                                 ["a third directory" "a/b/0a1b2c3d/x.svg" "0a1b2c3d"]
                                 ["what a release does put there" (str "photos/" real "/x.svg") real]]]
      (let [got (read-one file)]
        (is (and (string? got)
                 (str/ends-with? got (str "/svgfx-h/svg/" file " is in a directory named by eight hexadecimal digits, " digits
                                          ", which reads as a release's fingerprint: name it otherwise, 2026-12-21 say")))
            (str label ": refused naming the file and its directory, got " (pr-str got)))))
    (doseq [[label file read] [["a first-level directory" "20261221/x.svg" {"20261221" #{"x"}}]
                               ["one that is not the last" "photos/20261221/farm/x.svg" {"photos.20261221.farm" #{"x"}}]
                               ["a date with hyphens" "photos/2026-12-21/x.svg" {"photos.2026-12-21" #{"x"}}]
                               ["seven digits" "photos/2026122/x.svg" {"photos.2026122" #{"x"}}]
                               ["nine digits" "photos/202612210/x.svg" {"photos.202612210" #{"x"}}]
                               ["a letter past f" "photos/2026122g/x.svg" {"photos.2026122g" #{"x"}}]
                               ["the file, not its directory" "photos/20261221.svg" {"photos" #{"20261221"}}]]]
      (is (= read (read-one file)) (str label ": admitted, since its address has one reading")))))

;; --- served in development ---------------------------------------------------------------

(defn- app-over
  "A handler over a host whose `:assets` root is `root`, and a route at `/h` answering what
  `wb/svg-href` gives for the keyword in its query."
  [root]
  (wb/handler {:routes  [["/" {:get (fn [_] {:status 200 :body "home"})}]
                         ["/svg" {:get (fn [r] {:status 200 :body (pr-str (:wb/svg r))})}]
                         ["/h" {:get (fn [r] {:status 200
                                              :body (try (wb/svg-href r (keyword (get-in r [:query-params "k"])))
                                                         (catch ExceptionInfo e (str "REFUSED " (ex-message e))))})}]]
               :session {:store (memory/memory-store)}
               :csrf    false
               :assets  [{:path "/a/" :root root}]}))

(defn- body [r]
  (let [b (:body r)] (if (string? b) b (some-> b slurp))))

(deftest development-serves-each-groups-sprite-revalidated-by-its-etag
  (let [a (dir-root {"svgfx-g/svg/icons/lucide/menu.svg" menu-a})
        a2 (dir-root {"svgfx-g/svg/icons/lucide/menu.svg" menu-other})
        sprite (str "<svg xmlns=\"http://www.w3.org/2000/svg\">\n"
                    "<symbol fill=\"currentColor\" id=\"menu\" viewBox=\"0 0 10 10\"><path d=\"M1 1h8\"/></symbol>\n</svg>\n")
        app (with-loader [a] #(app-over "svgfx-g"))
        r (app (mock/request :get "/wb/svg/icons.lucide.svg"))
        etag (get-in r [:headers "ETag"])]
    (is (= [200 "home"] ((juxt :status body) (app (mock/request :get "/")))) "witness: the handler answers a page")
    (is (= [200 sprite "image/svg+xml" "no-cache" true]
           [(:status r) (body r) (get-in r [:headers "Content-Type"]) (get-in r [:headers "Cache-Control"]) (boolean (re-matches #"\"[0-9a-f]{8}\"" (str etag)))])
        "the group's sprite — symbols, not the file — as SVG, revalidated, with an ETag")
    (let [again (app (-> (mock/request :get "/wb/svg/icons.lucide.svg") (mock/header "If-None-Match" etag)))]
      (is (= [304 nil etag "no-cache"] [(:status again) (body again) (get-in again [:headers "ETag"]) (get-in again [:headers "Cache-Control"])])
          "the same ETag back is a 304, still revalidated"))
    (is (= [200 sprite] ((juxt :status body) (app (-> (mock/request :get "/wb/svg/icons.lucide.svg") (mock/header "If-None-Match" "\"00000000\"")))))
        "another ETag is the sprite")
    (is (not= etag (get-in ((with-loader [a2] #(app-over "svgfx-g")) (mock/request :get "/wb/svg/icons.lucide.svg")) [:headers "ETag"]))
        "another drawing, another ETag")
    (doseq [p ["/wb/svg/nope.svg" "/wb/svg/Icons.lucide.svg" "/wb/svg/icons.lucide.svg.br"]]
      (is (= 404 (:status (app (mock/request :get p)))) (str p ": no group is served there")))
    (is (not= sprite (body (app (mock/request :post "/wb/svg/icons.lucide.svg")))) "a POST is not answered with the sprite")
    (let [bad (dir-root {"svgfx-h/svg/flags/x.svg" (doc "<script/>")})]
      (is (str/includes? (str (refusal #(with-loader [bad] (fn [] (app-over "svgfx-h"))))) "svg/flags/x.svg draws with a <script>")
          "a host whose svg/ holds a file that is not drawing does not start"))))

(deftest svg-href-names-the-sprite-and-refuses-what-is-not-served
  (let [a (dir-root {"svgfx-i/svg/icons/lucide/menu.svg" menu-a "svgfx-i/svg/flags/es.svg" es})
        app (with-loader [a] #(app-over "svgfx-i"))
        href #(body (app (mock/request :get "/h" {"k" %})))]
    (is (= {"flags" {:path "/wb/svg/flags.svg" :names #{"es"}} "icons.lucide" {:path "/wb/svg/icons.lucide.svg" :names #{"menu"}}}
           (read-string (body (app (mock/request :get "/svg")))))
        "a page's request carries each group's sprite path and names, and not its bytes")
    (is (= "/wb/svg/icons.lucide.svg#menu" (href "icons.lucide/menu")) "the sprite of its group, and its name")
    (is (= "/wb/svg/flags.svg#es" (href "flags/es")) "a group of colours alike")
    (is (str/includes? (body (app (mock/request :get "/wb/svg/icons.lucide.svg"))) "<symbol fill=\"currentColor\" id=\"menu\"")
        "and the path it gives serves the symbol it names")
    (is (= "REFUSED web-base: no SVG group nope is served: its files go in svg/nope/ of the application's or a plugin's assets"
           (href "nope/x")) "a group nothing serves")
    (is (= "REFUSED web-base: SVG group icons.lucide has no absent" (href "icons.lucide/absent")) "a name its group lacks")
    (is (= "REFUSED web-base: an SVG is named :<group>/<name>, not :menu" (href "menu")) "a keyword with no group")
    (is (= "REFUSED web-base: an SVG is named :<group>/<name>, not \"icons/menu\""
           (try (wb/svg-href {} "icons/menu") (catch ExceptionInfo e (str "REFUSED " (ex-message e)))))
        "a string")))

;; --- served in a release -----------------------------------------------------------------

(defn- sha256 ^bytes [^String text] (.digest (MessageDigest/getInstance "SHA-256") (.getBytes text "UTF-8")))

(deftest a-release-draws-from-the-sprite-its-manifest-names-and-reads-no-svg-directory
  (let [sprite (str "<svg xmlns=\"http://www.w3.org/2000/svg\">\n"
                    "<symbol fill=\"currentColor\" id=\"menu\" viewBox=\"0 0 10 10\"><path d=\"M1 1h8\"/></symbol>\n"
                    "<symbol fill=\"currentColor\" id=\"x\" viewBox=\"0 0 10 10\"><path d=\"M1 1 9 9\"/></symbol>\n</svg>\n")
        fp   (subs (.formatHex (HexFormat/of) (sha256 sprite)) 0 8)
        path (str "/wb/svg/icons.lucide." fp ".svg")
        out  (dir-root {(str "dev/arkaitz/web_base/public/svg/icons.lucide." fp ".svg") sprite
                        ;; Not admitted: a release never reads svg/, so it must not refuse the start.
                        "svgfx-r/svg/flags/x.svg" (doc "<script/>")})
        manifest {:css   {:path "/wb/base-5ced12e7.css" :integrity "sha256-XO0S52av2DFC2n/HSZQB69qZfMXY5Wq0YEBxp3psONw=" :members ["/wb/wb.css"]}
                  :js    {:path "/wb/base-1877cf8f.js" :integrity "sha256-GHfPj1jeJx0777eRqyorjraKCfJY4uoIbaYMwr47rR4=" :members ["/wb/htmx.min.js" "/wb/nav.js"]}
                  :files {"/wb/svg/icons.lucide.svg" {:path path :integrity (str "sha256-" (.encodeToString (Base64/getEncoder) (sha256 sprite)))}}}
        app (with-loader [out]
              #(wb/handler {:routes  [["/svg" {:get (fn [r] {:status 200 :body (pr-str (:wb/svg r))})}]
                                      ["/h" {:get (fn [r] {:status 200
                                                           :body (try (wb/svg-href r (keyword (get-in r [:query-params "k"])))
                                                                      (catch ExceptionInfo e (str "REFUSED " (ex-message e))))})}]]
                            :session {:store (memory/memory-store)}
                            :csrf    false
                            :assets  [{:path "/a/" :root "svgfx-r"}]
                            :asset-manifest manifest}))
        href #(body (app (mock/request :get "/h" {"k" %})))]
    (is (= {"icons.lucide" {:path "/wb/svg/icons.lucide.svg" :names #{"menu" "x"}}} (read-string (body (app (mock/request :get "/svg")))))
        "the groups are the manifest's sprites, their names read from the bytes it names; svg/ is not read")
    (is (= (str path "#menu") (href "icons.lucide/menu")) "a page draws from the fingerprinted sprite")
    (let [r (with-loader [out] #(app (mock/request :get path)))]
      (is (= [200 "public, max-age=31536000, immutable" sprite] [(:status r) (get-in r [:headers "Cache-Control"]) (body r)])
          "which is served immutable, as the manifest's other files"))
    (is (= 404 (:status (with-loader [out] #(app (mock/request :get "/wb/svg/icons.lucide.svg"))))) "and no sprite is built at the unfingerprinted path")
    (is (= "REFUSED web-base: SVG group icons.lucide has no absent, or a release's cut left it out" (href "icons.lucide/absent"))
        "a name the cut left out is refused saying so")))

;; --- a release's cut: optimise! :svg -----------------------------------------------------

(def ^:private lucide-fixture
  #(slurp (io/resource (str "dev/arkaitz/web_base/svg-fixtures/lucide/" % ".svg")) :encoding "UTF-8"))

(defn- cut-fixture
  "Two roots, `/o/` over a directory and `/s/` over a jar written as tools.build writes one,
  each with a bundle member and drawings: in the directory three Lucide icons, a licence and
  an icon group nothing keeps; in the jar a flag and one more Lucide icon. Neither is on the
  test's class loader: only `:classpath` reaches them."
  []
  {:a   (dir-root {"svgfx-o/a.css" ".a{}" "svgfx-o/b.js" "b()"
                   "svgfx-o/svg/icons/lucide/menu.svg" (lucide-fixture "menu")
                   "svgfx-o/svg/icons/lucide/x.svg" (lucide-fixture "x")
                   "svgfx-o/svg/icons/lucide/star.svg" (lucide-fixture "star")
                   "svgfx-o/svg/icons/lucide/LICENSE" "ISC License -- lucide"
                   "svgfx-o/svg/icons/unused/dot.svg" (lucide-fixture "info")})
   :jar (jar-root {"svgfx-s/x.css" ".x{}"
                   "svgfx-s/svg/flags/es.svg" (doc "<rect width=\"10\" height=\"5\" fill=\"#c60b1e\"/>")
                   "svgfx-s/svg/icons/lucide/info.svg" (lucide-fixture "info")}
                  true)
   :out (temp-dir)})

(def ^:private cut-roots [{:path "/o/" :root "svgfx-o"} {:path "/s/" :root "svgfx-s"}])

(defn- cut! [{:keys [a jar out]} more]
  (optimise/optimise! (merge {:roots cut-roots :classpath [a jar] :out out :manifest "m.edn"
                              :bundles {:css ["/o/a.css"] :js ["/o/b.js"]}}
                             more)))

(defn- listing [^File dir]
  (let [p (.toPath dir)]
    (set (for [^File f (file-seq dir) :when (.isFile f)] (str/replace (str (.relativize p (.toPath f))) File/separator "/")))))

(defn- decoded
  "The bytes `program -dc` gives back for `file`: the program's own decoder, not the code's."
  ^bytes [program ^File file]
  (:out (shell/sh program "-dc" :in (Files/readAllBytes (.toPath file)) :out-enc :bytes)))

(def ^:private lucide-symbol
  #(str "<symbol fill=\"none\" id=\"" % "\"" lucide-root (lucide-shapes %) "</symbol>\n"))

(def ^:private cut-head "<svg xmlns=\"http://www.w3.org/2000/svg\">\n<!-- ISC License - - lucide -->\n")

;; Fingerprints and integrities below are shasum's and openssl's over these texts, written
;; out by hand: never assets/fingerprint, assets/integrity or svg/sprite.
(def ^:private lucide-cut (str cut-head (lucide-symbol "info") (lucide-symbol "menu") (lucide-symbol "x") "</svg>\n"))
(def ^:private flags-cut
  (str "<svg xmlns=\"http://www.w3.org/2000/svg\" viewBox=\"0 0 10 10\">\n"
       "<view id=\"es\" viewBox=\"0 0 10 10\"/><svg height=\"10\" width=\"10\" x=\"0\" y=\"0\" viewBox=\"0 0 10 10\"><rect fill=\"#c60b1e\" height=\"5\" width=\"10\"/></svg>\n"
       "</svg>\n"))

(def ^:private svg-dir "dev/arkaitz/web_base/public/svg/")

(deftest a-release-cuts-each-kept-groups-sprite-from-directories-and-jars-and-never-reads-out
  (let [fx (cut-fixture)
        keep #{:icons.lucide/menu :icons.lucide/x :icons.lucide/info :flags/es}
        result (cut! fx {:svg {:keep keep}})
        out (:out fx)
        written (listing out)]
    (is (nil? (io/resource "svgfx-o/svg/icons/lucide/menu.svg")) "witness: the fixture is on no class loader of the test's")
    (is (= {"/wb/svg/flags.svg"        {:path "/wb/svg/flags.8956cbf0.svg" :integrity "sha256-iVbL8KKIhorOGAW0XxySOcxcwKbQXAHyT6fQD4Uriy8="}
            "/wb/svg/icons.lucide.svg" {:path "/wb/svg/icons.lucide.289cc3ec.svg" :integrity "sha256-KJzD7CILpowdhf8yutkiB9pGtvXc/CRxhj/sMcTTCwU="}}
           (:files result))
        "the manifest names each kept group's sprite at its logical path, by shasum's fingerprint and openssl's integrity")
    (is (= [lucide-cut flags-cut] [(slurp (io/file out svg-dir "icons.lucide.289cc3ec.svg")) (slurp (io/file out svg-dir "flags.8956cbf0.svg"))])
        "each sprite holds only what was kept — star cut — with the directory's icons and the jar's in one, and its licence")
    (is (= (into #{"m.edn"} (map #(str svg-dir %) ["icons.lucide.289cc3ec.svg" "icons.lucide.289cc3ec.svg.gz" "icons.lucide.289cc3ec.svg.br"
                                                    "flags.8956cbf0.svg" "flags.8956cbf0.svg.gz" "flags.8956cbf0.svg.br"]))
           (set (remove #(re-find #"/base-[0-9a-f]{8}\.(css|js)$" %) written)))
        "written under the base's root and nowhere else: no sprite of a group nothing kept, nothing under a host's root")
    (is (= 2 (count (filter #(re-find #"/base-[0-9a-f]{8}\.(css|js)$" %) written))) "witness: the two bundles beside them")
    (doseq [ext [".gz" ".br"]
            :let [plain (Files/readAllBytes (.toPath (io/file out svg-dir "icons.lucide.289cc3ec.svg")))]]
      (is (Arrays/equals plain (decoded (if (= ext ".gz") "gzip" "brotli") (io/file out svg-dir (str "icons.lucide.289cc3ec.svg" ext))))
          (str ext " decodes to the sprite, by the program's own decoder")))
    (is (= result (edn/read-string (slurp (io/file out "m.edn")))) "the manifest written as EDN holds it")
    (is (= [result written] [(cut! fx {:svg {:keep keep}}) (listing out)])
        "a second build over its own :out gives the same manifest and the same files: what it wrote there is no source")
    (let [ghost (lucide-fixture "star")]
      (doseq [rel [(str svg-dir "icons/lucide/ghost.svg") "svgfx-o/svg/icons/lucide/ghost.svg" "svgfx-o/svg/garbage.txt"]]
        (io/make-parents (io/file out rel))
        (spit (io/file out rel) ghost))
      (is (= result (cut! fx {:svg {:keep keep}})) "drawings and a stray file planted in :out, under both roots, change nothing")
      (is (= result (cut! fx {:svg {:keep keep} :classpath [(:a fx) (:jar fx) out]}))
          "nor with :out named on :classpath too, as a build's class directory may be")
      (is (= "web-base optimise: :svg :keep names :icons.lucide/ghost, which no file draws — it would be svg/icons/lucide/ghost.svg under a root"
             (refusal #(cut! fx {:svg {:keep (conj keep :icons.lucide/ghost)}})))
          "control: what was planted in :out is never a drawing a release can keep"))
    (is (some? (io/resource "svgfx-sys/svg/icons/sys/only.svg")) "witness: a drawing on the JVM's own classpath")
    (is (= "web-base optimise: :svg :keep names :icons.sys/only, which no file draws — it would be svg/icons/sys/only.svg under a root"
           (refusal #(optimise/optimise! {:roots [{:path "/y/" :root "svgfx-sys"}] :out (temp-dir) :bundles {:css ["/y/a.css"] :js ["/y/b.js"]}
                                          :classpath [(dir-root {"svgfx-sys/a.css" ".a{}" "svgfx-sys/b.js" "b()"})]
                                          :svg {:keep #{:icons.sys/only}}})))
        "a drawing the JVM running the build can see, but :classpath does not name, is not read")
    (let [fx (cut-fixture)
          base (dir-root {(str svg-dir "icons/base/dot.svg") (lucide-fixture "info")})
          r (cut! fx {:classpath [(:a fx) (:jar fx) base] :svg {:keep #{:icons.base/dot}}})]
      (is (= ["/wb/svg/icons.base.svg"] (keys (:files r)))
          "a drawing under the base's own root is read without the base's root in :roots"))
    (let [ctx (dir-root {"svgfx-o/svg/icons/ctx/only.svg" (lucide-fixture "x")})]
      (is (= "web-base optimise: :svg :keep names :icons.ctx/only, which no file draws — it would be svg/icons/ctx/only.svg under a root"
             (with-loader [ctx] #(refusal (fn [] (cut! (assoc (cut-fixture) :out (temp-dir)) {:svg {:keep #{:icons.ctx/only}}})))))
          "a drawing on the build's own class loader but not on :classpath is not read"))
    (let [fx (cut-fixture)
          _ (spit (io/file (:a fx) "svgfx-o/i.svg") "<svg>I</svg>")
          r (cut! fx {:svg {:keep #{:flags/es}} :files ["/o/i.svg"]})]
      (is (= [["/o/i.svg" "/wb/svg/flags.svg"] "/o/i.b2f14057.svg" "/wb/svg/flags.8956cbf0.svg"]
             [(sort (keys (:files r))) (get-in r [:files "/o/i.svg" :path]) (get-in r [:files "/wb/svg/flags.svg" :path])])
          "beside :files, each single file and each sprite is named, the single under its own root")
      (is (= ["<svg>I</svg>" flags-cut] [(slurp (io/file (:out fx) "svgfx-o/i.b2f14057.svg")) (slurp (io/file (:out fx) svg-dir "flags.8956cbf0.svg"))])
          "and written there"))))

(deftest a-release-refuses-a-cut-it-cannot-make-naming-why-and-writes-nothing
  (let [shape "web-base optimise: :svg is {:keep #{:<group>/<name> …}}, the SVGs the release draws — "
        none  #(str "web-base optimise: :svg :keep names " %1 ", which no file draws — it would be svg/" %2 " under a root")]
    (doseq [[svg message data]
            [[{:keep [:icons.lucide/menu]} (str shape "{:keep [:icons.lucide/menu]}") {:svg {:keep [:icons.lucide/menu]}}]
             [{:keep #{:menu}} (str shape "{:keep #{:menu}}") {:svg {:keep #{:menu}}}]
             [{:keep #{:icons.lucide/menu :menu}} (str shape (pr-str {:keep #{:icons.lucide/menu :menu}})) {:svg {:keep #{:icons.lucide/menu :menu}}}]
             [{:keep #{"icons.lucide/menu"}} (str shape "{:keep #{\"icons.lucide/menu\"}}") {:svg {:keep #{"icons.lucide/menu"}}}]
             [{:keep #{'icons.lucide/menu}} (str shape "{:keep #{icons.lucide/menu}}") {:svg {:keep #{'icons.lucide/menu}}}]
             [#{:icons.lucide/menu} (str shape "#{:icons.lucide/menu}") {:svg #{:icons.lucide/menu}}]
             [{} (str shape "{}") {:svg {}}]
             [{:keep #{:icons.lucide/menu} :x 1} (str shape "{:keep #{:icons.lucide/menu}, :x 1}") {:svg {:keep #{:icons.lucide/menu} :x 1}}]
             [{:keep #{:icons.lucide/menu :icons.lucide/nope}} (none ":icons.lucide/nope" "icons/lucide/nope.svg") {:svg :icons.lucide/nope}]
             [{:keep #{:icons.lucide/menu :nope/menu}} (none ":nope/menu" "nope/menu.svg") {:svg :nope/menu}]
             [{:keep #{:icons.lucide/Menu}} (none ":icons.lucide/Menu" "icons/lucide/Menu.svg") {:svg :icons.lucide/Menu}]
             [{:keep #{:icons.lucide/menu :icons.unused/menu}} (none ":icons.unused/menu" "icons/unused/menu.svg") {:svg :icons.unused/menu}]]
            :let [fx (cut-fixture)
                  ;; Any exception, so a row a defect makes throw something else still says which row.
                  r (try (cut! fx {:svg svg}) ::returned (catch Exception e [(ex-message e) (ex-data e)]))]]
      (is (= [message data] r) (str (pr-str svg) ": refused, naming why"))
      (is (= #{} (listing (:out fx))) (str (pr-str svg) ": nothing written")))
    (let [config {:roots (cons assets/base-root cut-roots) :files ["/wb/svg/icons.lucide.svg"]}
          fx (cut-fixture)]
      (is (= "web-base optimise: /wb/svg/icons.lucide.svg is not under dev/arkaitz/web_base/public on the classpath"
             (refusal #(cut! fx (assoc config :classpath [(:a fx) (:jar fx) (io/file "resources")]))))
          "witness: without :svg, that single file is refused as absent")
      (let [fx (cut-fixture)
            r (try (cut! fx (assoc config :classpath [(:a fx) (:jar fx) (io/file "resources")]
                                   :svg {:keep #{:flags/es :icons.lucide/menu}}))
                   ::returned (catch Exception e [(ex-message e) (ex-data e)]))]
        (is (= ["web-base optimise: /wb/svg/icons.lucide.svg is in :files and is the sprite :svg writes there" {:file "/wb/svg/icons.lucide.svg"}] r)
            "with :svg writing that sprite — beside another — the clash is refused, naming it, before the file is looked for")
        (is (= #{} (listing (:out fx))) "and nothing written")))
    (doseq [svg [nil {:keep #{}}]
            :let [fx (cut-fixture) r (cut! fx {:svg svg})]]
      (is (not (contains? r :files)) (str (pr-str svg) ": accepted, with no sprite in the manifest"))
      (is (= #{"m.edn"} (set (remove #(re-find #"/base-[0-9a-f]{8}\.(css|js)$" %) (listing (:out fx)))))
          (str (pr-str svg) ": and none written")))
    (let [fx (cut-fixture)]
      (is (= ["/wb/svg/icons.lucide.svg"] (keys (:files (cut! fx {:svg {:keep #{:icons.lucide/menu}}}))))
          "control: the same fixture, keeping what is drawn, writes a sprite"))))

(defn- sri [^bytes b]
  (str "sha256-" (.encodeToString (Base64/getEncoder) (.digest (MessageDigest/getInstance "SHA-256") b))))

(deftest what-a-release-cuts-boots-a-handler-that-draws-from-the-fingerprinted-sprite
  (let [{:keys [a out]} (cut-fixture)
        _ (spit (doto (io/file a "svgfx-o/svg/flags/es.svg") io/make-parents) (doc "<rect width=\"10\" height=\"5\" fill=\"#c60b1e\"/>"))
        sheets ["/o/a.css"] scripts ["/o/b.js"]
        result (optimise/optimise! {:roots [assets/base-root {:path "/o/" :root "svgfx-o"}] :classpath [(io/file "resources") a] :out out
                                    :bundles (wshell/linked sheets scripts) :svg {:keep #{:icons.lucide/menu :icons.lucide/x :flags/es}}})
        sprite (str cut-head (lucide-symbol "menu") (lucide-symbol "x") "</svg>\n")
        path "/wb/svg/icons.lucide.96f849e4.svg"
        config {:routes  [["/svg" {:get (fn [r] {:status 200 :body (pr-str (:wb/svg r))})}]
                          ["/h" {:get (fn [r] {:status 200
                                               :body (try (wb/svg-href r (keyword (get-in r [:query-params "k"])))
                                                          (catch ExceptionInfo e (str "REFUSED " (ex-message e))))})}]]
                :session {:store (memory/memory-store)} :csrf false
                :assets [{:path "/o/" :root "svgfx-o"}] :stylesheets sheets :scripts scripts :asset-manifest result}]
    (is (= {:path path :integrity "sha256-lvhJ5G2M2FfXBovtLkmerwQ1TbnegCgPoEvJzw+e9Oc="} (get-in result [:files "/wb/svg/icons.lucide.svg"]))
        "the build names the cut sprite by shasum's fingerprint and openssl's integrity")
    (is (nil? (io/resource (str svg-dir (subs path 8)))) "witness: the test's classpath holds no sprite of this build")
    (with-loader [out a]
      (fn []
        (is (some? (io/resource "svgfx-o/svg/icons/lucide/star.svg")) "witness: star's file is on the classpath, so leaving it out is the cut's doing")
        (let [app (wb/handler config)
              get* (fn [p & [ae]] (app (cond-> (mock/request :get p) ae (mock/header "Accept-Encoding" ae))))
              href #(body (app (mock/request :get "/h" {"k" %})))]
          (is (= {"icons.lucide" {:path "/wb/svg/icons.lucide.svg" :names #{"menu" "x"}}
                  "flags"        {:path "/wb/svg/flags.svg" :names #{"es"}}}
                 (read-string (body (get* "/svg"))))
              "the release serves each group the build cut, with the names it kept, a stack of views read back like a sprite of symbols")
          (is (= ["/wb/svg/flags.8956cbf0.svg#es" flags-cut] [(href "flags/es") (slurp (:body (get* "/wb/svg/flags.8956cbf0.svg")))])
              "a page draws a drawing of colours from its fingerprinted stack, by its view")
          (is (= [(str path "#menu") (str path "#x")] [(href "icons.lucide/menu") (href "icons.lucide/x")])
              "a page draws from the fingerprinted sprite")
          (let [r (get* path)
                b (.readAllBytes (io/input-stream (:body r)))]
            (is (= [200 "public, max-age=31536000, immutable"] [(:status r) (get-in r [:headers "Cache-Control"])]) "served immutable")
            (is (= [sprite "sha256-lvhJ5G2M2FfXBovtLkmerwQ1TbnegCgPoEvJzw+e9Oc="] [(String. b "UTF-8") (sri b)])
                "its bytes are the cut, by the test's own digest the integrity the manifest names"))
          (let [r (get* path "br")]
            (is (= ["br" sprite] [(get-in r [:headers "Content-Encoding"])
                                  (String. ^bytes (:out (shell/sh "brotli" "-dc" :in (.readAllBytes (io/input-stream (:body r))) :out-enc :bytes)) "UTF-8")])
                "and its .br, negotiated, decodes to it"))
          (is (= 404 (:status (get* "/wb/svg/icons.lucide.svg"))) "no sprite is built at the unfingerprinted path")
          (is (= "REFUSED web-base: SVG group icons.lucide has no star, or a release's cut left it out" (href "icons.lucide/star"))
              "a drawing the cut left out is refused, saying so")
          (is (= "REFUSED web-base: no SVG group icons.unused is served: its files go in svg/icons/unused/ of the application's or a plugin's assets"
                 (href "icons.unused/dot"))
              "a group the build wrote nothing of is not served, though its files are on the classpath"))))))

(deftest a-release-built-without-svg-serves-no-sprite-and-reads-no-svg-directory
  (let [{:keys [a out]} (cut-fixture)
        _ (spit (doto (io/file a "svgfx-o/svg/flags/bad.svg") io/make-parents) (doc "<script/>"))
        sheets ["/o/a.css"] scripts ["/o/b.js"]
        result (optimise/optimise! {:roots [assets/base-root {:path "/o/" :root "svgfx-o"}] :classpath [(io/file "resources") a] :out out
                                    :bundles (wshell/linked sheets scripts)})]
    (is (not (contains? result :files)) "witness: the build wrote no sprite")
    (with-loader [out a]
      (fn []
        (is (re-matches #"web-base svg: .*/svgfx-o/svg/flags/bad\.svg .*" (str (refusal #(app-over "svgfx-o"))))
            "control: in development the same files refuse the start, so they are on the classpath and not admitted")
        (let [app (wb/handler {:routes  [["/svg" {:get (fn [r] {:status 200 :body (pr-str (:wb/svg r))})}]
                                         ["/h" {:get (fn [r] {:status 200
                                                              :body (try (wb/svg-href r (keyword (get-in r [:query-params "k"])))
                                                                         (catch ExceptionInfo e (str "REFUSED " (ex-message e))))})}]]
                               :session {:store (memory/memory-store)} :csrf false
                               :assets [{:path "/o/" :root "svgfx-o"}] :stylesheets sheets :scripts scripts :asset-manifest result})]
          (is (= "nil" (body (app (mock/request :get "/svg")))) "the release boots, serving no group: svg/ is not read")
          (is (= 404 (:status (app (mock/request :get "/wb/svg/icons.lucide.svg")))) "no sprite is built")
          (is (= "REFUSED web-base: no SVG group icons.lucide is served: its files go in svg/icons/lucide/ of the application's or a plugin's assets"
                 (body (app (mock/request :get "/h" {"k" "icons.lucide/menu"}))))
              "and a page that draws one is refused, naming the group"))))))
