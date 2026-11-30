// What /wb/nav.js does in a real engine, run against `clojure -M:nav-probe [port]`:
//
//   PLAYWRIGHT_CORE=<path to playwright-core/index.mjs> node test/browser/nav-check.mjs <engine> <url>
//
// <engine> is `webkit` or `chromium` (CHROMIUM=<executable> for one Playwright did not
// install). Headless; Chromium keeps its scrollbars (no --hide-scrollbars), so a page that
// overflows has one that takes width, and the header's :aligned inset is checked where the
// body's width and the viewport's differ. Prints `{engine version checks {check {pass seen}}}` as JSON; its
// results are recorded in test/resources/nav-checks.edn, held to nav.js's bytes.
const { webkit, chromium } = await import(process.env.PLAYWRIGHT_CORE || 'playwright-core');

const [engine, base = 'http://localhost:3092'] = process.argv.slice(2);
const type = { webkit, chromium }[engine];
if (!type) { console.error('engine: webkit or chromium'); process.exit(2); }
const browser = await type.launch(engine === 'chromium'
  ? { ignoreDefaultArgs: ['--hide-scrollbars'], ...(process.env.CHROMIUM ? { executablePath: process.env.CHROMIUM } : {}) } : {});
const ctx = await browser.newContext();
await ctx.addInitScript(`window.__csp=[];document.addEventListener("securitypolicyviolation",e=>window.__csp.push(e.violatedDirective));`);
const p = await ctx.newPage();
const errors = []; p.on('pageerror', e => errors.push(String(e)));
const checks = {};
const check = async (name, f, pass) => {
  try { const seen = await f(); checks[name] = { pass: pass(seen), seen }; }
  catch (e) { checks[name] = { pass: false, seen: 'ERROR ' + String(e).split('\n')[0] }; }
};
const marks = () => p.evaluate(() => Object.fromEntries([...document.querySelectorAll('a[id]')].map(a => [a.id, a.getAttribute('aria-current')])));
const at = (path) => p.waitForFunction(path => location.pathname === path, path).then(() => p.waitForTimeout(150));
const only = (m, id) => ['nav-a', 'nav-b', 'nav-c'].every(k => (m[k] === 'page') === (k === id));
const kept = (m, c) => m['nav-section'] === 'true' && m['nav-fragment'] === null && m['nav-query'] === null && m['nav-section-of-a'] === null && m['nav-elsewhere'] === null && m['main-c'] === null
  && (c === undefined || m['nav-c'] === c);

await p.goto(base + '/a');
await p.evaluate(() => { window.__loaded = 1; });
await check('on load: the page is marked, a host\'s section and false marks, a fragment, a query, a section of the page and another origin\'s same path are not', marks,
  m => only(m, 'nav-a') && kept(m, 'false'));
await check('a nav link swaps <main> and the mark follows, without a reload', async () => {
  await p.locator('#nav-b').click(); await at('/b');
  return { m: await marks(), same: await p.evaluate(() => window.__loaded === 1), focus: await p.evaluate(() => document.activeElement?.matches('main.wb-main')) };
}, s => only(s.m, 'nav-b') && kept(s.m, 'false') && s.same && s.focus);
await check('a link inside <main> moves the mark too, and a false mark becomes the page', async () => {
  await p.locator('#main-c').click(); await at('/c');
  return marks();
}, m => only(m, 'nav-c') && kept(m));
await check('Back marks the page it returns to', async () => {
  await p.goBack(); await at('/b'); return marks();
}, m => only(m, 'nav-b') && kept(m));
await check('Forward marks the page it goes to', async () => {
  await p.goForward(); await at('/c'); return marks();
}, m => only(m, 'nav-c') && kept(m));

