/* Word editor. The document is shown as editable HTML in which every paragraph, run, picture and table
 * remembers the XML it came from: what was not changed is written back exactly as it was, and a changed
 * paragraph keeps every property the editor does not know about. */
'use strict';
B.docx = function () {
  var root = B.$('doc'), pkg = B.pkg;
  var main = 'word/document.xml';
  B.kids((pkg.xml('_rels/.rels') || { documentElement: null }).documentElement, 'Relationship').forEach(function (r) {
    if (/\/officeDocument$/.test(r.getAttribute('Type'))) main = r.getAttribute('Target').replace(/^\//, '');
  });
  var doc = pkg.xml(main); if (!doc) throw new Error('word/document.xml');
  var bodyEl = B.kid(doc.documentElement, 'body'), dir = main.slice(0, main.lastIndexOf('/'));
  var mainRels = pkg.rels(main);
  function relPart(type, dflt) { for (var k in mainRels) if (mainRels[k].type === type) return mainRels[k].target; return dflt; }
  var theme = B.theme(relPart('theme', dir + '/theme/theme1.xml'));

  /* ---------------------------------------------------------------- maps from HTML back to XML */
  var P = {}, R = {}, X = {}, H = {}, T = {}, seq = 0;
  function id() { return 'e' + (++seq); }

  /* ---------------------------------------------------------------- properties */
  function color(el) {
    if (!el) return undefined;
    var th = B.at(el, 'w:themeColor'), v = el.getAttribute('w:val');
    if (th && theme[th]) {
      var c = theme[th], ti = B.at(el, 'w:themeTint'), sh = B.at(el, 'w:themeShade');
      if (ti) c = B.mix(c, 255, 1 - parseInt(ti, 16) / 255);
      if (sh) c = B.mix(c, 0, 1 - parseInt(sh, 16) / 255);
      return c;
    }
    return v && /^[0-9a-f]{6}$/i.test(v) ? v.toUpperCase() : undefined;
  }
  var HL = { yellow: 'FFFF00', green: '00FF00', cyan: '00FFFF', magenta: 'FF00FF', blue: '0000FF', red: 'FF0000', darkBlue: '00008B', darkCyan: '008B8B', darkGreen: '006400', darkMagenta: '8B008B', darkRed: '8B0000', darkYellow: '808000', darkGray: 'A9A9A9', lightGray: 'D3D3D3', black: '000000', white: 'FFFFFF' };
  function shade(el) {
    if (!el) return undefined;
    var f = el.getAttribute('w:fill'), th = B.at(el, 'w:themeFill');
    if (th && theme[th]) {
      var c = theme[th], ti = B.at(el, 'w:themeFillTint'), sh = B.at(el, 'w:themeFillShade');
      if (ti) c = B.mix(c, 255, 1 - parseInt(ti, 16) / 255);
      if (sh) c = B.mix(c, 0, 1 - parseInt(sh, 16) / 255);
      return c;
    }
    return f && /^[0-9a-f]{6}$/i.test(f) ? f.toUpperCase() : undefined;
  }
  /** Direct run properties; [cs] = the text is Arabic, so the complex-script size and bold count. */
  function rp(el, cs) {
    var p = {}; if (!el) return p;
    var g = function (n) { return B.kid(el, n); }, v;
    v = (cs && g('bCs')) || g('b'); if (v) p.b = B.on(v);
    v = (cs && g('iCs')) || g('i'); if (v) p.i = B.on(v);
    v = g('u'); if (v) p.u = v.getAttribute('w:val') !== 'none';
    v = g('strike') || g('dstrike'); if (v) p.s = B.on(v);
    v = g('color'); if (v) p.color = color(v);
    v = g('highlight'); if (v) p.bg = HL[v.getAttribute('w:val')] || '';
    else { v = shade(g('shd')); if (v) p.bg = v; }
    v = (cs && g('szCs')) || g('sz'); if (v) p.size = B.num(v.getAttribute('w:val'), 22) / 2;
    v = g('rFonts');
    if (v) {
      p.font = (cs && v.getAttribute('w:cs')) || v.getAttribute('w:ascii') || v.getAttribute('w:hAnsi') || undefined;
      if (!p.font) { var tf = (cs && v.getAttribute('w:cstheme')) || v.getAttribute('w:asciiTheme'); if (tf) p.font = themeFont(tf, cs); }
    }
    v = g('vertAlign'); if (v) p.vert = { superscript: 'super', subscript: 'sub' }[v.getAttribute('w:val')] || '';
    if (g('vanish') && B.on(g('vanish'))) p.hide = true;
    return p;
  }
  function themeFont(t, cs) {
    var d = pkg.xml(relPart('theme', '')), f = d && B.path(d.documentElement, 'themeElements', 'fontScheme', /^major/.test(t) ? 'majorFont' : 'minorFont');
    if (!f) return undefined;
    if (cs || /Bidi$/.test(t)) {
      var a = B.kids(f, 'font').filter(function (e) { return e.getAttribute('script') === 'Arab'; })[0];
      return (B.kid(f, 'cs') && B.kid(f, 'cs').getAttribute('typeface')) || (a && a.getAttribute('typeface')) || undefined;
    }
    return B.kid(f, 'latin') ? B.kid(f, 'latin').getAttribute('typeface') || undefined : undefined;
  }
  function pp(el) {
    var p = {}; if (!el) return p;
    var v = B.kid(el, 'jc'); if (v) p.jc = v.getAttribute('w:val');
    v = B.kid(el, 'bidi'); if (v) p.bidi = B.on(v);
    v = B.kid(el, 'ind');
    if (v) { var s = B.num(v.getAttribute('w:start')), e = B.num(v.getAttribute('w:end'));
      ['left', 'right', 'firstLine', 'hanging'].forEach(function (k) { var x = B.num(v.getAttribute('w:' + k)); if (x !== null) p['i_' + k] = x / 20; });
      if (s !== null) p.i_left = s / 20; if (e !== null) p.i_right = e / 20;
      if (p.i_firstLine !== undefined && v.hasAttribute('w:firstLine')) p.i_hanging = 0; else if (v.hasAttribute('w:hanging')) p.i_firstLine = 0; }
    v = B.kid(el, 'spacing');
    if (v) {
      var x = B.num(v.getAttribute('w:before')); if (x !== null) p.before = x / 20;
      x = B.num(v.getAttribute('w:after')); if (x !== null) p.after = x / 20;
      x = B.num(v.getAttribute('w:line')); if (x !== null) { p.line = x; p.rule = v.getAttribute('w:lineRule') || 'auto'; }
    }
    v = B.kid(el, 'numPr');
    if (v) { var ni = B.kid(v, 'numId'), lv = B.kid(v, 'ilvl'); if (ni) p.num = ni.getAttribute('w:val'); if (lv) p.lvl = +lv.getAttribute('w:val') || 0; }
    v = shade(B.kid(el, 'shd')); if (v) p.bg = v;
    v = B.kid(el, 'pBdr'); if (v) p.bdr = v;
    return p;
  }
  function over(a) { var o = {}; for (var i = 0; i < arguments.length; i++) for (var k in arguments[i]) if (arguments[i][k] !== undefined) o[k] = arguments[i][k]; return o; }

  /* styles */
  var stylesPart = relPart('styles', dir + '/styles.xml'), stylesDoc = pkg.xml(stylesPart), S = {}, dfltP = null, dR = null, dP = null;
  if (stylesDoc) {
    B.kids(stylesDoc.documentElement, 'style').forEach(function (s) {
      var i = s.getAttribute('w:styleId');
      S[i] = { el: s, type: s.getAttribute('w:type'), base: B.kid(s, 'basedOn') && B.kid(s, 'basedOn').getAttribute('w:val'), name: B.kid(s, 'name') ? B.kid(s, 'name').getAttribute('w:val') : i };
      if (S[i].type === 'paragraph' && B.on(s, 'w:default') && s.hasAttribute('w:default')) dfltP = i;
    });
    dR = B.path(stylesDoc.documentElement, 'docDefaults', 'rPrDefault', 'rPr');
    dP = B.path(stylesDoc.documentElement, 'docDefaults', 'pPrDefault', 'pPr');
  }
  var stCache = {};
  function styleProps(i, cs) {
    var k = i + (cs ? '!' : ''); if (stCache[k]) return stCache[k];
    var s = S[i], up = s && s.base && s.base !== i ? styleProps(s.base, cs) : { r: {}, p: {} };
    return (stCache[k] = s ? { r: over(up.r, rp(B.kid(s.el, 'rPr'), cs)), p: over(up.p, pp(B.kid(s.el, 'pPr'))) } : { r: {}, p: {} });
  }
  /** Id of the heading / normal style, created when the file has none. */
  function styleFor(level) {
    var names = level === 'title' ? ['title'] : ['heading ' + level];
    for (var i in S) if (S[i].type === 'paragraph' && names.indexOf(String(S[i].name).toLowerCase()) >= 0) return i;
    if (!stylesDoc) return null;
    var sid = level === 'title' ? 'BsmTitle' : 'BsmHeading' + level, sz = level === 'title' ? 52 : [36, 30, 26][level - 1];
    var el = B.frag(stylesDoc, '<w:style w:type="paragraph" w:styleId="' + sid + '"><w:name w:val="' + names[0] + '"/>' + (dfltP ? '<w:basedOn w:val="' + B.esc(dfltP) + '"/><w:next w:val="' + B.esc(dfltP) + '"/>' : '') +
      '<w:qFormat/><w:pPr><w:keepNext/><w:spacing w:before="240" w:after="120"/>' + (level === 'title' ? '' : '<w:outlineLvl w:val="' + (level - 1) + '"/>') +
      '</w:pPr><w:rPr><w:b/><w:bCs/><w:sz w:val="' + sz + '"/><w:szCs w:val="' + sz + '"/></w:rPr></w:style>');
    stylesDoc.documentElement.appendChild(el); pkg.put(stylesPart, B.ser(stylesDoc)); stylesDoc = pkg.xml(stylesPart);
    B.kids(stylesDoc.documentElement, 'style').forEach(function (s) { if (S[s.getAttribute('w:styleId')]) S[s.getAttribute('w:styleId')].el = s; });
    var last = B.kids(stylesDoc.documentElement, 'style').pop();
    S[sid] = { el: last, type: 'paragraph', base: dfltP, name: names[0] };
    return sid;
  }

  /* numbering */
  var numPart = relPart('numbering', null), NUM = {}, ABS = {};
  function loadNum() {
    NUM = {}; ABS = {};
    var d = numPart && pkg.xml(numPart); if (!d) return;
    B.kids(d.documentElement, 'abstractNum').forEach(function (a) {
      var lv = {};
      B.kids(a, 'lvl').forEach(function (l) {
        var g = function (n, z) { var e = B.kid(l, n); return e ? e.getAttribute('w:val') : z; };
        lv[+l.getAttribute('w:ilvl')] = { fmt: g('numFmt', 'decimal'), text: g('lvlText', ''), start: +g('start', 1), p: pp(B.kid(l, 'pPr')) };
      });
      ABS[a.getAttribute('w:abstractNumId')] = lv;
    });
    B.kids(d.documentElement, 'num').forEach(function (n) {
      var o = {}; B.kids(n, 'lvlOverride').forEach(function (x) { var s = B.kid(x, 'startOverride'); if (s) o[+x.getAttribute('w:ilvl')] = +s.getAttribute('w:val'); });
      var ab = B.kid(n, 'abstractNumId'); NUM[n.getAttribute('w:numId')] = { abs: ab ? ab.getAttribute('w:val') : null, over: o };
    });
  }
  loadNum();
  function level(num, lvl) { var n = NUM[num], a = n && ABS[n.abs]; return a ? a[lvl] || a[0] : null; }
  var AB1 = 'أبجدهوزحطيكلمنسعفصقرشتثخذضظغ', AB2 = 'أبتثجحخدذرزسشصضطظعغفقكلمنهوي';
  function fmtNum(n, f) {
    if (f === 'lowerLetter' || f === 'upperLetter') { var s = String.fromCharCode(97 + (n - 1) % 26); while (n > 26) { s += s.charAt(0); n -= 26; } return f === 'upperLetter' ? s.toUpperCase() : s; }
    if (f === 'lowerRoman' || f === 'upperRoman') {
      var r = '', m = [[1000, 'm'], [900, 'cm'], [500, 'd'], [400, 'cd'], [100, 'c'], [90, 'xc'], [50, 'l'], [40, 'xl'], [10, 'x'], [9, 'ix'], [5, 'v'], [4, 'iv'], [1, 'i']];
      m.forEach(function (q) { while (n >= q[0]) { r += q[1]; n -= q[0]; } }); return f === 'upperRoman' ? r.toUpperCase() : r;
    }
    if (f === 'arabicAbjad') return AB1.charAt((n - 1) % 28);
    if (f === 'arabicAlpha') return AB2.charAt((n - 1) % 28);
    if (f === 'decimalZero') return (n < 10 ? '0' : '') + n;
    if (f === 'none') return '';
    return String(n);
  }
  var SYM = { '\uF0B7': '•', '\uF0A7': '▪', '\uF0D8': '➢', '\uF0FC': '✓', '\uF076': '❖', '\uF0A8': '◻', '\uF06E': '■', 'o': '○', '\uF02D': '–' };
  /** Writes the list labels ("1.", "•") next to the paragraphs. */
  function relabel() {
    Array.prototype.forEach.call(root.querySelectorAll('.region'), function (reg) {
      var cnt = {}, seen = {};
      Array.prototype.forEach.call(reg.querySelectorAll('.p[data-num]'), function (p) {
        var q = p.getAttribute('data-num').split(':'), n = NUM[q[0]], lv = +q[1] || 0, L = level(q[0], lv), lbl = '';
        if (n && L) {
          var c = cnt[n.abs] || (cnt[n.abs] = {});
          if (!seen[q[0]]) { seen[q[0]] = 1; for (var o in n.over) c[o] = n.over[o] - 1; }
          c[lv] = (c[lv] === undefined ? L.start - 1 : c[lv]) + 1;
          for (var k in c) if (+k > lv) delete c[k];
          if (L.fmt === 'bullet') lbl = SYM[L.text] || (/[\uE000-\uF8FF]/.test(L.text) ? '•' : L.text);
          else lbl = L.text.replace(/%(\d)/g, function (_, d) { var z = level(q[0], +d - 1); var v = c[+d - 1]; return fmtNum(v === undefined ? (z ? z.start : 1) : v, z ? z.fmt : 'decimal'); });
        }
        if (p.getAttribute('data-lbl') !== lbl) p.setAttribute('data-lbl', lbl);
      });
      Array.prototype.forEach.call(reg.querySelectorAll('.p[data-lbl]:not([data-num])'), function (p) { p.removeAttribute('data-lbl'); });
    });
  }
  /** numId of a bullet or number list made by this editor. */
  function listNum(kind) {
    if (!numPart) {
      numPart = dir + '/numbering.xml';
      pkg.put(numPart, '<?xml version="1.0" encoding="UTF-8" standalone="yes"?>\n<w:numbering xmlns:w="' + B.NS.w + '"/>');
      pkg.setType(numPart, 'application/vnd.openxmlformats-officedocument.wordprocessingml.numbering+xml');
      pkg.addRel(main, 'numbering', 'numbering.xml');
    }
    var d = pkg.xml(numPart), rt = d.documentElement, mark = kind === 'ul' ? '5B534D01' : '5B534D02', abs = null, max = 0, maxN = 0;
    B.kids(rt, 'abstractNum').forEach(function (a) { max = Math.max(max, +a.getAttribute('w:abstractNumId') + 1); var ns = B.kid(a, 'nsid'); if (ns && ns.getAttribute('w:val') === mark) abs = a.getAttribute('w:abstractNumId'); });
    var firstNum = B.kids(rt, 'num')[0] || null, found = null;
    B.kids(rt, 'num').forEach(function (n) { maxN = Math.max(maxN, +n.getAttribute('w:numId')); if (abs !== null && B.kid(n, 'abstractNumId').getAttribute('w:val') === abs) found = n.getAttribute('w:numId'); });
    if (kind === 'ul' && found) return found;
    if (abs === null) {
      abs = String(max); var x = '<w:abstractNum w:abstractNumId="' + abs + '"><w:nsid w:val="' + mark + '"/><w:multiLevelType w:val="hybridMultilevel"/>';
      for (var i = 0; i < 9; i++) x += '<w:lvl w:ilvl="' + i + '"><w:start w:val="1"/><w:numFmt w:val="' + (kind === 'ul' ? 'bullet' : ['decimal', 'lowerLetter', 'lowerRoman'][i % 3]) + '"/><w:lvlText w:val="' +
        (kind === 'ul' ? ['•', '○', '▪'][i % 3] : '%' + (i + 1) + '.') + '"/><w:lvlJc w:val="left"/><w:pPr><w:ind w:left="' + (720 * (i + 1)) + '" w:hanging="360"/></w:pPr></w:lvl>';
      rt.insertBefore(B.frag(d, x + '</w:abstractNum>'), firstNum);
    }
    var n = String(maxN + 1), cleanup = B.kid(rt, 'numIdMacAtCleanup');
    rt.insertBefore(B.frag(d, '<w:num w:numId="' + n + '"><w:abstractNumId w:val="' + abs + '"/>' + (kind === 'ol' ? '<w:lvlOverride w:ilvl="0"><w:startOverride w:val="1"/></w:lvlOverride>' : '') + '</w:num>'), cleanup);
    pkg.put(numPart, B.ser(d)); loadNum();
    return n;
  }

  /* ---------------------------------------------------------------- XML -> HTML */
  function twCss(v) { return v + 'pt'; }
  /** Sets the look of a paragraph element from its data-* attributes and its style. */
  function dressP(div, tableBase) {
    var st = div.getAttribute('data-st') || dfltP || '', cs = B.isRtl(div.textContent) || div.getAttribute('data-bidi') === '1';
    var base = P[div.getAttribute('data-p')], direct = base && base.pPr ? pp(base.pPr) : {};
    var sp = styleProps(st, cs), r = over(rp(dR, cs), tableBase && tableBase.r, sp.r), num = div.getAttribute('data-num'), L = null;
    if (num) { var q = num.split(':'); L = level(q[0], +q[1] || 0); }
    var p = over(pp(dP), tableBase && tableBase.p, sp.p, L ? L.p : {}, base && div.getAttribute('data-num') !== base.at['data-num'] ? {} : direct);
    if (base && div.getAttribute('data-num') !== base.at['data-num']) { ['before', 'after', 'line', 'rule', 'bg'].forEach(function (k) { if (direct[k] !== undefined) p[k] = direct[k]; }); }
    ['before', 'after'].forEach(function (k) { var v = div.getAttribute('data-' + k); if (v !== null) p[k] = +v; });
    if (div.hasAttribute('data-line')) { p.line = +div.getAttribute('data-line'); p.rule = 'auto'; }
    if (div.hasAttribute('data-ind')) p.i_left = +div.getAttribute('data-ind');
    var bidi = div.hasAttribute('data-bidi') ? div.getAttribute('data-bidi') === '1' : !!p.bidi;
    var jc = div.getAttribute('data-jc') || p.jc || 'start', al;
    // Word: "left" means the start side, which is the right side of a right-to-left paragraph
    if (jc === 'center') al = 'center'; else if (jc === 'both' || jc === 'distribute' || /Kashida$/.test(jc)) al = 'justify';
    else if (jc === 'right' || jc === 'end') al = bidi ? 'left' : 'right'; else al = bidi ? 'right' : 'left';
    var s = 'direction:' + (bidi ? 'rtl' : 'ltr') + ';text-align:' + al + ';';
    s += 'margin:' + (p.before || 0) + 'pt ' + (bidi ? (p.i_left || 0) : (p.i_right || 0)) + 'pt ' + (p.after || 0) + 'pt ' + (bidi ? (p.i_right || 0) : (p.i_left || 0)) + 'pt;';
    if (p.i_hanging) s += 'text-indent:-' + p.i_hanging + 'pt;'; else if (p.i_firstLine) s += 'text-indent:' + p.i_firstLine + 'pt;';
    if (p.line) s += 'line-height:' + (p.rule === 'auto' ? Math.round(p.line / 240 * 1.22 * 100) / 100 : p.rule === 'exact' ? Math.max(1, p.line / 20) + 'pt' : 'normal;min-height:' + p.line / 20 + 'pt') + ';';
    if (p.bg) s += 'background-color:#' + p.bg + ';';
    if (p.bdr) B.kids(p.bdr).forEach(function (b) { var n = { top: 'top', bottom: 'bottom', left: 'left', right: 'right', start: bidi ? 'right' : 'left', end: bidi ? 'left' : 'right' }[b.localName]; if (n && !/^(nil|none)$/.test(b.getAttribute('w:val'))) s += 'border-' + n + ':' + border(b) + ';'; });
    s += B.propsCss(over({ size: 10 }, r));
    div.setAttribute('style', s + (div._abs || div.getAttribute('data-abs') || ''));
  }
  function border(b) { return Math.max(0.5, B.num(b.getAttribute('w:sz'), 4) / 8) + 'pt ' + ({ double: 'double', dashed: 'dashed', dotted: 'dotted' }[b.getAttribute('w:val')] || 'solid') + ' #' + (color({ getAttribute: function (k) { return b.getAttribute(k === 'w:val' ? 'w:color' : k); }, hasAttribute: function (k) { return b.hasAttribute(k); } }) || '000000'); }

  function atom(run, cls, fill, block) {
    var i = id(); X[i] = run;
    var e = B.h(block ? 'div' : 'span', { 'data-x': i, 'class': 'x ' + cls, contenteditable: 'false' });
    if (typeof fill === 'string') e.textContent = fill; else if (fill) e.appendChild(fill);
    return e;
  }
  function runOf(rPr, child) { var r = B.el(doc, 'w:r'); if (rPr) r.appendChild(rPr.cloneNode(true)); r.appendChild(child.cloneNode(true)); return r; }
  function drawing(run, node, rels, ctx) {
    var ext = B.all(node, 'extent')[0], w = null, h = null, blip = B.all(node, 'blip')[0] || B.all(node, 'imagedata')[0], src = null;
    if (ext) { w = +ext.getAttribute('cx') / 12700; h = +ext.getAttribute('cy') / 12700; }
    else { var sh = B.all(node, 'shape')[0], st = sh && sh.getAttribute('style') || ''; var m = /width:([\d.]+)(pt|in)?/.exec(st), m2 = /height:([\d.]+)(pt|in)?/.exec(st); if (m) w = m[1] * (m[2] === 'in' ? 72 : 1); if (m2) h = m2[1] * (m2[2] === 'in' ? 72 : 1); }
    if (blip) { var rid = blip.getAttributeNS(B.REL, 'embed') || blip.getAttributeNS(B.REL, 'id') || blip.getAttributeNS(B.REL, 'link'); if (rid && rels[rid]) src = rels[rid].ext ? null : rels[rid].target; }
    var tx = B.all(node, 'txbxContent')[0], a = B.all(node, 'anchor')[0], behind = a && a.getAttribute('behindDoc') === '1';
    if (tx) {
      // a text box: its paragraphs can be edited in place
      var box = B.h('span', { 'class': 'txin', contenteditable: 'true' });
      blocks(tx, box, rels, {});
      var e0 = atom(run, 'txb', box); if (w) e0.style.width = w + 'pt';
      e0.setAttribute('data-tx', '1');
      return e0;
    }
    if (!src || /\.(emf|wmf|tiff?)$/i.test(src)) {
      var chart = B.all(node, 'chart')[0], e1 = atom(run, 'obj', B.t(chart ? 'رسم بياني (محفوظ كما هو)' : 'عنصر (محفوظ كما هو)'));
      if (w) { e1.style.width = w + 'pt'; e1.style.height = Math.min(h || 40, 260) + 'pt'; }
      return e1;
    }
    var im = B.h('img', { src: pkg.url(src), alt: '', draggable: 'false' });
    if (w) { im.style.width = w + 'pt'; im.style.height = h + 'pt'; }
    var e = atom(run, 'pic', im);
    if (w) { e.setAttribute('data-w', w); e.setAttribute('data-h', h); }
    if (a) {
      var ph = B.kid(a, 'positionH'), pv = B.kid(a, 'positionV'), ox = ph && B.kid(ph, 'posOffset'), oy = pv && B.kid(pv, 'posOffset');
      if (behind && ctx.page && ox && oy && ph.getAttribute('relativeFrom') === 'page') {
        e.className += ' behind'; e.style.left = +ox.textContent / 12700 + 'pt'; e.style.top = +oy.textContent / 12700 + 'pt';
      }
    }
    return e;
  }
  function runs(el, out, rels, ctx) {
    for (var c = el.firstChild; c; c = c.nextSibling) {
      if (c.nodeType !== 1) continue;
      switch (c.localName) {
        case 'r': run(c, out, rels, ctx); break;
        case 'hyperlink': { var i = id(); H[i] = c; var a = B.h('span', { 'class': 'lnk', 'data-h': i }); runs(c, a, rels, ctx); out.appendChild(a); break; }
        case 'ins': case 'smartTag': case 'moveTo': case 'customXml': case 'dir': case 'bdo': runs(c, out, rels, ctx); break;
        case 'sdt': if (B.kid(c, 'sdtContent')) runs(B.kid(c, 'sdtContent'), out, rels, ctx); break;
        case 'fldSimple': case 'oMath': case 'oMathPara': out.appendChild(atom(c, 'fld', c.textContent)); break;
        case 'pPr': case 'proofErr': case 'bookmarkStart': case 'bookmarkEnd': if (c.localName.indexOf('bookmark') === 0) out.appendChild(atom(c, 'hid')); break;
        default: out.appendChild(atom(c, 'hid'));   // deleted text, comments, permissions: kept, not shown
      }
    }
  }
  function run(r, out, rels, ctx) {
    var rPr = B.kid(r, 'rPr'), txt = '', cs = B.AR.test(r.textContent) || (rPr && B.kid(rPr, 'rtl') && B.on(B.kid(rPr, 'rtl')));
    var rs = rPr && B.kid(rPr, 'rStyle'), p = over(rs ? styleProps(rs.getAttribute('w:val'), cs).r : {}, rp(rPr, cs));
    var span = null;
    function text() { if (!span) { span = B.h('span', {}); } if (txt) { span.appendChild(document.createTextNode(txt)); txt = ''; } }
    function flush() {
      text(); if (!span.firstChild) { span = null; return; }
      var i = id(); R[i] = { rPr: rPr }; span.setAttribute('data-r', i);
      var css = B.propsCss(p); if (css) span.setAttribute('style', css); if (p.hide) span.className = 'van';
      out.appendChild(span); R[i].base = B.eff(span, out); span = null;
    }
    for (var c = r.firstChild; c; c = c.nextSibling) {
      if (c.nodeType !== 1) continue;
      switch (c.localName) {
        case 'rPr': case 'lastRenderedPageBreak': break;
        case 't': txt += c.getAttribute('xml:space') === 'preserve' ? c.textContent : c.textContent.replace(/^\s+|\s+$/g, ''); break;
        case 'tab': txt += '\t'; break;
        case 'noBreakHyphen': txt += '\u2011'; break;
        case 'softHyphen': txt += '\u00AD'; break;
        case 'cr': text(); span.appendChild(B.h('br', { 'data-b': '1' })); break;
        case 'br':
          if (c.getAttribute('w:type') === 'page' || c.getAttribute('w:type') === 'column') { flush(); out.appendChild(atom(runOf(rPr, c), 'pgbr', B.t('فاصل صفحة'))); }
          else { text(); span.appendChild(B.h('br', { 'data-b': '1' })); }
          break;
        case 'sym': flush(); { var ch = String.fromCharCode(parseInt(c.getAttribute('w:char') || '2022', 16)); out.appendChild(atom(runOf(rPr, c), 'sym', SYM[ch] || (/[\uE000-\uF8FF]/.test(ch) ? '•' : ch))); } break;
        case 'footnoteReference': case 'endnoteReference': flush(); out.appendChild(atom(runOf(rPr, c), 'note', c.getAttribute('w:id'))); break;
        case 'drawing': case 'pict': case 'object': case 'AlternateContent': flush(); out.appendChild(drawing(runOf(rPr, c), c, rels, ctx)); break;
        default: flush(); out.appendChild(atom(runOf(rPr, c), 'hid'));
      }
    }
    flush();
  }
  function para(el, rels, ctx) {
    var i = id(), pPr = B.kid(el, 'pPr'), d = B.h('div', { 'class': 'p', 'data-p': i }), p = pp(pPr), st = pPr && B.kid(pPr, 'pStyle');
    if (st) d.setAttribute('data-st', st.getAttribute('w:val'));
    var eff = over(styleProps(st ? st.getAttribute('w:val') : dfltP || '').p, p);
    if (p.jc) d.setAttribute('data-jc', p.jc);
    if (p.bidi !== undefined) d.setAttribute('data-bidi', p.bidi ? '1' : '0');
    if (eff.num && eff.num !== '0' && NUM[eff.num]) d.setAttribute('data-num', eff.num + ':' + (eff.lvl || 0));
    runs(el, d, rels, ctx);
    if (!d.firstChild || !hasShown(d)) d.appendChild(B.h('br', {}));
    P[i] = { el: el, pPr: pPr, at: {} };
    ATS.forEach(function (a) { P[i].at[a] = d.getAttribute(a); });
    dressP(d, ctx.tb);
    P[i].tb = ctx.tb;
    return d;
  }
  var ATS = ['data-st', 'data-jc', 'data-bidi', 'data-num', 'data-ind', 'data-before', 'data-after', 'data-line'];
  function hasShown(n) { return !!n.querySelector('br,img,.obj,.txb,.fld,.sym,.note,.pgbr') || n.textContent !== ''; }

  function tblBorders(el) { var o = {}; if (el) B.kids(el).forEach(function (b) { o[b.localName === 'start' ? 'left' : b.localName === 'end' ? 'right' : b.localName] = /^(nil|none)$/.test(b.getAttribute('w:val')) ? 'none' : border(b); }); return o; }
  function tableStyle(sid) {
    var o = { b: {}, first: null, band: null, r: {}, p: {} }, chain = [];
    for (var s = S[sid], g = 0; s && g < 10; s = S[s.base], g++) chain.unshift(s.el);
    chain.forEach(function (e) {
      o.b = over(o.b, tblBorders(B.path(e, 'tblPr', 'tblBorders'))); o.r = over(o.r, rp(B.kid(e, 'rPr'))); o.p = over(o.p, pp(B.kid(e, 'pPr')));
      B.kids(e, 'tblStylePr').forEach(function (t) {
        var v = { bg: shade(B.path(t, 'tcPr', 'shd')), r: rp(B.kid(t, 'rPr')) };
        if (t.getAttribute('w:type') === 'firstRow') o.first = v; if (t.getAttribute('w:type') === 'band1Horz') o.band = v;
      });
    });
    return o;
  }
  function table(el, rels, ctx) {
    var i = id(), pr = B.kid(el, 'tblPr'), grid = B.kids(B.kid(el, 'tblGrid'), 'gridCol').map(function (g) { return B.num(g.getAttribute('w:w'), 0) / 20; });
    var ts = tableStyle(pr && B.kid(pr, 'tblStyle') ? pr && B.kid(pr, 'tblStyle').getAttribute('w:val') : ''), b = over(ts.b, tblBorders(pr && B.kid(pr, 'tblBorders')));
    var bidi = pr && B.kid(pr, 'bidiVisual') && B.on(B.kid(pr, 'bidiVisual')), look = pr && B.kid(pr, 'tblLook'), first = !look || look.getAttribute('w:firstRow') !== '0', band = !look || look.getAttribute('w:noHBand') !== '1';
    var t = B.h('table', { 'data-t': i, dir: bidi ? 'rtl' : 'ltr' }), tb = B.h('tbody', {}), rows = B.kids(el, 'tr'), total = grid.reduce(function (a, c) { return a + c; }, 0);
    T[i] = { el: el, cols: grid.length };
    if (total) { t.style.width = total + 'pt'; var cg = B.h('colgroup', {}); grid.forEach(function (g) { cg.appendChild(B.h('col', { style: 'width:' + g + 'pt' })); }); t.appendChild(cg); }
    var jc = pr && B.kid(pr, 'jc'); if (jc && jc.getAttribute('w:val') === 'center') t.style.margin = '0 auto';
    var open = {};  // grid column -> cell element that is merged downwards
    rows.forEach(function (tr, ri) {
      var trPr = B.kid(tr, 'trPr'), ti = id(), hr = B.h('tr', { 'data-t': ti }), gc = trPr && B.kid(trPr, 'gridBefore') ? +B.kid(trPr, 'gridBefore').getAttribute('w:val') : 0;
      T[ti] = { el: tr };
      var hh = trPr && B.kid(trPr, 'trHeight'); if (hh) hr.style.height = B.num(hh.getAttribute('w:val'), 0) / 20 + 'pt';
      var cells = []; B.kids(tr).forEach(function (c) { if (c.localName === 'tc') cells.push(c); else if (c.localName === 'sdt' && B.kid(c, 'sdtContent')) cells = cells.concat(B.kids(B.kid(c, 'sdtContent'), 'tc')); });
      cells.forEach(function (tc, ci) {
        var tp = B.kid(tc, 'tcPr'), span = tp && B.kid(tp, 'gridSpan') ? +B.kid(tp, 'gridSpan').getAttribute('w:val') || 1 : 1, vm = tp && B.kid(tp, 'vMerge');
        if (vm && vm.getAttribute('w:val') !== 'restart' && open[gc]) { open[gc].rowSpan++; gc += span; return; }
        var ci2 = id(), td = B.h('td', { 'data-t': ci2 }); T[ci2] = { el: tc };
        if (span > 1) td.colSpan = span;
        for (var k = 0; k < span; k++) delete open[gc + k];
        if (vm) open[gc] = td;
        var cb = tblBorders(tp && B.kid(tp, 'tcBorders')), last = ri === rows.length - 1, css = '';
        var pick = function (own, edge, inside, isEdge) { return cb[own] || (isEdge ? b[edge] : b[inside]) || 'none'; };
        css += 'border-top:' + pick('top', 'top', 'insideH', ri === 0) + ';border-bottom:' + pick('bottom', 'bottom', 'insideH', last) + ';';
        var L = pick('left', 'left', 'insideV', ci === 0), Rr = pick('right', 'right', 'insideV', ci === cells.length - 1);
        css += 'border-left:' + (bidi ? Rr : L) + ';border-right:' + (bidi ? L : Rr) + ';';
        var cond = first && ri === 0 && ts.first ? ts.first : band && ts.band && (ri - (first ? 1 : 0)) % 2 === 0 ? ts.band : null;
        var bg = shade(tp && B.kid(tp, 'shd')) || (cond && cond.bg); if (bg) css += 'background-color:#' + bg + ';';
        var va = tp && B.kid(tp, 'vAlign'); if (va) css += 'vertical-align:' + ({ center: 'middle', bottom: 'bottom' }[va.getAttribute('w:val')] || 'top') + ';';
        td.setAttribute('style', css);
        blocks(tc, td, rels, { tb: { r: over(ts.r, cond && cond.r), p: ts.p } });
        hr.appendChild(td); gc += span;
      });
      tb.appendChild(hr);
    });
    t.appendChild(tb);
    return t;
  }
  function blocks(el, out, rels, ctx) {
    B.kids(el).forEach(function (c) {
      switch (c.localName) {
        case 'p': out.appendChild(para(c, rels, ctx)); break;
        case 'tbl': out.appendChild(table(c, rels, ctx)); break;
        case 'sdt': { var i = id(), d = B.h('div', { 'data-sdt': i }); X[i] = c; blocks(B.kid(c, 'sdtContent'), d, rels, ctx); out.appendChild(d); break; }
        case 'tcPr': case 'sectPr': break;
        default: out.appendChild(atom(c, 'hid', null, true));
      }
    });
  }

  /* pages laid out with frames (files made by "exact" PDF conversion): every page is drawn at its real size */
  function framePages(out, rels) {
    var page = null, pend = [], sect = [];
    function np() { page = B.h('div', { 'class': 'pg' }); sect.push(page); out.appendChild(page); }
    function put(d) { if (!page) np(); page.appendChild(d); }
    function flush() { pend.forEach(put); pend = []; }
    function size(pr) { var z = pr && B.kid(pr, 'pgSz'); sect.forEach(function (g) { g.style.width = (z ? B.num(z.getAttribute('w:w'), 11906) / 20 : 595) + 'pt'; g.style.height = (z ? B.num(z.getAttribute('w:h'), 16838) / 20 : 842) + 'pt'; }); sect = []; }
    B.kids(bodyEl).forEach(function (c) {
      if (c.localName === 'sectPr') return;
      if (c.localName !== 'p') { flush(); if (c.localName === 'tbl') put(table(c, rels, {})); else put(atom(c, 'hid', null, true)); return; }
      var pr = B.kid(c, 'pPr'), f = pr && B.kid(pr, 'framePr');
      if (f && f.getAttribute('w:hAnchor') === 'page') {
        var d = para(c, rels, { page: true }), g = function (k) { return B.num(f.getAttribute('w:' + k), 0) / 20; };
        d.setAttribute('data-abs', 'position:absolute;margin:0;left:' + g('x') + 'pt;top:' + g('y') + 'pt;width:' + g('w') + 'pt;' + (f.getAttribute('w:wrap') === 'none' ? '' : 'white-space:pre;'));
        d.className += ' frame'; dressP(d); pend.push(d); return;
      }
      var brk = pr && B.kid(pr, 'pageBreakBefore'), sp = pr && B.kid(pr, 'sectPr');
      if (brk && B.on(brk)) page = null; else if (sp) flush();
      var q = para(c, rels, { page: true }); put(q); flush();
      if (sp) { size(sp); page = null; }
    });
    flush(); size(B.kid(bodyEl, 'sectPr'));
  }

  var regions = [], framed = false;
  function sigOf(e) { return e.outerHTML.replace(/ data-lbl="[^"]*"/g, '').replace(/ class="x pic sel"/g, ' class="x pic"'); }
  function build() {
    root.innerHTML = '';
    var sp = B.kid(bodyEl, 'sectPr') || B.all(bodyEl, 'sectPr').pop(), z = sp && B.kid(sp, 'pgSz'), m = sp && B.kid(sp, 'pgMar');
    var tw = function (e, k, d) { return Math.max(0, e ? B.num(e.getAttribute('w:' + k), d) : d) / 20; };
    framed = B.all(bodyEl, 'framePr').filter(function (f) { return f.getAttribute('w:hAnchor') === 'page'; }).length > 0;
    var paper = B.h('div', { id: 'paper', 'class': framed ? 'framed' : '' });
    if (!framed) {
      paper.setAttribute('data-w', tw(z, 'w', 11906));
      paper.setAttribute('data-pad', [tw(m, 'top', 1440), tw(m, 'right', 1440), tw(m, 'bottom', 1440), tw(m, 'left', 1440)].join(' '));
    } else paper.setAttribute('data-w', tw(z, 'w', 11906));
    root.appendChild(paper);
    function hf(kind) {
      if (framed || !sp) return;
      var refs = B.kids(sp, kind + 'Reference'), r = refs.filter(function (x) { return x.getAttribute('w:type') === (B.kid(sp, 'titlePg') && B.on(B.kid(sp, 'titlePg')) ? 'first' : 'default'); })[0] || refs.filter(function (x) { return x.getAttribute('w:type') === 'default'; })[0];
      var rel = r && mainRels[r.getAttributeNS(B.REL, 'id')], d = rel && pkg.xml(rel.target);
      if (!d) return;
      var e = B.h('div', { 'class': 'region ' + kind, contenteditable: 'true', 'data-part': rel.target });
      blocks(d.documentElement, e, pkg.rels(rel.target), {}); paper.appendChild(e);
      regions.push({ part: rel.target, el: d.documentElement });
    }
    hf('header');
    var body = B.h('div', { 'class': 'region body', contenteditable: 'true', 'data-part': main, spellcheck: 'false' });
    paper.appendChild(body);
    if (framed) framePages(body, mainRels); else blocks(bodyEl, body, mainRels, { page: true });
    if (!body.firstChild) body.appendChild(B.h('div', { 'class': 'p' }, B.h('br', {})));
    regions.push({ part: main, el: bodyEl });
    hf('footer');
    regions.forEach(function (r) { r.sig = sigOf(regEl(r)); });
    Array.prototype.forEach.call(root.querySelectorAll('.p[data-p]'), function (p) { P[p.getAttribute('data-p')].sig = sigOf(p); });
    Array.prototype.forEach.call(root.querySelectorAll('table[data-t]'), function (t) { T[t.getAttribute('data-t')].sig = sigOf(t); });
    relabel();
  }
  function regEl(r) { return root.querySelector('.region[data-part="' + r.part + '"]'); }

  /* ---------------------------------------------------------------- HTML -> XML */
  var used;
  var RORDER = ['rStyle', 'rFonts', 'b', 'bCs', 'i', 'iCs', 'caps', 'smallCaps', 'strike', 'dstrike', 'outline', 'shadow', 'emboss', 'imprint', 'noProof', 'snapToGrid', 'vanish', 'webHidden', 'color', 'spacing', 'w', 'kern', 'position', 'sz', 'szCs', 'highlight', 'u', 'effect', 'bdr', 'shd', 'fitText', 'vertAlign', 'rtl', 'cs', 'em', 'lang'];
  var PORDER = ['pStyle', 'keepNext', 'keepLines', 'pageBreakBefore', 'framePr', 'widowControl', 'numPr', 'suppressLineNumbers', 'pBdr', 'shd', 'tabs', 'suppressAutoHyphens', 'kinsoku', 'wordWrap', 'overflowPunct', 'topLinePunct', 'autoSpaceDE', 'autoSpaceDN', 'bidi', 'adjustRightInd', 'snapToGrid', 'spacing', 'ind', 'contextualSpacing', 'mirrorIndents', 'suppressOverlap', 'jc', 'textDirection', 'textAlignment', 'textboxTightWrap', 'outlineLvl', 'divId', 'cnfStyle', 'rPr', 'sectPr', 'pPrChange'];
  /** Child [name] of [pr] in its schema position (created when missing). */
  function ensure(pr, name, order) {
    var e = B.kid(pr, name); if (e) return e;
    e = B.el(pr.ownerDocument, 'w:' + name);
    var at = order.indexOf(name), ref = null;
    B.kids(pr).some(function (c) { var i = order.indexOf(c.localName); if (i > at || i < 0) { ref = c; return true; } return false; });
    pr.insertBefore(e, ref); return e;
  }
  function drop(pr, name) { B.kids(pr, name).forEach(function (e) { pr.removeChild(e); }); }
  function makeRPr(d, p, text) {
    var base = p.rid && R[p.rid], pr = base && base.rPr ? d.importNode(base.rPr, true) : B.el(d, 'w:rPr'), o = base ? base.base : {};
    var diff = function (k) { return (p[k] === undefined ? '' : p[k]) !== (o[k] === undefined ? '' : o[k]); };
    var flag = function (names, v) { names.forEach(function (n) { var e = ensure(pr, n, RORDER); if (v) e.removeAttribute('w:val'); else e.setAttribute('w:val', '0'); }); };
    if (diff('b')) { if (p.b === undefined) { drop(pr, 'b'); drop(pr, 'bCs'); } else flag(['b', 'bCs'], p.b); }
    if (diff('i')) { if (p.i === undefined) { drop(pr, 'i'); drop(pr, 'iCs'); } else flag(['i', 'iCs'], p.i); }
    if (diff('s')) flag(['strike'], !!p.s);
    if (diff('u')) ensure(pr, 'u', RORDER).setAttribute('w:val', p.u ? 'single' : 'none');
    if (diff('color') && p.color) { drop(pr, 'color'); ensure(pr, 'color', RORDER).setAttribute('w:val', p.color); }
    if (diff('bg')) {
      drop(pr, 'highlight'); drop(pr, 'shd');
      if (p.bg) { var sh = ensure(pr, 'shd', RORDER); sh.setAttribute('w:val', 'clear'); sh.setAttribute('w:color', 'auto'); sh.setAttribute('w:fill', p.bg); }
    }
    if (diff('size')) ['sz', 'szCs'].forEach(function (n) { if (!p.size) drop(pr, n); else ensure(pr, n, RORDER).setAttribute('w:val', String(Math.round(p.size * 2))); });
    if (diff('font') && p.font) { drop(pr, 'rFonts'); var f = ensure(pr, 'rFonts', RORDER); ['ascii', 'hAnsi', 'cs', 'eastAsia'].forEach(function (a) { f.setAttribute('w:' + a, p.font); }); }
    if (diff('vert')) { drop(pr, 'vertAlign'); if (p.vert) ensure(pr, 'vertAlign', RORDER).setAttribute('w:val', p.vert === 'super' ? 'superscript' : 'subscript'); }
    if (text && B.AR.test(text)) { var rt = ensure(pr, 'rtl', RORDER); rt.removeAttribute('w:val'); }
    else if (text && /[A-Za-z]/.test(text)) drop(pr, 'rtl');
    return pr.firstChild ? pr : null;
  }
  function textRun(d, t, p) {
    var r = B.el(d, 'w:r'), pr = makeRPr(d, p, t); if (pr) r.appendChild(pr);
    t.replace(/\u00A0/g, function (c) { return p.rid ? c : ' '; }).split(/(\t|\n)/).forEach(function (s) {
      if (s === '\t') r.appendChild(B.el(d, 'w:tab')); else if (s === '\n') r.appendChild(B.el(d, 'w:br'));
      else if (s) { var e = B.el(d, 'w:t'); e.setAttributeNS('http://www.w3.org/XML/1998/namespace', 'xml:space', 'preserve'); e.textContent = s; r.appendChild(e); }
    });
    return r;
  }
  function outAtom(d, s) {
    var src = X[s.x]; if (!src) return null;
    var e = d.importNode(src, true);
    var w = B.num(s.el.getAttribute('data-w')), nw = s.el.getAttribute('data-nw');
    if (nw && w) {
      var k = +nw / w;
      B.all(e, 'extent').concat(B.all(e, 'ext').filter(function (x) { return x.hasAttribute('cx'); })).forEach(function (x) { x.setAttribute('cx', Math.round(+x.getAttribute('cx') * k)); x.setAttribute('cy', Math.round(+x.getAttribute('cy') * k)); });
    }
    if (s.el.hasAttribute('data-tx')) {
      var box = s.el.querySelector('.txin'), content = box && writeBlocks(box, d);
      if (content) B.all(e, 'txbxContent').forEach(function (t) { while (t.firstChild) t.removeChild(t.firstChild); content.forEach(function (c) { t.appendChild(c.cloneNode(true)); }); });
    }
    return e;
  }
  function writeP(div, d) {
    var pid = div.getAttribute && div.getAttribute('data-p'), src = pid && P[pid], again = pid && used[pid];
    if (pid) used[pid] = 1;
    if (src && src.sig === sigOf(div)) {
      var same = d.importNode(src.el, true);
      if (again) { var q = B.kid(same, 'pPr'); if (q) drop(q, 'sectPr'); B.kids(same).forEach(function (c) { if (/^bookmark/.test(c.localName)) same.removeChild(c); }); same.removeAttribute('w14:paraId'); }
      return same;
    }
    var p = B.el(d, 'w:p'), pPr = src && src.pPr ? d.importNode(src.pPr, true) : B.el(d, 'w:pPr'), at = src ? src.at : {};
    if (again) drop(pPr, 'sectPr');
    var g = function (k) { return div.getAttribute(k); }, ch = function (k) { return (g(k) || '') !== (at[k] || ''); };
    if (ch('data-st')) { drop(pPr, 'pStyle'); if (g('data-st')) ensure(pPr, 'pStyle', PORDER).setAttribute('w:val', g('data-st')); }
    if (ch('data-num')) {
      drop(pPr, 'numPr'); drop(pPr, 'ind');
      var n = g('data-num'), np = ensure(pPr, 'numPr', PORDER), a = B.el(d, 'w:ilvl'), b = B.el(d, 'w:numId');
      a.setAttribute('w:val', n ? n.split(':')[1] : '0'); b.setAttribute('w:val', n ? n.split(':')[0] : '0'); np.appendChild(a); np.appendChild(b);
      if (!n && !at['data-num']) drop(pPr, 'numPr');
    }
    if (ch('data-bidi')) { drop(pPr, 'bidi'); var bd = ensure(pPr, 'bidi', PORDER); if (g('data-bidi') !== '1') bd.setAttribute('w:val', '0'); }
    if (ch('data-before') || ch('data-after') || ch('data-line')) {
      var s = ensure(pPr, 'spacing', PORDER);
      if (g('data-before') !== null) s.setAttribute('w:before', Math.round(g('data-before') * 20));
      if (g('data-after') !== null) s.setAttribute('w:after', Math.round(g('data-after') * 20));
      if (g('data-line') !== null) { s.setAttribute('w:line', g('data-line')); s.setAttribute('w:lineRule', 'auto'); }
    }
    if (ch('data-ind')) { var ie = ensure(pPr, 'ind', PORDER); ie.removeAttribute('w:start'); ie.setAttribute('w:left', Math.round(g('data-ind') * 20)); }
    if (ch('data-jc')) { drop(pPr, 'jc'); if (g('data-jc')) ensure(pPr, 'jc', PORDER).setAttribute('w:val', g('data-jc')); }
    if (pPr.firstChild) p.appendChild(pPr);
    var link = null, lk = null;
    B.segments(div).forEach(function (s) {
      var lid = s.p.link || null, e;
      if (s.x) e = outAtom(d, s);
      else if (s.br) { e = B.el(d, 'w:r'); var pr = makeRPr(d, s.p, ''); if (pr) e.appendChild(pr); e.appendChild(B.el(d, 'w:br')); }
      else e = textRun(d, s.t, s.p);
      if (!e) return;
      if (lid && H[lid]) { if (lk !== lid) { link = d.importNode(H[lid], false); p.appendChild(link); lk = lid; } link.appendChild(e); } else { lk = null; p.appendChild(e); }
    });
    return p;
  }
  var BLK = /^(DIV|TABLE|P|UL|OL|LI|H[1-6]|BLOCKQUOTE|PRE)$/;
  function writeBlocks(el, d) {
    var out = [], stray = null;
    function endStray() { if (stray && (stray.textContent || stray.querySelector('img'))) out.push(writeP(stray, d)); stray = null; }
    for (var c = el.firstChild; c; c = c.nextSibling) {
      if (c.nodeType === 1 && BLK.test(c.tagName)) {
        endStray();
        if (c.hasAttribute('data-x')) { var a = X[c.getAttribute('data-x')]; if (a) out.push(d.importNode(a, true)); }
        else if (c.tagName === 'TABLE') out.push(writeTable(c, d));
        else if (c.hasAttribute('data-sdt')) {
          var s = d.importNode(X[c.getAttribute('data-sdt')], true), k = B.kid(s, 'sdtContent'); while (k.firstChild) k.removeChild(k.firstChild);
          var inner = writeBlocks(c, d); if (inner.length) { inner.forEach(function (x) { k.appendChild(x); }); out.push(s); }
        } else if (c.classList.contains('pg') || (Array.prototype.some.call(c.children, function (x) { return BLK.test(x.tagName) && !x.hasAttribute('data-x'); }))) out = out.concat(writeBlocks(c, d));
        else out.push(writeP(c, d));
      } else if (c.nodeType === 1 || (c.nodeType === 3 && c.data.trim())) { if (!stray) stray = B.h('div', { 'class': 'p' }); stray.appendChild(c.cloneNode(true)); }
    }
    endStray();
    return out;
  }
  function gridOf(t) {   // [{td,row,col,cs,rs}], number of columns
    var occ = [], cells = [], cols = 0;
    Array.prototype.forEach.call(t.rows, function (tr, r) {
      var c = 0; occ[r] = occ[r] || [];
      Array.prototype.forEach.call(tr.cells, function (td) {
        while (occ[r][c]) c++;
        var o = { td: td, row: r, col: c, cs: td.colSpan || 1, rs: td.rowSpan || 1 };
        for (var i = 0; i < o.rs; i++) { occ[r + i] = occ[r + i] || []; for (var j = 0; j < o.cs; j++) occ[r + i][c + j] = o; }
        c += o.cs; cells.push(o); cols = Math.max(cols, c);
      });
    });
    return { occ: occ, cells: cells, cols: cols };
  }
  var TCO = ['cnfStyle', 'tcW', 'gridSpan', 'hMerge', 'vMerge', 'tcBorders', 'shd', 'noWrap', 'tcMar', 'textDirection', 'tcFitText', 'vAlign', 'hideMark'];
  function writeTable(t, d) {
    var src = T[t.getAttribute('data-t')]; if (src && src.sig === sigOf(t) && !used['t' + t.getAttribute('data-t')]) { used['t' + t.getAttribute('data-t')] = 1; return d.importNode(src.el, true); }
    var e = B.el(d, 'w:tbl'), g = gridOf(t), pr = src && B.kid(src.el, 'tblPr'), old = src ? B.kids(B.kid(src.el, 'tblGrid'), 'gridCol').map(function (c) { return B.num(c.getAttribute('w:w'), 0); }) : [];
    e.appendChild(pr ? d.importNode(pr, true) : B.frag(d, '<w:tblPr>' + (t.dir === 'rtl' ? '<w:bidiVisual/>' : '') + '<w:tblW w:w="0" w:type="auto"/><w:tblBorders>' + ['top', 'left', 'bottom', 'right', 'insideH', 'insideV'].map(function (k) { return '<w:' + k + ' w:val="single" w:sz="4" w:space="0" w:color="auto"/>'; }).join('') + '</w:tblBorders></w:tblPr>'));
    var colEls = t.querySelectorAll('colgroup col'), w = [];
    for (var i = 0; i < g.cols; i++) w.push(Math.round((colEls[i] ? parseFloat(colEls[i].style.width) || 0 : 0) * 20));
    var changed = g.cols !== old.length || !src;
    if (!changed) w = old;
    var ge = B.el(d, 'w:tblGrid'); w.forEach(function (x) { var c = B.el(d, 'w:gridCol'); c.setAttribute('w:w', x || 1000); ge.appendChild(c); }); e.appendChild(ge);
    Array.prototype.forEach.call(t.rows, function (tr, r) {
      var so = T[tr.getAttribute('data-t')], re = B.el(d, 'w:tr'), tp = so && B.kid(so.el, 'trPr'); if (tp) re.appendChild(d.importNode(tp, true));
      var c = 0;
      while (c < g.cols) {
        var o = g.occ[r] && g.occ[r][c]; if (!o) { c++; continue; }
        var cont = o.row !== r, sc = T[o.td.getAttribute('data-t')], te = B.el(d, 'w:tc'), cp = sc && B.kid(sc.el, 'tcPr') ? d.importNode(B.kid(sc.el, 'tcPr'), true) : B.el(d, 'w:tcPr');
        if (changed || !B.kid(cp, 'tcW')) { var sum = 0; for (var j = 0; j < o.cs; j++) sum += w[c + j] || 1000; var tw = ensure(cp, 'tcW', TCO); tw.setAttribute('w:w', sum); tw.setAttribute('w:type', 'dxa'); }
        drop(cp, 'gridSpan'); if (o.cs > 1) ensure(cp, 'gridSpan', TCO).setAttribute('w:val', o.cs);
        drop(cp, 'vMerge'); if (o.rs > 1) { var vm = ensure(cp, 'vMerge', TCO); if (!cont) vm.setAttribute('w:val', 'restart'); }
        var bg = o.td.getAttribute('data-bg'); if (bg !== null) { drop(cp, 'shd'); if (bg) { var sh = ensure(cp, 'shd', TCO); sh.setAttribute('w:val', 'clear'); sh.setAttribute('w:color', 'auto'); sh.setAttribute('w:fill', bg); } }
        te.appendChild(cp);
        var inner = cont ? [] : writeBlocks(o.td, d); inner.forEach(function (x) { te.appendChild(x); });
        if (!inner.length || inner[inner.length - 1].localName !== 'p') te.appendChild(B.el(d, 'w:p'));
        re.appendChild(te); c = o.col + o.cs;
      }
      if (B.kid(re, 'tc')) e.appendChild(re);
    });
    return e;
  }
  /** A half-deleted field (its start without its end) would damage the file: drop the leftovers. */
  function fixFields(el) {
    var open = [], bad = [];
    B.all(el, 'fldChar').forEach(function (f) {
      var t = f.getAttribute('w:fldCharType');
      if (t === 'begin') open.push([f]); else if (!open.length) bad.push(f);
      else if (t === 'separate') open[open.length - 1].push(f); else open.pop();
    });
    open.forEach(function (o) { bad = bad.concat(o); });
    bad.forEach(function (f) { var r = f.parentNode; if (r && r.parentNode) r.parentNode.removeChild(r); });
    if (open.length) B.all(el, 'instrText').forEach(function (f) { /* text of a removed field */
      var prev = f.parentNode; while (prev && !(prev.previousSibling && B.all(prev.previousSibling, 'fldChar').length)) prev = prev.previousSibling;
      if (!prev) { var r = f.parentNode; r.parentNode.removeChild(r); } });
  }
  function collect() {
    regions.forEach(function (r) {
      var e = regEl(r); if (!e) return;
      if (sigOf(e) === r.sig) { delete pkg.text[r.part]; return; }
      used = {};
      var d = pkg.xml(r.part), host = r.part === main ? B.kid(d.documentElement, 'body') : d.documentElement, copy = d.cloneNode(true);
      var h2 = r.part === main ? B.kid(copy.documentElement, 'body') : copy.documentElement, sect = r.part === main ? B.kids(h2, 'sectPr').pop() : null;
      var list = writeBlocks(e, copy);
      // the section mark belongs to the last paragraph it was split into
      while (h2.firstChild) h2.removeChild(h2.firstChild);
      list.forEach(function (x) { h2.appendChild(x); });
      if (!B.kid(h2, 'p') && !B.kid(h2, 'tbl')) h2.appendChild(B.el(copy, 'w:p'));
      if (sect) h2.appendChild(sect);
      fixFields(h2);
      pkg.text[r.part] = B.ser(copy); host = null;
    });
  }

  /* ---------------------------------------------------------------- undo: snapshots of the page's HTML */
  var hist = [], hp = -1, timer = null;
  function caret() {
    var s = getSelection(); if (!s.rangeCount || !root.contains(s.anchorNode)) return null;
    var path = function (n, o) { var a = [o]; while (n && n !== root) { a.unshift(Array.prototype.indexOf.call(n.parentNode.childNodes, n)); n = n.parentNode; } return a; };
    return [path(s.anchorNode, s.anchorOffset), path(s.focusNode, s.focusOffset)];
  }
  function toCaret(c) {
    if (!c) return;
    try {
      var go = function (a) { var n = root; for (var i = 0; i < a.length - 1; i++) n = n.childNodes[a[i]]; return [n, a[a.length - 1]]; };
      var a = go(c[0]), b = go(c[1]), h = (a[0].nodeType === 1 ? a[0] : a[0].parentNode).closest('[contenteditable=true]'); if (h) h.focus();
      getSelection().setBaseAndExtent(a[0], a[1], b[0], b[1]);
    } catch (e) { /* the place is gone */ }
  }
  function snap() {
    clearTimeout(timer); timer = null;
    var h = root.innerHTML;
    if (hp >= 0 && hist[hp][0] === h) return;
    hist.length = hp + 1; hist.push([h, caret()]); if (hist.length > 60) hist.shift(); hp = hist.length - 1;
    // very large documents: keep fewer steps so the phone's memory is not used up
    var size = 0; for (var i = hist.length - 1; i >= 0; i--) { size += hist[i][0].length; if (size > 4e7 && i > 0) { hist.splice(0, i); hp = hist.length - 1; break; } }
    B.setDirty(hist[hp][0] !== clean);
  }
  var clean = '';
  function touched() { B.setDirty(true); clearTimeout(timer); timer = setTimeout(function () { relabel(); snap(); }, 350); }
  function step(d) {
    if (timer) snap();
    if (hp + d < 0 || hp + d >= hist.length) { B.toast(B.t(d < 0 ? 'لا يوجد ما يتم التراجع عنه' : 'لا يوجد ما تتم إعادته')); return; }
    hp += d; root.innerHTML = hist[hp][0]; toCaret(hist[hp][1]); selPic = null; bar(); B.setDirty(hist[hp][0] !== clean);
  }

  /* ---------------------------------------------------------------- commands */
  function each(fn) {
    var b = B.selBlocks(); if (!b.length) { B.toast(B.t('ضع المؤشر داخل النص أولاً')); return; }
    b.forEach(function (p) { fn(p); dressP(p, P[p.getAttribute('data-p')] && P[p.getAttribute('data-p')].tb); }); touched(); state();
  }
  function isBidi(p) { return getComputedStyle(p).direction === 'rtl'; }
  function align(side) { each(function (p) { var r = isBidi(p); p.setAttribute('data-jc', side === 'center' ? 'center' : side === 'justify' ? 'both' : (side === 'right') === r ? 'left' : 'right'); }); }
  function list(kind) {
    var b = B.selBlocks(); if (!b.length) return each(function () {});
    var fmt = function (p) { var q = (p.getAttribute('data-num') || '').split(':'), L = q[0] && level(q[0], +q[1] || 0); return L ? (L.fmt === 'bullet' ? 'ul' : 'ol') : null; };
    if (b.every(function (p) { return fmt(p) === kind; })) return each(function (p) { p.removeAttribute('data-num'); });
    var prev = b[0].previousElementSibling, n = prev && prev.classList.contains('p') && fmt(prev) === kind ? prev.getAttribute('data-num').split(':')[0] : listNum(kind);
    each(function (p) { p.setAttribute('data-num', n + ':' + ((p.getAttribute('data-num') || ':0').split(':')[1] || 0)); });
  }
  function indent(d) {
    each(function (p) {
      var n = p.getAttribute('data-num');
      if (n) { var q = n.split(':'); p.setAttribute('data-num', q[0] + ':' + Math.max(0, Math.min(8, (+q[1] || 0) + d))); }
      else { var cs = getComputedStyle(p), cur = parseFloat(isBidi(p) ? cs.marginRight : cs.marginLeft) * 0.75; p.setAttribute('data-ind', Math.max(0, Math.round(cur / 36) * 36 + d * 36)); }
    });
  }
  function setStyle(s) {
    each(function (p) {
      var i = s ? styleFor(s) : dfltP; if (i) p.setAttribute('data-st', i); else p.removeAttribute('data-st');
      Array.prototype.forEach.call(p.querySelectorAll('span[data-r]'), function (r) { if (s) { r.style.fontSize = ''; r.style.fontWeight = ''; } });
    });
  }
  function curCell() { var s = getSelection(), n = s.anchorNode; n = n && (n.nodeType === 1 ? n : n.parentNode); var td = n && n.closest('td'); return td && root.contains(td) ? td : null; }
  function emptyP(like) { var d = B.h('div', { 'class': 'p' }, B.h('br', {})); if (like && like.classList.contains('p')) { d.setAttribute('style', like.getAttribute('style') || ''); ['data-bidi', 'data-jc'].forEach(function (a) { if (like.hasAttribute(a)) d.setAttribute(a, like.getAttribute(a)); }); } else dressP(d); return d; }
  function caretIn(e) { var r = document.createRange(); r.setStart(e, 0); r.collapse(true); var s = getSelection(); s.removeAllRanges(); s.addRange(r); }
  function insertTable(rows, cols) {
    rows = Math.max(1, Math.min(200, +rows || 3)); cols = Math.max(1, Math.min(30, +cols || 3));
    var b = B.selBlocks(), at = b[b.length - 1] || root.querySelector('.body').lastElementChild, like = at && at.classList.contains('p') ? at : null, rtl = like ? isBidi(like) : B.lang === 'ar';
    var host = at.closest('td,.region'), wpt = Math.max(120, host.clientWidth * 0.75 - (host.tagName === 'TD' ? 8 : 0));
    if (host.classList.contains('body')) { var pd = (B.$('paper').getAttribute('data-pad') || '0 72 0 72').split(' '); wpt = (+B.$('paper').getAttribute('data-w') || 595) - pd[1] - pd[3]; }
    var t = B.h('table', { dir: rtl ? 'rtl' : 'ltr', 'class': 'new', style: 'width:' + wpt + 'pt' }), cg = B.h('colgroup', {}), tb = B.h('tbody', {});
    for (var c = 0; c < cols; c++) cg.appendChild(B.h('col', { style: 'width:' + wpt / cols + 'pt' }));
    for (var r = 0; r < rows; r++) { var tr = B.h('tr', {}); for (c = 0; c < cols; c++) { var p = emptyP(null); p.setAttribute('data-bidi', rtl ? '1' : '0'); dressP(p); tr.appendChild(B.h('td', { style: LINE }, p)); } tb.appendChild(tr); }
    t.appendChild(cg); t.appendChild(tb);
    at.parentNode.insertBefore(t, at.nextSibling);
    if (!t.nextElementSibling) t.parentNode.appendChild(emptyP(like));
    caretIn(t.querySelector('.p')); touched(); state();
  }
  var LINE = 'border:0.5pt solid #000000;';
  function newCell(td) { var n = B.h('td', { style: td.getAttribute('style') || LINE }); if (td.hasAttribute('data-t')) n.setAttribute('data-t', td.getAttribute('data-t')); if (td.hasAttribute('data-bg')) n.setAttribute('data-bg', td.getAttribute('data-bg')); n.appendChild(emptyP(td.querySelector('.p'))); return n; }
  function rowOp(del) {
    var td = curCell(); if (!td) return B.toast(B.t('ضع المؤشر داخل جدول أولاً'));
    var t = td.closest('table'), g = gridOf(t), me = g.cells.filter(function (c) { return c.td === td; })[0], r = me.row + (del ? 0 : me.rs - 1);
    if (del) {
      if (t.rows.length === 1) return tableDel();
      g.cells.forEach(function (c) {
        if (c.row < r && c.row + c.rs > r) c.td.rowSpan--;
        else if (c.row === r && c.rs > 1) { c.td.rowSpan--; var next = t.rows[r + 1], ref = null; g.cells.forEach(function (x) { if (x.row === r + 1 && x.col > c.col && !ref) ref = x.td; }); next.insertBefore(c.td, ref); }
      });
      t.rows[r].parentNode.removeChild(t.rows[r]);
      caretIn((t.rows[Math.min(r, t.rows.length - 1)].querySelector('.p')) || t.querySelector('.p'));
    } else {
      var src = t.rows[r], tr = B.h('tr', { style: src.getAttribute('style') }); if (src.hasAttribute('data-t')) tr.setAttribute('data-t', src.getAttribute('data-t'));
      for (var c = 0; c < g.cols;) { var o = g.occ[r][c]; if (!o) { c++; continue; } if (o.row + o.rs - 1 > r) o.td.rowSpan++; else { var n = newCell(o.td); if (o.cs > 1) n.colSpan = o.cs; tr.appendChild(n); } c = o.col + o.cs; }
      src.parentNode.insertBefore(tr, src.nextSibling); if (tr.querySelector('.p')) caretIn(tr.querySelector('.p'));
    }
    touched();
  }
  function colOp(del) {
    var td = curCell(); if (!td) return B.toast(B.t('ضع المؤشر داخل جدول أولاً'));
    var t = td.closest('table'), g = gridOf(t), me = g.cells.filter(function (c) { return c.td === td; })[0], c = me.col + (del ? 0 : me.cs - 1), cols = t.querySelectorAll('colgroup col');
    if (del && g.cols === 1) return tableDel();
    for (var r = 0; r < t.rows.length; r++) {
      var o = g.occ[r][c]; if (!o || o.row !== r) continue;
      if (del) { if (o.cs > 1) o.td.colSpan--; else o.td.parentNode.removeChild(o.td); }
      else if (o.col + o.cs - 1 > c) o.td.colSpan++;
      else { var n = newCell(o.td); if (o.rs > 1) n.rowSpan = o.rs; o.td.parentNode.insertBefore(n, o.td.nextSibling); }
    }
    if (cols.length) {   // the table keeps its width
      var w = Array.prototype.map.call(cols, function (x) { return parseFloat(x.style.width) || 40; }), sum = w.reduce(function (a, b) { return a + b; }, 0);
      if (del) { w.splice(c, 1); cols[c].parentNode.removeChild(cols[c]); } else { w.splice(c + 1, 0, w[c]); cols[c].parentNode.insertBefore(B.h('col', {}), cols[c].nextSibling); }
      var s2 = w.reduce(function (a, b) { return a + b; }, 0); Array.prototype.forEach.call(t.querySelectorAll('colgroup col'), function (x, i) { x.style.width = w[i] * sum / s2 + 'pt'; });
    }
    if (del) caretIn(t.querySelector('.p'));
    touched();
  }
  function tableDel() { var td = curCell(); if (!td) return B.toast(B.t('ضع المؤشر داخل جدول أولاً')); var t = td.closest('table'), p = emptyP(null); t.parentNode.insertBefore(p, t); t.parentNode.removeChild(t); caretIn(p); touched(); state(); }
  function insertImage() {
    B.pickImage(function (url, w, h) {
      var b = B.selBlocks(), at = b[b.length - 1] || root.querySelector('.body > .p:last-of-type') || root.querySelector('.body .p'), part = at.closest('.region').getAttribute('data-part');
      var name = pkg.addMedia(dir, url), rid = pkg.addRel(part, 'image', name.slice(dir.length + 1)), k = Math.min(1, 430 / (w * 0.75), 600 / (h * 0.75)), cx = Math.round(w * 9525 * k), cy = Math.round(h * 9525 * k), n = 9000 + (++seq);
      var r = B.frag(doc, '<w:r><w:drawing><wp:inline distT="0" distB="0" distL="0" distR="0"><wp:extent cx="' + cx + '" cy="' + cy + '"/><wp:docPr id="' + n + '" name="Picture ' + n + '"/><wp:cNvGraphicFramePr/><a:graphic><a:graphicData uri="' + B.NS.pic + '"><pic:pic><pic:nvPicPr><pic:cNvPr id="' + n + '" name="Picture ' + n + '"/><pic:cNvPicPr/></pic:nvPicPr><pic:blipFill><a:blip r:embed="' + rid + '"/><a:stretch><a:fillRect/></a:stretch></pic:blipFill><pic:spPr><a:xfrm><a:off x="0" y="0"/><a:ext cx="' + cx + '" cy="' + cy + '"/></a:xfrm><a:prstGeom prst="rect"><a:avLst/></a:prstGeom></pic:spPr></pic:pic></a:graphicData></a:graphic></wp:inline></w:drawing></w:r>');
      var rel = {}; rel[rid] = { target: name };
      var e = drawing(r, r, rel, {}), s = getSelection();
      if (s.rangeCount && at.contains(s.anchorNode) && s.anchorNode !== at) s.getRangeAt(0).insertNode(e); else at.insertBefore(e, at.lastChild && at.lastChild.tagName === 'BR' ? at.lastChild : null);
      touched(); pickPic(e);
    });
  }
  function pageBreak() {
    var b = B.selBlocks(); if (!b.length) return each(function () {});
    var br = B.el(doc, 'w:br'); br.setAttribute('w:type', 'page');
    var p = emptyP(b[0]); p.innerHTML = ''; p.appendChild(atom(runOf(null, br), 'pgbr', B.t('فاصل صفحة')));
    var last = b[b.length - 1]; last.parentNode.insertBefore(p, last.nextSibling);
    var n = emptyP(b[0]); p.parentNode.insertBefore(n, p.nextSibling); caretIn(n); touched();
  }

  /* pictures: tap to select, then make them bigger or smaller, or delete them */
  var selPic = null;
  function pickPic(e) { if (selPic) selPic.classList.remove('sel'); selPic = e; if (e) { e.classList.add('sel'); getSelection().removeAllRanges(); } bar(); }
  function sizePic(k) {
    var im = selPic.querySelector('img'), w = B.num(selPic.getAttribute('data-nw'), B.num(selPic.getAttribute('data-w'), 200)), r = B.num(selPic.getAttribute('data-h'), 200) / B.num(selPic.getAttribute('data-w'), 200);
    w = Math.max(12, Math.min(1000, w * k)); selPic.setAttribute('data-nw', Math.round(w * 10) / 10); im.style.width = w + 'pt'; im.style.height = w * r + 'pt'; touched();
  }

  /* ---------------------------------------------------------------- toolbar */
  var tools = B.$('tools'), btns = {};
  function bar() {
    tools.innerHTML = ''; btns = {};
    var add = function (k, icon, label, fn, short) { var b = B.btn(icon, label, fn, short); btns[k] = b; tools.appendChild(b); return b; };
    if (selPic) {
      add('a', 'zoomin', 'تكبير الصورة', function () { sizePic(1.15); }, 'تكبير'); add('b', 'zoomout', 'تصغير الصورة', function () { sizePic(1 / 1.15); }, 'تصغير');
      add('c', 'trash', 'حذف الصورة', function () { var e = selPic, p = e.parentNode; pickPic(null); p.removeChild(e); if (!hasShown(p)) p.appendChild(B.h('br', {})); touched(); }, 'حذف');
      add('d', 'check', 'تم', function () { pickPic(null); }, 'تم'); return;
    }
    var ex = function (c, v) { return function () { B.exec(c, v); touched(); state(); }; };
    add('bold', 'bold', 'غامق', ex('bold')); add('italic', 'italic', 'مائل', ex('italic')); add('underline', 'underline', 'تحته خط', ex('underline')); add('strikeThrough', 'strike', 'يتوسطه خط', ex('strikeThrough'));
    add('size', 'size', 'حجم الخط', sizeMenu, '12');
    add('font', 'font', 'الخط', function () { B.pickFont(function (f) { B.exec('fontName', f); touched(); }); });
    add('color', 'color', 'لون الخط', function () { B.pickColor('لون الخط', false, function (c) { B.exec('foreColor', '#' + c); touched(); }); });
    add('hl', 'hilite', 'لون التظليل', function () { B.pickColor('لون التظليل', true, function (c) { B.exec('hiliteColor', c ? '#' + c : 'transparent'); touched(); }); });
    tools.appendChild(B.sep());
    add('right', 'aright', 'محاذاة لليمين', function () { align('right'); }); add('center', 'acenter', 'توسيط', function () { align('center'); }); add('left', 'aleft', 'محاذاة لليسار', function () { align('left'); }); add('justify', 'ajust', 'ضبط', function () { align('justify'); });
    add('dir', 'rtl', 'اتجاه الفقرة: يمين / يسار', function () { each(function (p) { var r = isBidi(p); p.setAttribute('data-bidi', r ? '0' : '1'); }); });
    tools.appendChild(B.sep());
    add('style', 'heading', 'نمط الفقرة', function () {
      B.menu('نمط الفقرة', [[null, 'نص عادي', function () { setStyle(null); }], [null, 'عنوان المستند', function () { setStyle('title'); }, false, 'font-size:22px;font-weight:bold'], [null, 'عنوان 1', function () { setStyle(1); }, false, 'font-size:20px;font-weight:bold'], [null, 'عنوان 2', function () { setStyle(2); }, false, 'font-size:18px;font-weight:bold'], [null, 'عنوان 3', function () { setStyle(3); }, false, 'font-size:16px;font-weight:bold']]);
    });
    add('ul', 'ul', 'قائمة نقطية', function () { list('ul'); }); add('ol', 'ol', 'قائمة مرقمة', function () { list('ol'); });
    add('in', 'indent', 'زيادة المسافة البادئة', function () { indent(1); }); add('out', 'outdent', 'إنقاص المسافة البادئة', function () { indent(-1); });
    add('sp', 'spacing', 'تباعد الأسطر', function () { B.menu('تباعد الأسطر', [1, 1.15, 1.5, 2, 2.5, 3].map(function (v) { return [null, String(v), function () { each(function (p) { p.setAttribute('data-line', Math.round(v * 240)); }); }, true]; })); });
    tools.appendChild(B.sep());
    add('img', 'image', 'إدراج صورة', insertImage);
    add('tbl', 'table', 'إدراج جدول', function () { B.ask('إدراج جدول', [{ label: 'عدد الصفوف', type: 'number', value: 3 }, { label: 'عدد الأعمدة', type: 'number', value: 3 }], insertTable); });
    add('pb', 'pagebreak', 'فاصل صفحة', pageBreak);
    var tg = B.h('span', { id: 'tblbtns' }); tools.appendChild(tg);
    [['row', 'إضافة صف تحته', function () { rowOp(false); }], ['col', 'إضافة عمود', function () { colOp(false); }], ['rowdel', 'حذف الصف', function () { rowOp(true); }], ['coldel', 'حذف العمود', function () { colOp(true); }], ['tabledel', 'حذف الجدول', tableDel],
      ['fill', 'لون الخلية', function () { B.pickColor('لون الخلية', true, function (c) { var td = curCell(); if (td) { td.setAttribute('data-bg', c || ''); td.style.backgroundColor = c ? '#' + c : ''; touched(); } }); }]].forEach(function (x) { tg.appendChild(B.btn(x[0], x[1], x[2])); });
    tools.appendChild(B.sep());
    add('zi', 'zoomin', 'تكبير العرض', function () { zoom(Z * 1.15); }); add('zo', 'zoomout', 'تصغير العرض', function () { zoom(Z / 1.15); });
    if (!framed) add('view', flow ? 'page' : 'phone', 'عرض الصفحة / عرض الجوال', function () { flow = !flow; layout(); bar(); });
    state();
  }
  function sizeMenu() {
    B.menu('حجم الخط', [8, 9, 10, 11, 12, 14, 16, 18, 20, 22, 24, 28, 32, 36, 48, 60, 72].map(function (v) { return [null, String(v), function () { B.setSize(v); touched(); state(); }, true]; })
      .concat([['edit', 'حجم آخر', function () { B.ask('حجم الخط', [{ label: 'الحجم بالنقاط', type: 'number', value: B.curSize() }], function (v) { v = parseFloat(v); if (v >= 1 && v <= 400) { B.setSize(v); touched(); state(); } }); }]]));
  }
  function state() {
    if (selPic || !btns.bold) return;
    ['bold', 'italic', 'underline', 'strikeThrough'].forEach(function (c) { var on = false; try { on = document.queryCommandState(c); } catch (e) { /* none */ } btns[c].classList.toggle('on', on); });
    btns.size.querySelector('span').textContent = B.curSize();
    var b = B.selBlocks()[0], al = b && getComputedStyle(b).textAlign;
    ['right', 'center', 'left', 'justify'].forEach(function (k) { btns[k].classList.toggle('on', al === k); });
    btns.dir.classList.toggle('on', !!b && isBidi(b));
    B.$('tblbtns').className = curCell() ? 'on' : '';
  }

  /* view: real page width, or text that fits the phone's screen */
  var Z = 1, flow = false;
  function layout() {
    var pap = B.$('paper'), w = +pap.getAttribute('data-w'), pad = pap.getAttribute('data-pad'), avail = B.$('view').clientWidth;
    pap.classList.toggle('flow', flow);
    if (flow) { pap.style.width = ''; pap.style.padding = '14px'; zoom(1); }
    else { if (!framed) { pap.style.width = w + 'pt'; pap.style.padding = pad.split(' ').map(function (x) { return x + 'pt'; }).join(' '); } zoom(Math.min(B.info.desktop ? 1.15 : 1, (avail - 12) / (w * 4 / 3))); }
  }
  function zoom(z) { Z = Math.max(0.25, Math.min(4, z)); root.style.zoom = Z; }

  function start() {
    document.execCommand('defaultParagraphSeparator', false, 'div');
    build();
    flow = !framed && B.$('view').clientWidth < 600;
    layout(); bar(); snap(); clean = root.innerHTML; hist[0][0] = clean; B.setDirty(false);
    root.addEventListener('input', function (e) {
      if (e.inputType === 'insertParagraph') {   // after a heading comes normal text
        var b = B.selBlocks()[0], pr = b && b.previousElementSibling;
        if (b && b.textContent === '' && b.getAttribute('data-st') && /^(heading|title)/i.test((S[b.getAttribute('data-st')] || {}).name || '') && pr && pr.getAttribute('data-st') === b.getAttribute('data-st')) { if (dfltP) b.setAttribute('data-st', dfltP); else b.removeAttribute('data-st'); dressP(b); }
      }
      if (e.inputType !== 'insertParagraph' && /^insert/.test(e.inputType || '')) {   // a line that starts in Arabic runs from the right
        var q = B.selBlocks()[0]; if (q && q.textContent.trim().length <= 2 && B.isRtl(q.textContent) && !isBidi(q)) { q.setAttribute('data-bidi', '1'); dressP(q); }
      }
      touched();
    });
    root.addEventListener('paste', B.plainPaste);
    root.addEventListener('drop', function (e) { e.preventDefault(); });
    root.addEventListener('click', function (e) {
      var pic = e.target.closest && e.target.closest('.pic');
      if (pic && !pic.classList.contains('behind')) { pickPic(pic); e.preventDefault(); } else if (selPic) pickPic(null);
      // the empty part of the page below the text: go on writing at the end
      var ps = pic ? [] : root.querySelectorAll('.region.body > .p'), end = ps[ps.length - 1];
      if (end && !e.target.closest('.p,table,.header,.footer') && e.clientY > end.getBoundingClientRect().bottom && getSelection().isCollapsed) {
        end.parentNode.focus();
        var at = document.createRange(); at.selectNodeContents(end); at.collapse(false);
        var s = getSelection(); s.removeAllRanges(); s.addRange(at);
      }
    });
    root.addEventListener('keydown', function (e) {
      if (e.keyCode === 9) { e.preventDefault(); var td = curCell(); if (td) { var all = Array.prototype.slice.call(td.closest('table').querySelectorAll('td')), n = all[all.indexOf(td) + (e.shiftKey ? -1 : 1)]; if (n) caretIn(n.querySelector('.p') || n); else if (!e.shiftKey) rowOp(false); } else { document.execCommand('insertText', false, '\t'); } }
    });
    document.addEventListener('selectionchange', function () { clearTimeout(state.t); state.t = setTimeout(state, 80); });
    var pinch = 0, z0 = 1, view = B.$('view');
    var dist = function (t) { return Math.hypot(t[0].clientX - t[1].clientX, t[0].clientY - t[1].clientY); };
    view.addEventListener('touchstart', function (e) { if (e.touches.length === 2) { pinch = dist(e.touches); z0 = Z; } });
    view.addEventListener('touchmove', function (e) { if (pinch && e.touches.length === 2) { e.preventDefault(); zoom(z0 * dist(e.touches) / pinch); } }, { passive: false });
    view.addEventListener('touchend', function () { pinch = 0; });
    view.addEventListener('wheel', function (e) { if (e.ctrlKey) { e.preventDefault(); zoom(Z * (e.deltaY < 0 ? 1.1 : 1 / 1.1)); } }, { passive: false });
  }
  function saved() { clean = root.innerHTML; }
  return {
    start: start, collect: function () { collect(); saved(); }, commit: function () { if (selPic) pickPic(null); if (timer) { relabel(); snap(); } },
    undo: function () { step(-1); }, redo: function () { step(1); }, back: function () { if (selPic) { pickPic(null); return true; } return false; },
    find: B.findText,
    replaceAll: function (f, r) { var n = 0; Array.prototype.forEach.call(root.querySelectorAll('.p'), function (p) { n += B.replaceIn(p, f, r); }); if (n) touched(); return n; }
  };
};
