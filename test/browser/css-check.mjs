// Whether minify-css keeps a stylesheet's meaning, judged by real engines:
//
//   clojure -M:css-probe <dir>
//   PLAYWRIGHT_CORE=<path to playwright-core/index.mjs> node test/browser/css-check.mjs <engine> <dir>
//
// Each sheet the probe printed is parsed by the engine twice, as written and as minified, each
// in a <style> of its own page (a constructed sheet would drop @import), and the trees of rules
// the engine built are serialised and compared: selectors, conditions, names and each rule's
// cssText, recursively. Prints `{engine version sheets {name {...}} controls {name {...}}}` as
// JSON, recorded in test/resources/css-checks.edn, held to the bytes it read by css_checks_test.
// The controls are hand-damaged pairs the comparison must find unequal: they prove it can fail.
import { readFileSync } from 'node:fs';
import { createHash } from 'node:crypto';
const { webkit, chromium } = await import(process.env.PLAYWRIGHT_CORE || 'playwright-core');

const [engine, dir] = process.argv.slice(2);
const type = { webkit, chromium }[engine];
if (!type || !dir) { console.error('usage: css-check.mjs webkit|chromium <probe dir>'); process.exit(2); }
const browser = await type.launch(engine === 'chromium' && process.env.CHROMIUM ? { executablePath: process.env.CHROMIUM } : {});
const page = await browser.newPage();

const tree = async (css) => {
  await page.setContent('<!doctype html><style></style>');
  return page.evaluate((css) => {
    document.querySelector('style').textContent = css;
    const walk = (rules) => [...rules].map(r => {
      const node = { type: r.constructor.name };
      for (const k of ['selectorText', 'conditionText', 'name', 'media', 'keyText', 'nameList'])
        if (r[k] !== undefined && r[k] !== null) node[k] = String(k === 'media' ? r.media.mediaText : r[k]);
      if (r.style) node.style = r.style.cssText;
      if (r.cssRules) node.rules = walk(r.cssRules);
      else node.cssText = r.cssText;
      return node;
    });
    return walk(document.styleSheets[0].cssRules);
  }, css);
};
const selectors = (nodes, acc = new Set()) => {
  for (const n of nodes) {
    for (const m of (n.selectorText || '').matchAll(/\.(t\d+)/g)) acc.add(m[1]);
    if (n.rules) selectors(n.rules, acc);
  }
  return [...acc].sort();
};
const sha = (s) => createHash('sha256').update(s, 'utf8').digest('hex');

const sheets = {};
for (const line of readFileSync(dir + '/index.txt', 'utf8').trim().split('\n')) {
  const [name, path, out] = line.split(' ');
  const original = readFileSync(path, 'utf8'), minified = readFileSync(out, 'utf8');
  const a = await tree(original), b = await tree(minified);
  sheets[name] = { equal: JSON.stringify(a) === JSON.stringify(b), rules: a.length, selectors: selectors(a),
                   original: sha(original), minified: sha(minified),
                   ...(JSON.stringify(a) === JSON.stringify(b) ? {} : { seen: { original: a, minified: b } }) };
}

const controls = {
  'a declaration removed': ['.a{color:red;margin:0}', '.a{color:red}'],
  'a descendant made a pseudo-class': ['.a :hover{color:red}', '.a:hover{color:red}'],
  'a media query losing its space': ['@media screen and (min-width:1px){.a{color:red}}', '@media screen and(min-width:1px){.a{color:red}}'],
  'a rule swallowed by a string': ['.a{content:"x"}.b{color:red}', '.a{content:"x}.b{color:red}'],
  'a nested rule dropped': ['@media screen{.a{color:red}.b{color:blue}}', '@media screen{.a{color:red}}'],
  'calc losing its spaces': ['.a{width:calc(1px - -2px)}', '.a{width:calc(1px--2px)}'],
  // The engines keep these as written, which is what makes minify-css's care for them checkable.
  'a custom property losing its spaces': [':root{--x:a   b}', ':root{--x:a b}'],
  'a var() value losing its spaces': ['.a{margin:var(--x, 0px)}', '.a{margin:var(--x,0px)}'],
  'an escape losing the space that ends it': ['.\\31  .a{color:red}', '.\\31 .a{color:red}'],
};
const controlResults = {};
for (const [name, [x, y]] of Object.entries(controls))
  controlResults[name] = { equal: JSON.stringify(await tree(x)) === JSON.stringify(await tree(y)) };

console.log(JSON.stringify({ engine, version: browser.version(), sheets, controls: controlResults }));
await browser.close();