// Section marks, in a data-wb-nav="sections" nav: each step compares the whole map of the
// section nav (s-*) and of a plain data-wb-nav beside it (p-*) with what the rule gives for the
// address, and each differs from the step before, so a mark the script failed to recompute
// reds. A swap is proved one by the page that was loaded staying loaded, and its landing by
// the label <main> shows. s-cat is server-rendered "true", stale everywhere but under
// /sec/catalogue/ with no deeper link: no load lands where it would be right.
const secIds = ['s-root', 's-query', 's-frag', 's-hashdeep', 's-other', 's-course', 's-deep', 's-courses', 's-cat', 's-cat3', 's-loc', 'p-courses', 'p-host', 'm-sec', 'm-stale'];
const secMap = (q) => q.evaluate(ids => Object.fromEntries(ids.map(id => [id, document.getElementById(id)?.getAttribute('aria-current') ?? null])), secIds);
const secWant = (marks) => Object.fromEntries(secIds.map(id => [id, id in marks ? marks[id] : ({ 's-loc': 'location', 'p-host': 'true', 'm-stale': 'true' })[id] ?? null]));
const same = (a, b) => secIds.every(id => a[id] === b[id]);
const sq = await ctx.newPage(); sq.on('pageerror', e => errors.push(String(e)));
const secGo = async (path) => {
  await sq.locator(`main a.to[data-to="${path}"]`).click();
  await sq.waitForFunction(path => location.pathname === path && document.getElementById('label')?.textContent === path, path);
  await sq.waitForTimeout(150);
  return { m: await secMap(sq), swapped: await sq.evaluate(() => window.__secLoaded === 1) };
};
await check('sections, on load: under /sec/courses/7 the section link is true, the stale server true taken off, the plain nav as it was', async () => {
  await sq.goto(base + '/sec/courses/7'); await sq.evaluate(() => { window.__secLoaded = 1; });
  return { m: await secMap(sq) };
}, s => same(s.m, secWant({ 's-courses': 'true', 's-deep': 'false' })));
// Each step names its own check, a literal (nav_checks_test reads them from this source), and
// is compared with the step before it, so a mark the script failed to recompute reds.
const secStep = async (path, marks, before) => {
  const want = secWant(marks);
  return { ...(await secGo(path)), want, differs: !same(want, secWant(before)) };
};
const secPass = s => s.swapped && s.differs && same(s.m, s.want);
await check('sections, after a swap to /sec/courses/7/lessons/2: the deepest prefix, though a shallower one comes after it', () => secStep('/sec/courses/7/lessons/2', { 's-deep': 'true' }, { 's-courses': 'true', 's-deep': 'false' }), secPass);
await check('sections, after a swap to /sec/catalogue/3: a page link, and no section mark though a shorter prefix stands before it', () => secStep('/sec/catalogue/3', { 's-cat3': 'page' }, { 's-deep': 'true' }), secPass);
await check('sections, after a swap to /sec/catalogue/3/x: the longer of two prefixes, the shorter first and with a trailing slash', () => secStep('/sec/catalogue/3/x', { 's-cat3': 'true' }, { 's-cat3': 'page' }), secPass);
await check('sections, after a swap to /sec/catalogue/9: a prefix written with a trailing slash', () => secStep('/sec/catalogue/9', { 's-cat': 'true' }, { 's-cat3': 'true' }), secPass);
await check('sections, after a swap to /sec/coursesx/1: nothing: /sec/courses is no prefix of /sec/coursesx, and / is no section', () => secStep('/sec/coursesx/1', {}, { 's-cat': 'true' }), secPass);
await check('sections, after a swap to /sec/courses: the page in both navs, and no section mark', () => secStep('/sec/courses', { 's-courses': 'page', 'p-courses': 'page' }, {}), secPass);
await check('sections, after a swap to /sec/loc/1: the host\'s location on the longest prefix kept, and no true beside it', () => secStep('/sec/loc/1', {}, { 's-courses': 'page', 'p-courses': 'page' }), secPass);
await check('sections, Back to /sec/courses: the page again, no section mark', async () => {
  await sq.goBack(); await sq.waitForFunction(() => location.pathname === '/sec/courses' && document.getElementById('label')?.textContent === '/sec/courses'); await sq.waitForTimeout(150);
  return { m: await secMap(sq), swapped: await sq.evaluate(() => window.__secLoaded === 1) };
  // htmx restores the page from the server, chrome included, without a reload: s-deep is back to
  // the false the server renders, which the script leaves as it is on a link that is no mark.
}, s => s.swapped && same(s.m, secWant({ 's-courses': 'page', 'p-courses': 'page', 's-deep': 'false' })));
await check('sections, on load of /sec/other: no section; the plain nav keeps its host\'s true, never made the page', async () => {
  await sq.goto(base + '/sec/other'); return { m: await secMap(sq) };
}, s => same(s.m, secWant({ 's-deep': 'false' })));
await sq.close();

