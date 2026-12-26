# Changelog

Versions are `0.MINOR.PATCH` while the API settles. A **patch** fixes a defect and never
changes what a working host sees. A **minor** adds, and may break: when it does, the entry
opens with **Breaking**, says what a host must change, and the README says "since" beside
the behaviour. Every release is on Clojars as `dev.arkaitz/web-base` and tagged `vX.Y.Z`.

## 0.37.0 — unreleased

- **Breaking: a request holding a NUL character is a 400.** PostgreSQL stores none in any text,
  so one in a form reached the statement and was a 500, logged at ERROR, in every application,
  sent by anyone and without signing in; SQLite stored it. Refused in a name or a value of the
  query string or of an urlencoded body, in a declared multipart body's fields and in a file's
  name or type, and in the path. A file's content is never judged, nor any other control
  character, nor what your application reads itself: a JSON body, a `:sessionless` route's
  query and body, a cookie. **In your app:** nothing in a form; where you parse a body or read a
  cookie yourself, refuse a NUL before it reaches the database.
- **Fixed: a file whose name held a NUL, or half of a surrogate pair, was a 500** on any
  database: the multipart parser threw on the name before the route ran. It is the 400 above.

## 0.36.0 — 2026-12-26

- **Breaking: an application with a route that takes files (`:wb/multipart`) refuses to start
  when the JVM's temporary directory cannot be written**, naming the route, the directory and
  the reason. A `scratch` image with no `/tmp`, a read-only container or a full disk started,
  answered `/health`, and gave a 500 to the first person who sent a file. **In your app:**
  nothing where uploads work. Where it refuses, give the process a directory it can write
  (`--tmpfs /tmp` on a container), or name another with `-Djava.io.tmpdir=<dir>`. One with no
  such route is never asked.

## 0.35.0 — 2026-12-25

- **Breaking: a group of SVGs cannot end in a directory named by eight hexadecimal digits**, as
  `svg/photos/20261221/` does: it refuses the start, naming the file. In development that group
  was served at `/wb/svg/photos.20261221.svg`, the very address a release gives `svg/photos/`
  under a fingerprint, so a test that reads a page's SVGs back took one group for the other and
  could pass over a drawing the release had left out. **In your app:** rename such a directory —
  `2026-12-21` — and the keywords that name it. A first-level directory, `svg/20261221/`, and one
  that holds only directories are not affected.

## 0.34.1 — 2026-12-23

- **Fixed: a native binary answered `GET /wb/svg` with a listing of its sprites' names.** The
  jar registered `public/*` for GraalVM, which since 0.33.0 also matched the directory a
  release writes its sprites in, and an image serves a registered directory as a listing: 200,
  where a jar answers 404. It registers `public/*.*` now — a name with an extension, which
  every file served there has. Nothing changes on a JVM.

## 0.34.0 — 2026-12-21

- **Breaking: a group of colours is drawn with an `<img>`, no longer a `<use>`.** Every group
  outside `svg/icons/` is now served as a stack of views — each drawing an `<svg>` of its own,
  corner to corner down a diagonal, framed by a `<view>` its name — and `wb/svg-href` answers, as
  before, `/wb/svg/<group>.svg#<name>`: put it in an `<img src>`. A `<use>` of it draws
  nothing. Icons are unchanged. **In your app:** every `[:svg [:use {:href (wb/svg-href r
  :flags/es)}]]` of a group outside `icons` becomes `[:img {:src (wb/svg-href r :flags/es)
  :alt …}]`, with the `aria-label` as its `alt` and `""` when it only decorates, and both a
  `:width` and a `:height` in the drawing's proportion. CSS `fill` or `color` no longer reaches
  the drawing, and a `currentColor` in one is black.
- **Fixed: 0.33.0's drawings of colours lost their gradients, patterns, clips and masks in
  Safari.** WebKit resolves none of a symbol's own ids through a `<use>` of another file:
  gradients and patterns painted nothing and clips and masks were ignored, the shape drawn
  whole. Chromium drew them, and so did the measurement that chose `<use>`, whose page also
  carried the symbols inline. An `<img>` of a view draws them in both, measured.
- A `viewBox` must be four numbers below a billion, of nine decimals at most, with a width and
  a height above zero — a drawing's place in the stack is computed from it — and a drawing of
  colours loses its `overflow`, and its `preserveAspectRatio` is carried by its view, which is
  where an image of another shape reads it. A viewBox out of those bounds — an exponent of
  more than four digits among them — refuses the start, naming the file. A viewBox is written back as its
  four numbers in their plainest spelling (`1.` or `1e1` is a number here and may not be one to
  an engine). A group of colours spanning more than ten million units corner to corner refuses
  the start, naming the group: past that, measured, an engine draws a small drawing beside a
  huge one blank.

## 0.33.0 — 2026-12-20

- **SVG by directory.** Every file under `svg/` of a served root is a drawing named
  `:<group>/<name>` after its path — `svg/icons/lucide/menu.svg` is `:icons.lucide/menu` —
  and each group is one sprite at `/wb/svg/<group>.svg`. `wb/svg-href` answers what a
  `<use>` draws it by. Files are checked when the handler is built and refused, naming the
  file, when they hold anything but a drawing: no DTD, script, style, event attribute or
  outside reference, no repetition of a repetition. Ids are rewritten per drawing. A group
  under `icons` paints in `currentColor` only; every other keeps its colours.
- `optimise!` takes `:svg {:keep #{…}}`: each group it names is written cut to the drawings
  it names, fingerprinted and compressed, into the manifest's `:files`, and a name no file
  draws stops the build.

## 0.32.4 — 2026-12-19

