// What a real engine draws of web-base's SVG groups, run against `clojure -M:svg-probe [port]`:
//
//   PLAYWRIGHT_CORE=<path to playwright-core/index.mjs> node test/browser/svg-check.mjs <engine> <url>
//
// <engine> is `webkit` or `chromium` (CHROMIUM=<executable> for one Playwright did not
// install). Each drawing of the group `scenes` is shown by an `<img>` of its view, and its
// pixels are read from a screenshot of that image — the paint an engine produced, not the
// markup it was given. Prints `{engine version checks {check {pass seen}}}` as JSON; its
// results are recorded in test/resources/svg-checks.edn, held to svg.clj's bytes.
const { webkit, chromium } = await import(process.env.PLAYWRIGHT_CORE || 'playwright-core');

const [engine, base = 'http://localhost:3093'] = process.argv.slice(2);
const type = { webkit, chromium }[engine];
if (!type) { console.error('engine: webkit or chromium'); process.exit(2); }
const browser = await type.launch(engine === 'chromium' && process.env.CHROMIUM ? { executablePath: process.env.CHROMIUM } : {});
const ctx = await browser.newContext();
await ctx.addInitScript(`window.__csp=[];document.addEventListener("securitypolicyviolation",e=>window.__csp.push(e.violatedDirective));`);
const p = await ctx.newPage();
const errors = []; p.on('pageerror', e => errors.push(String(e)));
const fetched = []; p.on('request', r => { const u = new URL(r.url()); if (u.pathname.startsWith('/wb/svg/')) fetched.push(u.pathname); });
const checks = {};
const check = async (name, f, pass) => {
  try { const seen = await f(); checks[name] = { pass: pass(seen), seen }; }
  catch (e) { checks[name] = { pass: false, seen: 'ERROR ' + String(e).split('\n')[0] }; }
};

await p.goto(base + '/');
await p.waitForFunction(() => [...document.images].every(i => i.complete));
await p.waitForTimeout(300);

// A screenshot decoded on a page of its own, so the probe's CSP never meets a data: URL.
const reader = await browser.newPage();
const pixels = async (selector, points) => {
  const png = (await p.locator(selector).screenshot()).toString('base64');
  return reader.evaluate(async ([b, points]) => {
    const im = new Image(); im.src = 'data:image/png;base64,' + b; await im.decode();
    const c = document.createElement('canvas'); c.width = im.width; c.height = im.height;
    const g = c.getContext('2d'); g.drawImage(im, 0, 0);
    return points.map(([fx, fy]) => Array.from(g.getImageData(Math.floor(fx * im.width), Math.floor(fy * im.height), 1, 1).data.slice(0, 3)));
  }, [png, points]);
};
const near = (seen, want) => seen.every((v, i) => Math.abs(v - want[i]) <= 48);
const all = (seen, wants) => seen.length === wants.length && seen.every((s, i) => near(s, wants[i]));
const RED = [255, 0, 0], BLUE = [0, 0, 255], PURPLE_MID = [128, 0, 128], GREEN = [0, 170, 0],
      PLUM = [136, 0, 136], ORANGE = [255, 136, 0], WHITE = [255, 255, 255], ICON = [0, 128, 0];

await check('every image of the group loaded, under the base\'s CSP, with no page error',
  () => p.evaluate(() => ({ broken: [...document.images].filter(i => !(i.naturalWidth > 0)).map(i => i.id), csp: window.__csp }))
    .then(s => ({ ...s, errors })),
  s => s.broken.length === 0 && s.csp.length === 0 && s.errors.length === 0);
await check('one request for the whole group, however many of its drawings the page shows',
  async () => fetched.filter(x => /^\/wb\/svg\/scenes(\.[0-9a-f]{8})?\.svg$/.test(x)).length,
  n => n === 1);
await check('a gradient: red at its start, blue at its end, between them both, and no neighbour at its edges',
  () => pixels('#grad', [[0.01, 0.5], [0.5, 0.5], [0.99, 0.5], [0.5, 0.02], [0.5, 0.98]]),
  s => all(s, [RED, PURPLE_MID, BLUE, PURPLE_MID, PURPLE_MID]));
await check('the same view at another size draws the same drawing, scaled',
  () => pixels('#grad-small', [[0.05, 0.5], [0.95, 0.5]]),
  s => all(s, [RED, BLUE]));
await check('a clip under a viewBox whose origin is not zero: its left half painted, its right half not',
  () => pixels('#clip', [[0.25, 0.5], [0.75, 0.5], [0.25, 0.02], [0.25, 0.98]]),
  s => all(s, [GREEN, WHITE, GREEN, GREEN]));
await check('a mask: its top half painted, its bottom half not',
  () => pixels('#mask', [[0.5, 0.25], [0.5, 0.75]]),
  s => all(s, [PLUM, WHITE]));
await check('a pattern: its tile repeated, painted where the tile paints and not between',
  () => pixels('#pattern', [[0.125, 0.125], [0.375, 0.375], [0.625, 0.125], [0.625, 0.625]]),
  s => all(s, [ORANGE, WHITE, ORANGE, ORANGE]));
await check('an image wider than its drawing shows nothing of the stack beside it, only its drawing in the middle',
  () => pixels('#pattern-wide', [[0.03, 0.2], [0.03, 0.8], [0.97, 0.2], [0.97, 0.8], [0.35, 0.1]]),
  s => all(s, [WHITE, WHITE, WHITE, WHITE, ORANGE]));
await check('an image square around a tall drawing shows nothing of the stack beside it',
  () => pixels('#mask-wide', [[0.1, 0.25], [0.9, 0.25], [0.5, 0.25], [0.5, 0.75]]),
  s => all(s, [WHITE, WHITE, PLUM, WHITE]));
await check('an image given only a width draws its drawing and nothing of the stack, whatever height the engine gives it',
  () => pixels('#grad-auto', [[0.5, 0.5], [0.5, 0.01], [0.5, 0.99], [0.01, 0.5], [0.99, 0.5]]),
  s => near(s[0], PURPLE_MID) && s.slice(1, 3).every(v => near(v, WHITE) || near(v, PURPLE_MID)) && near(s[3], RED) && near(s[4], BLUE));
await check('a drawing that asks to be stretched fills an image of another shape, its halves where it puts them',
  () => pixels('#stretch', [[0.02, 0.5], [0.25, 0.5], [0.75, 0.5], [0.98, 0.5]]),
  s => all(s, [RED, RED, BLUE, BLUE]));
await check('an icon drawn by a <use> still paints in the text\'s colour',
  () => pixels('#icon svg', [[0.5, 0.5]]),
  s => all(s, [ICON]));

const version = browser.version();
await browser.close();
console.log(JSON.stringify({ engine, version, checks }, null, 1));