// The shell's header at each :header-width, measured in a page of its own at a set width.
// 48rem = 768px and --wb-gap = 16px, so at 1470 the column is 351..1119 and its text 367..1103.
const box = async (path, width) => {
  const c = await browser.newContext({ viewport: { width, height: 700 } });
  await c.addInitScript(`window.__csp=[];document.addEventListener("securitypolicyviolation",e=>window.__csp.push(e.violatedDirective));`);
  const q = await c.newPage(); await q.goto(base + path);
  const seen = await q.evaluate(() => {
    const R = (s) => { const r = document.querySelector(s).getBoundingClientRect(); return [r.left, r.right]; };
    const f = document.querySelector('#hw-fixed').getBoundingClientRect();
    return { cw: document.documentElement.clientWidth, iw: innerWidth, header: R('header.wb-header'), child: R('#hw-child'),
      bleed: R('#hw-bleed'), text: R('#hw-text'), fixed: [f.right, f.bottom], ih: innerHeight, csp: window.__csp };
  });
  if (path.endsWith('/tall')) seen.stuck = await q.evaluate(() => { scrollTo(0, 3000); return [scrollY, document.querySelector('header.wb-header').getBoundingClientRect().top]; });
  await c.close(); return seen;
};
const eq = (a, b) => a[0] === b[0] && a[1] === b[1];
const at1470 = (s) => s.cw === 1470 && s.iw === 1470 && s.csp.length === 0;
await check('header width, default at 1470: the header spans the window, its content 16px in', () => box('/hw/default', 1470),
  s => at1470(s) && eq(s.header, [0, 1470]) && eq(s.child, [16, 1454]) && eq(s.bleed, [0, 1470]));
await check('header width, aligned at 1470: the header spans the window, its content starts and ends with main\'s text', () => box('/hw/aligned', 1470),
  s => at1470(s) && eq(s.header, [0, 1470]) && eq(s.child, [367, 1103]) && eq(s.text, [367, 1103]) && eq(s.bleed, [351, 1119]));
// A host's own --wb-gap (24px) and --wb-measure (40rem = 640px): the column is 415..1055, its text 439..1031.
await check('header width, aligned under a host\'s own gap and measure: its content follows them', () => box('/hw/aligned/themed', 1470),
  s => at1470(s) && eq(s.header, [0, 1470]) && eq(s.child, [439, 1031]) && eq(s.text, [439, 1031]) && eq(s.bleed, [415, 1055]));
await check('header width, measure at 1470: the header is the centred 48rem column', () => box('/hw/measure', 1470),
  s => at1470(s) && eq(s.header, [351, 1119]) && eq(s.child, [367, 1103]) && eq(s.text, [367, 1103]) && eq(s.bleed, [351, 1119]));
await check('header width at 360: every mode is the window with a 16px inset, never less', async () => {
  const out = {}; for (const m of ['default', 'aligned', 'measure']) out[m] = await box('/hw/' + m, 360); return out;
}, o => Object.values(o).every(s => s.cw === 360 && s.csp.length === 0 && eq(s.header, [0, 360]) && eq(s.child, [16, 344]) && eq(s.text, [16, 344]) && eq(s.bleed, [0, 360])));
await check('header width: a fixed element still stands against the viewport, in every mode', async () => {
  const out = {}; for (const m of ['default', 'aligned', 'measure']) out[m] = await box('/hw/' + m, 1470); return out;
}, o => Object.values(o).every(s => s.fixed[0] === s.cw && s.fixed[1] === s.ih));

// /hw.css styles the root's scrollbar 15px wide, which both engines then lay out beside the page.
await check('header width, beside a 15px scrollbar: the inset follows the body\'s width, not the viewport\'s, and a sticky header still sticks', async () => {
  const out = {}; for (const m of ['default', 'aligned', 'measure']) out[m] = await box('/hw/' + m + '/tall', 1470); return out;
}, o => Object.values(o).every(s => s.iw === 1470 && s.cw === 1455 && s.csp.length === 0 && eq(s.stuck, [3000, 0]))
  && eq(o.default.header, [0, 1455]) && eq(o.default.child, [16, 1439]) && eq(o.default.bleed, [0, 1455])
  && eq(o.aligned.header, [0, 1455]) && eq(o.aligned.child, [359.5, 1095.5]) && eq(o.aligned.text, [359.5, 1095.5]) && eq(o.aligned.bleed, [343.5, 1111.5])
  && eq(o.measure.header, [343.5, 1111.5]) && eq(o.measure.child, [359.5, 1095.5]) && eq(o.measure.bleed, [343.5, 1111.5]));

