(ns dev.arkaitz.web-base.shell
  "The page shell as a set of slots the host fills (SPEC §13): `:lang`,
  `:title`, `:head`, `:header`, `:header-width`, `:nav`, `:identity`, `:aside`,
  `:content`, `:footer`. `:header-width` (since 0.27.0) is how wide the header stands: `:full`, the
  default, spans the window; `:aligned` spans it with its content where `<main>`'s text
  starts and ends, never nearer the edge than `--wb-gap`; `:measure` is the column the rest
  of the page keeps.
  `:aside` (since 0.27.0) stands beside `<main>` from 48em up, `--wb-aside` (16rem) wide
  against the window's inline-start edge, its content a gap down as `<main>`'s is, with
  `<main>` centred at its measure in the room left; below 48em it sits above `<main>`. The
  nav, identity, footer and a header held to the column line up with `<main>`, and an
  `:aligned` header's content with its text. It is outside `<main>`, so a
  `wb/link` swap keeps it, and /wb/nav.js marks its current link when the links sit in a
  `data-wb-nav` element. It belongs to the layout, as the nav does: a swap keeps the aside of
  the page it leaves, so pages that do not share one are linked with a plain `<a>`.
  It is an ordinary layout — a function of one slot map — usable as the
  outermost entry of a route's `:wb/layouts` or called by the host's own
  layout. Absent slots emit nothing.

  What the shell reads from `:request`, when the request carries it: the
  stylesheets of the config's `:stylesheets` and its plugins, linked after the base's
  own and before `:head`; the negotiated locale for `lang` (SPEC §14), the CSP nonce for its own script
  tag and the CSRF token, sent on every htmx request as `X-CSRF-Token`
  through `hx-headers:inherited` on `<body>` (SPEC §15) — htmx 4 inherits
  nothing without the modifier. The config's `:scripts` and its plugins' (since 0.25.0)
  are a deferred `<script>` each, under the request's nonce, after htmx and nav.js, on
  every page: a page arrives as often swapped in as loaded whole, and a swap never runs
  a `<head>`, so no page has scripts of its own (since 0.31.0). A `<script>` the host
  writes into `:head` itself needs its own `nonce`. With the config's `:asset-manifest`
  (since 0.31.0) the shell links two files in their place — every stylesheet joined in one,
  every script in another, each with its `integrity` — as a release build wrote them.

  The token goes on `<body>` only when the page uses it: when the rendered body
  carries an htmx attribute (`hx-…` or `data-hx-…`), or when its content already
  read the token for a form. Reading it is what writes it into the session, so a
  page with neither — a public page, crawled — leaves no session behind. The body
  is rendered before that decision, so a form or an htmx attribute inside lazy
  content counts. What it cannot see is htmx reached from a script
  (`htmx.ajax`, `fetch`) on a page with neither, or attributes under a prefix the host
  configured for htmx in place of `data-hx-`: such a page puts `security/csrf-meta` in
  `:head`, which reads the token."
  (:require [dev.arkaitz.web-base.render :as render]
            [dev.arkaitz.web-base.security :as security]
            [hiccup2.core :as h]))

(def css-path "/wb/wb.css")
(def htmx-path "/wb/htmx.min.js")
(def nav-path
  "The base's own script that moves the focus to `<main>` after `wb/link` swaps it."
  "/wb/nav.js")

(defn- csrf-headers
  "The token is base64: no quote or backslash can reach the JSON."
  [token]
  (str "{\"" security/csrf-header "\":\"" token "\"}"))

(def ^:private htmx-attribute
  "An attribute htmx acts on, as the body renders it: htmx 4 reads both prefixes. Text
  that merely spells one only makes the shell send the token, as it always did."
  #"(?i)\s(?:data-)?hx-[a-z]")

(defn- token-for
  "The token, read only when `body` — the rendered body — needs it."
  [request body]
  (when (or (some-> (::security/csrf-used request) deref)
            (re-find htmx-attribute body))
    (security/csrf-token request)))

(def ^:private header-classes
  {nil "wb-header" :full "wb-header" :aligned "wb-header wb-header--aligned" :measure "wb-header wb-header--measure"})

(defn- header-class
  "Refused whether or not there is a header: a misspelt width is a mistake either way."
  [width]
  (or (get header-classes width)
      (throw (ex-info "web-base: :header-width is one of :full, :aligned or :measure" {:slot :header-width :value width}))))

(defn linked
  "What a page links, in order, given the config's stylesheets and scripts (its plugins'
  among them): `{:css [...] :js [...]}` — the base's stylesheet before them all, htmx and
  nav.js before every script, each once. A release build joins exactly these."
  [stylesheets scripts]
  {:css (vec (distinct (cons css-path stylesheets)))
   :js  (vec (distinct (concat [htmx-path nav-path] scripts)))})

(defn page
  [{:keys [lang title head header header-width nav aside content footer request] who :identity}]
  (let [hclass (header-class header-width)
        lang  (or lang (:wb/locale request))
        nonce (:wb/nonce request)
        body  (render/html (list (when header [:header {:class hclass} header])
                                 (when nav [:nav.wb-nav nav])
                                 (when who [:div.wb-identity who])
                                 ;; Focusable from a script, never by Tab: where /wb/nav.js puts the focus after a swap.
                                 (let [main [:main.wb-main {:tabindex "-1"} content]]
                                   (if aside [:div.wb-columns [:aside.wb-aside aside] main] main))
                                 (when footer [:footer.wb-footer footer])))
        token (token-for request body)]
    [:html (cond-> {} lang (assoc :lang lang))
     [:head
      [:meta {:charset "utf-8"}]
      [:meta {:name "viewport" :content "width=device-width, initial-scale=1"}]
      (when title [:title title])
      (if-let [{:keys [css js]} (:wb/bundles request)]
        (list [:link {:rel "stylesheet" :href (:path css) :integrity (:integrity css)}]
              [:script (cond-> {:src (:path js) :integrity (:integrity js) :defer true} nonce (assoc :nonce nonce))])
        (let [{:keys [css js]} (linked (:wb/stylesheets request) (:wb/site-scripts request))]
          (list (for [href css] [:link {:rel "stylesheet" :href href}])
                (for [src js] [:script (cond-> {:src src :defer true} nonce (assoc :nonce nonce))]))))
      head]
     [:body (cond-> {} token (assoc (keyword "hx-headers:inherited") (csrf-headers token)))
      (h/raw body)]]))