- **Fixed: a query string under a charset the JVM cannot decode lost its pairs in silence.**
  Ring decodes the query in the charset the request's Content-Type names, whatever the type,
  and dropped every pair it could not decode — those holding a `%` or a `+` — so the route ran
  on data the client did not send. Such a request is now the base's 415 page, as its form body
  already was since 0.32.3; the query is refused whole. A declared multipart body with such a
  charset and a query is that bare 415 too, before its parse could answer your page's.
- **Fixed: a malformed escape in a query string or an urlencoded body lost its pair in
  silence.** Ring's parser dropped every pair holding a `%` not followed by two hex digits —
  `%zz`, `%4`, a trailing `%` — in any charset, and ran the route on the rest. Such a request
  is now the base's 400 page, decided before params and after the charset's 415; the body is
  read in Ring's charset and handed on whole. Escapes Ring decodes are untouched, including
  bytes that are no valid text, which still arrive as U+FFFD.
- A client that hangs up in the middle of an upload, through the base's Jetty, is the 400 and
  the one INFO line any body it does not send is, its temporary files deleted — as it already
  was; now a test says so.

## 0.32.3 — 2026-12-19

- **Fixed: a form in a charset the JVM cannot decode was the base's 500.** Ring's parameter
  parser threw on `charset=nope-zz` — or on a name no charset may have — and the base
  answered its 500 page and logged the stack at ERROR, so any client could fill a host's
  log with errors at will. It is now the client's 415: the base's own page for an
  urlencoded body, judged exactly as Ring reads one, and your `:error-layout`'s 415 in the
  person's language for a field of a declared multipart body, whether the charset is the
  header's, the part's or `_charset_`'s — and for a multipart header charset the JVM has
  but that does not write ASCII as ASCII (UTF-16, UTF-32, EBCDIC), which the parser threw
  on as well. Part headers that do not decode back to their line ends (a lead byte EUC-JP
  or Big5-HKSCS reads with the CR) were a 500 too, and are now the 413 of a body the parser
  cannot read. Nothing is logged but the access line. Assets, `:sessionless` paths and
  multipart on an undeclared route are untouched. A query string under such a charset still
  loses, silently and as Ring decides, every pair holding a `%` or a `+`.

## 0.32.2 — 2026-12-15

- **Fixed: every release build said htmx was bundled with its comment lines.** It has none:
  it is one line holding a backtick, which is why it is joined whole. The build now names a
  member joined whole only when it holds a line the rule would have dropped, so the line
  is said when it is true and a host's build prints nothing for the base's own scripts.

## 0.32.1 — 2026-12-15

- **Fixed: a release's script carried its members' comment lines.** Only uikit-base's
  `ui.js` arrived without them, cut by the kit; the base's `nav.js` (22 lines) and a host's
  own scripts were joined as written. `optimise!` now drops, from every script it joins,
  each line that is only a `//` comment or blank, keeping every other line as written and a
  newline between them. A member holding a backtick or a line ending in `\` is joined whole
  — a line of it opening with `//` may be data — and the build names it on stderr. Measured
  on a host's bundle: 46,240 bytes to 44,510, 14,679 to 14,037 in Brotli.

## 0.32.0 — 2026-12-12

- **New: single files under a fingerprint.** `optimise!` takes `:files ["/ui/icons.svg" …]`:
  each is written beside itself as `/ui/icons.<8 hex>.svg`, with `.gz` and `.br` when they
  are smaller, read as a member is (`:out` first, then the first root whose path it starts
  with), and the manifest gains `:files {logical {:path :integrity}}`. The boot checks each
  as it checks a bundle — the bytes served at its path carry its fingerprint and its
  integrity, a `.gz` decodes to them, and the path is the logical one's — and refuses
  naming `[:asset-manifest :files logical]`. They are served `immutable`; the logical path
  still answers, revalidated. The request carries `:wb/files`, and the new
  `wb/asset-path request logical` answers the path a page should use: the fingerprinted one
  under a manifest that names it, the logical one otherwise. For a file a page refers to by
  its path rather than links, such as uikit-base's SVG sprite.
- **Fixed:** a manifest entry that is a list was destructured as key-value pairs and threw;
  it is now refused like any entry that is not a map.

## 0.31.1 — 2026-12-11

- **Fixed: a path with a malformed escape after a `;` threw at the adapter.** Jetty refuses
  an escape not followed by two hex digits in a path segment (`/me%zz`) with a 400 of its
  own, but forwards one after a `;` (`/me;x=%zz`, `/nope;%zz`) under every URI compliance
  (measured on Jetty 12.1.8). reitit's decoding then threw outside the error boundary — in
  the assets, in a route parameter's match for the access line, in the body limit's
  lookup of a multipart route — and the visitor got Jetty's raw 500 naming
  `IllegalArgumentException`. The handler now answers any path it cannot decode with a
  400, before the body limit and the session: the base's own page, never the
  `:error-layout`, or a `:sessionless` prefix's `:render-error`, as its 413 is; with the
  base's headers and request id. A marked route's secret still logs behind its prefix.

## 0.31.0 — 2026-12-06

- **Breaking: a release serves one stylesheet and one script**, each with its Subresource
  Integrity. `optimise!` takes `:bundles {:css [...] :js [...]}` — what the shell links, in
  its order; `shell/linked` answers it from the config — and joins each kind into
  `/wb/base-<8 hex>.css` or `.js` (a stylesheet minified, scripts kept apart by a `;` on a
  line of its own), with `.gz` and `.br`. `:asset-manifest` is now `{:css {:path :integrity
  :members} :js {…}}`; the shell links the two bundles with `integrity`, the script deferred
  under the nonce, in place of the files they join; they are served `immutable`, and any
  other bundle-shaped name is not. The boot refuses a manifest whose bytes are not its
  name's or its integrity's, whose `.gz` lies, or whose members are not what this config
  links — a plugin added since the build, say. A member of the wrong extension, or a
  stylesheet holding `@import`, `@charset` or `@namespace`, which a browser honours only at
  the head of a sheet, is refused by the build, and a member refused leaves nothing written.
  **A host passes `:bundles` to `optimise!`** and rebuilds; a 0.30.0 manifest refuses to
  boot. Gone with the old shape: `assets/logical-path`, `fingerprinted-path` and
  `fingerprint-length`; `assets/fingerprint` is now eight hex digits, beside
  `assets/integrity`, `bundle-path` and `bundle-path?`.
