// web-base: after wb/link swaps the page's <main>, move the focus to it, as loading a
// page would, so a screen reader announces the new page and Tab starts from its top.
// An [autofocus] in the new content is focused by htmx after this, and wins. A file and
// not hx-on, which a strict CSP forbids. htmx 4 dispatches on document when the link
// that started the swap is gone with the old <main>.
//
// It also marks the chrome's current page. The header and the nav sit outside <main> and
// are not swapped, so a mark drawn for the first page would stay on it: on load and after
// every swap, the link of a .wb-nav or of a [data-wb-nav] outside <main> whose path is the
// address bar's is aria-current=page, and no other is: page means this very page, and in
// the chrome it is this script's. A section a page belongs to is the host's to mark, as
// aria-current="true" or "location", which is left as it is ("false" counts as no mark).
// A link to a fragment or to a query of the same page ("#…", "?…", "") is no page of its own,
// and neither is a link to a section of a page ("/p#…"): it never stands for the page itself.
//
// A nav that says data-wb-nav="sections" also has its section marked, since a server's "true"
// would stay on the old section after a swap: when none of its links is the page, the one whose
// path is the longest prefix of the address bar's, at a segment boundary ("/courses" for
// "/courses/7", never for "/coursesx"; "/" is no section), is aria-current="true", and there the
// script owns "true", taking off any other. A host's "location" on that link stands for the mark
// and is kept, with no "true" beside it.
function own(a) {
  var href = a.getAttribute("href");
  return href && href[0] !== "#" && href[0] !== "?" && a.origin === location.origin && !a.hash;
}

function markSections(nav) {
  if (nav.closest("main")) return;
  var links = Array.prototype.filter.call(nav.querySelectorAll("a[href]"), own), best = null, depth = 0;
  if (!links.some(function (a) { return a.pathname === location.pathname; })) links.forEach(function (a) {
    // "/" is "" here, and never longer than no section at all.
    var path = a.pathname.replace(/\/$/, "");
    if (location.pathname.indexOf(path + "/") === 0 && path.length > depth) { best = a; depth = path.length; }
  });
  links.forEach(function (a) {
    var mark = a.getAttribute("aria-current");
    if (a === best && mark !== "location") a.setAttribute("aria-current", "true");
    if (a !== best && mark === "true") a.removeAttribute("aria-current");
  });
}

function markCurrent() {
  document.querySelectorAll(".wb-nav a[href], [data-wb-nav] a[href]").forEach(function (a) {
    var href = a.getAttribute("href");
    if (a.closest("main") || !href || href[0] === "#" || href[0] === "?") return;
    var here = a.origin === location.origin && a.pathname === location.pathname && !a.hash;
    var mark = a.getAttribute("aria-current");
    if (here && (!mark || mark === "false")) a.setAttribute("aria-current", "page");
    if (!here && mark === "page") a.removeAttribute("aria-current");
  });
  document.querySelectorAll('[data-wb-nav="sections"]').forEach(markSections);
}

document.addEventListener("htmx:after:swap", function (event) {
  markCurrent();
  var ctx = event.detail && event.detail.ctx;
  if (!ctx || ctx.select !== "main") return;
  var main = document.querySelector("main.wb-main");
  if (main) main.focus({ preventScroll: true });
});

markCurrent();
