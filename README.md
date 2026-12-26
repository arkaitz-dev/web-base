# web-base

[![Clojars Project](https://img.shields.io/clojars/v/dev.arkaitz/web-base.svg)](https://clojars.org/dev.arkaitz/web-base)

A super-micro-framework for server-rendered Clojure web applications: the
operational plumbing a project plugs in so it does not reassemble it every time.
Server-rendered HTML with [htmx 4](https://four.htmx.org) and
[Hiccup](https://github.com/weavejester/hiccup), routing with
[reitit](https://github.com/metosin/reitit), Jetty behind two functions.

`SPEC.md` says what it is and why every boundary sits where it sits. This file
says how to use it.

## The two rules

**A library you call, never a framework that calls you.** The host wires the
modules explicitly. There is no plugin registry, no auto-discovery, no hook
system, no ambient global state: configuration is passed in. A plugin (since 0.11.0)
is a value the host passes, not something the base finds — see "Plugins".

**The membership test.** Before adding anything: would a bicycle rental or a
clinic's appointment book need this, unchanged? If not, it does not belong here.

## Coordinates

```clojure
;; deps.edn — from Clojars
dev.arkaitz/web-base {:mvn/version "0.37.0"}

;; or straight from git, to track a commit
dev.arkaitz/web-base {:git/url "https://github.com/arkaitz-dev/web-base"
                      :git/sha "<commit>"}
```

The badge at the top is the version actually published.

The library depends on `metosin/reitit-ring`, `hiccup`, `ring-jetty-adapter`,
`tools.logging`, `tempura`, `ring-anti-forgery` and `integrant` — and nothing
else reaches your classpath. Coercion is passed through: bring malli, spec or
schema yourself. For malli it is `metosin/reitit-malli` at the version of the
`reitit-ring` web-base declares (`0.10.1`): eight jars on your production classpath,
malli and `org.clojure/test.check` among them, about 300 KB together (measured
2026-11-06). Malli's `:uuid` takes an upper-case spelling too, so `/courses/6B33…` and
`/courses/6b33…` reach the same handler with the same coerced id: two URLs per row,
unless the host redirects one to the other.

## Quick start

```clojure
(require '[dev.arkaitz.web-base :as wb] '[dev.arkaitz.web-base.response :as response])

(def app (wb/handler {:routes  [["/" {:get (fn [_] (response/ok [:h1 "Hello"]))}]]
                      :session {:key (System/getenv "WB_SESSION_KEY")}}))  ; (session/generate-key), once

(def server (wb/start #'app {:port 3000}))
```

That is a page inside the default shell, with the security headers, a request id, CSRF
and a signed session. Signing people in is auth-base's plugin, and a database with
sessions in a row is db-base's: one line each under `:plugins`, shown in their READMEs.
"A host, in full" below is every key at once; the sections after it are the reference.

## What it gives you

- **Routing and a page shell.** Routes are reitit data. A route declares its
  layout stack in route data (`:wb/layouts`, outermost first; nested routes
  concatenate). Handlers return a Ring response whose `:body` is Hiccup —
  `response/ok` builds it; the base renders it through the stack — the whole
  stack for a navigation, nothing for an htmx swap, or exactly the height the
  handler names with `:wb/height`.
- **A gate that speaks htmx.** `:wb/gate` is a predicate over the request, declared
  on a route or on the parent of a group of them — then every route nested there is
  gated, including one added later without a word. A refusal becomes a `303` for a navigation, an `HX-Redirect` for an
  htmx swap (never a `302` htmx would follow into its target), or a `403` when a
  subject is present.
- **Errors as data with three renderings** — page, fragment, plain text — chosen
  per request, never a whole page inside a swap.
- **Sessions** over Ring's store protocol, cookie store by default, the signing
  key never generated at startup, `Secure`/`HttpOnly`/`SameSite=Lax` by default,
  and `session/rotate` for the moment someone logs in.
- **A request id** on every request, response and log line.
- **Locale negotiation** with a Tempura dictionary: `:wb/locale` and `:wb/tr` on
  every request, `<html lang>` that never lies.
- **Web security**: `nosniff`, `X-Frame-Options`, `Referrer-Policy`, optional
  HSTS, a per-request CSP nonce, CSRF through ring-anti-forgery, opt-in proxy
  headers. Static assets answer before the session, are revalidated on every load
  (`Cache-Control: no-cache`, since 0.19.0) and answer `304` only to their own date
  (since 0.20.0), so a deploy's stylesheet — or a rollback's — reaches a returning
  browser at once. A date at or before 1980-01-02 is no date (since 0.21.0): it is the
  constant a build that clamps file times writes, under which new bytes would read as
  unchanged, so such an asset is sent whole on every load. Do not clamp the jar's own
  time — a jar's assets are dated by it.
- **Test helpers** for the host's own suite: the cookies a response set, the
  CSRF token a page carries, a request shaped like an htmx swap.
- **Lifecycle** as plain `start`/`stop` functions; an optional Integrant
  namespace for hosts that use it, and an optional one that lets the whole
  thing compile to a native binary.

What it does not do: authenticate, authorise, persist, or know your domain.

## A host, in full

```clojure
(ns my.app
  (:require [dev.arkaitz.web-base :as wb]
            [dev.arkaitz.web-base.response :as response]
            [dev.arkaitz.web-base.security :as security]   ; csrf-field, in a view with a form
            [dev.arkaitz.web-base.session :as session]
            [dev.arkaitz.web-base.shell :as shell]
            [reitit.coercion.malli :as malli-coercion]))

(defn my-shell [{:keys [content request] :as slots}]
  (shell/page (assoc slots
                     :title    "My app"
                     :nav      [:a {:href "/"} "Home"]
                     :identity (if-let [who (:wb/subject request)] (str "hi, " who) "anonymous")
                     :content  content)))

(defn home [{:keys [wb/tr]}]
  (response/ok [:p (tr :hi)]))

(defn private [request]
  (response/ok [:p (str "Only you, " (:wb/subject request))] {:slots {:title "Private"}}))

(defn login [request]
  ;; the host authenticates however it likes; the base only learns a subject exists
  (session/rotate (response/see-other "/private")
                  (assoc (:session request) :subject (get-in request [:form-params "name"]))))

(def app
  (wb/handler
   {:routes     [["" {:wb/layouts [my-shell]}
                  ["/" {:get home}]
                  ["/login" {:post login}]
                  ["" {:wb/gate wb/subject-present?}   ; every route below is private
                   ["/private" {:get private}]]]]
    :coercion   malli-coercion/coercion
    :subject-fn #(get-in % [:session :subject])
    :login-path "/login"
    :session    {:key (System/getenv "WB_SESSION_KEY")}   ; base64 of 16 bytes
    :static     {:root "public"}
    :i18n       {:dict {:en {:hi "Hello"} :es {:hi "Hola"}} :default-locale :en :locales [:en :es]}
    :security   {:csp "default-src 'self'; script-src 'nonce-{nonce}'"}}))

(def server (wb/start #'app {:port 3000}))   ; => {:server … :port 3000}; (wb/stop server)
```

A method's value is the handler itself or a map with `:handler` and reitit's
`:parameters`. Without a coercion a path parameter is reitit's, a string under
`:path-params` — `/things/:id` answers `{:id "7"}`; with one, `(:parameters request)`
holds it typed.

Gate the group, not each route: a private route added under the gated parent is
private without anyone remembering to say so. Public routes, a login included, go
outside it. A child's own `:wb/gate` composes with the parent's — both must admit, the
parent asked first (since 0.16.0; before, it replaced it, and one line under a
members-only group opened it to anybody signed in) — and a child's `nil` keeps the
parent's. A child can narrow a group and never widen it, so a page that must be public
moves out of the group. A composed gate is a new function, identical to none of its
parts; it lists them, flattened, under `:wb/gates` in its metadata, for a test that names
the gates a route is guarded by — `testing/router` compiles routes as the handler does,
where reitit's own `ring/router` would still show the child's gate alone. A gate under a
method of a route with routes under it is refused, as is a gated route whose
`:middleware ^:replace […]` drops the base's: reitit lets a child replace either.

A refused navigation — a GET or HEAD, not a swap — is sent to `login-path?next=<the
page, with its query>` (since 0.10.0), so a sign-in can return there; a refused POST or
swap goes to `login-path` alone, having no page to return to. The base never reads
`next` back: whoever does must check it is a local path, since anybody can type one
(auth-base does). Every response to a request with a subject, or one that writes the
session, or whose page read the CSRF token, carries `Cache-Control: no-store` unless the
handler said how it may be cached: it is somebody's own.

A detour of the host's own — an organisation not chosen yet — is route middleware
after the gate, sending the visitor away the way the gate does:

```clojure
(defn wrap-org [handler]
  (fn [request]
    (if (current-org request) (handler request) (wb/redirect-for request "/orgs"))))
```

A second `:wb/gate` would not do: a gate's refusal goes to the login page or is a 403,
never to a page of the host's choosing.

**A resource that is not yours is a 404** (since 0.22.0). A gate answers a signed-in
stranger 403, which tells them the course exists, and runs before coercion, seeing the
raw id. `:wb/guard (fn [request] truthy)` runs after coercion, the last of the base's own
middleware — a route's own `:middleware` runs after it, so it cannot feed the guard —
and its no is the 404 a path no route matches — the same response, headers and all, for
a stranger signed in or not:

```clojure
["/courses/:id" {:parameters {:path [:map [:id :uuid]]}
                 :wb/guard   (fn [r] (member? ds (:wb/subject r) (get-in r [:parameters :path :id])))}
 ["" {:get course-page}]
 ["/assignments" {:get  assignments
                  :post {:wb/guard teaches? :handler add-assignment}}]]   ; the POST narrows
```

Guards compose as gates do — parent, then route, then method, each asked only if the
one before admitted — and a child's `nil` keeps its parent's. One may sit under a method
of a route with no routes under it; under a method of a route with children it is
refused, as a gate is, since a child's method data would drop it. A guard that throws is
a 500, never a refusal. Its answer is a yes or a no and nothing else: a handler that needs
the row reads it again. And a multipart route still parses its body before any of this —
a non-member's upload is written to disk, bounded by the route, and deleted when the 404
is sent.

`(testing/route-checks router)` reads which predicates check which endpoint, as
`{[path method] {:gates [g …] :guards [f …]}}` over `testing/router` or `wb/router`: a
test that declares an application's authorisation reads both, so a POST that lost its
guard shows in its own row.

### Sessions

The session travels in a cookie signed with a 16-byte key. Generate one once, in
a REPL, and keep it in the environment or in the file the last section of this
README describes:

```clojure
(dev.arkaitz.web-base.session/generate-key)   ; => "AAECAwQFBgcICQoLDA0ODw=="
```

The base refuses to invent one: a key generated at startup destroys every session
on every deploy, silently, and differs per instance when there is more than one.
Changing the key later has the same effect on purpose — it is how you invalidate
everything at once.

**Rotate the session on login. This one is yours to call.** The mechanism belongs
to the base and the moment belongs to you, because only your code knows when
someone has just authenticated:

```clojure
(session/rotate (response/see-other "/private")
                (assoc (:session request) :subject who))
```

It is the defence against session fixation, and skipping it produces no symptom
at all: everything works, and an attacker who planted a session id before the
login still holds a valid one after it.

The CSRF token does not cross the rotation — copying the old session, as above, drops
it. The new session always holds a fresh one (since 0.21.0), which the next page renders
after a redirect; a login that
renders a page through the base shows the fresh token its new session holds, as long as
the token is read in a layout (a form the handler built before rotating would carry the
old one, and is logged by name). An htmx login answered with a fragment makes htmx reload
the page (`HX-Refresh`), since only a whole page can replace the token in `<body>`.

**On `http://localhost`, opt out of `Secure`.** The cookie carries
`Secure`/`HttpOnly`/`SameSite=Lax` by default, and a browser drops a `Secure`
cookie sent over plain HTTP without a word, so you get no session and no error:

```clojure
:session {:key … :cookie-attrs {:secure false}}   ; development only
```

The default is the safe one so that the opt-out is the thing you write, not the
thing you forget. And note what the cookie store cannot do: a cookie session
cannot be revoked from the server, it only expires. Pass your own `:store` — any
implementation of Ring's session store protocol — when you need to end a session
on demand.

**A session that slides as it is used** (since 0.15.0). `:renew {:every-ms n
:absolute-ms m}` writes a used session again once `every-ms` has passed since it was last
written, and sends its cookie again, so the store and the browser both count the lifetime
afresh — until `absolute-ms` after the sign-in, past which it is left to expire:

```clojure
:session {:store store :cookie-attrs {:max-age 3600}
          :renew {:every-ms 600000 :absolute-ms 43200000}}   ; every 10 min, at most 12 h
```

A page in steady state still writes nothing: one write per window, none for a visitor
with no session. A response that sets `:session` itself — a sign-in's `rotate`, a
sign-out's nil, a revocation — is never replaced; when it writes the same session — a
CSRF token — that write is the renewal, and its cookie goes again too. The stamps live in
the session map under `:dev.arkaitz.web-base.session/renewed-at` and `/born-at`, so it
works over any store, the cookie included; a session from before `:renew` was on is
renewed and stamped at its next request. With a `:max-age`, `every-ms` must be shorter
than it or the base refuses to build, and over a store the longest a session's cookie can
live is `absolute-ms` plus one `:max-age`. Under the cookie store every write seals a new
value that Ring sends with its `Max-Age`, so a handler's write past the cap still slides
it: the cap there bounds renewal, not the handler.

A renewal writes the session as its request read it, onto an existing key. So a change
another request of the same session commits in between — a CSRF token, a flash — is lost,
as with any two Ring writes that overlap, at most once per window; a store whose
`write-session` creates a row that is gone — Ring's `MemoryStore` does — would bring back
a session ended by a concurrent sign-out (db-base's updates and never inserts on that
path); and under the cookie store, a renewal answered after a sign-out's can set the old
cookie again, which that store could never revoke anyway.

### Configuration keys

| key | meaning |
|---|---|
| `:routes` | reitit route data (required) |
| `:session` | `{:key base64-or-bytes}` or `{:store ring-session-store}` (required); `:cookie-attrs`, `:cookie-name` (default `ring-session`) and `:renew {:every-ms :absolute-ms}` optional |
| `:subject-fn` | request → subject or nil; default: always nil. It runs just inside the session (since 0.17.0) and sees the session and the headers — no parameter, translation or CSRF token, all computed after it |
| `:login-path` | where a refusal without a subject goes; required iff a route has `:wb/gate`, and then a route of the router that answers GET and is not gated itself (since 0.13.0) |
| `:coercion` | a reitit coercion, passed through |
| `:static` | `create-resource-handler` options for the host's assets, e.g. `{:root "public"}` |
| `:error-layout` | slot function used for error pages: receives `:content`, `:request`, `:error` |
| `:i18n` | `{:dict tempura-dict :default-locale k :locales [k …] :locale-fn (fn [request] preferences)}` — `:locales` are the languages the site speaks, the default alone when absent (since 0.12.0); a `:dict` entry in any other is refused |
| `:security` | `{:frame-options "DENY" :csp "…{nonce}…" :hsts {:max-age seconds} :proxy-hops n}` — HSTS's `max-age` is seconds, the header's own unit (a year is `31536000`); a value past a billion is refused as milliseconds. `:frame-options` is for browsers without CSP: a CSP that says `frame-ancestors` governs where both are sent, so relax framing there |
| `:csrf` | `false` to disable the anti-forgery token; on for anything else |
| `:sessionless` | `{"/health" handler "/api/" api}`: answered before the session — no session read or written, no CSRF, no locale, no subject; the request id, security headers and body limit still apply. A path ending in `/` takes everything under it (an exact path wins, a longer prefix over a shorter); `/` itself is refused. A handler may be a var; a path or prefix that covers one of `:routes` is refused |
| `:max-body-bytes` | the largest request body read, `200000` by default — counted however it is sent, with a length or without; past it, a 413 (since 0.10.0) |
| `:assets` | `[{:path "/name/" :root "classpath/prefix"}]`: resource roots served beside `/wb/`, before the session, with 304s; a path is one lower-case segment, never `/wb/`, never covering a route or a sessionless path (since 0.11.0). A root serves every resource under its classpath prefix, so a prefix that also holds migrations or configuration serves them too: give scripts and images a prefix of their own, `app/js` at `/js/`. A host's `:static` already serves `public/` with the same revalidation |
| `:stylesheets` | `["/app.css"]`: linked by the shell after `wb.css`, a plugin's before the host's, on every page and error page drawn with the shell (since 0.11.0) |
| `:scripts` | `["/js/app.js"]`: loaded by the shell on every page and error page it draws, after `/wb/nav.js`, each deferred under the CSP nonce, a plugin's before yours; local paths, each given once. They are the only scripts a page loads: no page has its own (since 0.31.0), because a page arrives swapped in as often as whole (since 0.25.0) |
| `:plugins` | values contributing the keys above; see "Plugins" (since 0.11.0) |
| `:asset-manifest` | `{:css {:path "/wb/base-3f9a2c1b.css" :integrity "sha256-…" :members […]} :js {…}}`, written by a release build: the two bundles are served `immutable` and linked by the shell, each with its integrity, in place of the files they join; checked at construction against the bytes served and against what the shell links; and `:files`, single files served `immutable` under a fingerprint (since 0.32.0); see "Assets for production" (since 0.30.0; this shape since 0.31.0) |

Every malformed or missing required value fails at construction, naming the key, and
every refusal the base throws says `web-base:` first, so a host's log names who refused.

Unknown keys at the top level are yours — the base ignores them. **Inside the maps the
base owns they are refused** (since 0.8.0, a breaking change): `:session`, `:security`
and its `:hsts`, `:i18n` and `:static` each take exactly the keys above (`:static` takes
reitit's `create-resource-handler` options), and anything else fails at construction as
`{:config-key [:security :hts]}`, because a misspelt `:hts` would otherwise serve without
HSTS and say nothing. `:cookie-attrs` is Ring's map and Ring refuses an unknown attribute
itself, at the first cookie it writes.

### Plugins

A plugin is a value a library prepares from the keys you would otherwise write
yourself — routes, sessionless routes, a dictionary, an asset root with its stylesheets
and scripts, and at most one `:subject-fn`, `:login-path` and `:session` — and you hand it over:

```clojure
(wb/handler {:routes  (routes/app db)
             :plugins [(db-web/plugin db {…}) (auth-web/plugin ceremony {…})]
             :i18n    {:default-locale :es}})
```

`(wb/expand config)` answers the plain config the plugins stand for; `handler` builds
from nothing else, so what a plugin adds is one call away at the REPL. The rules:
routes are yours first, then each plugin's; sessionless paths, asset roots and
stylesheets are unions, a path given twice refused; so are scripts (since 0.25.0), each a
plain path under the plugin's own asset path — no backslash, space or `.`/`..` segment,
spelt or percent-encoded, which a browser would resolve out of it; each plugin owns the dictionary keys
it brings per locale, and your `:i18n :dict` is merged over them key by key, so you can
reword any string a plugin ships; `:default-locale`, `:locales` and `:locale-fn` are
yours alone, and a plugin's dictionary is taken only in the languages you list — an
English-only site stays English whatever a plugin speaks (since 0.12.0);
for `:subject-fn`, `:login-path` and `:session` your value wins (an explicit nil is no
value), one plugin may supply a missing one, and two are refused. Every collision fails
at construction, naming the plugins and the key. A plugin names one asset root, `{:path
"/ab/" :root "…"}`, where yours is a vector of them. A plugin's routes are siblings of
yours, not children: they bring their own layouts and gates and inherit none of yours.

The base finds no plugin and calls none on its own: a plugin brings no middleware, no
hook and no lifecycle, only keys you could have written. A library whose plugin needs
more is asking the base to become a framework, which it will not.

### The wiring order

It is the product, so it is written down, outermost first:

```
request-id → security headers → proxy (opt-in) → body limit → [assets, sessionless]
→ error boundary → session → subject → charset 415 → escape 400 → params → NUL 400
→ i18n → declared-length 413 → multipart (declared routes) → csrf
→ router: error → gate → render → coercion → handler
```

The subject is computed just inside the session (since 0.17.0; it was innermost), so a
`:locale-fn` reads `(:wb/subject request)` — a person's chosen language — and the page of
a refused upload or CSRF token knows who asked.

A body whose declared length is past its bound is never read (since 0.23.0). The body
limit puts an empty body in its place and passes the request on, and just inside i18n,
outside multipart and CSRF, it is answered with your `:error-layout`'s 413 page — the
datum `{:status 413 :wb/limit :body}`, with the session, subject and negotiated
language present, the htmx fragment or text where those are asked for — while the
multipart parse, CSRF and the route never run. A `:sessionless` path is still answered
at once, by its own `:render-error` or the base's page, and so is an asset its handler
would serve; a request to an asset path that serves nothing goes on to your page. A
body sent in chunks or with a false length is found past its bound only as it is read,
by the parameter parser outside i18n, so that one is still the base's page — browsers
declare the length and do not send it. A refused request now reads its session (one
read, as any request does) and asks the subject function once; with `:renew`, a
session due for renewal is renewed by it, as by any response.

The outer error boundary exists for what throws before the router — a session store
whose database is down, above all, or a subject function that fails: that is the base's
500 page (fragment, text), logged once, never the exception at the adapter. It is the
base's own page, never your `:error-layout`: out there the request has no session,
translations or subject for a layout to read, and a layout that threw would have nothing
left to catch it. No negotiated language either, since i18n is inside. `:sessionless`
routes that throw get the same page, for the same reason, unless the path brought its own
`:render-error` (since 0.17.0; see "An API beside the pages").

A route may add its own `:middleware` in route data; reitit merges it
**innermost**, inside the base's four, so it wraps the handler only. It sees
a handler's exception before `error` does; it does not see a layout, gate or
coercion failure, nor the default 404. `:middleware ^:replace […]` replaces the
base's four as well, silently. Three things a host may want there:

- a stack trace in the browser during development — `ring-devel`'s
  `wrap-stacktrace`, or your own catcher; in production a 500 is logged with its
  stack under the request id the response carries in `X-Request-Id`;
- `ring.middleware.flash/wrap-flash` — with a hazard: it consumes the flash on
  any request that carries it, so an htmx fragment (a poll, a keyup in flight)
  arriving between the 303 and the navigation eats the message. Consume it only
  when `(not (htmx/partial-request? request))`;
- `ring.middleware.keyword-params/wrap-keyword-params` — note Ring's merged
  `:params` lets a query-string key shadow a form field — `wb/param` reads the body
  first on a POST — and reitit's `:parameters` give typed, keyword access without that.

### Responses

`(response/ok body)` is `{:status 200 :body body}`; `(response/ok body {:slots m
:height n})` adds `:wb/slots` and `:wb/height`. `(response/see-other path)` is
the 303 after a classic form. A 404 or 403 the handler decides is
`(error/throw! {:status 404})`: it reaches the error renderer, not the layouts. A thing
that exists but is not the subject's is a 404 too — "not yours" answered as "not found",
so an id tried at random says nothing about what exists. For a whole subtree of such
things, `:wb/guard` says it once on the route, as "A host, in full" shows.

`:wb/height` is rarely written. A navigation renders the whole stack and an htmx
swap renders none of it; name a height only for the cases in between — a tab
swap that wants its section but not the shell, or `0` for a script's `fetch` that swaps
the answer in itself. It counts from the innermost
layout, so an outer layout added later never invalidates a height already
written.

### Layouts

A layout is a function of one map of slots: `:content`, `:request`, plus whatever
the handler put under `:wb/slots`. Nesting is composition. `shell/page` is one
such layout, with slots `:lang :title :head :header :header-width :nav :identity
:aside :content :footer`. `:header-width` (since 0.27.0) is `:full`, the default, a header that
spans the window; `:aligned`, one that spans it with its content where `<main>`'s text
starts and ends, never nearer the edge than `--wb-gap`; or `:measure`, the page's column.
`:aside` (since 0.27.0) stands beside `<main>` from 48em up, `--wb-aside` (16rem) wide against
the window's inline-start edge, its content a gap down as `<main>`'s is, and `<main>` is
centred at its measure in the room left; below 48em the aside sits above `<main>`. The nav,
the identity, the footer and a `:measure` header line up with `<main>`, and an `:aligned`
header's content with its text. It is outside `<main>`, so a `wb/link` swap keeps it, and
`/wb/nav.js` marks its current link when its links sit in a `data-wb-nav` element. Like the
nav it belongs to the layout: a swap keeps the aside of the page it leaves, so pages that do
not share one are linked with a plain `<a>`. uikit-base's `sidenav` is one to put there. The
shell links `/wb/wb.css` (structural CSS, every colour a `--wb-*` custom
property you redefine), `/wb/htmx.min.js` and `/wb/nav.js` (since 0.24.0, see "htmx"), and puts the CSRF token in
`hx-headers:inherited` on `<body>` so every htmx request carries it — on a page whose
markup uses htmx (an `hx-…` or `data-hx-…` attribute) or a form (since 0.18.0). Classic
forms add `(security/csrf-field request)`. Read the token through those two, while the
handler runs, and never from `:anti-forgery-token` directly.

**A script that calls the server** (since 0.22.0) — a `fetch`, `htmx.ajax`, a drag that
saves an order — is one of the config's `:scripts`, loaded on every page, and the page it
acts on carries the token where the script reads it:

```clojure
{:scripts ["/js/reorder.js"]}                         ; the config: every page
(response/ok (view r) {:slots {:head (security/csrf-meta r)}})   ; the page it acts on
```

There are no scripts of a route or of a page (since 0.31.0, when the route's
`:wb/scripts` and the shell's `:scripts` slot went): htmx swaps a page in as often as it
loads one, and a swap never runs a `<head>`, so a script tied to one page was there or
not by the way the visitor arrived. Such a script listens on `document` and acts only
where its markup is. `(security/csrf-meta request)` is `<meta name="csrf-token" content=…
data-header="X-CSRF-Token">`, so the script spells neither the token nor the header:
`headers[m.dataset.header] = m.content`. It is nil for an anonymous visitor, whose
session holds no token and whose requests CSRF checks by their origin; a script that
finds no meta sends no header. Reading it marks the token used, as a form does, so the
shell sends it from `<body>` too. A path here runs under the page's nonce, so it must
serve the host's own code — never a directory of uploads.

**CSRF has two checks** (since 0.21.0). A token is born only when the session rotates —
`session/rotate`, at sign-in — and a session holding one needs it on every POST, PUT,
PATCH and DELETE, as before. A session holding none — every anonymous visitor, a cart
included — is checked by what the browser says of the request's origin:
`Sec-Fetch-Site` `same-origin` or `none` passes, `same-site` and `cross-site` are
refused; a browser that sends no `Sec-Fetch-Site` (Safari before 16.4) passes when its
`Origin` is this scheme and this `Host`; a request with neither is refused. So
`csrf-field` and `csrf-token` answer nil for an anonymous visitor, and a public page with
forms writes no session row and stays cacheable. A program that POSTs belongs under
`:sessionless`. **Behind a proxy that ends TLS, set `:proxy-hops`** — without it the
scheme reads `http`, and the `Origin` fallback refuses every older Safari — and pass the
`Host` the browser sent through unchanged (nginx's `proxy_set_header Host $host`, never
`$proxy_host`).

A layout receives the request as the router saw it: what a route's own `:middleware` adds
never reaches it, because that middleware sits innermost, around the handler alone. What
a layout, a gate and a handler all need about the person — a role, a time zone, the
address they signed in with — belongs in the subject: compose `:subject-fn` so it answers
a map instead of an id, and `:wb/subject` carries it everywhere at once.

```clojure
:subject-fn (fn [request]
              (when-let [id ((auth/subject-fn ceremony) request)]
                (account-of datasource id)))   ; {:id … :role … :zone …}; nil when there is none
```

Answer nil exactly when there is no live subject — a gate reads non-nil as "signed in",
and auth-base's `wrap-revoked` reads nil after a session as "revoked". Anything only one
page needs stays in its handler and reaches the layouts through `:wb/slots`.

An `:error-layout` renders without a session token on its request, so a crawler's 404
writes no session row: a shell fragment that draws a form with `csrf-field` — a language
switcher in the footer, a logout button — belongs in the page layouts only.

### Forms and validation

Two roads, and they do not meet. Route `:parameters` with a coercion refuse an
invalid request **before the handler**, as a `400` through the error renderer
with the humanized explanation under `:wb/coercion` for your error layout. A
form that must come back re-rendered with its errors is validated **in the
handler** — with malli:

```clojure
(defn signup [request]
  (let [values (select-keys (:form-params request) ["name" "email"])
        parsed (m/decode Signup values (mt/string-transformer))]
    (if-let [explanation (m/explain Signup parsed)]
      (wb/rerender request "/signup" {:values values :errors (me/humanize explanation)})
      (response/see-other "/welcome"))))
```

`wb/rerender` renders the page's own GET again — its gate, layouts and CSRF token
included — with `{:values … :errors …}` under `:wb/form` on the request and status 422,
so the GET handler that draws the form draws it refused too, and no redirect loses what
was typed. Give the form the same path for GET and POST and a reload does the sensible
thing.

On an htmx request `rerender` renders the page as any GET renders under htmx: its content
without its layouts, which lands inside whatever the form targeted — the whole page's
content inside the form, for a form that swaps only itself. Such a form, when it must also
work without JavaScript, answers through the two helpers instead of branching by hand:

```clojure
(defn save [request]
  (let [values (select-keys (:form-params request) ["name"])]
    (if-let [errors (validate values)]
      (wb/refuse-form request "/things" {:values values :errors errors}
                      (thing-form request values errors))   ; the form with its errors
      (wb/form-done request "/things" (thing-row (save! values))))))
```

`refuse-form` answers an htmx swap with that fragment as a 422
(`response/unprocessable`) and a navigation with `rerender` of the page's GET; `form-done`
answers a swap with its fragment, 200, and a navigation with a 303 to the location. All of
this relies on htmx 4 swapping a 422; under htmx 2 a host would have to allow it in
`htmx.config.responseHandling`. The fragment is built on every call and thrown away on a
navigation; a host whose fragment costs queries branches on `htmx/partial-request?`.
`response/unprocessable` is also the answer to a script's `fetch` that swaps the list in
itself — with `{:height 0}`, since a fetch is no htmx request and would get the layouts
— and to a classic form whose POST draws the page from the view its GET shares, the road
beside `rerender` when re-reading the page costs more than drawing it.

**One field, one string.** `(wb/param request "name")` is the field when it arrived once as
a string, and nil when it is absent, sent twice or a file. When those must differ — an
optional filter that means "all" when absent and is refused when sent twice — give it a
value for absent (since 0.19.0) and choose the answer yourself. On a GET, HEAD or
OPTIONS the field is the query's; on any other method the body's, urlencoded or
multipart alike, and the query's only for what the body does not carry (since 0.20.0):

```clojure
(let [typed (wb/param request "status" ::absent)]
  (cond (= ::absent typed)      nil                              ; all of them
        (some #{typed} statuses) typed
        :else                   (error/throw! {:status 404})))   ; twice, or unknown
```

**Several values, one field.** `(wb/params request "lesson")` (since 0.22.0) is always a
vector of strings: `[]` when absent, one string for a field sent once, every value in
order for one sent several times — a multi-select, or a list a script posts as
`URLSearchParams` — with a file under that name left out. It reads from where `param`
reads: on a POST the body's values, and the query's only when the body does not carry the
field at all — so a multi-select left wholly unselected, which sends nothing, answers what
the action's query names under that field, if anything.

**A notice after a redirect** — "saved", "the invitation is on its way" — needs no
session: the 303 names it in the query, and the page draws only names it knows, so a
link nobody sent cannot put words on the page:

```clojure
(response/see-other "/teams/7?outcome=invited")
;; in the view
(def outcomes {"invited" :app/outcome-invited "failed" :app/outcome-failed})
(when-let [k (outcomes (get-in request [:query-params "outcome"]))]
  [:p {:role "status"} ((:wb/tr request) k)])
```

**A link to a route** is built from its name (since 0.17.0): give the route a `:name` and
ask `(wb/path-for request ::team {:team-id id})`, or with a query,
`(wb/path-for request ::team {:team-id id} {:outcome "saved"})`. The source is the
request a page is answering, or — for a link built outside any request, a job's mail —
the handler `wb/handler` returned, which carries its router (`#ig/ref` the handler key).
An unknown name or a missing path parameter is refused naming the route, so a renamed
route fails where it is used, not as a link to nowhere. Nothing checks at boot that every
link resolves; a test that reads the names your source spells against the router does.

**A file upload** is declared on its route (since 0.10.0), and only there is a
`multipart/form-data` body parsed — to temporary files, and before CSRF has judged the
request, since the token is one of its fields:

```clojure
["/avatar" {:wb/multipart {:max-file-size 1048576 :max-files 1}
            :post (fn [request] (if-let [{:keys [filename size tempfile]} (wb/upload request "photo")] … (refuse …)))}]
```

The files go to the JVM's temporary directory, so an application with such a route refuses
to start where that directory cannot be written (since 0.36.0), naming the route, the
directory and the reason: a `scratch` image with no `/tmp`, a read-only container, a full
disk. Give the process one it can write, or name another with `-Djava.io.tmpdir=<dir>`. It
is asked once, at the start; one that stops being writable later is still a 500 then. Give
the process a UTF-8 locale too (`LANG=C.UTF-8`): on Linux with none, the JVM cannot write
`café.txt` and the multipart parser throws on that name, a 500 (measured 2026-12-26). The
`eclipse-temurin` images set one, and a native image keeps the one it was built under.

`wb/uploads` (since 0.17.0) answers the field's files as `{:filename :content-type
:tempfile :size}`, one or several alike, and `wb/upload` (since 0.22.0) the one file of a
form with one file input, nil for none or several: the empty part a browser sends for a file input
left empty is left out, the name is its last segment — nothing a `/` or `\` separates,
never `.` or `..` — and a part with no type is `application/octet-stream`. The name is
still the sender's: keep it as a label and store the file under a key of your own, since
on some filesystems a name like `C:x.png` or `CON` means more than a name. To send a file back,
`(response/attachment bytes-or-stream filename)` is a download under its name, its
non-ASCII spelt as RFC 6266 wants and its fallback free of `/`, `\` and `:`. A file you
have checked may go under its own type, `{:content-type "application/pdf"}`, and be shown
in place with `:inline? true` — only as `application/pdf`, `image/png`, `image/jpeg`,
`image/gif` or `image/webp`, spelt exactly; an SVG or an HTML document would run its
script in your origin, and is refused at the call. In place means a page of its own: the
default `X-Frame-Options: DENY` keeps it out of a frame of your page. A response to a
request with a subject or a session is already `no-store`, so a file of somebody's needs
no `Cache-Control` of yours there; one reached with neither — by a credential in its URL,
from a mail — is yours to mark `no-store`.
A spreadsheet export is `(csv/attachment rows "orders.csv")` (since 0.18.0, namespace
`dev.arkaitz.web-base.csv`). It writes UTF-8 with a byte order mark, quotes every field
and ends lines in CRLF. A field a spreadsheet would run as a formula gets an apostrophe
before it, so the user's text arrives as text: that is any field starting with `=`, `+`,
`-`, `@`, a tab, a carriage return, a line feed, or a full-width `＝＋－＠`, OWASP's CSV
injection list. `csv/write` gives the bytes alone. The guard has a price on identifiers:
an address may begin with `+`, `-` or `=`, and `+amy@example.test` is exported as
`'+amy@example.test`, a different string to whoever reads the file back.

A list in numbered pages (since 0.18.0, namespace `dev.arkaitz.web-base.paging`): count
the rows, then let `paging/paged` pick the page the query's `page` asks for —

```clojure
(paging/paged request (orders/total ds status) 20
  (fn [{:keys [page pages offset limit]}]
    (response/ok (views/orders request (orders/page ds status offset limit) page pages))))
```

A well-formed `page` past the last answers a 303 to the last page with the rest of the
query kept — the last row of a filtered list moved away, by you or a colleague, and the
page you were on is gone, not broken. Junk, zero, a leading zero or `page` sent twice is a
404. `(paging/path request n)` is page `n` of the same list for the pager's links, page 1
spelt without `page`. The statement and the pager's words stay yours.

A list others change while you page through it — a work queue a colleague empties as you
read — skips a row under numbered pages. `paging/keyset` (since 0.21.0) pages from a
cursor instead: the id of the row a page ends or starts at.

```clojure
(paging/keyset request {:size 20 :cursor :id :decode #(orders/anchor ds %) :fetch #(orders/around ds status %)}
  (fn [{:keys [rows next previous]}]
    (response/ok (views/queue request rows next previous))))
```

`decode` turns the cursor string into your key — the anchor row's sort columns, read
again — and answers nil when it cannot, never throwing. `fetch` receives `{:direction
:first|:after|:before :key k :limit n}` and answers up to `n` rows; for `:before`, the
nearest rows first (`ORDER BY` reversed), which `keyset` puts back in the list's order.
`next` and `previous` are paths, nil at either end, with every other query parameter
kept. A cursor whose row is gone, an empty page under a cursor and a `before` that
reaches the start answer a 303 to the first page; a cursor of any other shape, both
cursors, or one sent twice is a 404. No "page N of M": a cursor knows where it is, not
how far.

For a list ordered by a column `a` that may tie, then by a unique `id`, the key is the
anchor's `[a id]`; after it come the rows with `a > ?`, or `a = ?` and `id > ?`, in
`a, id` order, and before it the mirror, `a < ?` or `a = ?` and `id < ?`, in `a DESC, id
DESC`. Test `:before` with at least three pages and a cursor on a tied row: with two,
every `before` reaches the start, a 303 whatever the SQL says.

`:max-file-size` is required. `:max-files` (since 0.22.0, replacing `:max-file-count`,
which counted every part, the CSRF field included) counts the parts that carry a file —
not the text fields, not the empty part of an input left empty, which is written nowhere
— and refuses the one past it before anything of it is written. `:max-body-bytes` bounds the whole body, and without
it the route takes its file size plus the base's limit. A part past them, or a body past
them as it is read, is the 413 page in the negotiated language, its datum naming the bound under
`:wb/limit` — `:file-size`, `:files` or `:body` — for the `:error-layout` to tell the
person which one to fix. A text field in a charset the JVM cannot decode — the header's, the
part's own, or an html5 `_charset_` field's — is your 415 page in the person's language
(since 0.32.3; a 500 before), and so is a header charset that does not write ASCII as ASCII
(UTF-16, UTF-32, EBCDIC), in which the parser cannot find where a part's headers end. Part
headers whose bytes do not decode back to their line ends — a lead byte EUC-JP or Big5-HKSCS
reads together with the CR — are a body the parser cannot read: the 413 that names no bound
(since 0.32.3; a 500 before). A body the parser cannot read, or a text field past
`:max-file-size` (the parser bounds every part it reads by it — the empty part of an
input left empty is skipped unread, bounded by the body alone), is a 413 that names no bound, so a
layout reading `:wb/limit` keeps a default. A body whose declared length is already past
the route's bound is refused before it is read, and since 0.23.0 it is your 413 page too,
its datum saying `:body`, rendered in the person's language with nothing parsed (see "The
wiring order"). A browser declares the length, so give `:max-body-bytes` room above the
files it allows: a file past `:max-file-size` that still fits the body reaches your page as
`:file-size`, and one past the body's bound as `:body`. A no-JS form works as it is — `csrf-field` inside it — and a
multipart body sent to a route that did not declare it is never parsed: CSRF refuses it.

The files live for the request: they are deleted once the handler has answered, so move
or copy what you keep before answering, and never answer with the temporary file itself.
Because the parse runs before CSRF and before any gate, an anonymous POST to a declared
route is written to disk while it is refused — bounded by the route's limit and removed
when the refusal is sent.

### Internationalisation

`:wb/tr` takes a resource id, `(tr :nav/home)`, an id with arguments,
`(tr :greet ["Ann"])`, or Tempura's vector of ids with fallbacks,
`(tr [:nav/home :nav/default])`. An id the dictionary lacks answers `nil` —
no exception, no placeholder, so a plugin's own fallback still works — and is logged at
WARN once per id (since 0.16.0): a misspelt key no longer renders as an empty element in
silence.

**Words outside a request** — the mail a job sends — come from
`(wb/translator (:i18n (wb/expand config)) [:es])`: the same dictionary, the plugins'
words included, tried in the locales given and then the site's default. Which language a
person reads is the host's to keep; the base remembers nobody's.

### Testing a host

`dev.arkaitz.web-base.testing` reads the shapes the base emits, so a host's
tests need no regex of their own. With ring-mock:

```clojure
(let [login  (app (-> (mock/request :post "/login" {"name" "ada"})
                      (mock/header "Sec-Fetch-Site" "same-origin")))  ; anonymous: checked by origin
      page   (app (-> (mock/request :get "/me") (testing/with-cookies login)))
      token  (testing/csrf-token page)              ; hidden field or the shell's body attribute
      swap   (app (-> (mock/request :get "/private") (testing/with-cookies login) testing/fragment))]
  …)
```

`(testing/cookies response)` is the map behind `with-cookies`: every cookie a
response set, with a deletion — `Max-Age` zero or less — as `nil`. `with-cookies`
keeps the request's own jar, so chaining it across a flow does what a browser
does.

For a whole flow, `testing/browser` is that chain as a value:

```clojure
(let [b (-> (testing/browser app)
            (testing/visit :get "/login")
            (testing/visit :post "/login" {"name" "ada"}))]   ; sent as the site's own page sends it
  (:path b)                                                   ; "/me" — where the 303 landed
  (:response b))                                              ; the page it landed on
```

`visit` answers a new browser: the jar accumulated (a deletion forgets), the token of
the last page that had one, 301/302/303 followed as a GET up to ten times, and `:path`
— the last request's path and query string, which is the address bar. Params go where a
browser puts them: the query string for a GET and for htmx's DELETE, a form body for a
POST, PUT or PATCH. A POST carries the token as its hidden field; `{:htmx? true}` sends it
as the header with the headers of a swap, and leaves an `HX-Redirect` for the test to
read; `{:fetch? true}` (since 0.22.0) sends it as the header alone, as a page's script
does with `fetch` and `security/csrf-meta`, so the answer is the whole page. A PUT, PATCH
or DELETE needs one of the two, since no browser form sends one. `{:link? true}` (since
0.26.0) sends a GET as htmx does when a `wb/link` is followed — `htmx/link-headers`, a
whole-page request swapped into `<main>` — so a test reads the page's whole document with the
jar's session. Each
also sends `Sec-Fetch-Site: same-origin` and `Origin: http://localhost` (since 0.21.0), as
a browser does from the site's own page — what an anonymous session is checked by; a test
of a refusal overrides them with `:headers`. After a sign-in the session holds a token
the browser has not seen yet: GET a page before the next POST.
`{:files {"photo" {:filename "a.png" :content-type "image/png" :bytes b}}}` sends the
form as `multipart/form-data`, the CSRF field among its parts, as a browser does — a
name's `"`, CR and LF as `%22`, `%0D` and `%0A` (since 0.22.0), so a test can upload the
hostile file name a browser would.
`{:follow? false}` sends one request and follows nothing, for a test that asks *who*
answered — a handler that redirects to a gated page lands on the login page exactly as
the gate would — and the jar still takes what that response set.
`{:headers {"accept-language" "es"}}` adds headers to every request, redirects followed
included, as a browser keeps sending its own; one `visit` writes itself — the cookie, the
host, the body's, the CSRF header or a swap's — throws, naming it.

Hiccup 2 escapes `'` as `&apos;`, never as `&#39;`, so a negative assertion on a
rendered body — `(not (str/includes? body "&#39;"))` — is vacuous: it passes whatever
the page says. Assert on the spelling the renderer produces.

`(testing/gate-refusal? response login-path)` says whether a response is the gate's
refusal of somebody with no subject: a 303 for a navigation (with or without `next`), an
`HX-Redirect` for a swap, each with the refusal's own `Vary` and `Cache-Control: no-store`. Those headers
are what tell it from a handler that redirects to the login page by itself, so a host
asserting "no private route is open" asks this rather than copying them.

### htmx

The base's htmx coupling lives in three named places: the request classifier
(`HX-Request` and `HX-Request-Type`), the redirect (`HX-Redirect`) and the error
renderer. htmx 4 swaps every response, 4xx and 5xx included, so an error inside
a swap lands inside its target. `hx-on`, `hx-vals js:` and trigger filters need
`unsafe-eval`; under a strict CSP, do without them — the demo does.

Target the element the server answers with, by its id, and swap its outer HTML: a form
whose answer is `[:form#thing …]` wants `hx-target="#thing" hx-swap="outerHTML"`. Aimed
at a parent, or swapping the inner HTML, the answer lands inside what it was meant to
replace, and the page nests a form in a form.

A page and its own fragment can share one route — a list that filters as you type, whose
address must stay shareable. Branch on `htmx/partial-request?`: a swap gets the list
alone, a navigation the page with the list inside. `hx-push-url="true"` on the input keeps
the address bar on the filtered URL, so a reload or a copied link lands on the same page;
an element elsewhere that the answer must also refresh — a counter, the list after an
add — rides along with `hx-swap-oob="true"` and its own id.

```clojure
(defn contacts [request]
  (let [q    (get-in request [:query-params "q"] "")
        rows (list-of (search q))]
    (if (htmx/partial-request? request)
      (response/ok rows)
      (response/ok (contacts-page q rows)))))
```

An answer aimed elsewhere that redraws a piece of the chrome out of band — a cart's count in
the bar — marks it for the page it lands in, not for its own request: `(htmx/current-path
request)` (since 0.29.0) is that page's path, read from the `HX-Current-URL` htmx 4 sends, raw
as Ring's `:uri` is, or nil. The client sends it, so it marks and never authorizes.

**Links between your pages** (since 0.24.0) repaint only `<main>`, as a single-page
application would, and keep a real `href`:

```clojure
(wb/link (wb/path-for request :route/orders) "Orders")
(wb/link (paging/path request 2) {:rel "next"} "Next")
```

`link` renders the `<a>` with `hx-get` on the same path, `hx-select` and `hx-target` on
`main`, an outer swap that brings the top of the page into view, and `hx-push-url`. Because
of `hx-select`, htmx asks for the whole page (`HX-Request-Type: full`), so your route answers
as it does a navigation — layouts, the gate's redirect to sign in, error pages, a route of
yours that answers its own fragment to htmx — and htmx takes `<main>` and the `<title>`. A
new tab, a modified click, a reload and a browser without JavaScript follow the `href`.
After the swap the base's `/wb/nav.js` moves the focus to `<main>`, which carries
`tabindex="-1"`, unless the new content has an `[autofocus]`.

- **The href is a path of this origin** (`"/"` or `render/local-path?`), and the attrs may
  not give `href` or an htmx attribute; either is refused. A link that needs its own htmx
  is an `[:a]` you write.
- **What must load as a document stays an `[:a]`**: a download (`csv/attachment`,
  `response/attachment`), the sign-in and sign-out links, another site.
- **Every script is every page's**: the config's or a plugin's `:scripts` (since 0.25.0),
  and nothing else since 0.31.0. The page a link swaps in has them already, so a swap stays
  a swap. Such a script must work on content that arrives after it ran (listen on
  `document`, or on htmx's swap events), because a swap does not run it again.
- **What sits outside `<main>` is not repainted**: the header, the nav and the identity
  corner stay as the page that was loaded drew them. The current page is the exception
  (since 0.27.0): `/wb/nav.js` marks it on load and after every swap — in the shell's nav,
  or in any element outside `<main>` that carries `data-wb-nav`, the link whose path is the
  address bar's is `aria-current="page"`, and no other is. `page` there is the script's:
  mark a section a page belongs to as `aria-current="true"` (or `"location"`), which it
  keeps. A link to a fragment, a query of the same page or another origin is never marked.
  Since 0.28.0 a nav may leave its section mark to the script too: in an element with
  `data-wb-nav="sections"`, when none of its links is the page, the one whose path is the
  longest prefix of the address bar's at a segment boundary is `aria-current="true"` —
  `/courses` for `/courses/7`, never for `/coursesx/1`, and `/` for nothing — and there
  `true` is the script's: a stale one is taken off after every swap. A host's `"location"` on
  that link stands for the mark and is kept, with no `true` beside it.
  A counter in the header still needs `hx-swap-oob` from the page.

### Lifecycle

```clojure
(def server (wb/start #'app {:port 3000}))   ; => {:server <jetty> :port 3000}
(wb/stop server)
```

`start` takes the handler and ring-jetty-adapter's options. `:port` is required,
and `0` asks the operating system for a free one — which is why the handle
carries the port back: with `:port 0` there is no other way to learn it without
reaching into Jetty. `:join?` is forced to false whatever you pass, because a
start that blocks its caller forever is a hang, not a server; keep the process
alive yourself, and stop the server on the way out:

```clojure
(.addShutdownHook (Runtime/getRuntime) (Thread. #(wb/stop server)))
```

`stop` takes the handle `start` returned, not the Jetty object inside it. Passing
the var `#'app` rather than `app` lets a REPL redefine the handler without
restarting Jetty.

**Stopping drains.** `stop` closes the connector at once and lets requests already in
flight finish within `:stop-timeout-ms`, a `start` option — 10 000 by default, which
fits well inside the grace Kubernetes (30 s) and systemd (90 s) give a process before
killing it. A request arriving meanwhile on a connection that was already open is
answered 503. One still running when the window closes is cut, and `stop` logs a WARN
and returns rather than throwing, so the rest of a system still halts. `0` cuts at once.
Through Integrant the option goes in `:dev.arkaitz.web-base/server`'s map beside
`:port`.

**Every request runs on a virtual thread** (since 0.9.0, a breaking change). A request
waiting for a database connection parks instead of holding a thread. On platform threads
it held one: once as many connections waited on the pool as there were threads — 50 by
default — a new connection was not answered at all until the load dropped, and a
balancer's health probe timed out on an instance that was merely busy (measured with a
pool of four on PostgreSQL: 4 to 27 s at 48 to 200 connections; on virtual threads,
milliseconds at 1000). The limit is now where it belongs, the connection pool, and an
overload arrives as its timeout — a logged 500 for the page, a 503 from `ready?` in a
health check — never as silence; size the pool and its `:timeout-ms` for that.
ring-jetty-adapter's pool options still apply (`:max-threads` bounds Jetty's own
platform threads, which accept and select), `:virtual-threads? false` restores platform
threads, and a `:thread-pool` of your own is used as given; `:max-queued-requests` still
bounds what waits, though it now counts Jetty's own jobs rather than parked requests, so
the number admitted differs. A request still running when `stop`'s window closes is
interrupted, as on platform threads. It needs JDK 21 or later — on an older JVM `start`
refuses, naming `:virtual-threads?` — and on JDK 21 to 23 a virtual thread blocked inside
`synchronized` code pins the carrier it runs on, of which there is one per core: a driver
that blocks that way brings the freeze back with fewer threads. JDK 24 removed that. In a
GraalVM native image it runs as on the JVM — measured after 0.9.0's release on a generated
project, a macOS binary and a static musl one, each signing somebody in. On SQLite, whose
driver waits for a lock in native code, a waiting write pins its carrier; keep a SQLite
pool smaller than the cores, or set `:virtual-threads? false`.

**What a slow or large request costs** (since 0.10.0). The base reads no body larger
than `:max-body-bytes` (200 000 by default) — counted as it is read, so a body sent in
chunks or with a false length is bounded too, and one declared too long is refused
unread, through your `:error-layout` (since 0.23.0). Jetty's own form limit never applied: Ring reads the body itself. An idle
connection is closed after 30 s (`:max-idle-time`; Ring's own default is 200 s), and a
body arriving slower than 500 bytes a second is cut with a 408 — an idle timeout alone
cannot end a client that sends one byte just inside it. A client that hangs up
mid-body, or is cut, is one INFO line, never an ERROR with a stack. Responses do not
name the server's version. A host that must accept slower clients lowers the rate in
its `:configurator`, which runs after the base's; one that wants a cap on connections
adds it there too — measured, a connection trickling a body holds about 45 KB:

```clojure
:configurator (fn [server] (.addBean server (org.eclipse.jetty.server.NetworkConnectionLimit. 2000 server)))
```

Jetty answers a malformed request, or one with headers too large, before any handler
runs, so that 400 or 431 carries none of the base's headers. A path with an escape not
followed by two hex digits that Jetty forwards — one after a `;`, as `/me;x=%zz` — is the
base's own 400, with its headers, before any session is read (since 0.31.1; it threw at
the adapter before).

A form whose body names a charset the JVM cannot decode — `charset=nope-zz`, or a name no
charset may have — is the base's own 415 page (since 0.32.3). Ring's parameter parser threw
on it, and the base answered a 500 and logged the stack at ERROR, for a fault that is the
client's. It is judged exactly as Ring would have read the body: an urlencoded type, a body,
and the charset Ring's reader finds, so a charset it ignores (`charset=@@`) is decoded as
UTF-8 as before. It is decided before routing, so such a body to a path no route serves is a
415 too, not a 404. Assets and `:sessionless` paths never reach it; a webhook reads its own
body. A query string under such a charset, whatever the content type, is the same 415 (since
0.32.4): Ring decodes the query in the body's charset, and there it dropped every pair it could
not decode, without an error, and ran the route on the rest. The query is refused whole, since
the charset it was sent in is unknown; a request with neither a query nor a form body passes.

A query string or an urlencoded body holding an escape that cannot be read — `%zz`, `%4`, a
`%` at the end — is the base's own 400 page (since 0.32.4). Ring's parameter parser dropped
every pair holding one, in any charset, without an error, and ran the route on the rest:
`?a=%zz&b=x` reached it as `{"b" "x"}`. Bytes that are no valid text in the request's charset
(`%C3` alone, `%FF` in UTF-8) are not this: they arrive as U+FFFD, as before. The body is read
in the charset Ring reads it in, bounded by the body limit, and handed on whole; a JSON or
multipart body, an asset or a `:sessionless` path is never judged.

A NUL character — `%00` — is a 400 too (since 0.37.0). PostgreSQL stores none in any text, so
one in a form was a 500 in every application, sent by anyone, and SQLite stored it. In a name
or a value of the query or of an urlencoded body it is the base's own page, judged on what
Ring decoded, whatever the charset; in a declared multipart body — a field's name or value, a
file's name or type, never its content (a part with no file name is a field) — it is your `:error-layout`'s page, as its 413 is; in
the path, wherever it leads, it is the 400 of a path that does not decode. No other control
character is refused: a tab and a line break belong in a text, and the rest is yours to judge.
**What you read yourself is yours to check**: a JSON body, where it is written `\u0000`, and
the query and body of a `:sessionless` route, and a cookie of your own, which is not refused
because a browser holding one could not get past the 400. Refuse it, or read it as absent,
before it reaches a statement.

**Behind a proxy** (since 0.10.0, replacing `:proxy?`, which is refused by name):
`:security {:proxy-hops n}` says how many proxies you run in front, each APPENDING the
address it saw to `X-Forwarded-For` — nginx's `$proxy_add_x_forwarded_for`, AWS's load
balancers, Heroku's and Fly's routers all do. The client address is the entry `n` from
the right: what the outermost of your proxies saw; everything to its left the client
could have written, which is how `:proxy?`'s first entry let anyone choose their own
rate-limit bucket. One proxy is `1`; a CDN in front of a load balancer is `2`. Fewer
entries than `n` leave the socket's address. `X-Forwarded-Proto` is read from its last
entry. The address is the proxy's spelling, brackets and port removed. The scheme it
gives is also what an anonymous POST's `Origin` is compared with (since 0.21.0), so a
host behind TLS without `:proxy-hops` refuses those from browsers that send no
`Sec-Fetch-Site`.

### SVG

SVG files are grouped by the directory they sit in (since 0.33.0), and each group is served
as one file a page draws from — a group of icons with a `<use>`, any other group with an
`<img>` (since 0.34.0). Where a file sits decides three things at once: the keyword a page
names it by, the rules it is held to, and the element that draws it.

**Where they go.** Under `svg/` of a root the base serves, and nowhere else:

- the application's, under its `:static` root — with `:static {:root "public"}`, that is
  `resources/public/svg/`;
- a plugin's, under the root of its `:assets` — `<its classpath prefix>/svg/`.

A file outside a served root — `resources/svg/`, say — is never read, and a page that names
it is refused because its group is not served. Every file under `svg/` sits in at least one
directory, and each directory and file name is lowercase words joined by single hyphens.
Anything else under `svg/` refuses the start: a stray file, a name in capitals, a symbolic
link. Hidden files (`.DS_Store`) are skipped.

One name more is refused, since 0.35.0: a directory inside another, right above its files,
named by exactly eight hexadecimal digits, as a date is — `svg/photos/20261221/`. Its sprite
would be `/wb/svg/photos.20261221.svg`, which is also how a release serves `svg/photos/`, a
fingerprint before the extension, so nothing that reads a page back could tell which of the two
it draws. Write it `2026-12-21`.

**How they are named.** The directories under `svg/`, joined with dots, are the group; the
file, without `.svg`, is the name:

| File | Keyword | Sprite |
|---|---|---|
| `resources/public/svg/icons/lucide/menu.svg` | `:icons.lucide/menu` | `/wb/svg/icons.lucide.svg` |
| `resources/public/svg/icons/brand/logo.svg` | `:icons.brand/logo` | `/wb/svg/icons.brand.svg` |
| `resources/public/svg/flags/es.svg` | `:flags/es` | `/wb/svg/flags.svg` |
| `resources/public/svg/animals/farm/cow.svg` | `:animals.farm/cow` | `/wb/svg/animals.farm.svg` |

A group's files merge across roots: a plugin's `svg/icons/lucide/` and yours make one
sprite, and the same name in both is accepted only when the two draw the same thing — two
different drawings of one name refuse the start, naming both files. A `LICENSE` file in a
group's directory goes at the head of its sprite, as a comment.

**Inside `svg/icons/` or outside it.** A group whose first directory is `icons` holds icons;
every other group holds drawings with colours of their own:

| | under `svg/icons/…` | anywhere else under `svg/` |
|---|---|---|
| Colour | the text's, `currentColor`: an icon takes whatever colour the text around it has, in light and dark alike, so it meets the text's contrast | its own, as drawn; a `currentColor` in it is black, since an image takes no colour from the page |
| What it may say about paint | only `currentColor` and `none`; any other colour refuses the start, naming the file and the attribute | any colour, gradients, patterns |
| A file that sets no fill | fills in `currentColor` | fills black, as any SVG |
| Elements | shapes (`path`, `circle`, `ellipse`, `rect`, `line`, `polyline`, `polygon`) and `g` | those, plus `defs`, gradients, `clipPath`, `mask`, `pattern` and a `<use>` of its own ids |
| Drawn with | `<svg><use href=…></svg>`, inline in the page, so it can take the text's colour | `<img src=…>`, an image of its own, so its gradients, clips, masks and patterns resolve inside it |
| Served as | a sprite of `<symbol>`s | a stack of `<view>`s, the drawings corner to corner down a diagonal |
| Meant for | glyphs drawn like letters: buttons, menus, statuses | flags, logos in colour, illustrations |

So moving a file across that line changes its keyword — every page that names it must
change too — the rules it must pass and the element that draws it: a flag moved under
`icons/` is refused for its colours, and an icon moved out of it is drawn black unless it
says otherwise, by an `<img>` that can no longer take the text's colour.

Why two elements: a `<use>` of a drawing in another file draws no gradient or pattern in
WebKit and ignores its clips and masks there (measured 2026-12-20; Chromium draws them), so
0.33.0's coloured groups lost them in Safari. An `<img>` of a `<view>` draws all of it in
both, one request for every drawing of the group, and an icon needs none of it.

**What every file is checked for**, when the handler is built — a file that does not pass
refuses the start, naming the file and why. It is parsed with no DTD and no external
entity, and holds nothing but drawing: no script, no `foreignObject`, no `style` element or
attribute, no event attribute, no reference outside itself, no `clip-path` or `mask` that is
not one of its own ids, no text — an editor's text is converted to paths before the file goes
here — and no attribute a drawing is not made of. Something a `<use>` or a pattern repeats may not repeat anything in
turn, so no file can multiply its own size. Its ids are rewritten `<name>--<id>`, with every
reference to them, so two drawings in one sprite never collide. A `title`, `desc`,
`metadata`, comments, `class`, `role`, `data-*`, `aria-*` and whatever an editor writes in a
namespace of its own (`inkscape:`, `sodipodi:`) are dropped:
what a drawing means is said by the page that shows it. Its `viewBox` — or the `width` and
`height` it is made from — is four numbers below a billion with nine decimals at most, and a
width and height above zero. A drawing of colours loses its `overflow`, so it never paints
outside its own view, and its `preserveAspectRatio` goes on its view, where it decides how the
drawing fills an image of another shape. Each drawing is one line.

**Drawing one in a page.** `wb/svg-href` answers the group's file and the drawing's name,
`/wb/svg/icons.lucide.svg#menu` — what a `<use>` points to for an icon, and what an `<img>`
shows for any other drawing — and refuses, naming it, a keyword that is not
`:<group>/<name>`, a group that is not served and a name its group does not draw. The element
gives the size; the drawing's own `viewBox` scales into it:

```clojure
;; An icon: the text's colour, hidden from screen readers when a label beside it says the same.
[:svg {:width 24 :height 24 :aria-hidden "true"}
 [:use {:href (wb/svg-href request :icons.lucide/menu)}]]

;; A drawing with colours of its own that means something: its alt is its name.
[:img {:src (wb/svg-href request :flags/es) :width 30 :height 20 :alt "Spain"}]

;; One that only decorates: an empty alt.
[:img {:src (wb/svg-href request :scenes/sunrise) :width 48 :height 32 :alt ""}]
```

Give an `<img>` both a width and a height, in its drawing's proportion. An image of another
shape shows the drawing whole, where its `preserveAspectRatio` puts it — centred unless it
says otherwise, stretched under `none`, cropped to cover under `slice` — with nothing around
it: the drawings sit corner to corner, so no other is ever beside the one framed. A group of
colours may span at most ten million units corner to corner — the sum of its drawings'
viewBoxes, across or down — since past that an engine draws a small drawing beside a huge one
blank; one that spans more refuses the start, naming the group. An image given only a width is sized differently by
each engine: Chromium takes the drawing's proportion, WebKit the whole file's, and shows the
drawing placed in that. A `<use>` of a drawing of colours draws nothing, and neither does an
`<img>` of an icon: each group answers to its own element. A subtle edge to set a coloured drawing off from what
is around it is the page's to add, in CSS on the `<img>`: `border: 1px solid` in a colour of
your palette. An icon needs none. A kit may wrap all of this in components of its own.

**In development and in a release.** In development and in tests each group's sprite is
built when the handler is, from every file of the group, and served at `/wb/svg/<group>.svg`,
revalidated by its ETag on every load: add a file and restart. A release serves only what
the build wrote: `optimise!`'s `:svg {:keep #{…}}` (see "Assets for production") cuts each
group to the drawings named there, under a fingerprint, and a keyword the cut left out is
refused at render with "a release's cut left it out". So a keyword put together at run time
— `(keyword "flags" country)` — has to be listed in `:keep` by hand, every one it may be.

### Assets for production

In development every asset is served as its file and revalidated on each load. For a
release (since 0.30.0; one bundle of each kind since 0.31.0) a build step joins every
stylesheet a page links into one file and every script into another — a stylesheet
minified — each named by its bytes, `/wb/base-<8 hex>.css` and `/wb/base-<8 hex>.js`,
with a `.br` and a `.gz` beside it, and writes a manifest the handler serves them by. A
page then asks for two files where it asked for one per stylesheet and script, which is
what a browser on HTTP/1.1 waits on. Nothing of it runs in development or in tests, and a
host that never calls it is served as before.

In the host's `build.clj`, before the uberjar, on a clean class directory:

```clojure
(require '[dev.arkaitz.web-base.assets :as assets]
         '[dev.arkaitz.web-base.optimise :as optimise])

(optimise/optimise! {:roots     [assets/base-root                    ; /wb/, the base's own
                                 {:path "/ui/" :root "…"}            ; each :assets root, a plugin's too
                                 {:path "/" :root "public"}]         ; your :static, last
                     :classpath (:classpath-roots basis)             ; directories and jars
                     :out       "target/classes"
                     :bundles   {:css ["/wb/wb.css" "/ui/kit.css" "/app.css"]
                                 :js  ["/wb/htmx.min.js" "/wb/nav.js" "/ui/ui.js"]}
                     :manifest  "asset-manifest.edn"})
```

`:bundles` names what the shell links, in its order: `shell/linked` answers it from the
config's stylesheets and scripts, its plugins' among them. Each member is read under the
first root whose path it starts with, so list the roots as the handler serves them — the
base's, the `:assets` roots, `:static` last. Where the host builds its config, the
manifest as a value — the base never looks for a file:

```clojure
:asset-manifest (some-> (io/resource "asset-manifest.edn") slurp edn/read-string)
```

What follows from it:

- **The shell links the two bundles**, each with its Subresource Integrity —
  `<link href="/wb/base-….css" integrity="sha256-…" rel="stylesheet">` and a deferred
  `<script integrity="sha256-…" nonce=…>` — and nothing else. A browser refuses a bundle
  whose bytes are not the ones the page names, whatever altered them on the way.
- **A bundle's path names its bytes**, so it is served `Cache-Control: public,
  max-age=31536000, immutable`: a returning browser asks for nothing until a deploy changes
  a file, which changes the bundle's name. Each member's own path still answers,
  revalidated, for anything that links it by hand. The eight hex digits are there to be
  unique; the integrity, the whole SHA-256, is what is checked.
- **`.br` and `.gz` are negotiated** by `Accept-Encoding` — q-values, `*`, br on a tie —
  under every root, with `Vary: Accept-Encoding` on every answer for such a file. Pages
  are never compressed by the base: a compressed page that carries a CSRF token leaks it
  to whoever can measure its length.
- **The manifest is checked when the handler is built**: each bundle's bytes are re-hashed
  against its name and its integrity, a `.gz` must decode to them, and each must join
  exactly what the shell would link with this config, in order. A manifest whose bundles
  are not the files beside it, or from a build that left a stylesheet or a script out — a
  plugin added since, say — refuses to start, naming the bundle; so does a `:static` with
  `:loader` or `:paths`, whose files the base cannot read. A name spelt like a bundle that
  the manifest does not carry is not served, so one a previous build left behind never
  is. What the check cannot see is a whole build left over, manifest and bundles together,
  whose members have changed since — which is why the build starts from a clean class
  directory.
- **Joining has rules of its own**: a member is a `.css` in the stylesheet bundle and a
  `.js` in the script bundle; a stylesheet holding `@import`, `@charset` or `@namespace` is
  refused, since a browser honours them only at the head of a sheet; scripts are kept
  apart by a `;` on a line of its own, so one that ends without one, or inside a line
  comment, cannot run into the next. A member refused leaves nothing written.
- **A script is bundled without its comment lines** (since 0.32.1): a line that is only a
  `//` comment, or blank, is dropped, and every other line is kept as written — a script is
  never minified, so its source stays the readable one. A member holding a backtick, or a
  line ending in `\`, is bundled whole, since a line of it opening with `//` may be data,
  and the build says so on stderr when it holds a line the rule would have dropped (since
  0.32.2; htmx, one line with a backtick, goes unsaid).
- **The build needs `brotli`** on its PATH (`:brotli` names another program); a release
  without it stops there rather than ship uncompressed. Each run of it is bounded
  (`:timeout-ms`).
- **The minifier removes what no parser reads** — comments (a `/*! … */` stays),
  whitespace, the last semicolon — and leaves strings, `url()`, escapes and the values of
  custom properties as written. Whether a sheet means the same afterwards is judged by
  WebKit and Chromium against a corpus of traps, recorded in the repository.
- A step that rewrites a library's file first — a kit cut to what the host uses — writes
  it into `:out`, which is read first.
- **A file a page refers to by its path** — an SVG sprite a `<use href>` points into —
  is no member of a bundle. Name it in `:files` (since 0.32.0): `:files ["/ui/icons.svg"]`
  writes it beside itself under its fingerprint, `/ui/icons.<8 hex>.svg`, with its `.br`
  and `.gz` when they are smaller, and the manifest's `:files` names it, checked at boot as a bundle is and served
  `immutable`. A page asks for the path through `(wb/asset-path request "/ui/icons.svg")`,
  which answers the fingerprinted one under a manifest that names it and the logical one
  otherwise, in development as in tests. A fingerprint-shaped name the manifest does not
  carry is an ordinary file, served revalidated.
- **SVG sprites are cut to what the release draws** (since 0.33.0): `:svg {:keep
  #{:icons.lucide/menu :flags/es}}` writes each group it names holding only the drawings it
  names, at `/wb/svg/<group>.<8 hex>.svg` with its `.br` and `.gz` when they are smaller,
  into the manifest's `:files`; a group it names nothing of is not written. The groups are
  read from `svg/` under the base's root and each of `:roots` through `:classpath` alone,
  never from `:out`, and a jar's `svg/` only when the jar lists its directories, as
  tools.build writes one. A name no file draws stops
  the build, naming the file it would be. Under that manifest `wb/svg-href` answers the
  fingerprinted path, and refuses a drawing the cut left out — so a keyword put together
  at run time belongs in `:keep` by hand. Without `:svg` a release serves no sprite.

In a native image, register the manifest, the bundles and the single files as resources,
as any other file your `:static` serves.

### A native binary

A web-base application compiles to a GraalVM native image. Measured on one
machine, the same application both ways:

| | startup | resident |
|---|---|---|
| native binary | 41 ms | 25 MB |
| JVM | 625 ms | 220 MB |

The very first run of a freshly built binary takes about a second on macOS,
which is the system verifying it, not the program starting: run it twice.

Require `dev.arkaitz.web-base.native` from your main namespace — like the
Integrant one, requiring it is the opt-in — put
`com.github.clj-easy/graal-build-time` on the classpath, AOT-compile your main
namespace, and then:

```
native-image -cp $(clojure -Spath) \
  --features=clj_easy.graal_build_time.InitClojureClasses \
  --initialize-at-build-time=org.slf4j \
  -H:+UnlockExperimentalVMOptions \
  -H:IncludeResourceBundles=jakarta.servlet.LocalStrings \
  -H:IncludeResources='public/.*[^/]\.[a-z]+$' \
  -o target/app my.app
```

Why each one, because a flag nobody can explain is a flag nobody can remove:

- `graal-build-time` registers Clojure's namespaces for build-time
  initialisation, which every Clojure image needs.
- slf4j's logger factory reaches the image heap through `tools.logging`.
- Jetty's servlet layer reads `jakarta.servlet.LocalStrings` when it writes a
  response; without the bundle every request answers `500`.
- The pattern is your own `:static` root, without which its files are not in
  the binary. The base's own CSS and htmx need no flag (since 0.14.0): the jar
  carries `META-INF/native-image/dev.arkaitz/web-base/reachability-metadata.json`,
  which registers them, and GraalVM reads it from the classpath on its own. It
  is data, so it holds no flag; the flags above stay yours.

**Match files, not directories**, as that pattern and the jar's metadata do. A directory registered
as a resource is served as a listing of its names: measured, `GET /css` on a
host root containing `css/site.css` answered `200` with `site.css` where the
jar answers `404`. The library refuses the spellings it can recognise — `/wb/`
and `/css/` — and an include pattern that ends in an extension closes the rest.

These are GraalVM's flags, not the library's, and they move between releases;
this set was observed working with GraalVM CE 25. Anything else your
application brings — a database driver, a JSON library — is yours to
configure, and you do not have to guess: run it once on a JVM under the
tracing agent and it writes the configuration by watching.

```
java -agentlib:native-image-agent=config-output-dir=native-config -cp $(clojure -Spath) my.app
```

Exercise the application, stop it, and pass that directory to `native-image`
with `-H:ConfigurationFileDirectories=native-config`.

On macOS a Homebrew GraalVM is deliberately not linked, so the `java` on your
PATH stays the one you had. Use it one command at a time with
`JAVA_HOME=/opt/homebrew/opt/graalvm`, or call `native-image` by its full path.

### An API beside the pages

A `:sessionless` path ending in `/` takes everything under it, answered before the
session (since 0.10.0): the place for an API authenticated per request — a bearer token,
never the session cookie — with no CSRF to satisfy, and still the request id, security
headers, body limit and error page. Its value can be a whole reitit application:

```clojure
:sessionless {"/health" (response/health #(db/ready? db 2))
              "/api/"   (ring/ring-handler (ring/router api-routes) (constantly {:status 404 :body ""}))}
```

An API answers its own errors in its own format: give the path a map,
`{:handler api :render-error (fn [datum request] response)}` (since 0.17.0), and the
errors the base decides there — a throw, a nil answer, a body past the limit, declared or
found by reading it — are rendered by your function, with your codec, from a datum
carrying at least `:status`: the whole datum you threw with `error/throw!`, `:title` and
`:detail` included. A renderer that throws or answers nil is logged and answered with the
base's own page. Without it a JSON client gets the base's page: HTML, or text when it
asks for JSON.

What every API host otherwise finds out by a bug (helpdesk's, measured):

- Mount its routes with `(ring/ring-handler (ring/router api-routes) (error/default-handler
  render))`, `render` the same function as `:render-error`: a path with no route is a 404
  and a known path with another method a 405 with `Allow`, in your format.
- Read the body whole, then parse it inside a `try` of its own: a body past the limit
  throws the base's 413 as it is read, and a parser's `try` around the read would turn it
  into your 400. Nesting deep enough to fit the limit can overflow a recursive parser's
  stack — catch `StackOverflowError` there too, and answer 400: it is the body's fault.
- A field is one string or nothing: `wb/param` is for forms; for a query string read
  without params middleware, refuse a repeated or undecodable value rather than drop it.
- Refuse a NUL character in any field, a JSON body's `\u0000` included: PostgreSQL stores
  none, and the base's own 400 for one never sees a sessionless route.
- Test it with `(testing/call handler :post "/api/x" {:headers {"authorization" "Bearer …"}
  :body "{…}"})` (since 0.17.0): one request as a program sends it — no cookie, no CSRF
  token — which `visit`, a browser, refuses to send. `:chunked? true` sends no length.

A prefix that covers one of `:routes` is refused. A sessionless handler receives the
request as it came: no params middleware runs before it, so it reads `:query-string`
itself (`ring.util.codec/form-decode`). For a 401, auth-base's
`(auth/unauthorized ceremony "Bearer realm=\"api\"")` names the scheme.
`response/health` answers 200 `ok` while `ready?` is truthy and 503 otherwise, an
exception logged (an `Error` is the base's 500); it says nothing else, since a probe is
public. A prefix is matched segment by segment, so `"/acme/"` over a route `/:org/secret`
is refused as well.

### Integrant

```clojure
{:my/web-config {…}                                       ; your component building the map above
 :dev.arkaitz.web-base/handler #ig/ref :my/web-config
 :dev.arkaitz.web-base/server  {:handler #ig/ref :dev.arkaitz.web-base/handler :port 3000}}
```

`dev.arkaitz.web-base.integrant/read-string` reads `#ig/ref` and `#wb/env "VAR"`
in the same EDN; requiring that namespace is what adds the methods. Its
two-argument form takes readers of your own, which is what the next section
uses.

A host's whole `-main` can be `run!`: it reads the resource (with the readers of the
env file you name, and no other), puts a port given on the command line at the path you
name, starts the system, prints your banner, halts on shutdown and blocks.

```clojure
(defn -main [& args]
  (wbi/run! {:config    "config.edn"
             :env-file  "env.local.edn"
             :port-path [:dev.arkaitz.web-base/server :port]
             :banner    #(str "serving on " (get-in % [:dev.arkaitz.web-base/server :port]))}
            args))
```

`:port-path` is where in the configuration the port given on the command line goes —
here straight into the server's own map, beside the `:port` it replaces. A key of its own
(`:my/port`, referred to with `#ig/ref`) is needed only when two components read the
port, and it then needs an `init-key` that returns its value.

A bad port, a missing or malformed resource, a variable nobody set, a system that fails
to start or a banner that throws is one line on stderr and exit status 1 — the failing
key's own message, never the configuration: Integrant's own failure carries the resolved
configuration of the key that threw, password included. Whatever had started is halted
rather than leaked, and SIGTERM halts the running system; a halt that fails then is
logged at ERROR through tools.logging rather than printed by the JVM, configuration and
all.

`wbi/init` is that start without the rest, for a host's tests or a `-main` of its own:
`(wbi/init config)` or `(wbi/init config keys)` answers the system, and a key that throws
halts what had started and throws an `ex-info` whose message is that key's own and
whose data is `{:key <the Integrant key that threw> :config-key <the path its own
refusal named>}` — `:config-key` only when the key's exception carries one, as web-base's
and db-base's refusals do. Nothing else of either exception's data is copied: Integrant's
carries the key's resolved configuration, and the key's own may carry what it refused.

### Logging, for a library that plugs in

The base logs through `clojure.tools.logging` and ships no backend; the host chooses
one. For the length of a request the SLF4J MDC holds `request-id`, the id the response
carries in `X-Request-Id`, so `%X{request-id}` in the host's pattern puts it on every
line written on that request's thread. A library that plugs into a host of the base —
auth-base does — logs through the same facade and gets the id for nothing, without
depending on the base.

Every request gets one access line — method, path, status, milliseconds — and never its
query string. A path that carries a secret, a sign-in token above all, is logged by its
route template instead when the route says so in its data:

```clojure
["/login/redeem/:token" {:wb/log-path :template :get redeem}]   ; GET /login/redeem/:token 303 4ms
```

The decision is taken against the router before anything else runs, so it holds when a
session store throws first, and every error line of the base shows the same path. It
belongs on the route's own data, where it covers every method; under `:get` it would hide
nothing, and is refused, as is any value but `:template`.

A parent's mark reaches every route under it, and a child cannot take it back — reitit
merges a `nil` as no value — so a group marked for a secret stays hidden whole.

A request that misses the route — a trailing slash, a segment a mail client or link
scanner appended — is a 404 logged by the template's static part (since 0.17.0):
`GET /login/redeem/… 404`, the secret left out. A marked route whose template starts with
a parameter — `/:token`, or `/:lang/reset/:token` — makes every request no route matches,
a sessionless one included, log as `/…`; mark it only if that is what you want. The
prefix is compared as spelt: `/T/<token>/` or `/t%2F<token>` logs as it came.

A `:sessionless` path is one no route may match, so it cannot be marked — it is hidden
only when it happens to sit under a marked route's prefix — and a secret there is kept
out of the line another way: a sessionless endpoint whose credential travels with the
request — a calendar feed, a webhook — takes it in the query string, which the line
never shows, or in a header, and never in a path segment. Nor can the base keep a secret
out of an exception the host throws: a logged `ex-info` prints its data, so an `ex-info`
carrying the request or its `:path-params` logs the token with it.

### Configuration, and not exporting secrets on every start

`#wb/env "VAR"` resolves while the config is read, and has no default form:
a default is how a development key reaches production. On a development
machine, name the variables in an EDN file instead and hand the readers in:

```clojure
;; env.local.edn — never committed
{"WB_SESSION_KEY" "…base64 of 16 bytes…"}

(wbi/read-string (config/env-file-readers "env.local.edn")   ; or config/read-string, read-resource, read-file
                 (slurp (io/resource "config.edn")))
```

Both sides of the map are strings, and anything else is refused when the
readers are built, naming the file. Then:

- **The base never looks for that file.** It reads the path you pass and
  nothing else; an absent file is not an error, it is the production case, and
  yields the plain `readers`.
- **The environment always wins**, including a variable exported empty — an
  operator who exported it named it. An empty session key then fails at
  startup asking for sixteen bytes, which names the key but not the variable.
- **A value that comes from the file is logged at warn** by
  `dev.arkaitz.web-base.config`, naming the variable and the file's absolute
  path, so a file left next to a deployment is visible and findable. Silencing
  that logger removes the only signal there is.
- A `#wb/env` inside the file still means the environment.

Keep the file out of the repository. `*.local.edn` in `.gitignore` is the
pattern this project uses, and the demo's test asks git itself rather than
trusting the pattern.

## The demo

`demo/` is the acceptance test: a small application using nothing but web-base —
tasks, live search, a validated signup, a login of its own, a gated page, a
deliberate error, two languages, a strict CSP.

```
WB_SESSION_KEY=<base64 of 16 bytes> clojure -M:demo [port]
clojure -M:dev     # REPL: (go) (reset) (halt)
```

Or write the key once into `env.local.edn` in the directory you start from,
and drop the variable:

```
echo '{"WB_SESSION_KEY" "<base64 of 16 bytes>"}' > env.local.edn
clojure -M:demo [port]
clojure -T:build demo-uber && java -jar target/web-base-demo-0.20.0.jar [port]
```

## Development

```
clojure -M:test                 # the whole suite, demo included
clojure -T:build jar            # target/web-base-0.20.0.jar
clojure -T:build install        # into ~/.m2
CLOJARS_USERNAME=… CLOJARS_PASSWORD=<deploy token> clojure -T:build deploy
```

Every test was written against a contract and watched go red by named mutations;
the security-adjacent ones went through an adversarial review panel. The rules
are in `CLAUDE.md`.

## License

MIT. See `LICENSE`.
