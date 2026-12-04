# web-base — specification

> **Coordinates.** Directory `web-base` · repository `arkaitz-dev/web-base`
> · artifact `dev.arkaitz/web-base`.
>
> **Status.** Specification, briefly. This is a small piece and does not warrant the
> treatment a domain receives; it moved to implementation the same day.
>
> **Provenance.** Extracted from the modularity decisions (2026-09-07 and 2026-09-08)
> of a separate, domain-specific application, which is the first consumer, **not the
> owner**.

## 1 · What it is

A **super-micro-framework**: the operational web foundation a project plugs in so it
does not have to reassemble the same plumbing every time. The first consumer uses it
exactly as it uses any other module, and another project should be able to reuse it
**as-is**.

Most of what it needs already exists in the Clojure ecosystem as **libraries**. What
is genuinely ours is therefore **a wiring convention plus a page shell** — much less
than "framework" suggests, which is what allows it to be micro.

## 2 · What it is not

- **Not a framework that calls you.** See §3.
- **Not an application.** It has no screens of its own beyond the shell and its own
  harness.
- **It knows no domain.** Not its first consumer's, not anyone's. No customer, no
  invoice, no booking, no appointment.
- **It does not authenticate.** See §5.
- **It does not choose your persistence.** It never opens a database.

## 3 · The rule that governs everything here

> **A library you call. Never a framework that calls you.**

What made Django's `contrib.auth` impossible to lift was not that it carried screens.
It was **inversion of control**: the framework owned the lifecycle and you hooked into
it, so nothing could leave without bringing the framework along.

Applied here, in one direction only:

- **The host plugs in web-base.** The host decides, wires and calls. ✔
- **Modules plug into web-base** — a plugin registry, auto-discovery, a hook system. ✘
  The moment the base *calls* a module, that module must know the base in order to be
  called, and it stops being liftable.

So the host writes its wiring **explicitly**. Verbose and dull, and that is exactly
what keeps every other module free.

**Amended 2026-09-29, with the user: plugins, as values.** The user's direction —
auth-base and db-base are *plugins* of web-base, the one library that is independent;
login and logout are to be standard, brandable and used as a whole in every project —
made the wiring every host repeated a thing to ship once. It ships without crossing the
line above: a plugin is **a value the host passes** (`:plugins [...]`), made of the same
keys a host writes — routes, sessionless routes, a dictionary, an asset root and its
stylesheets (and, since 0.25.0, its scripts), at most one subject function, login path and session. `expand` merges them
into the plain config by fixed rules, refusing every collision by name, and the host's
own keys win. The base discovers nothing, registers nothing, runs no plugin lifecycle
and accepts no middleware or hook from one: it never calls a plugin that the host did
not hand it, and the call it makes is the one it already made to the host's function.
The host still decides and wires — in one line per plugin.

**Corollary — no global mutable state.** No ambient `settings` module that code reads
from wherever it happens to run. Configuration is **passed in**, so a component is a
function of its inputs and not of the environment it woke up in. This is the second
half of the Django lesson.

## 4 · The membership test

Before adding anything, ask:

> **Would a completely unrelated project — a bicycle rental, a clinic's appointment
> book — need this, unchanged?**

If no, it does not belong in web-base. The test is deliberately blunt, because the way
this kind of library dies is by absorbing one convenient thing at a time until only
its first consumer can use it.

## 5 · The authentication seam

**This is where the boundary will erode, so it is stated before anything is written.**

The shell needs to know whether there is a session and who the subject is — to paint
the top bar and to gate private pages. The temptation will be to put login inside the
base, which is literally what Django's middleware does.

**The line:**

- web-base **knows there is a session, and that it carries a subject**.
- web-base **does not know how that subject came to be authenticated**, nor what a
  subject *is* beyond an opaque value.
- It receives **a function** from the host: given a request, return the subject or
  nothing.

That keeps the separate `auth` module replaceable, and keeps web-base usable by a
project that authenticates by a means we have not imagined.

**The same shape applies to authorisation**, and more strongly: whether a subject may
see a page is **never** web-base's judgement. It receives a predicate and honours the
answer.

## 6 · Scope

**In:**

- HTTP server and routing.
- Session handling — the mechanism, not the identity.
- Configuration loading, passed explicitly to components.
- Component **lifecycle**: start, stop, and the dependency order between them.
- A **uniform error shape**, so every consumer fails the same way and the shell can
  render it.
- Static asset serving.
- Logging with a **request id** threaded through, so one request can be followed.
- The **page shell**: layout, navigation, the gate on private pages.

**Out:** authentication, authorisation, persistence, background jobs, email, file
storage, and every domain concept of every consumer.

*Anything ambiguous is left out until a second consumer asks for it — see §7.*

## 7 · Build it thin

Built before there are two consumers, it will be built to fit the first — and a base
that only fits its first consumer is not a base, it is a part of that consumer that we
have to maintain separately, which is worse than not extracting it.

**So: start minimal, and let the *second* project be what pulls things in.** When in
doubt, leave it in the consumer. Moving code *into* a library later is cheap; getting
it back *out* is not.