- **Breaking: a page has no scripts of its own.** The route's `:wb/scripts` and the shell's
  `:scripts` slot are gone, and with them the `HX-Redirect` a whole-page htmx GET of such a
  page was answered with (since 0.24.0). htmx swaps a page in as often as it loads one, and a
  swap never runs a `<head>`, so a script tied to one page was there or not by the way the
  visitor arrived. **A host moves each such script to its config's `:scripts`**, loaded on
  every page, and writes it to act only where its markup is (listen on `document`). Neither
  key is refused: a route or a slot still carrying one builds, and loads nothing.
- Fixed: beside a plugin, the config's `:stylesheets` and `:scripts` were merged with the
  plugins' before they were checked, so a set was accepted in no order and a string was
  refused naming a value it had become. They are checked as the host wrote them, plugin or
  not, and the refusal names that value (`:value` joins `:stylesheets`' refusal too). A
  plugin's own `:stylesheets` or `:scripts` that is not a vector is refused, naming it in the
  message. `wb/router` and `wb/expand` refuse the config's as `wb/handler` does, where they
  passed it through before.

## 0.30.0 — 2026-12-02

Assets for production: fingerprinted, minified, precompressed — and nothing changes for a
host that does not ask.

- `:asset-manifest`, a map a build writes from each served path to the path carrying its
  bytes' fingerprint (`/ui/kit.css` → `/ui/kit.<16 hex>.css`). A fingerprinted path is served
  `Cache-Control: public, max-age=31536000, immutable`, under every root; the shell links every
  stylesheet and script it emits at its manifest path; a logical path answers as before. The
  manifest is checked when the handler is built — every entry re-hashed from the bytes served,
  a `.gz` decoded — so one from another build refuses to start, naming the entry. With a
  manifest, a fingerprinted name it does not carry is not served.
- A file with a `.br` or `.gz` beside it is answered with the coding the request's
  `Accept-Encoding` takes best (q-values, `*`, br on a tie, never a 406), with
  `Vary: Accept-Encoding` on every answer for that file. A file without one is answered
  byte for byte as before. Pages are not compressed.
- `dev.arkaitz.web-base.optimise/optimise!`, the build step: for the stylesheets and scripts
  under the roots it is given, read through a classpath of directories and jars, it writes the
  fingerprinted files — a stylesheet minified — their `.gz` and `.br`, and the manifest. It
  needs the `brotli` program and refuses without it. `minify-css` is judged by WebKit and
  Chromium against a corpus of traps (`test/browser/css-check.mjs`).
- `dev.arkaitz.web-base.assets`: `fingerprint`, `logical-path`, `fingerprinted-path`,
  `base-root`, `check-manifest!`.
- A `:static` with `:loader` or `:paths` is refused beside a manifest: the base checks the
  files of its `:root`, and could not read what such a handler serves.

## 0.29.0 — 2026-11-30

- `htmx/current-path`: the path of the page an htmx request was sent from, read from the
  `HX-Current-URL` htmx 4 sends — raw, percent-encoded as Ring's `:uri` is, without its query or
  fragment — or nil without one, or when it is no URL with an absolute path. For an answer that
  redraws a piece of the chrome out of band and marks the page it lands in (uikit-base's
  `navbar-link`); every host had parsed the header by hand (shop U-N1). The client sends it, so
  it marks and never authorizes.

## 0.28.0 — 2026-11-30

A nav marks the section a page belongs to, and keeps it right across swaps.

- `/wb/nav.js` marks a section in an element outside `<main>` that carries
  `data-wb-nav="sections"`: when none of its links is the page, the one whose path is the
  longest prefix of the address bar's at a segment boundary is `aria-current="true"` —
  `/courses` for `/courses/7` and `/courses/7/lessons/2` unless a deeper link is a prefix too,
  never for `/coursesx/1`; `/` is no section; a trailing slash on the link is ignored. There
  `true` is the script's, on load and after every swap: one the server rendered, or the one
  the page before needed, is taken off. A host's `"location"` on the winning link stands for
  the mark and is kept, with no `true` beside it. A server-side `true` alone could not do it:
  a `wb/link` swap keeps the chrome, so the old section stayed marked.
- A nav without that value is unchanged: its `true` and `"location"` stay the host's.
- Held in a real engine: the nav probe's `/sec/…` pages and ten new checks in
  `test/browser/nav-check.mjs`, recorded in `nav-checks.edn`.

**In your app:** nothing, unless a nav of yours wants its section marked: give it
`data-wb-nav="sections"` and drop any `aria-current="true"` you computed for it.

## 0.27.0 — 2026-11-30

The chrome's current page follows a swap, the header spans the window, the text follows
the reader's own font size, and a page can hold an aside beside `<main>`.

**Breaking:** the shell's header is no longer held to the page's column. It spans the
window, its content `--wb-gap` from the edges; a header that is not a full-width bar moves
from the column to those edges. `:header-width :measure` gives back the column.

- `shell/page` takes `:header-width`: `:full` (the default) spans the window; `:aligned`
  spans it with the header's content where `<main>`'s text starts and ends, never nearer
  the edge than `--wb-gap`; `:measure` is the 48rem column of the rest of the page. Any
  other value is refused when the page renders, naming the slot, with or without a header.
- The body's text is `1rem`, no longer `16px`: a reader who raised the browser's default
  font size gets it on every page, where everything sized in `rem` already followed it. At
  the default nothing moves. Held in Chromium by setting that size (WebKit has no such
  setting); `wb.css` sets no type size in an absolute length.
- `:aligned` takes its inset from the body's width, which a scrollbar narrows and `100vw`
  does not, so it lines up with `<main>` beside one; it follows a host's own `--wb-gap` and
  `--wb-measure`. The header is padded with `--wb-gap`, but for `:aligned`'s inline padding,
  so a bar that bleeds over `--wb-gap` reaches the header's edges under `:full` (the
  window's) and `:measure` (the column's); under `:aligned` it reaches the column's edges, or
  the window's where the window is narrower than the column.

