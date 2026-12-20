(ns dev.arkaitz.web-base.svg-probe
  "A page of SVGs, served for `test/browser/svg-check.mjs`: what no JVM test can see — that a
  group of colours, served as a stack of views, draws each drawing alone through an `<img>`,
  with its gradient, clip, mask and pattern, in a real engine, under the base's own CSP; and
  that a group of icons still paints in the text's colour through a `<use>`.
  `clojure -M:svg-probe [port]`.

  The drawings are written here, into a directory of their own put on the class loader the
  handler is built under, so this file is the whole of what the check ran against. They sit in
  the group `scenes` side by side, in name order: `clip` has a viewBox whose origin is not
  zero, `grad` is the widest and `mask` the tallest, so a stack that misplaces a drawing, or a
  view that frames the wrong place, shows a neighbour's paint or none. Some images are of
  another shape than their drawing — wider, square, or given only a width — where a view
  shows the stack around it; and `stretch` asks to be stretched, which only its view can do."
  (:require [clojure.java.io :as io]
            [dev.arkaitz.web-base :as wb]
            [dev.arkaitz.web-base.response :as response]
            [dev.arkaitz.web-base.server :as server])
  (:import [java.io File]
           [java.net URL URLClassLoader]
           [java.nio.file Files]
           [java.nio.file.attribute FileAttribute]))

(def drawings
  "`{path text}` under the probe's root."
  {"svgprobe/svg/scenes/clip.svg"
   (str "<svg xmlns=\"http://www.w3.org/2000/svg\" viewBox=\"-10 -10 20 40\">"
        "<defs><clipPath id=\"left\"><rect x=\"-10\" y=\"-10\" width=\"10\" height=\"40\"/></clipPath></defs>"
        "<rect x=\"-10\" y=\"-10\" width=\"20\" height=\"40\" fill=\"#00aa00\" clip-path=\"url(#left)\"/></svg>")
   "svgprobe/svg/scenes/grad.svg"
   (str "<svg xmlns=\"http://www.w3.org/2000/svg\" viewBox=\"0 0 300 200\">"
        "<defs><linearGradient id=\"g\" x1=\"0\" x2=\"1\"><stop offset=\"0\" stop-color=\"#ff0000\"/><stop offset=\"1\" stop-color=\"#0000ff\"/></linearGradient></defs>"
        "<rect width=\"300\" height=\"200\" fill=\"url(#g)\"/></svg>")
   "svgprobe/svg/scenes/mask.svg"
   (str "<svg xmlns=\"http://www.w3.org/2000/svg\" viewBox=\"0 0 40 400\">"
        "<defs><mask id=\"top\"><rect width=\"40\" height=\"200\" fill=\"#fff\"/></mask></defs>"
        "<rect width=\"40\" height=\"400\" fill=\"#880088\" mask=\"url(#top)\"/></svg>")
   "svgprobe/svg/scenes/pattern.svg"
   (str "<svg xmlns=\"http://www.w3.org/2000/svg\" viewBox=\"0 0 40 40\">"
        "<defs><pattern id=\"p\" width=\"20\" height=\"20\" patternUnits=\"userSpaceOnUse\"><rect width=\"10\" height=\"10\" fill=\"#ff8800\"/></pattern></defs>"
        "<rect width=\"40\" height=\"40\" fill=\"url(#p)\"/></svg>")
   "svgprobe/svg/scenes/stretch.svg"
   (str "<svg xmlns=\"http://www.w3.org/2000/svg\" viewBox=\"0 0 10 10\" preserveAspectRatio=\"none\">"
        "<rect width=\"5\" height=\"10\" fill=\"#ff0000\"/><rect x=\"5\" width=\"5\" height=\"10\" fill=\"#0000ff\"/></svg>")
   "svgprobe/svg/icons/probe/dot.svg"
   "<svg xmlns=\"http://www.w3.org/2000/svg\" viewBox=\"0 0 10 10\"><rect width=\"10\" height=\"10\"/></svg>"})

(def ^:private css
  (str "body { margin: 0; background: #fff; }\n"
       "img { display: block; margin: 4px; }\n"
       "#icon { color: #008000; }\n"))

(defn- page [request]
  (let [img (fn [id k w h] [:img {:id id :src (wb/svg-href request k) :width w :height h :alt ""}])]
    (response/ok [:div
                  (img "grad" :scenes/grad 150 100)
                  (img "clip" :scenes/clip 40 80)
                  (img "mask" :scenes/mask 20 200)
                  (img "pattern" :scenes/pattern 80 80)
                  (img "grad-small" :scenes/grad 30 20)
                  (img "pattern-wide" :scenes/pattern 240 80)
                  (img "mask-wide" :scenes/mask 200 200)
                  [:img {:id "grad-auto" :src (wb/svg-href request :scenes/grad) :width 150 :alt ""}]
                  (img "stretch" :scenes/stretch 200 20)
                  [:p {:id "icon"} [:svg {:width 40 :height 40 :aria-hidden "true"} [:use {:href (wb/svg-href request :icons.probe/dot)}]]]])))

(defn- layout [{:keys [content]}]
  [:html [:head [:link {:rel "stylesheet" :href "/probe.css"}]] [:body content]])

(defn- root ^File []
  (let [d (.toFile (Files/createTempDirectory "svgprobe" (make-array FileAttribute 0)))]
    (doseq [[rel text] drawings]
      (let [f (io/file d rel)]
        (io/make-parents f)
        (spit f text :encoding "UTF-8")))
    d))

(defn handler
  "The probe's handler, its drawings read from a fresh directory while it is built."
  []
  (let [t (Thread/currentThread)
        before (.getContextClassLoader t)]
    (.setContextClassLoader t (URLClassLoader. (into-array URL [(.toURL (.toURI (root)))]) before))
    (try
      (wb/handler {:session {:key (byte-array 16 (byte 7))}
                   :csrf    false
                   :routes  [["/" {:get page :wb/layouts [layout]}]
                             ["/probe.css" {:get (fn [_] {:status 200 :headers {"Content-Type" "text/css; charset=utf-8"} :body css})}]]
                   :assets  [{:path "/p/" :root "svgprobe"}]})
      (finally (.setContextClassLoader t before)))))

(defn -main [& [port]]
  (let [{:keys [port]} (server/start (handler) {:port (if port (Long/parseLong port) 3093)})]
    (println (str "svg-probe on http://localhost:" port "/"))))