*A second, 2026-09-26: `run!`* in the optional Integrant namespace — a host's whole
`-main`. Five mains had been written by hand across the consumers, web-base's own demo
among them, each reading the config, validating a port, starting, hooking the shutdown
and blocking, and differing only in their mistakes: one ignored a bad port silently,
none halted a system that failed halfway, and none knew that Integrant's failure carries
the configuration. It lives beside `read-string` because it is Integrant's lifecycle and
nothing else; a host that wires by hand never loads it.

*The one deliberate exception, 2026-09-09:* `dev.arkaitz.web-base.native`, an
optional namespace teaching Ring to read a classpath resource inside a GraalVM
native image. It is a pull from the first consumer, which §7 says to resist, and
the gap is Ring's rather than the base's. It is here anyway because the assets
that answer `500` without it are the ones **the base itself** serves, so the
failure is the base's whatever its cause; because it is inert on a JVM and adds
no dependency; and because the alternative is every consumer writing the same
fifteen lines. Its exit condition is written into a test: the day ring-core
defines `:resource` itself, this namespace stops being an addition and becomes a
silent override, and the test says so and asks for it to be deleted. Also
settled the same day: no random generator may sit in a var root anywhere in the
base, because native-image bakes it into the binary with its seed — a delay
holds it instead, and a scan enforces it.

*Considered and held on 2026-09-08, after a DX review, so nobody re-derives them:*
flash messages in the base (an htmx fragment arriving between the 303 and the
navigation eats the flash; the page-only form is a design decision, so a host
recipe is documented instead); `:wb/slots` in route data (once titles are
translated, nothing static is left to move, and "a slot as a function of the
request" is §12's slope); a `:dev-errors?` switch (the log already carries the
stack under the request id, and a disclosure knob whose wrong value has no symptom
is the trap of §11 again); `wrap-keyword-params` (a third way to read input, with
query-string shadowing); the router as handler metadata (no consumer names routes
yet); `Cache-Control` on `/wb/` (no content hash in the path, so any `max-age`
pins an old htmx after an upgrade); `not-found`/`forbidden` constructors (they
would bypass the error renderer — `error/throw!` is that); a validation helper
(couples the base to a schema library).

*Amended on 2026-09-25, from four hosts' evidence:* a form's **round trip** is the base's,
though validation still is not. db-base's hosts measured the cost of its absence
(`FRICTION.md`, F3): a form that failed validation either reached the 400 error page or
redirected with a flag in the query string, losing what the person typed. What the base
now ships knows no schema and validates nothing: `rerender` renders a route's own GET
again with `:wb/form` on the request and status 422, and `response/unprocessable` is `ok`
with 422 for the handler that renders its own fragment. The host decides what is invalid
and what `:wb/form` holds; the base only owns getting the page back, with its gate,
layouts and CSRF token, which is the part every host would otherwise rebuild. The 422
relies on htmx 4, which swaps every response but 204 and 304 — htmx 2 swapped no 4xx.
*Amended for 0.8.0:* every host wrote the same branch for a form that works with and
without JavaScript — the handler's fragment for a swap, the page for a navigation — so the
base names both answers, `refuse-form` and `form-done`. They still validate nothing.

*Amended for 0.8.0, 2026-09-28 — a breaking change:* **an unknown key inside a map the
base owns is refused at construction**, naming its path (`{:config-key [:security
:hts]}`). Those maps are `:session`, `:security` with its `:hsts`, `:i18n` and `:static`;
a key nobody reads there is a setting the host believes is in force, and the cheapest
misspelling — `:hts` — served without HSTS and without a word. The top level stays open,
because a host assembles its config from wider maps of its own and its unknown keys are
its business. `:session`'s `:cookie-attrs` is Ring's map, which Ring already refuses to
write with an unknown attribute.

## 8 · Its own harness

web-base ships a **tiny demo application** that uses nothing but web-base: a couple of
routes, one public page, one gated page, a deliberate error. It is not a showcase — it
is the acceptance test. **If the demo needs anything that is not in web-base, the
seam is in the wrong place.**

## 9 · Settled 2026-09-08 — HTMX and Hiccup, extracted from an existing prototype

**The largest open question — server-rendered HTML, a JSON API, or both — is closed:
server-rendered HTML with HTMX, and Hiccup for the markup.**

This dissolves the fork rather than straddling it. There is one face, not two to keep
in step, and with Hiccup the "one answer, two renderings" discipline is not a rule to
impose but the natural shape: **the view returns data, and the handler decides how to
emit it**. The cost, stated so it is not discovered later: **the day a real API is
needed** — a native app, a third party integrating — **it still has to be built.** The
approach solves the web and leaves that untouched.

### Datastar was considered and set aside — deliberately