- `shell/page` takes `:aside`, a column beside `<main>` from 48em up: `--wb-aside` (a new
  property, 16rem) wide against the window's inline-start edge, its content a gap down as
  `<main>`'s is, with `<main>` centred at its measure in the room left; above `<main>` below
  48em. With an aside on the page the nav, the identity, the footer and a `:measure` header
  line up with `<main>`, and an `:aligned` header's content with its text; a page without one
  is unchanged, byte for byte. Outside `<main>`, a `wb/link` swap
  keeps it, and `/wb/nav.js` marks its current link in a `data-wb-nav` element. Nothing in
  it is sticky: a menu that stays in view is the plugin's that draws it, which knows a
  sticky header above it.

- `/wb/nav.js` marks the current page on load and after every swap: in the shell's nav
  (`.wb-nav`) or any element outside `<main>` that carries `data-wb-nav`, the link whose
  path is the address bar's is `aria-current="page"`, and no other is. A `wb/link` swaps only
  `<main>`, so until now a mark drawn for the first page stayed there, and no host marked
  the current page at all; `wb.css` already draws the mark.
- The contract: `page` in the chrome is the script's. A section a page belongs to is the
  host's to mark, as `aria-current="true"` or `"location"`, which the script keeps; a
  server-rendered `page` on a chrome link that is not this page is taken off. `"false"`
  counts as no mark. A link to a fragment (`#…`) or to a section of a page (`/p#…`), a query
  of the same page (`?…`), an empty href or another origin is never marked: only one link,
  the page's own, reads as the page.
- Held in a real engine: `test/browser/nav-check.mjs` runs `clojure -M:nav-probe` (a shell
  with a nav of every kind of link) and `test/resources/nav-checks.edn` records each check,
  held to nav.js's bytes by `nav_checks_test`.

**In your app:** a header you want in the column takes `:header-width :measure`. A nav of
your own outside the shell's slot takes `data-wb-nav` to be followed; a section mark you
render as `page` becomes `true`.

## 0.26.0 — 2026-11-16

A test follows a link as htmx does.

- `testing/visit` takes `{:link? true}`: a GET with `htmx/link-headers` — `HX-Request:
  true`, `HX-Request-Type: full`, `HX-Target: main`, what htmx 4 sends when a `wb/link` is
  followed — through the browser's jar. A page that loads scripts of its own answers it
  with `HX-Redirect` to itself, left in the response; another is answered with the whole
  document. Asked for by academy (FRICTION U-B6), which built that request by hand.
- `htmx/link-headers`, beside `fragment-headers`.
- `{:link? true}` goes with `:get` only, and with neither `{:htmx? true}` nor `{:fetch?
  true}`: each is refused by name before anything is sent. `hx-target` is now among the
  headers `visit` writes itself, so `:headers` cannot set it. The refusals' wording names
  the new option; a test that pinned the old text of the htmx-and-fetch refusal, or of a
  header `visit` owns, reads the new one.

**In your app:** nothing is required. A test that builds a link's request by hand can
become `(testing/visit b :get path nil {:link? true})`.

## 0.25.0 — 2026-11-15

Scripts every page loads, so a page that has one stays swappable.

- A plugin takes `:scripts`, local paths under its own `:assets` path, refused as its
  `:stylesheets` are — outside its path, or with no path — and also with a backslash, a
  space, a control character or a `.`/`..` segment, spelt or percent-encoded, naming the
  plugin and the path. The config's top-level `:scripts` is the same key for the host, so
  a plugin still brings only keys a host could write; it was ignored before.
- **A plugin's `:stylesheets` are now refused as its `:scripts` are**: a path with a
  backslash, a space, a control character or a `.`/`..` segment, spelt or percent-encoded,
  no longer passes for being under the plugin's `:assets` path. Before, `/ui/../app.css`
  started with `/ui/` and was linked, and a browser resolved it to `/app.css`, outside the
  plugin's own files. A plugin listing such a path now fails at boot naming it; the
  plugins of this set list plain paths and are unaffected.
- `expand` merges them in plugin order, the config's last; `handler` refuses one that is
  not a local path, or given twice. The shell loads them on every page and error page it
  draws, after `/wb/nav.js` and before a route's `:wb/scripts` and the `:scripts` slot,
  each a deferred `<script>` under the request's nonce, a path the route also names loaded
  once.
- They never make a page one with scripts of its own: a whole-page htmx GET of a page that
  has only these is answered with the document, not `HX-Redirect`, because every page's
  `<head>` already loads them. A route's `:wb/scripts` and the `:scripts` slot redirect as
  in 0.24.0.

## 0.24.0 — 2026-11-14

Links between pages repaint only `<main>`.

- `wb/link`: an `<a>` with its `href` plus `hx-get`, `hx-select`/`hx-target` `main`, an outer
  swap that shows the page's top, and `hx-push-url`. `hx-select` makes htmx ask for the whole
  page, so every route answers as it does a navigation and htmx takes `<main>` and the
  title. A non-local `href`, or attrs giving `href` or any htmx attribute, are refused. The
  README's "htmx" says what to keep as a plain `[:a]`.