// An :aside beside main from 48em = 768px: the aside against the window's inline-start edge, its
// 16rem column 0..256 (its content 16px in, 16..240), main centred at its 48rem in the rest,
// 256..1470: (1214 - 768) / 2 = 223 in, so 479..1247 and its text 495..1231. The nav, identity,
// footer and a header held to the column line up with main, and an aligned header's content
// with main's text. The aside's content starts where main's text does, a gap down.
const sides = async (path, width, fontSize = null) => {
  const c = await browser.newContext({ viewport: { width, height: 700 } });
  await c.addInitScript(`window.__csp=[];document.addEventListener("securitypolicyviolation",e=>window.__csp.push(e.violatedDirective));`);
  const q = await c.newPage();
  if (fontSize) await (await c.newCDPSession(q)).send('Page.setFontSizes', { fontSizes: { standard: fontSize } });
  await q.goto(base + path);
  const seen = await q.evaluate(() => {
    const B = (s) => { const e = document.querySelector(s); if (!e) return null; const r = e.getBoundingClientRect(); return [r.left, r.right]; };
    const T = (s) => { const e = document.querySelector(s); if (!e) return null; const r = e.getBoundingClientRect(); return [r.top, r.bottom]; };
    return { cw: document.documentElement.clientWidth, sw: document.documentElement.scrollWidth, dir: getComputedStyle(document.documentElement).direction,
      columns: B('.wb-columns'), aside: B('aside.wb-aside'), child: B('#as-child'), main: B('main.wb-main'), text: B('#hw-text'),
      header: B('header.wb-header'), hchild: B('#hw-child'), nav: B('nav.wb-nav'), identity: B('.wb-identity'), footer: B('footer.wb-footer'),
      root: getComputedStyle(document.documentElement).fontSize,
      overflow: (e => e ? e.scrollWidth - e.clientWidth : null)(document.querySelector('#hw-text')),
      asideV: T('aside.wb-aside'), mainV: T('main.wb-main'), childV: T('#as-child'), inner: ['aside.wb-aside', 'main.wb-main'].map(q => { const e = document.querySelector(q); return e ? e.getBoundingClientRect().top + parseFloat(getComputedStyle(e).paddingTop) : null; }), csp: window.__csp };
  });
  await c.close(); return seen;
};
const beside = (s) => s.asideV[0] === s.mainV[0];
// The aside's content box and main's each a gap (16px, or the host's) below the columns' top, the
// aside's content starting there.
const level = (s, gap = 16) => s.inner[0] === s.asideV[0] + gap && s.inner[1] === s.mainV[0] + gap && s.childV[0] === s.inner[0];
const stacked = (s) => s.asideV[1] <= s.mainV[0];
await check('aside at 1470, header aligned: the aside 0..256 at the window\'s edge, main centred in the rest 479..1247, nav and footer with main, the header\'s content on main\'s text, the aside\'s content level with main\'s', () => sides('/as/aligned', 1470),
  s => s.cw === 1470 && s.csp.length === 0 && s.dir === 'ltr' && beside(s) && level(s) && eq(s.columns, [0, 1470]) && eq(s.aside, [0, 256]) && eq(s.child, [16, 240])
    && eq(s.main, [479, 1247]) && eq(s.text, [495, 1231]) && eq(s.header, [0, 1470]) && eq(s.hchild, [495, 1231]) && eq(s.nav, [479, 1247]) && eq(s.identity, [479, 1247]) && eq(s.footer, [479, 1247]));
await check('no aside at 1470: the nav, identity and footer keep main\'s 48rem column, 351..1119', () => sides('/as/aligned/none', 1470),
  s => s.cw === 1470 && s.csp.length === 0 && s.columns === null && s.aside === null && eq(s.main, [351, 1119]) && eq(s.nav, [351, 1119]) && eq(s.identity, [351, 1119]) && eq(s.footer, [351, 1119]) && eq(s.hchild, [367, 1103]));
await check('aside at 1470, header held to the column: the header lines up with main, 479..1247', () => sides('/as/measure', 1470),
  s => s.cw === 1470 && s.csp.length === 0 && beside(s) && eq(s.header, [479, 1247]) && eq(s.hchild, [495, 1231]) && eq(s.aside, [0, 256]) && eq(s.main, [479, 1247]));
