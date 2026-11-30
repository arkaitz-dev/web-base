(ns dev.arkaitz.web-base.nav-probe
  "A shell with a nav, served for `test/browser/nav-check.mjs`: what no JVM test can see of
  `/wb/nav.js` — the chrome's current page following `wb/link` swaps, Back and Forward.
  `clojure -M:nav-probe [port]`. The nav holds every kind of link the script must judge:
  pages, a host's own section mark, a `false` mark, a fragment and a query of the same page,
  a link to a section of page A,
  and another origin's link to the same path. Under `/hw/<mode>` (and `/hw/<mode>/tall`, a page
  that overflows, and `/hw/aligned/themed`, whose host redefines `--wb-gap` and `--wb-measure`)
  it serves the shell's header at each `:header-width`, with `/hw.css`, whose `#hw-bleed` bleeds
  over the header's `--wb-gap` as uikit's bar does. Under `/as/<mode>` (and `/tall`, `/themed`
  and `/rtl`, whose page is written right to left) it serves the same header beside an
  `:aside`, with a nav, an identity and a footer (`/none`: the same page with no aside; `/long`:
  a word wider than main's column); under `/side/a`, `/side/b` and `/side/c`, an aside whose
  `data-wb-nav` links are swapped between. Under `/sec/…`, a header holding a
  `data-wb-nav=\"sections\"` nav — every case of a section mark: a root link, a boundary decoy,
  a deeper and a shallower prefix in both orders, a trailing slash, a stale server `true` and a
  host's `location`, a `false` that must become the mark, and links that never count (a query, a
  fragment, a hashed path, another origin) — beside a plain `data-wb-nav` nav that must stay as it
  is, and with a sections nav inside `<main>` the script must leave alone."
  (:require [dev.arkaitz.web-base :as wb]
            [dev.arkaitz.web-base.response :as response]
            [dev.arkaitz.web-base.server :as server]
            [dev.arkaitz.web-base.shell :as shell]))

(def csp "default-src 'self'; script-src 'nonce-{nonce}'; style-src 'self'")

(defn- layout [slots]
  (shell/page (assoc slots :nav (list (wb/link "/a" {:id "nav-a"} "A")
                                      (wb/link "/b" {:id "nav-b"} "B")
                                      (wb/link "/c" {:id "nav-c" :aria-current "false"} "C")
                                      [:a {:id "nav-section" :href "/a" :aria-current "true"} "Section"]
                                      [:a {:id "nav-fragment" :href "#top"} "Top"]
                                      [:a {:id "nav-query" :href "?q=1"} "Query"]
                                      [:a {:id "nav-section-of-a" :href "/a#top"} "A's top"]
                                      [:a {:id "nav-elsewhere" :href "http://example.test/a"} "Elsewhere's /a"]))))

(defn- page [label]
  (fn [_] (response/ok [:div [:p {:id "label"} label]
                        (wb/link "/c" {:id "main-c"} "C from main")])))

(def ^:private hw-css
  (str "#hw-bleed { margin-inline: calc(-1 * var(--wb-gap)); }\n"
       "#hw-fixed { position: fixed; inset-inline-end: 0; bottom: 0; inline-size: 10px; block-size: 10px; }\n"
       ;; As uikit's sticky bar makes it: sticky within the body, so the body must keep its height.
       "header.wb-header { position: sticky; inset-block-start: 0; }\n"
       ;; Chromium, launched without --hide-scrollbars, then gives the root a scrollbar that takes
       ;; 15px, so the body's width and 100vw differ.
       "::-webkit-scrollbar { inline-size: 15px; width: 15px; background: #888; }\n"))

(def ^:private hw-theme-css ":root { --wb-gap: 24px; --wb-measure: 40rem; --wb-aside: 12rem; }\n")

(defn- hw-layout [{:keys [request] :as slots}]
  (let [mode (get-in request [:path-params :mode])]
    (shell/page (assoc slots
                       :head (list [:link {:rel "stylesheet" :href "/hw.css"}]
                                   (when (.endsWith ^String (:uri request) "/themed") [:link {:rel "stylesheet" :href "/hw-theme.css"}]))
                       :header [:div {:id "hw-child"} "h" [:div {:id "hw-bleed"} "b"]]
                       :header-width (when-not (= mode "default") (keyword mode))))))

(defn- hw-page [tall?]
  (fn [_] (response/ok (list [:p {:id "hw-text"} "text"] [:div {:id "hw-fixed"}]
                             (when tall? (repeat 200 [:p "x"]))))))

(def ^:private rtl-css "html { direction: rtl; }\n")

(defn- as-layout [{:keys [request] :as slots}]
  (let [mode (get-in request [:path-params :mode]) uri ^String (:uri request)]
    (shell/page (assoc slots
                       :head (list [:link {:rel "stylesheet" :href "/hw.css"}]
                                   (when (.endsWith uri "/themed") [:link {:rel "stylesheet" :href "/hw-theme.css"}])
                                   (when (.endsWith uri "/rtl") [:link {:rel "stylesheet" :href "/rtl.css"}]))
                       :header [:div {:id "hw-child"} "h"]
                       :header-width (when-not (= mode "default") (keyword mode))
                       :nav [:span "n"]
                       :identity [:span "me"]
                       :aside (when-not (.endsWith uri "/none") [:div {:id "as-child"} "side"])
                       :footer [:span "f"]))))