- **Breaking, for a page with scripts of its own:** an htmx GET that swaps `<main>` or
  `<body>` with the whole page — a `wb/link`, Back — is answered with `HX-Redirect` to the
  page itself, its headers and session kept, so the browser loads it and its `<head>` runs.
  Before, such a request got the document. A form `rerender` shows again, another method, a
  status other than 200 and a swap of another element are unchanged.
- **Breaking, markup:** every shell page loads `/wb/nav.js` after htmx, under the same
  nonce, and `<main class="wb-main">` carries `tabindex="-1"`: after a link's swap the script
  moves the focus to `<main>`, as loading a page would. A test that pins the shell's exact
  head or `<main>` tag sees both. The base's own scripts never count as a page's own.
- `htmx/partial-request?` is unchanged; its docstring no longer says `HX-Request` is on
  every htmx request: htmx 4 sends a history restore without it.

## 0.23.0 — 2026-11-06

The declared-length 413 reaches the host's page.

- **Breaking:** a body whose declared length is past its route's bound is answered by
  your `:error-layout` — the 413 datum with `:wb/limit :body`, inside the session,
  subject and negotiated language, a fragment for an htmx swap and text where text is
  asked for — instead of the base's bare page. A browser uploading a file past
  `:max-body-bytes` now sees your translated "the whole body is too large" page. The
  body is still never read: the limit puts an empty one in its place, and the multipart
  parse, CSRF and the route never run for it. A layout that reads `:wb/limit` already
  words it; one that throws turns this 413 into the base's 500, as it does for every
  other page it draws. A refused request now reads its session and asks `:subject-fn`
  once, and a session due under `:renew` is renewed by it.
- Unchanged: a `:sessionless` path is answered at once by its own `:render-error` or the
  base's page, and so is an asset its handler serves; a body found past its bound only as
  it is read — sent in chunks, or with a false length — is still the base's page.
- `security/wrap-body-limit` takes a `refuse-here?` predicate before its renderer, and
  `security/wrap-declared-over` answers what it marks; `handler` wires both.

## 0.22.0 — 2026-11-06

The academy's friction (A2–A35), decided by a panel and chosen by the user.

- **Breaking:** `:wb/multipart :max-file-count` is gone, refused at construction as an
  unknown key. It counted every part, the CSRF field included. `:max-files` counts the
  parts that carry a file name and refuses the one past it before anything of it is
  written; the empty part of a file input left empty is written nowhere. A host renames
  the key and drops the fields it was adding to the count: `{:max-file-count 2}` for
  one file and its form is `{:max-files 1}`. A form that used to reach its own count
  check with one file too many now gets the 413.
- **Breaking:** every 413 the base produces names the bound under `:wb/limit` —
  `:file-size`, `:files` or `:body`, for the error layout to say which to fix. A body
  the parser cannot read, or a text field past `:max-file-size`, is a 413 naming none;
  a body whose declared length is past the bound is refused before any layout runs.
- **Breaking:** `response/attachment`'s ASCII fallback turns `/`, `\` and `:` into `_`
  too; `filename*` still carries the name whole. `csv/attachment` goes through it.
- **Breaking (tests):** `testing/visit` writes a multipart part's name and file name as
  a browser does, `"`, CR and LF as `%22`, `%0D` and `%0A`; a host test that uploaded
  such a name now sees the browser's spelling. Its refusals name `{:fetch? true}`
  beside `{:htmx? true}`.
- `:wb/guard (fn [request] truthy)`: asked after the gate and after coercion, its no is
  the 404 of a path no route matches, for a stranger signed in or not. Composed parent,
  route, method, as gates are; refused when not callable, under a method of a route
  with children, or dropped by `:middleware ^:replace`. `testing/route-checks` reads
  `{[path method] {:gates … :guards …}}`.
- `wb/upload`, the one file of a field or nil; `wb/params`, a field's values as a
  vector of strings, read body-first like `param`.
- `security/csrf-meta`: `<meta name="csrf-token" content=… data-header=…>` for a
  page's script, nil without a stored token. The shell's `:scripts` slot and route
  `:wb/scripts` load local scripts under the CSP nonce; another origin's is refused.
- `testing/visit {:fetch? true}`: the token as the CSRF header, no form field, no htmx
  headers.
- `response/attachment` takes `{:content-type t :inline? b}`; `:inline?` only for
  `application/pdf`, `image/png`, `image/jpeg`, `image/gif` and `image/webp`, spelt
  exactly — never SVG or HTML. A refused stream is closed.
- Docs: the coercion coordinate and its cost, and malli's upper-case `:uuid`; an
  `:assets` prefix serves everything under it; `unprocessable`'s three callers; the
  keyset predicate and its three-page test; who marks a download `no-store`; the CSV
  guard's price on identifiers; `:frame-options` beside `frame-ancestors`.

## 0.21.0 — 2026-11-06

Three items left open, decided by a panel and chosen by the user.

- **Breaking:** CSRF has two checks. A token is born only when the session rotates, and
  a session holding one needs it, as before. A session holding none — every anonymous
  visitor — passes a POST, PUT, PATCH or DELETE only when `Sec-Fetch-Site` is
  `same-origin` or `none`, or, without that header, when `Origin` is this scheme and
  `Host`; `same-site`, `cross-site` and a request with neither are the 403. An anonymous
  page with forms now renders no token, writes no session row and is not marked
  `no-store` — a crawler of the shop's catalogue wrote one row per request. A host must:
  set `:proxy-hops` behind a TLS proxy and pass the browser's `Host` through, or Safari
  before 16.4 is refused; expect `csrf-field` and `csrf-token` to answer nil for an
  anonymous request, a hand-built `{:anti-forgery-token "T"}` included; sign in before
  reading a token in its tests. `testing/visit` sends `Sec-Fetch-Site: same-origin` and
  `Origin: http://localhost` on every unsafe method and no longer throws without a token.