await check('aside right to left at 1470: the aside at the inline start, the window\'s right edge 1214..1470, main centred in the rest 223..991', () => sides('/as/aligned/rtl', 1470),
  s => s.cw === 1470 && s.csp.length === 0 && s.dir === 'rtl' && beside(s) && level(s) && eq(s.aside, [1214, 1470]) && eq(s.child, [1230, 1454]) && eq(s.main, [223, 991]) && eq(s.text, [239, 975])
    && eq(s.nav, [223, 991]) && eq(s.footer, [223, 991]) && eq(s.hchild, [239, 975]));
// /hw-theme.css: --wb-gap 24px, --wb-measure 40rem = 640px and --wb-aside 12rem = 192px: the aside
// 0..192, main centred in 192..1470 at 640, (1278 - 640) / 2 = 319 in, 511..1151.
await check('aside under a host\'s own gap, measure and aside width: its column, main and the insets follow them', () => sides('/as/aligned/themed', 1470),
  s => s.cw === 1470 && s.csp.length === 0 && beside(s) && level(s, 24) && eq(s.columns, [0, 1470]) && eq(s.aside, [0, 192]) && eq(s.child, [24, 168]) && eq(s.main, [511, 1151]) && eq(s.text, [535, 1127]) && eq(s.hchild, [535, 1127])
    && eq(s.nav, [511, 1151]) && eq(s.identity, [511, 1151]) && eq(s.footer, [511, 1151]));
// A 15px scrollbar: the body is 1455 wide, main centred in 256..1455, (1199 - 768) / 2 = 215.5 in.
await check('aside beside a 15px scrollbar: main centres in the body\'s width, not the viewport\'s', () => sides('/as/aligned/tall', 1470),
  s => s.cw === 1455 && s.csp.length === 0 && beside(s) && eq(s.aside, [0, 256]) && eq(s.main, [471.5, 1239.5]) && eq(s.text, [487.5, 1223.5]) && eq(s.hchild, [487.5, 1223.5]) && eq(s.footer, [471.5, 1239.5]));
await check('aside at its breakpoint: at 768 beside main (0..256, 256..768), the nav, footer and aligned header\'s content with main, at 767 above it', async () => ({ at768: await sides('/as/aligned', 768), at767: await sides('/as/aligned', 767) }),
  o => o.at768.cw === 768 && beside(o.at768) && eq(o.at768.aside, [0, 256]) && eq(o.at768.main, [256, 768]) && eq(o.at768.text, [272, 752])
    && eq(o.at768.nav, [256, 768]) && eq(o.at768.footer, [256, 768]) && eq(o.at768.hchild, [272, 752])
    && o.at767.cw === 767 && stacked(o.at767) && eq(o.at767.aside, [0, 767]) && eq(o.at767.main, [0, 767]) && o.at767.csp.length === 0 && o.at768.csp.length === 0);
await check('aside beside a word wider than main\'s column: at 768 main keeps 256..768, the word overflows it, never the grid', () => sides('/as/aligned/long', 768),
  s => s.cw === 768 && s.csp.length === 0 && beside(s) && eq(s.aside, [0, 256]) && s.overflow > 0 && eq(s.main, [256, 768]));
// 48em follows the user's default font size where 768px would not: at 20px it is 960px and the
// aside's 16rem column 320px. Chromium takes the size through CDP; WebKit has no such knob, so
// there the check holds the breakpoint at the engine's own 16px default only.
await check('aside breakpoint in em: at the user\'s default font size (20 where the engine lets it be set, else its 16), 48em - 1px above main, 48em beside it, the aside 16rem', async () => {
  const knob = engine === 'chromium' ? 20 : null, px = (knob || 16) * 48;
  return { knob, px, at: await sides('/as/aligned', px, knob), below: await sides('/as/aligned', px - 1, knob) };
}, o => {
  const size = o.knob || 16;
  return o.at.root === size + 'px' && o.below.root === size + 'px' && beside(o.at) && eq(o.at.aside, [0, 16 * size]) && eq(o.at.main, [16 * size, o.px])
    && stacked(o.below) && o.at.csp.length === 0 && o.below.csp.length === 0;
});
await check('aside at 360: above main, both the window with a 16px inset, nothing wider than the window', () => sides('/as/aligned', 360),
  s => s.cw === 360 && s.sw === 360 && s.csp.length === 0 && stacked(s) && eq(s.aside, [0, 360]) && eq(s.child, [16, 344]) && eq(s.main, [0, 360]) && eq(s.text, [16, 344]));