**[Datastar](https://github.com/starfederation/datastar)** (starfederation) unifies in
~14 KiB what htmx ends up needing htmx **plus** Alpine for: server interaction and
client-side reactivity in one piece. The deeper difference is that it uses **SSE**
rather than AJAX, so real-time push comes free. It remains **pre-release** (v1.0.0-RC.8
when checked, 2026-09-08). In Clojure there is an official SDK and, more interestingly,
**[Hyperlith](https://github.com/andersmurphy/hyperlith)** (Anders Murphy) — a
hypermedia monolith built on Datastar with Hiccup and server-held state, which is very
nearly our own problem solved by someone else.

**Why htmx nonetheless:**

- **Our need for real-time is close to nil.** The only candidate in the first consumer
  is a meeting in progress with attendance and votes updating live — and it is already
  established that its ordinary case is a show of hands with the result entered
  directly, not a live count. Billing, accounting, files and notifications need no push
  at all. SSE would be paid for in long-lived connections, threads, proxies, timeouts
  and horizontal scaling, against almost no benefit here.
- **The plan is an extraction, not a rewrite.** `../prueba` works, with htmx. Datastar
  would turn the extraction into a rewrite of the whole view layer, and **all three of
  the base's htmx-specific behaviours would change** — `HX-Request` for fragment vs
  page, `HX-Redirect` on the gate, and error rendering — since Datastar answers with SSE
  events rather than HTML fragments.

**And what makes the choice reversible:** that coupling is **small and localised** —
one header check, one redirect header, one error renderer. **Three places.** So this is
not a one-way door, provided `HX-` strings are not scattered through the codebase.

**Recorded as an instruction, not as speculative abstraction:** keep those three points
**named and isolated**. We are not building a layer to support both; we are simply not
spreading the dependency around.

**A note on method:** Hyperlith deserves reading, but **afterwards**. Our own
implementation first, then it as a second opinion. Read before, we would adopt its
decisions without having understood our own.

### The stack, taken from `../prueba`

| | |
|---|---|
| lifecycle | **integrant** — `config.edn` with `#ig/ref`, `ig/init` / `ig/halt!` |
| routing | **reitit** — with malli coercion and its exception middleware |
| schemas | **malli** |
| markup | **hiccup 2** |
| server | **ring-jetty-adapter** |
| build | **tools.build**, `integrant/repl` under a `:dev` alias |

### Not a fresh start: an extraction

`../prueba` is not a sketch. It is **a working prototype of most of §6**: lifecycle
with its shutdown hook, EDN config with a CLI port override, routing with coercion, an
exception middleware, static assets via `create-resource-handler`, and a page shell in
`views/layout`. Handlers take their dependencies explicitly (`(partial handler store)`)
— no ambient state, which is §3's corollary already honoured.

It also already states the discipline, in a docstring: *"Every function returns plain
Hiccup data; turning it into a string is the responsibility of the handlers."*

**So the honest path is to extract and generalise `prueba`, not to start from zero.**
And §8 comes free: strip the base out and what remains — store, todos, search, signup —
**is** the demo application the spec asks for.

### What web-base must own that the prototype does not yet

1. **Fragment or full page, decided from the `HX-Request` header — not by the
   handler.** *(Refined in §12: with nested layouts the question is not binary but
   "from what height of the layout stack".)* Left to the handler it produces duplicate routes: one for direct
   navigation, another for the htmx swap. Decided by the base, one handler serves both:
   it returns Hiccup, and the base wraps it in the shell **only when the request did not
   come from htmx**. That is what a page shell is for.

2. **The gate must speak HTMX.** Answer an htmx request with a `302` and **htmx follows
   the redirect**, planting the login page inside the target `div` — a form embedded in
   half a screen. The fix is the **`HX-Redirect`** response header. Exactly the kind of
   detail that belongs in the base rather than being rediscovered by every consumer.

   This extends §5: the base receives a function saying whether there is a subject, and
   **translates a refusal into the right outcome for the kind of request** — an ordinary
   redirect, an `HX-Redirect`, or a `401` if an API ever exists.

   *Settled 2026-09-08, during implementation: no `401` from the base.* A proper `401`
   carries `WWW-Authenticate`, and only whoever authenticates knows the scheme (§5). An
   API client refused by the gate gets the same `303` as a browser; the day an API
   exists, its auth module answers its own `401`. The redirect is a `303`, not a `302`,
   so a refused POST is never re-posted to the login page.

3. **The uniform error shape, as data with renderers.** The prototype's exception
   middleware answers `text/plain`, with a comment explaining that the app speaks only
   HTML. In the base this becomes **an error datum with several renderings**: a full
   page, a fragment to swap into its target, or plain text. **An error inside an htmx
   swap must not return a whole page.**

4. **Sessions**, which the prototype has none of.

5. **Logging with a request id.** The prototype depends on `slf4j-nop`, which silences
   logging altogether — convenient in a toy, incompatible with §6. That dependency has
   to become a real backend.

## 10 · Dependencies: impose what you are, not what you use

Raised by the author against an earlier, sloppier argument of the assistant's — that
Garden should be avoided because it "imposes a dependency". That distinguishes nothing:
every library imposes one. The usable criterion is different.

> **Does the dependency appear in the *consumer's own code*, or does it stay inside the
> base?**

By that measure ours are not alike:

**Shallow — the consumer never writes them:**

- **Jetty** lives entirely behind the base. The consumer never sees it.
  Amended for 0.9.0, 2026-09-28, decided with the user — a breaking change: every
  request runs on a virtual thread. On ring-jetty-adapter's 50 platform threads, a host
  whose requests waited on a full connection pool stopped answering new connections
  altogether (measured, 4 to 27 s at 48 to 200 connections), silently; on virtual
  threads the pool is the limit and an overload is its logged timeout.
  `:virtual-threads? false` restores platform threads.
- **Hiccup** — a view returns **plain Clojure vectors and maps**. Nobody requires hiccup
  to write one; only the renderer touches it, inside the base. **The contract is data.**
- **Reitit** — routes are **plain data**. Reitit-shaped, but still vectors and maps.

**Deep — they shape the consumer's own code:**

- **Integrant** would make the consumer write `defmethod ig/init-key`, turn their
  components into multimethods keyed by namespaced keywords, and their configuration
  into EDN with `#ig/ref`. It is also the closest thing in the stack to inversion of
  control, since `ig/init` calls your methods.
- **Malli** would appear wherever the consumer declares a schema.
- **Garden** would appear wherever the consumer wants to restyle anything.

### The cost of an imposition

Popularity is **not** the criterion — Django was popular and well-liked, and that did
not make `contrib.auth` liftable. What popularity changes is not whether the imposition
exists but **what it costs**:

> **cost = depth × probability of disagreement**

Almost nobody objects to malli. **Everybody has opinions about CSS.** So Garden and
malli are not the same case even though both are deep: styling is maximally contested
ground, data validation is not.

### And the distinction that resolves it

**Using a library internally has nothing to do with imposing it.** Only **the contract**
matters. With that, neither has to be given up:

- **Malli** — nothing need be decided. Reitit supports coercion with malli, spec or
  schema, so **the base passes coercion through** and the consumer chooses. We use malli
  in our own consumers because we like it; web-base obliges no one. Zero cost, imposition
  gone.
- **Integrant** — the answer is not to drop it but **not to make it load-bearing**. The
  base exposes ordinary start and stop functions, and **ships an optional namespace with
  the `init-key` methods**. Whoever uses integrant gets it free; whoever does not is not
  blocked. This is what well-behaved Clojure libraries do.
- **CSS** — the base ships **structural CSS only**, no brand colours or typography, and
  exposes the theming seam as **CSS custom properties** (`--wb-bg`, `--wb-text`, …) that
  the consumer redefines. No dependency, no build step. The consumer may then use
  Garden, Tailwind or hand-written CSS, and **the base never finds out**. *(This also
  closes the "how is the shell themed" question that was open here.)*

### The rule, in full

> **Impose what you are; do not impose what you use. And what you use, use without
> apology.**

web-base **is** a routing-and-shell layer, so reitit-shaped route data is legitimately
its contract. It merely **uses** a lifecycle mechanism and a schema library, and those
have no business showing.

With the caution not to over-purify: **a base with no opinions is not a base.** Removing
Ring and the routing would remove its reason to exist.

## 11 · Sessions

**The question is interesting because it collides with §2**, which says the base *never
opens a database* — and a revocable session must, by definition, be kept somewhere on
the server.

**The port need not be invented: Ring already defines one.** Its session store protocol
is `read-session` / `write-session` / `delete-session`, and the neat part is that
**`cookie-store` is one implementation of it**: instead of looking a session up by id, it
encodes the state into the signed key itself. Ring already unified both mechanisms behind
one port.

So **web-base uses that protocol as its port**, ships **`cookie-store` as the default** —
so the demo runs with no infrastructure at all — and the host plugs in whatever it wants.
No database is opened, nothing is imposed, and both mechanisms remain available.

### The real choice is not where it is kept, but whether it can be revoked

**A cookie session cannot be killed from the server.** The cookie stays valid until it
expires, whatever you do. That meets what was established about magic links: the link
attests **control of a mailbox**, and that leap is the weakest link in the whole chain.
The day a user with reach over dozens of accounts has their mailbox compromised, *"end
their session now"* must have an answer. With a cookie store it has none.

So **a consumer with that exposure will want a server-side store**, even though the
base defaults to a cookie. That is the intended division: the base carries what makes the demo run, the
consumer supplies what its own risk demands.

### Two traps, written down before they exist

**Never generate the signing key at startup.** It is tempting — no key configured, so
generate a random one and carry on. It works beautifully in development and **destroys
every session on every deployment** in production, and worse, differs per instance when
there is more than one. **The base must fail loudly when the key is missing**, not cope.

**A file may supply the key; the base must never find it by itself** (settled
2026-09-08, during the DX pass). Exporting the key on every start is friction, and
friction is what makes people write the key into the repository. So the base lets a
host hand in variables from a file it names — and only that. Four conditions, each
one the reason the rest is safe: it is **explicit**, never auto-detected, or the
working directory would decide the signing key and the base would be calling the
host; the **environment always wins**, including a variable exported empty, since an
operator who exported it named it and an empty key then fails loudly at construction;
a value that does come from the file is **said out loud** at warn, naming the
variable and the file, because a development convenience has to be visible anywhere
else; and a variable in **neither** still fails while the config is read, exactly as
before. The mechanical guard in the suite is narrow — no EDN file name appears in the
base's own sources — and the condition itself rests on the first rule and on review.

**Rotate the session id on login.** The defence against session fixation, and it has a
division problem: the mechanism belongs to the base, but **only the auth module knows
when someone has just authenticated**. So the base must **expose "rotate this session"**
in its API and document that the consumer is required to call it. Unsaid, it does not get
done — and it produces no symptom at all.

### Sliding, with a cap (settled 2026-10-06)

A session in a row expires one lifetime after it was last written, and a page in steady
state writes nothing — so a person working all morning is signed out mid-task. `:renew`
writes a used session again once per `every-ms`, with `:session-cookie-attrs` so Ring
sends the cookie again and the browser's Max-Age moves with the row. It stops
`absolute-ms` after the session was born, because a stolen cookie that is used now and
then must not live for ever.

It sits inside the session middleware and outside everything else, and it never replaces
a `:session` a response set: a sign-out's or a revocation's nil must delete, and a
sign-in's `:recreate` must rotate. Such a session is only stamped — born anew on
`:recreate`, and otherwise keeping the birth of the session it replaces, so no handler
that writes a fresh map can reset the cap. The stamps live in the session itself, which
is what lets the cookie store slide too and keeps the base from asking a store for
anything Ring's port does not have.

## 12 · Layouts: nesting is composition, not inheritance

**Different layouts for different pages, and nested layouts: yes — and more easily than
in any template framework**, for a reason worth stating.

**Template inheritance exists because templates are strings.** `{% extends %}`, blocks,
`yield` — all of it is machinery for composing text, which does not compose by itself.
Here the markup **is data** and a layout **is a function**:

```clojure
(defn app     [content] [:html ... content])
(defn section [content] [:main.panel content])

(app (section page))
```

**Nesting layouts is calling one function inside another.** There is nothing to invent.

With one refinement already reached by another route: a layout usually has not *one*
hole but several — title, breadcrumbs, content, aside. So it takes **a map of slots**
rather than a single argument, which is exactly §13's conclusion that the shell is a set
of slots rather than a layout with fields.

### The real difficulty is not nesting — it is htmx

§9 says the base decides **fragment or full page** from `HX-Request`. With nested layouts
that is too coarse, because **"fragment" stops being binary**: an htmx swap may target
the whole main area — wanting the section layout but not the outer shell — or a small
widget, wanting none at all.

So the question is not *"page or fragment?"* but **"from what height of the stack do I
render?"**

**And the answer is already in the house: the route knows its own stack.** Reitit lets
arbitrary data hang off a route, so a route declares its layouts and the response says
how many layers to apply. No global registry, no magic convention — route data, which is
already in use.

**A default that covers the ordinary case:** `HX-Request` present → render **only the
innermost layer**; absent → **the whole stack**. The handler names the intermediate cases
on the rare occasions they arise. Nothing more.

*Wording settled 2026-09-08, during implementation.* "The innermost layer" is **the
handler's own markup with no layout at all** — the intermediate cases only make sense if
the two named cases are the extremes, and in the prototype five of six htmx routes want
exactly that. The intermediate case — a swap that wants the section but not the shell —
is named by the handler as a height counted from the innermost layout, and **what it
names is obeyed on both kinds of request**: a full navigation with an explicit height
below the stack gets exactly that, without a doctype. And under htmx 4 "`HX-Request`
present" is not enough on its own: a body-targeted swap or an `hx-select` also carries it
and wants the whole document, which it says with `HX-Request-Type: full`; a history
restore says `full` without `HX-Request` at all (htmx builds its headers anew). The base
reads both headers, in one place.

*Amended 2026-11-14 (0.24.0), internal navigation.* A link between pages of the host
repaints only `<main>`: `wb/link` asks for the whole page with `hx-select`, so nothing
server-side tells a link from a navigation, and htmx takes `<main>` and the title. What
htmx cannot do is run the `<head>` it is answered with, so a page that loads scripts of its
own answered such a swap — and Back into it — with `HX-Redirect` to itself (until 0.31.0, below), decided by the
shell that rendered it, never by the link. *Amended 2026-11-15 (0.25.0):* scripts every
page loads — the config's `:scripts`, a plugin's under its own asset path — are not a
page's own: every `<head>` has them, so a swap loses nothing and stays a swap; a plugin's
`:scripts` joins the keys of §3's amendment. `hx-boost` was rejected: it swaps `<body>`'s
content and leaves `<body>`'s token behind, runs scripts under another response's nonce, and
captures downloads. *Amended 2026-12-04 (0.31.0):* a page has no scripts of its own any
more — the route's `:wb/scripts` and the shell's `:scripts` slot are gone, and with them
the `HX-Redirect` above. A page arrives swapped in as often as whole, so a script tied to
one page was there or not by the way the visitor came; every script is every page's.

### The one way to spoil this

**Do not build a layout engine.** The temptation will be a `deflayout` macro, a registry,
an inheritance mechanism. All of it unnecessary: functions and route data suffice. **If we
find ourselves writing a macro for this, we have gone wrong** — because the whole argument
for Hiccup is that the language already solved composition.

## 13 · The subject, and the shell as a set of slots

**Settled: the subject belongs to the auth module, and the base needs to know nothing
about it — not even as an opaque value it inspects.**

The only thing that needs anything from the subject is the shell, to paint the
"signed in as…" corner. That is not solved with a field but with a **slot**: the host
hands the base **an already-rendered Hiccup fragment** for that area. The base never
inspects the subject, never needs it to have a name, an id, or any shape at all. It
carries it in the session and hands it back to whoever asked.

**And that generalises into what is probably the shell's entire design.** Breadcrumbs,
navigation, footer, the identity corner — all of them are **slots the host fills**. The
page shell is therefore **not a layout with fields but a set of slots**, which should fit
in very little code.

### On "it is the base *we* will always use"

Accepted as a criterion, and it is healthy not to design for imaginary third parties.
But the trap deserves naming, because it is the author's own history: *"they always go
together"* is exactly the reasoning that produced `contrib.auth`. Django ships auth
always, and that is precisely why it cannot be taken out.

**What settles it here without appealing to purity: decoupling is the cheaper
implementation, not the more expensive one.** A base that does not understand the
subject is *less* code than one that does; a slot to be filled is simpler than a user
model. No price is being paid for independence — **independence *is* the simple
version.** Where that holds, there is no dilemma to weigh.

### Who §4 actually protects

A restatement of the membership test that fits this project better: **it is not for
strangers, it is for the author in two years.** §7 already says the second consumer is
what should pull things inward — and the second consumer will almost certainly be his
own next project. The base is not being protected from third parties: it is being
protected from a future idea having to argue with assumptions its first consumer made.

*(Theming was settled in §10: structural CSS plus custom properties.)*

## 14 · Internationalisation — settled 2026-09-08, during implementation

Raised by the author after the plan was approved: the base must **allow**
internationalisation and, by the author's decision, **include** it.

**What already allowed it, unsaid.** No base namespace emits visible prose: error data
carry a status and optional strings the host supplies, the default error page shows the
status alone, and the shell exposes a `:lang` slot. A base that knows no domain knows no
language either, and that had to be true before anything here could be built on it.

**What was missing is what a bicycle rental needs unchanged:** knowing, per request,
which language to render. That is request context, exactly like the request id, and it
belongs to the base: the host's handlers, layouts and error pages must all agree on it,
and an htmx fragment must render in the same language as the page it lands in.

### Options considered

1. **Negotiation only**, translations left to the host with whatever library it likes.
2. **Negotiation plus a minimal catalogue of our own** — EDN dictionaries, fallback,
   simple interpolation. Forty lines duplicating what the ecosystem does better.
3. **Negotiation plus [Tempura](https://github.com/taoensso/tempura) integrated.**

The ecosystem, checked 2026-09-08: Tempura (Taoussanis; EDN dictionaries, fallback,
Hiccup content, the choice of Luminus and Kit; 1.5.4, June 2024) and
[Tongue](https://github.com/tonsky/tongue) (Prokopov; zero dependencies, functions for
plurals, number and date formatters; 0.4.4, March 2022) are the two live choices;
Tower is superseded by Tempura; clj-i18n is a gettext workflow for translator teams.
Both live choices use **plain maps as dictionaries**.

**The author chose 3.** Recorded against §10 honestly: Tempura is a **deep** dependency
by §10's own test — the consumer writes its dictionaries in Tempura's shape and calls
its `tr` — and every consumer inherits encore, truss and tools.reader. The cost formula
is `depth × probability of disagreement`, and the judgement is that disagreement is
low: the dictionary is an EDN map, which is also what Tongue would want, and Tempura is
the ecosystem's default. What is bought is that the demo, and every consumer, gets
translation working from the first request with nothing to assemble. The assistant
recommended option 1; the author's call stands, and this paragraph is its paper trail.

### The seam

- The host configures `:i18n {:dict … :default-locale … :locales […] :locale-fn …}`.
  `:dict` is a Tempura dictionary keyed by locale. **Amended 2026-09-29 (0.12.0):** the
  supported locales are `:locales`, and without it the default alone — no longer the
  dictionary's keys. Plugins made the difference: a plugin's dictionary in English and
  Spanish turned an English-only site into one that answered a Spanish browser with a
  Spanish login and `<html lang="es">` over its own English pages, measured on the first
  host that installed one. The languages are the host's decision: a plugin's dictionary
  is taken only in them, a host dictionary in a language `:locales` does not name is
  refused, and a language the site lists with no strings of its own names the request
  while its strings fall back.
- Per request the base computes the preference list — `(:locale-fn request)` when the
  host supplies one (the subject's own choice, a preference kept in the session, a
  cookie, a URL prefix), else the
  parsed `Accept-Language` — followed by the default locale.
- It puts on the request `:wb/tr`, Tempura's translate function bound to that list, and
  `:wb/locale`, the **first supported** locale in the list, resolved the way Tempura
  resolves it (`en-GB` matches a dictionary with `:en`). `:wb/locale` therefore never
  names a language the page is not actually rendered in, and `<html lang>` — which the
  shell fills from it when the host gives no `:lang` — never lies.
- Missing `:i18n` is allowed: single-language hosts get no `:wb/tr` and no `lang`
  unless they set the slot themselves.

**Out, deliberately:** number and date formatting (`java.text` in the host, or Tongue's
formatters), pluralisation rules, translated URLs, locale prefixes in paths. The host
can build all of them on `:wb/locale`; the base does not guess which it wants.

**The trap, written down:** never cache a rendered page per language across requests
without keying on `:wb/locale`, and never read the language from anywhere but the
request — the htmx fragment that arrives a second later carries the same headers and
must land in the same language.

## 15 · Web security — settled 2026-09-08, during implementation

Raised by the author: the base must carry the web security measures that are not
authentication or authorisation (those stay in the auth module and the domain, §5).

**What the design already gave, because §11 and §9 demanded it:** the session cookie is
`Secure`, `HttpOnly` and `SameSite=Lax` by default and its key is never generated at
startup; session rotation is exposed for the login; no exception message and nothing
from the request reaches an error response; the gate answers htmx with `HX-Redirect`;
Hiccup escapes every string and attribute unless the host says `raw`; Ring's resource
handler refuses `..` and symlinks outside the root; the access line never logs the
query string.

**Amended for 0.9.0, 2026-09-28:** a path can carry a secret too — a magic link's token
is its last segment. A route whose data says `:wb/log-path :template` is logged by its
route template, in the access line and in every error line of the base, decided by
matching the router before anything else runs, so a session store that throws first
cannot put the token in the log. **Amended for 0.17.0:** a path that matches no route
but starts with a marked template's static part — up to its earliest parameter — logs as
that part and `…`, the near miss of a secret link; any other unmatched path keeps its own
spelling. What the host puts in an exception's data the base cannot see.

**What Ring does not ship**, checked 2026-09-08 in the jars: `ring-core` carries no
security headers and no CSRF protection. They live in sibling libraries by the same
author — `ring-anti-forgery` (synchroniser token kept in the session, `X-CSRF-Token`
header, constant-time comparison), `ring-headers`, `ring-ssl` — and `ring-defaults`
bundles them with an order of its own, which would fight the explicit wiring that is
this base's product.

### What the base carries

- **Response headers**, added only when the response lacks them, on every response
  including static assets and errors: `X-Content-Type-Options: nosniff`,
  `X-Frame-Options: DENY`, `Referrer-Policy: strict-origin-when-cross-origin`;
  `Strict-Transport-Security` only when the host says there is TLS in front.
- **Content-Security-Policy** as the host's own string, with a **per-request nonce**
  substituted and placed on the request, so the shell can mark its own `<script>`.
  Written down so it is not rediscovered: htmx's `hx-on`, `hx-vals js:` and trigger
  filters need `unsafe-eval` or the `hx-csp` extension; a strict policy means not using
  them. The demo ships a strict policy and does without them.
- **CSRF**: `ring-anti-forgery` integrated, on by default, refusal rendered as the
  base's 403 error (a fragment inside an htmx swap, a page otherwise). The shell puts
  the token in `hx-headers:inherited` on `<body>` — htmx 4 inherits nothing without the
  modifier — so every htmx request carries it; classic forms get a helper for the
  hidden field. Recorded honestly: `SameSite=Lax` and the custom header htmx already
  sends block cross-site requests in current browsers; the token is defence in depth,
  and the price of it is one small dependency on `ring-core` alone.
  **Amended 2026-09-26: a token reaches the session only when the request used it.**
  ring-anti-forgery's default strategy mints one on every request that passes and
  writes it into any session that lacks one, so an anonymous `/health`, a JSON answer or
  the gate's redirect each created a session — a row per load-balancer probe with a
  server-side store (measured in db-base's hosts). The base's strategy is the library's
  own with one change: `write-token` writes only if `security/csrf-token` was called
  during the request, which `csrf-field` and the shell do. Validation is the library's,
  untouched, so a token never written fails closed like a forged one. The cost is a rule:
  read the token through `csrf-token` or `csrf-field` while the handler runs — reading
  `:anti-forgery-token` directly, or building the body after the handler returned, mints
  a token that is never stored and whose form earns a 403.
  **Amended again 2026-09-26: the token never survives a rotation.** A response whose
  session is marked for rotation leaves a new session holding the token minted for it
  in that request — the render step mints one and renders the page with it — or none;
  never the pre-login token, which whoever fixed the pre-login session knew. Until then
  the README's own login, which copies the old session into the new one, carried that
  token across, and a login that rendered a page instead of redirecting showed a token
  its new session did not hold. A page rendered outside the base (a string body) cannot
  be given the new token after the fact: the base logs it by name and the new session
  still gets a fresh one. An htmx fragment that rotates is answered with `HX-Refresh`,
  because the page around it keeps the old token in `<body>`'s `hx-headers`.
  **Amended 2026-11-04: the shell reads the token only for a page that uses it.**
  Reading it was unconditional in the shell, so every page it rendered wrote a session,
  and a public, crawled page with no form cost a row per visitor (measured in the
  shop, the set's third study: an anonymous `GET /` on an empty shop wrote one row,
  three visits three). The shell now renders the body first and reads the token only
  when the rendered body carries an attribute htmx acts on (`hx-…` or `data-hx-…`) or
  its content already read the token for a form. "Every htmx request carries it" above
  therefore means every htmx request from a page whose markup uses htmx. A page that
  reaches htmx only from a script (`htmx.ajax`, `fetch`) puts `security/csrf-meta` in its
  `:head` (since 0.22.0), which reads the token. A
  page with a classic form still costs a row, because its field needs the token; a
  stateless token would remove that too, and is not taken: ring-anti-forgery's signed
  and encrypted strategies bind the token to an identity an anonymous visitor does not
  have, which makes it a bearer value anyone can replay. The base still marks a
  response `no-store` when the request arrived with a session (`gate/wrap-subject`):
  the shell's read had been doing that for an anonymous visitor's page painted from the
  session, a cart in the header. What is left cacheable is a page for a request with no
  session — a crawler's — and a shared cache in front of the host that stores HTML must
  key it on the `Cookie` header, or a visitor with a session is served the crawler's
  page. Before this, no page drawn by the shell was cacheable at all.
  **Amended 2026-11-06 (0.21.0), by the user's choice among a panel's options: a
  session holding no token is checked by its origin, and a token is born only at
  rotation.** The amendment above left a page with a classic form costing a row per
  visitor — one per request for a cookieless crawler, measured on the shop's catalogue.
  A session that holds a token keeps the token check, unchanged. One that holds none
  passes an unsafe method only when `Sec-Fetch-Site` is `same-origin` or `none`, or, with
  that header absent, when `Origin` is the request's scheme and `Host` header — never
  `:server-port`, which reads 80 behind a TLS proxy; `same-site` is refused, so a sibling
  subdomain stays out, and a request with neither header is refused, so a proxy that
  strips them fails loudly instead of opening the door (Go 1.25's
  `CrossOriginProtection` lets such a request through; this does not). `rotated-session`
  always stores a fresh token, and `csrf-token` answers one only when the session holds
  it or a rotation is minting it, so nothing else ever writes one: an anonymous visitor,
  cart or not, never holds a token, and a tab opened before anything changed never meets
  a token minted behind its back. Rejected: no token for anyone (it drops the signed-in
  defence), a signed double-submit cookie (it needs a secret), a second store.
- **Static assets answer before the session.** The base's `/wb/` files and the host's
  own assets are served from outside the session, CSRF and locale layers: a stylesheet
  fetch never reads the store nor mints a session cookie, and a shared cache may keep
  the file. They still carry the request id and the headers above.
- **Sessionless routes answer before the session too** (2026-09-26). `:sessionless`
  maps exact paths to handlers mounted where the assets are: a load balancer's
  `/health`, a webhook. They read no session and write none, whatever cookie arrives,
  and carry the request id and the headers above; a throw or a nil answer is the base's
  500, never a fall-through into the session. They take no CSRF token, which is correct
  only because they have no session to act on: a route that changes anything a session
  owns does not belong there. A path the router also matches is refused at construction,
  so no route — a gated one above all — can be opened by naming it here.
- **An error boundary outside the session** (2026-09-27). Until then the error handling
  lived inside the router, so a session store whose database was down — or a subject
  function that threw — escaped as a raw exception at the adapter (measured in db-base's
  hosts: a `/health` that computed a 503 nobody saw). The same renderer now wraps
  everything from the session inward, once: a failure there is the base's 500, logged,
  its message never echoed, rendered with the base's own page — never the host's error
  layout, which is written for a request that went through session, i18n and subject,
  and which would have nothing left to catch it if it threw — and without a negotiated
  locale, because i18n is inside. `:sessionless` routes use the same page.
- **Behind a proxy**, opt-in: scheme and client address from `X-Forwarded-Proto` and
  `X-Forwarded-For`, only when the host says the proxy is trusted. Amended for 0.10.0,
  2026-09-29 (a breaking change): `:proxy?` took the first entry, which the client
  writes, so behind every proxy that appends — all the common ones — the login's rate
  limit could be escaped at will (measured). `:proxy-hops n` takes the entry `n` from
  the right, what the outermost trusted proxy saw; `:proxy?` is refused by name.

**Out, by §5 and §6:** rate limiting, lockout after failed attempts, password hashing,
second factors, authorisation, audit trails.

**Amended for 0.10.0, 2026-09-29:** "request size limits stay Jetty's defaults (200 KB
forms, 8 KB headers), documented rather than wrapped" was false for forms: Jetty's form
limit governs the servlet's own parameter parsing, which Ring never calls — Ring reads
the body itself — so one anonymous POST could fill the heap (measured: 1 GB raised it by
2 GB; four at once, an OutOfMemoryError; virtual threads remove the only cap there was).
The base now bounds every body it reads, 200 000 bytes by default (`:max-body-bytes`),
counted as it is read; a route's `:wb/multipart` declares its own. Jetty keeps its 8 KB
header limit. It also closes idle connections after 30 s and cuts a body arriving slower
than 500 bytes a second, a quiet end logged in one line; responses to somebody — a
subject, a session written, a CSRF token read — are `no-store`; and a refused navigation
carries the page as `next`.

**Amended for 0.23.0, 2026-11-06 (a breaking change):** a body whose declared length is
past its bound was refused by the body limit itself, outside the session, i18n and
subject, with the base's bare 413 page — so the commonest refusal, a browser uploading a
file too large, never reached the host's translated page. It is still never read: the
limit puts an empty body in its place and passes the request on marked with the 413
datum, and a middleware just inside i18n, outside multipart and CSRF, answers it with the
host's error renderer, so nothing that would parse or judge the body runs. A
`:sessionless` path and an asset its handler serves keep the page they had, answered at
once; a body found past its bound only as it is read (chunked, or a false length) is
still the base's page, since the parameter parser that reads it sits outside i18n.

*(Nothing remains open in this document; what is left is implementation.)*