- `paging/keyset`: a list paged from a cursor, for one that changes under the reader —
  a status-filtered queue skipped a row under numbered pages when the row ahead left the
  filter. Strict cursors, the host's own `decode` and `fetch`, a 303 to the first page
  when the anchor is gone; no SQL and no markup.
- An asset dated at or before 1980-01-02 carries no `Last-Modified` and so is never a
  304: that date is the constant a build that clamps file times writes, under which
  changed bytes would have read as unchanged.

## 0.20.0 — 2026-11-06

The items 0.19.0 recorded, decided by a panel.

- **Breaking:** on a method other than GET, HEAD or OPTIONS, `wb/param` reads the body
  over the query. Ring's `:params` let the query win on a urlencoded form and the body
  on a multipart one, so adding a file input to a form changed which value a handler
  saw. The query still fills in what the body lacks — a DELETE's fields, a POST's own
  `?page=2`. A host that posted a field in both places and read the query's now reads
  the body's; none of ours does. Ring's raw `:params` keeps its own order.
- Fixed: an asset answered 304 to an If-Modified-Since later than its own date, so
  redeploying the previous image — older files, older dates — left every returning
  browser on the newer ones. A 304 now needs the very date the file carries, as nginx's
  `if_modified_since exact`; any other date is the file, which costs one download, never
  the wrong one. Different bytes under an identical date — a build that clamps file
  times — still read as unchanged.
- Measured, nothing to change: a GraalVM native image gives its assets the build's file
  times, so they revalidate as a jar's do.

## 0.19.0 — 2026-11-05

From the two candidates the shop round left open, decided by a panel.

- Fixed: a POST carrying the CSRF field twice answered 500 — Ring reads a repeated field
  as a vector, and ring-anti-forgery's comparison throws on one — so any anonymous POST
  wrote a stack trace to the error log. It is the 403 refusal now, urlencoded and
  multipart alike, and a field sent twice is never passed over for a header.
- `wb/param` takes a value for an absent field: `(wb/param request k not-found)` answers it
  only when the field was not sent, and nil, as before, when it was sent twice or is a
  file. A host tells "not sent" from "sent wrong" and picks the status itself; the
  two-argument form is unchanged.
- Every asset — `/wb/`, each `:assets` root, the host's `:static` — answers
  `Cache-Control: no-cache` unless its handler set one, the `304` included. A browser
  kept the previous deploy's stylesheet for a tenth of its age; now it asks on every
  load and an unchanged file costs a `304`. Ring answers `304` to an If-Modified-Since
  later than the file, so a rollback to an older file is not seen without a reload.

## 0.18.0 — 2026-11-05

From what building `shop`, a fifth application, cost (its `FRICTION.md`).

- **Breaking:** the shell reads the CSRF token, and so writes it into the session, only
  for a page whose rendered body carries an htmx attribute (`hx-…`, `data-hx-…`) or whose
  content already read the token for a form (S5). A public page with neither, crawled,
  leaves no session behind; until now every page the shell drew wrote one. A page that
  calls htmx only from a script, with no form and no attribute, reads
  `security/csrf-token` itself, into a `meta` of `:head`.
- A response to a request that arrived with a session is marked `no-store`, as one to a
  subject or one that writes the session already was. The shell's read had been doing it
  for every page; an anonymous visitor's page painted from the session — a cart in the
  header — keeps it. A request with no session, a crawler's, stays cacheable, and a
  shared cache in front of the host keys HTML on `Cookie`.
- `dev.arkaitz.web-base.csv`: `write` and `attachment`, a CSV export a spreadsheet
  cannot run — UTF-8 with a byte order mark, every field quoted, CRLF, and a field
  beginning with one of OWASP's CSV-injection characters (the full-width forms and the
  line feed included) prefixed with an apostrophe.
- `dev.arkaitz.web-base.paging`: `paged` and `path`, a list in numbered pages. A
  well-formed `page` past the last answers a 303 to the last page with the rest of the
  query kept, where the shop answered a 404 — its staff landed on that 404 after moving
  the last order of a filtered page, since htmx reloads the page it is on. Junk, zero, a
  leading zero or a repeated `page` is a 404. No SQL and no markup.
- Fixed: content built lazily (a `for` in the body) that read the CSRF token of a
  response rotating the session read it only as the page was rendered, after the check,
  so the form carrying the pre-rotation token was refused with nothing logged. It is now
  logged by name, as an eager read was.

## 0.17.0 — 2026-10-09

From what building `helpdesk`, a fourth application, cost (its `FRICTION.md`).

- **Breaking:** the subject is computed just inside the session, where it was innermost:
  a `:locale-fn` reads `(:wb/subject request)` — a person's chosen language without a
  second read of the session — and the page of a refused CSRF token or upload knows who
  asked (H1). The subject function therefore sees the session, the headers, the request
  id and the nonce, and no longer `:params`, `:query-params`, `:form-params`,
  `:multipart-params`, `:wb/tr`, `:wb/locale` or the CSRF token. A subject read from
  a parameter is no subject now; none of the set's consumers read one. It is still
  called once per request, and never for a sessionless route.
- `wb/path-for` builds a route's path from its `:name`, from a request the router
  answered, the handler or a router; an unknown name, or a missing or empty path
  parameter, is refused naming the route. The handler carries its router in its
  metadata, so `reitit.ring/get-router` on it is true at last — the README's recipe,
  `get-router` on a request, answered nil (H20).