await check('aside kept across swaps: a link in it and one in <main> swap <main> only, the same aside node stays, its current link follows, no reload', async () => {
  const c = await browser.newContext();
  await c.addInitScript(`window.__csp=[];document.addEventListener("securitypolicyviolation",e=>window.__csp.push(e.violatedDirective));`);
  const q = await c.newPage(); const errs = []; q.on('pageerror', e => errs.push(String(e)));
  const state = () => q.evaluate(() => ({ same: document.querySelector('aside.wb-aside') === window.__aside, mark: window.__aside?.__mark, loaded: window.__loaded,
    current: ['as-a', 'as-b', 'as-c'].filter(id => document.getElementById(id).getAttribute('aria-current') === 'page'),
    asides: document.querySelectorAll('aside.wb-aside').length, mains: document.querySelectorAll('main').length, inMain: !!document.querySelector('main aside'),
    label: document.getElementById('label')?.textContent, focus: document.activeElement?.matches('.wb-columns > main.wb-main'), csp: window.__csp }));
  await q.goto(base + '/side/a');
  await q.evaluate(() => { window.__loaded = 1; window.__aside = document.querySelector('aside.wb-aside'); window.__aside.__mark = 7; });
  const before = await state();
  await q.locator('#as-b').click(); await q.waitForFunction(() => location.pathname === '/side/b'); await q.waitForTimeout(150);
  const fromAside = await state();
  await q.locator('#main-c').click(); await q.waitForFunction(() => location.pathname === '/side/c'); await q.waitForTimeout(150);
  const fromMain = await state();
  await c.close(); return { before, fromAside, fromMain, errs };
}, o => {
  const ok = (s, cur, label) => s.same && s.mark === 7 && s.loaded === 1 && s.current.length === 1 && s.current[0] === cur && s.asides === 1 && s.mains === 1 && !s.inMain && s.label === label && s.csp.length === 0;
  return o.before.current.join() === 'as-a' && o.before.same && ok(o.fromAside, 'as-b', 'page b') && o.fromAside.focus && ok(o.fromMain, 'as-c', 'page c') && o.fromMain.focus && o.errs.length === 0;
});

// The user's default font size. Chromium takes it through CDP (Page.setFontSizes, measured to
// take whether called before or after the load); WebKit has no such knob, so there the check
// holds the body at the engine's own default only, and the user-default half is Chromium's.
await check('type size: the body and a paragraph in <main> are the user\'s default font size (20 where the engine lets it be set, else its 16)', async () => {
  const c = await browser.newContext();
  await c.addInitScript(`window.__csp=[];document.addEventListener("securitypolicyviolation",e=>window.__csp.push(e.violatedDirective));`);
  const q = await c.newPage();
  const knob = engine === 'chromium' ? 20 : null;
  if (knob) await (await c.newCDPSession(q)).send('Page.setFontSizes', { fontSizes: { standard: knob } });
  await q.goto(base + '/a');
  const seen = await q.evaluate(() => {
    // On <html>, so no stylesheet of the page sizes them: `medium` is the default size itself,
    // and 16px stays 16px unless the knob scaled everything (a zoom, a minimum size).
    const span = (v) => { const e = document.createElement('span'); e.style.fontSize = v; document.documentElement.append(e); const f = getComputedStyle(e).fontSize; e.remove(); return f; };
    return { medium: span('medium'), fixed: span('16px'), root: getComputedStyle(document.documentElement).fontSize,
      body: getComputedStyle(document.body).fontSize, p: getComputedStyle(document.querySelector('main #label')).fontSize, csp: window.__csp };
  });
  await c.close(); return { knob, ...seen };
}, s => {
  const want = s.knob ? s.knob + 'px' : '16px';
  return s.medium === want && s.fixed === '16px' && s.root === want && s.body === want && s.p === want && s.csp.length === 0;
});
checks['no CSP violation, no script error'] = await (async () => {
  const csp = await p.evaluate(() => window.__csp); return { pass: csp.length === 0 && errors.length === 0, seen: { csp, errors } };
})();
const version = browser.version();
await browser.close();
console.log(JSON.stringify({ engine, version, checks }, null, 1));