(defn- long-page [_]
  (response/ok [:p {:id "hw-text"} (apply str (repeat 300 "x"))]))

(defn- side-layout [slots]
  (shell/page (assoc slots :aside [:nav {:data-wb-nav true :aria-label "Side"}
                                   (wb/link "/side/a" {:id "as-a"} "A")
                                   (wb/link "/side/b" {:id "as-b"} "B")
                                   (wb/link "/side/c" {:id "as-c"} "C")])))

(defn- sec-layout [slots]
  (shell/page (assoc slots :header (list [:nav {:data-wb-nav "sections" :aria-label "Sections"}
                                          [:a {:id "s-root" :href "/"} "Root"]
                                          [:a {:id "s-query" :href "?q=1"} "Query"]
                                          [:a {:id "s-frag" :href "#"} "Top"]
                                          [:a {:id "s-hashdeep" :href "/sec/courses/7/lessons#x"} "Lessons' top"]
                                          [:a {:id "s-other" :href "http://example.test/sec/courses/7/lessons/2"} "Elsewhere"]
                                          (wb/link "/sec/course" {:id "s-course"} "Course")
                                          (wb/link "/sec/courses/7/lessons" {:id "s-deep" :aria-current "false"} "Lessons")
                                          (wb/link "/sec/courses" {:id "s-courses"} "Courses")
                                          [:a {:id "s-cat" :href "/sec/catalogue/" :aria-current "true"} "Catalogue"]
                                          (wb/link "/sec/catalogue/3" {:id "s-cat3"} "Catalogue 3")
                                          [:a {:id "s-loc" :href "/sec/loc" :aria-current "location"} "Loc"]]
                                         [:nav {:data-wb-nav true :aria-label "Plain"}
                                          (wb/link "/sec/courses" {:id "p-courses"} "Courses")
                                          [:a {:id "p-host" :href "/sec/other" :aria-current "true"} "Other"]]))))

(def ^:private sec-pages
  "Every page of `/sec`, each linked from every other's <main>, so a step swaps to any."
  ["/sec/courses" "/sec/courses/7" "/sec/courses/7/lessons/2" "/sec/catalogue/3" "/sec/catalogue/3/x"
   "/sec/catalogue/9" "/sec/coursesx/1" "/sec/loc/1" "/sec/other"])

(defn- sec-page [path]
  (fn [_] (response/ok [:div [:p {:id "label"} path]
                        (for [to sec-pages] (wb/link to {:class "to" :data-to to} to))
                        ;; Inside <main>: the script marks no section here, nor takes a true off.
                        [:nav {:data-wb-nav "sections" :aria-label "In main"}
                         [:a {:id "m-sec" :href "/sec/courses"} "Courses"]
                         [:a {:id "m-stale" :href "/sec/catalogue/" :aria-current "true"} "Catalogue"]]])))

(defn- side-page [label]
  (fn [_] (response/ok [:div [:p {:id "label"} label] (wb/link "/side/c" {:id "main-c"} "C from main")])))

(defn handler []
  (wb/handler {:session  {:key (byte-array 16 (byte 7))}
               :routes   [["" {:wb/layouts [layout]}
                           ["/a" {:get (page "page a")}]
                           ["/b" {:get (page "page b")}]
                           ["/c" {:get (page "page c")}]]
                          ["/hw.css" {:get (fn [_] {:status 200 :headers {"Content-Type" "text/css; charset=utf-8"} :body hw-css})}]
                          ["/hw-theme.css" {:get (fn [_] {:status 200 :headers {"Content-Type" "text/css; charset=utf-8"} :body hw-theme-css})}]
                          ["/rtl.css" {:get (fn [_] {:status 200 :headers {"Content-Type" "text/css; charset=utf-8"} :body rtl-css})}]
                          ["/as/:mode" {:wb/layouts [as-layout]}
                           ["" {:get (hw-page false)}]
                           ["/tall" {:get (hw-page true)}]
                           ["/themed" {:get (hw-page false)}]
                           ["/rtl" {:get (hw-page false)}]
                           ["/none" {:get (hw-page false)}]
                           ["/long" {:get long-page}]]
                          (into ["/sec" {:wb/layouts [sec-layout]}]
                                (for [path sec-pages] [(subs path 4) {:get (sec-page path)}]))
                          ["/side" {:wb/layouts [side-layout]}
                           ["/a" {:get (side-page "page a")}]
                           ["/b" {:get (side-page "page b")}]
                           ["/c" {:get (side-page "page c")}]]
                          ["/hw/:mode" {:wb/layouts [hw-layout]}
                           ["" {:get (hw-page false)}]
                           ["/tall" {:get (hw-page true)}]
                           ["/themed" {:get (hw-page false)}]]]
               :security {:csp csp}}))

(defn -main [& [port]]
  (let [{:keys [port]} (server/start (handler) {:port (if port (Long/parseLong port) 3092)})]
    (println (str "nav-probe on http://localhost:" port "/a"))))