- `wb/router` builds the router `handler` answers with, for a path built where neither a
  request nor the handler is at hand: an API mounted under `:sessionless`.
- **Breaking (a log line):** a request that matches no route but starts with the static
  part of a route marked `:wb/log-path :template` — a trailing slash, an appended segment,
  a truncated link — logs that part and `…` (`GET /login/redeem/… 404`), where it logged
  the secret whole (H9). auth-base's own redeem and attach routes are covered without a
  word from the host. A marked `/:token` makes every unmatched request log as `/…`; a
  prefix in another case or with an encoded slash still logs as it came.
- A `:sessionless` value may be `{:handler h :render-error f}`: `f` renders the errors the
  base decides for that path — a throw, a nil answer, the body limit's 413 — so an API
  under `/api/` answers them in its own format, not the base's page (H19). A renderer
  that throws or answers nil is logged and falls back to the base's page.
- `wb/uploads` answers a multipart field's files, one or several alike — the empty part
  of an empty file input left out, the name its last segment — and
  `response/attachment` answers a download under a name, RFC 6266's `filename*` for
  anything past ASCII (H22). `:max-file-count` keeps its meaning — every part — now said
  plainly in the README.
- `testing/call` sends one request as a program does — no jar, no CSRF token, a raw body
  and query string — for an API under `:sessionless`, which `visit` cannot drive;
  `visit {:multipart? true}` sends a form with no file as multipart; `testing/header`
  reads one header's value (H16, H8). The README's API section gathers the protocol an
  API host otherwise re-finds.
