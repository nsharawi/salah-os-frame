/* Physical fallbacks for the frame app's own pages (assets/*.html) on old WebViews.
   The MWE-004 (RK3326) runs WebView 83, which predates the logical CSS these pages use:
   the inset shorthands, inset-inline/-block (-start/-end) and the padding-/margin-inline and
   -block shorthands (Chromium 87), and the logical corner radii (Chromium 89). WebView 83 drops
   them, so the first-setup screens lost their margins and their full-screen layout.
   This reads each page's <style>, works out the physical left/right/top/bottom equivalents
   (direction-aware: these pages put dir on <html>), and writes them into the page in its own
   <style id="logical-fallback">, wrapped in @supports not (...), so a modern WebView (the Onn's)
   skips all of it. The same approach as the website's tools/logical-fallback.js.
   Run after editing a page's CSS:  node tools/asset-logical-fallback.js */
const fs = require('fs');
const path = require('path');
const DIR = path.resolve(__dirname, '..', 'app', 'src', 'main', 'assets');
const MARK = /\n?<style id="logical-fallback">[\s\S]*?<\/style>/;

/* Split a shorthand value on top-level whitespace, keeping calc(...) etc. intact. */
function parts(v) {
  const out = []; let d = 0, cur = '';
  for (const c of v.trim()) {
    if (c === '(') d++; else if (c === ')') d--;
    if (/\s/.test(c) && d === 0) { if (cur) { out.push(cur); cur = ''; } }
    else cur += c;
  }
  if (cur) out.push(cur);
  return out;
}