- `wb/param` reads a field as one string or nil — absent, repeated (Ring's vector) or a
  file — never trimmed or coerced (H23).

## 0.16.0 — 2026-10-08

From what building `booking`, a third application, cost (its `FRICTION.md`).

- **Breaking:** a child route's `:wb/gate` composes with its parent's — both must admit,
  the parent asked first — where it replaced it: one line under a members-only group
  opened it to anybody signed in. A child that meant to widen a gated group no longer
  can; move such a page out of the group. A composed gate is a new function, listing its
  parts under `:wb/gates` in its metadata, so a test comparing gates by identity now
  names them: `testing/router` compiles routes as the base does, for such a test.
- **Breaking:** a `:wb/gate` under a method of a route that has routes under it is
  refused at construction — a child's method data or plain handler replaced it there —
  and so is a gated route whose `:middleware ^:replace […]` dropped the gate. A gate
  that is not callable is refused whether it is a parent's or a child's.
- A word the dictionary lacks still answers nil, and is now logged at WARN once per id.
- `wb/translator`: the words of the site outside a request, for the mail a job sends.
- `testing/header-values` and `testing/location` are public.
- The README says where a credential of a sessionless endpoint goes (the query string or
  a header, never the path, which the access line prints), how a notice survives a
  redirect without a session, how to link to a named route, and that a sessionless
  handler gets the raw request.
- `meta-merge/meta-merge` is declared: the base now requires it by name.

**In your app:** a `routes_test` that compiles routes with `ring/router` to read their
gates uses `testing/router` instead, and reads a composed gate's parts from
`(:wb/gates (meta gate))`.

## 0.15.0 — 2026-10-06

- `:session :renew {:every-ms :absolute-ms}`: a used session is written again, and its
  cookie sent again, once per `every-ms`, until `absolute-ms` after it was born. A page
  within the window writes nothing, a request with no session writes nothing, and a
  response that sets `:session` itself is never replaced — a write of the same session
  counts as the renewal and sends the cookie too. `every-ms` must be shorter than
  `:cookie-attrs :max-age`, and unknown keys under `:renew` are refused naming their
  path, like everywhere else the base owns.

## 0.14.0 — 2026-10-02

- The jar carries its native-image metadata, registering its CSS and htmx — the files,
  never their directory, which an image would serve as a listing. A host's image needs
  no `-H:IncludeResources` for `dev/arkaitz/web_base/public`; remove that line, and the
  traced entries naming it, from your configuration.
- A plugin's dictionary refused for want of `:i18n :default-locale` now says the line to
  paste, with a locale the plugins bring.

## 0.13.0 — 2026-09-30

- **Breaking:** with a gate on any route, `:login-path` must be a page of the router — a
  route that answers GET there and is not gated itself — or `handler` refuses to build,
  naming `[:login-path]`. It used to send every refused visitor to a 404, or round a
  loop, and say nothing until somebody signed out. A host `:login-path` that wins over a
  plugin's while the plugin's login page stays where it mounted it is the case that
  asked for it. A gate on a route or on one of its methods counts; the login path's query
  or fragment is ignored for the match, and a login page on another origin — a single
  sign-on's — is not checked.

## 0.12.0 — 2026-09-29

- **Breaking:** `:i18n :locales` lists the languages the site speaks; without it, the
  site speaks its `:default-locale` alone. It was the dictionary's keys, so a plugin's
  English and Spanish dictionary made an English-only site answer a Spanish browser with
  a Spanish login and `<html lang="es">` over every page. A plugin's dictionary is now
  taken only in the listed languages, and a host `:dict` entry in any other is refused
  at construction — a bilingual host adds `:locales [:en :es]`. A listed language with
  no strings still names the request (`:wb/locale`, `<html lang>`), its strings falling
  back to the default's.

## 0.11.0 — 2026-09-29

- **Breaking:** `:assets`, `:stylesheets` and `:plugins` are the base's names now. A host
  that kept its own values under them is refused at construction; rename them.
- `:plugins [...]`: values a library prepares from the keys a host writes — `:routes`,
  `:sessionless`, `:i18n {:dict …}`, one asset root, `:stylesheets`, and at most one
  `:subject-fn`, `:login-path`, `:session` — merged by `wb/expand` into the plain config,
  every collision refused by name, the host's own keys winning. Nothing is discovered: a
  plugin is data the host hands over, one line each, and the base calls its functions
  only where it already called the host's.
- `:assets [{:path "/name/" :root "classpath/prefix"}]`: resource roots served beside
  `/wb/`, before the session; `:stylesheets [...]`: linked by the shell after `wb.css`,
  plugins' first and the host's last, on every page and error page drawn with the shell. A host links its
  own CSS with `:stylesheets ["/app.css"]` instead of through `:head`.

## 0.10.1 — 2026-09-29

- A native image of 0.10.0 died at boot: the rate floor reached each connector's
  factories by reflection. Every call in the base now resolves at compile time, and a
  test says so.

## 0.10.0 — 2026-09-29

- **Breaking:** `:security :proxy?` is refused, naming its replacement. It took the first
  `X-Forwarded-For` entry, which the client writes: behind nginx, AWS, Heroku or Fly,
  which append, anyone chose their own rate-limit bucket (measured: 12 sign-ins, no 429).
  `:proxy-hops n` takes the entry `n` from the right; brackets and a port are removed.
- **Breaking:** a request body larger than `:max-body-bytes` (200 000 by default) is a
  413, whether it declares its length or not. Jetty's form limit never applied, since
  Ring reads the body; four 1 GB POSTs filled a 4 GB heap.
- **Breaking:** the gate sends a refused navigation to `login-path?next=<page>`;
  `testing/gate-refusal?` accepts it.
- **Breaking:** a response to a request with a subject, one that writes the session, or
  one whose page read the CSRF token carries `Cache-Control: no-store` unless the
  handler said how it may be cached.
- **Breaking:** idle connections close after 30 s (Ring's default was 200 s) and a body
  slower than 500 bytes a second is cut with a 408; responses no longer name Jetty's
  version.
- **Breaking:** a `:sessionless` path ending in `/` is a prefix answering its whole
  subtree, where it was one exact path; `/` itself, and a prefix covering one of the
  routes, are refused at construction.
- **Breaking:** `:hsts :max-age` past a billion is refused as milliseconds: it is seconds.
- A client that hangs up mid-body, or is cut for its rate, is one INFO line, never an
  ERROR with a stack. Only a failure read through the request body counts: the same
  Jetty exception from anything else is still an error.
- Route data `:wb/multipart {:max-file-size n …}` parses a file upload for that route
  alone, before CSRF, into temporary files deleted when the request ends;
  `testing/visit` takes `{:files …}` on a POST, PUT or PATCH.
- `wb/redirect-for`, the gate's redirect for a host's own detour; `response/health`, a
  probe that answers `ok` or 503 and nothing else.

## 0.9.0 — 2026-09-29

- **Breaking:** every request runs on a virtual thread of its own. With platform
  threads, once as many connections waited on a database pool as there were threads —
  50 by default — a new connection was not answered until the load dropped, and a
  balancer's health probe timed out on an instance that was merely busy (measured: 4
  to 27 s at 48 to 200 connections; on virtual threads, milliseconds at 1000). An
  overload now arrives as the pool's own timeout, a logged 500 and a 503 from a health
  check, instead of silence. `:virtual-threads? false` restores the platform pool; a
  host `:thread-pool` is used as given. Needs JDK 21 or later. Measured after the
  release in GraalVM native images, macOS and static musl, through this default path.
- `testing/visit` takes `{:headers {…}}`, sent on every request of the visit, redirects
  included; a header `visit` writes itself is refused by name.
- Route data `:wb/log-path :template` logs a route by its template
  (`/login/redeem/:token`) instead of its path — in the access line and in every error
  line of the base, even when the session store throws before the router runs. Any other
  value, or the key under one method, is refused at construction.
- README: what a layout sees of the request, per-account facts through a composed
  `:subject-fn`, a page and its fragment on one route, and why an error layout draws no
  form.

## 0.8.0 — 2026-09-28

- **Breaking:** inside the maps the base owns — `:session`, `:security` and its `:hsts`,
  `:i18n`, `:static` — an unknown key is refused at construction, naming its path. A
  misspelt key used to be ignored in silence.
- `refuse-form` and `form-done`, for a form that works with and without JavaScript.
- `testing/visit` sends PUT, PATCH and DELETE with the POST's CSRF rules, puts params
  where htmx does, and refuses what no browser form can send.
- `wbi/init`'s failure names the Integrant key that threw and its `:config-key`.
- Case conversions use `Locale/ROOT`: under a Turkish default locale `Allow` said
  `OPTİONS`.
- Every refusal's message starts with `web-base:`.

## 0.7.0 — 2026-09-28

- `stop` drains in-flight requests for up to `:stop-timeout-ms` (10 s by default).
- `wbi/init` is public; a halt that fails on shutdown is logged.
- `testing/visit` with `{:follow? false}`, and `testing/gate-refusal?`.

## 0.6.0 — 2026-09-27

- An error boundary outside the session: a session store or subject function that
  throws is the base's 500 page, never a raw exception at the adapter.

## 0.5.0 — 2026-09-26

- `wbi/run!`, a host's whole `-main`.
- The CSRF token never crosses a session rotation.

## 0.4.0 — 2026-09-26

- `:sessionless` routes, answered before the session — a health probe that carries a
  cookie answers while the session store is down.
- A CSRF token reaches the session only when the request used it, so a probe, JSON or a
  redirect writes no session row.

## 0.3.0 — 2026-09-25

- `testing/browser` and `testing/visit`, a browser for a host's suite.
- `rerender` and `response/unprocessable`, a form's round trip.

## 0.2.0 — 2026-09-09

- Compiles to a GraalVM native image.

## 0.1.0 — 2026-09-08

- First release.