/* Strip /* *​/ comments. */
function decomment(s) { return s.replace(/\/\*[\s\S]*?\*\//g, ''); }

/* Parse `a:b;c:d` into [[prop,val],...]; respects parens and ignores empty. */
function decls(body) {
  const out = []; let d = 0, buf = '';
  for (const c of body) {
    if (c === '(') d++; else if (c === ')') d--;
    if (c === ';' && d === 0) { push(buf); buf = ''; } else buf += c;
  }
  push(buf);
  function push(s) {
    s = s.trim(); if (!s) return;
    const i = s.indexOf(':'); if (i < 0) return;
    out.push([s.slice(0, i).trim().toLowerCase(), s.slice(i + 1).trim()]);
  }
  return out;
}

/* Walk top-level rules. Returns [{wrap, selector, body}] where wrap is an enclosing
   @media/@supports prelude (or '') so inner fallbacks stay inside the same condition. */
function rules(css, wrap = '') {
  const out = []; let i = 0;
  while (i < css.length) {
    const open = css.indexOf('{', i);
    if (open < 0) break;
    const prelude = css.slice(i, open).trim();
    /* find matching close brace */
    let d = 1, j = open + 1;
    for (; j < css.length && d; j++) { if (css[j] === '{') d++; else if (css[j] === '}') d--; }
    const body = css.slice(open + 1, j - 1);
    if (/^@(media|supports)/i.test(prelude)) out.push(...rules(body, prelude.replace(/\s+/g, ' ')));
    else if (/^@/.test(prelude)) { /* @keyframes, @font-face, @import, @charset: no layout fallback */ }
    else out.push({ wrap, selector: prelude.replace(/\s+/g, ' '), body });
    i = j;
  }
  return out;
}

/* Build the RTL-scoped form of a selector: put [dir=rtl] on the module root it is under. */
function rtlSel(sel) {
  if (/\[dir=/.test(sel)) return null;                 /* already direction-specific */
  /* these pages set dir on <html> */
  return sel.split(',').map(s => { s = s.trim(); const m = s.match(/^(html|:root)\b/); return m ? m[0] + '[dir=rtl]' + s.slice(m[0].length) : '[dir=rtl] ' + s; }).join(',');
}
function isLtrOnly(sel) { return /\[dir=ltr\]/.test(sel); }
function isRtlOnly(sel) { return /\[dir=rtl\]/.test(sel); }

const CORNER = {                                        /* logical corner -> [ltr physical, rtl physical] */
  'border-start-start-radius': ['border-top-left-radius', 'border-top-right-radius'],
  'border-start-end-radius':   ['border-top-right-radius', 'border-top-left-radius'],
  'border-end-start-radius':   ['border-bottom-left-radius', 'border-bottom-right-radius'],
  'border-end-end-radius':     ['border-bottom-right-radius', 'border-bottom-left-radius'],
};

/* For one rule, return {inset:{common[],ltr[],rtl[]}, radius:{ltr[],rtl[]}} of physical decls. */
function convert(ds) {
  const common = [], ltr = [], rtl = [], rLtr = [], rRtl = [];
  let s, e;                                             /* inline start/end accumulators */
  const add = (arr, p, v) => arr.push(p + ':' + v);
  for (const [p, v] of ds) {
    if (p === 'inset') {
      const a = parts(v), [t, r = t, b = t, l = r] = a;
      add(common, 'top', t); add(common, 'right', r); add(common, 'bottom', b); add(common, 'left', l);
    } else if (p === 'inset-block-start') { add(common, 'top', v);
    } else if (p === 'inset-block-end') { add(common, 'bottom', v);
    } else if (p === 'inset-block') {
      const [t, b = t] = parts(v); add(common, 'top', t); add(common, 'bottom', b);
    } else if (p === 'inset-inline') {
      const a = parts(v), st = a[0], en = a[1] !== undefined ? a[1] : a[0];
      if (st === en) { add(common, 'left', st); add(common, 'right', st); }
      else { add(ltr, 'left', st); add(ltr, 'right', en); add(rtl, 'left', en); add(rtl, 'right', st); }
    } else if (p === 'inset-inline-start') { s = v; }
    else if (p === 'inset-inline-end') { e = v; }
    else if (p === 'padding-inline') {
      const a = parts(v), st = a[0], en = a[1] !== undefined ? a[1] : a[0];
      if (st === en) { add(common, 'padding-left', st); add(common, 'padding-right', st); }
      else { add(ltr, 'padding-left', st); add(ltr, 'padding-right', en); add(rtl, 'padding-left', en); add(rtl, 'padding-right', st); }
    } else if (p === 'padding-block') {
      const [t, b = t] = parts(v); add(common, 'padding-top', t); add(common, 'padding-bottom', b);
    } else if (p === 'margin-inline') {
      const a = parts(v), st = a[0], en = a[1] !== undefined ? a[1] : a[0];
      if (st === en) { add(common, 'margin-left', st); add(common, 'margin-right', st); }
      else { add(ltr, 'margin-left', st); add(ltr, 'margin-right', en); add(rtl, 'margin-left', en); add(rtl, 'margin-right', st); }
    } else if (CORNER[p]) {
      add(rLtr, CORNER[p][0], v); add(rRtl, CORNER[p][1], v);
    }
  }
  /* one side only: the RTL rule also lets go of the side the LTR rule set */
  if (s !== undefined) { add(ltr, 'left', s); add(rtl, 'right', s); if (e === undefined) add(rtl, 'left', 'auto'); }
  if (e !== undefined) { add(ltr, 'right', e); add(rtl, 'left', e); if (s === undefined) add(rtl, 'right', 'auto'); }
  return { common, ltr, rtl, rLtr, rRtl };
}

function push(map, wrap, s) { (map[wrap] || (map[wrap] = [])).push(s); }
function render(map, gate) {
  let out = '';
  for (const wrap of Object.keys(map)) {
    const gated = gate + '{\n' + map[wrap].join('\n') + '\n}';
    out += (wrap ? wrap + '{\n' + gated + '\n}' : gated) + '\n';
  }
  return out;
}

for (const name of fs.readdirSync(DIR).filter(f => f.endsWith('.html')).sort()) {
  const file = path.join(DIR, name);
  let html = fs.readFileSync(file, 'utf8').replace(MARK, '');
  let css = ''; html.replace(/<style[^>]*>([\s\S]*?)<\/style>/g, (_, c) => { css += c + '\n'; return _; });
  const insetBlocks = {}, radiusBlocks = {};
  for (const { wrap, selector, body } of rules(decomment(css))) {
    const { common, ltr, rtl, rLtr, rRtl } = convert(decls(body));
    const rtlOnly = isRtlOnly(selector), rsel = rtlSel(selector);
    if (common.length || ltr.length || rtl.length) {
      if (!rtlOnly && (common.length || ltr.length)) push(insetBlocks, wrap, selector + '{' + common.concat(ltr).join(';') + '}');
      if (rtl.length) {
        if (rtlOnly) push(insetBlocks, wrap, selector + '{' + rtl.join(';') + '}');
        else if (rsel) push(insetBlocks, wrap, rsel + '{' + rtl.join(';') + '}');
      }
    }
    if (rLtr.length || rRtl.length) {
      if (!rtlOnly && rLtr.length) push(radiusBlocks, wrap, selector + '{' + rLtr.join(';') + '}');
      if (rRtl.length) {
        if (rtlOnly) push(radiusBlocks, wrap, selector + '{' + rRtl.join(';') + '}');
        else if (rsel) push(radiusBlocks, wrap, rsel + '{' + rRtl.join(';') + '}');
      }
    }
  }
  const n = Object.values(insetBlocks).flat().length + Object.values(radiusBlocks).flat().length;
  if (n) {
    const block = '\n<style id="logical-fallback">/* GENERATED by tools/asset-logical-fallback.js: physical fallbacks for WebView 83 (MWE-004); modern WebViews skip them */\n'
      + render(insetBlocks, '@supports not (inset: 0px)') + render(radiusBlocks, '@supports not (border-start-start-radius: 0px)') + '</style>';
    const at = html.indexOf('</head>'); if (at < 0) throw new Error(name + ': no </head>');
    html = html.slice(0, at) + block + html.slice(at);
  }
  fs.writeFileSync(file, html);
  console.log(name + ': ' + n + ' fallback rule(s)');
}
