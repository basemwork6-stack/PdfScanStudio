/* Spreadsheet editor. The workbook is a set of plain objects that are copied when they change, so undo is a
 * list of earlier states. Rows that were not touched are written back with the very text they came with. */
'use strict';
B.xlsx = function () {
  var pkg = B.pkg, FX = B.fx, addr = FX.addr, MAXR = 1048576, MAXC = 16384;
  var wbPart = 'xl/workbook.xml';
  B.kids((pkg.xml('_rels/.rels') || {}).documentElement, 'Relationship').forEach(function (r) { if (/\/officeDocument$/.test(r.getAttribute('Type'))) wbPart = r.getAttribute('Target').replace(/^\//, ''); });
  var dir = wbPart.slice(0, wbPart.lastIndexOf('/')), BASE = {};
  /** The part as it came in the file, whatever was saved since. */
  function base(n) { if (!(n in BASE)) BASE[n] = pkg.read(n); return BASE[n]; }
  var wbText = base(wbPart), wbRels = pkg.rels(wbPart), wbDoc = B.parse(wbText);
  function relPart(type, d) { for (var k in wbRels) if (wbRels[k].type === type) return wbRels[k].target; return d; }

  /* ---------------------------------------------------------------- styles */
  var stPart = relPart('styles', null), SD, theme = B.theme(relPart('theme', dir + '/theme/theme1.xml')), stDirty = false;
  if (!stPart || !base(stPart)) {
    stPart = dir + '/styles.xml';
    SD = B.parse('<styleSheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main"><fonts count="1"><font><sz val="11"/><name val="Calibri"/></font></fonts><fills count="2"><fill><patternFill patternType="none"/></fill><fill><patternFill patternType="gray125"/></fill></fills><borders count="1"><border><left/><right/><top/><bottom/><diagonal/></border></borders><cellStyleXfs count="1"><xf numFmtId="0" fontId="0" fillId="0" borderId="0"/></cellStyleXfs><cellXfs count="1"><xf numFmtId="0" fontId="0" fillId="0" borderId="0" xfId="0"/></cellXfs></styleSheet>');
    pkg.setType(stPart, 'application/vnd.openxmlformats-officedocument.spreadsheetml.styles+xml'); pkg.addRel(wbPart, 'styles', 'styles.xml'); stDirty = true;
  } else SD = B.parse(base(stPart));
  var sr = SD.documentElement, SNS = sr.namespaceURI, SPX = sr.prefix ? sr.prefix + ':' : '';
  function sel_(name) { return SD.createElementNS(SNS, SPX + name); }
  function group(n) { return B.kid(sr, n); }
  var fonts = B.kids(group('fonts')), fills = B.kids(group('fills')), borders = B.kids(group('borders')), xfs = B.kids(group('cellXfs')), fmts = {};
  B.kids(group('numFmts')).forEach(function (f) { fmts[f.getAttribute('numFmtId')] = f.getAttribute('formatCode'); });
  var IDX = '000000 FFFFFF FF0000 00FF00 0000FF FFFF00 FF00FF 00FFFF 000000 FFFFFF FF0000 00FF00 0000FF FFFF00 FF00FF 00FFFF 800000 008000 000080 808000 800080 008080 C0C0C0 808080 9999FF 993366 FFFFCC CCFFFF 660066 FF8080 0066CC CCCCFF 000080 FF00FF FFFF00 00FFFF 800080 800000 008080 0000FF 00CCFF CCFFFF CCFFCC FFFF99 99CCFF FF99CC CC99FF FFCC99 3366FF 33CCCC 99CC00 FFCC00 FF9900 FF6600 666699 969696 003366 339966 003300 333300 993300 993366 333399 333333'.split(' ');
  var TH = ['lt1', 'dk1', 'lt2', 'dk2', 'accent1', 'accent2', 'accent3', 'accent4', 'accent5', 'accent6', 'hlink', 'folHlink'];
  function clr(e) {
    if (!e) return null; var v = e.getAttribute('rgb'), c = null, t = B.num(e.getAttribute('tint'), 0);
    if (v) c = v.slice(-6).toUpperCase(); else if (e.hasAttribute('theme')) c = theme[TH[+e.getAttribute('theme')]] || '000000'; else if (e.hasAttribute('indexed')) c = IDX[+e.getAttribute('indexed')] || null;
    return c && t ? (t > 0 ? B.mix(c, 255, t) : B.mix(c, 0, -t)) : c;
  }
  var looks = {};
  function edge(e) { if (!e) return null; var s = e.getAttribute('style'); if (!s || s === 'none') return null; return ({ medium: '2px solid', thick: '3px solid', double: '3px double', dashed: '1px dashed', dotted: '1px dotted', hair: '1px dotted', mediumDashed: '2px dashed' }[s] || '1px solid') + ' #' + (clr(B.kid(e, 'color')) || '000000'); }
  /** What a style index looks like. */
  function look(s) {
    if (looks[s]) return looks[s];
    var x = xfs[s] || xfs[0], f = fonts[+x.getAttribute('fontId')] || fonts[0], fl = B.kid(fills[+x.getAttribute('fillId')], 'patternFill'), b = borders[+x.getAttribute('borderId')], al = B.kid(x, 'alignment'), o = {};
    var g = function (n) { return B.kid(f, n); }, a = function (n) { return al && al.getAttribute(n); };
    o.b = !!g('b') && B.on(g('b'), 'val'); o.i = !!g('i') && B.on(g('i'), 'val'); o.u = !!g('u') && g('u').getAttribute('val') !== 'none'; o.st = !!g('strike') && B.on(g('strike'), 'val');
    o.sz = g('sz') ? B.num(g('sz').getAttribute('val'), 11) : 11; o.name = g('name') ? g('name').getAttribute('val') : 'Calibri'; o.color = clr(g('color'));
    if (fl && fl.getAttribute('patternType') === 'solid') o.fill = clr(B.kid(fl, 'fgColor')) || 'FFFFFF';
    else if (fl && !/^(none|)$/.test(fl.getAttribute('patternType') || '')) o.fill = clr(B.kid(fl, 'bgColor')) && B.mix(clr(B.kid(fl, 'bgColor')), 128, 0.25);
    ['left', 'right', 'top', 'bottom'].forEach(function (k) { o[k] = b && edge(B.kid(b, k) || B.kid(b, k === 'left' ? 'start' : k === 'right' ? 'end' : '-')); });
    o.h = a('horizontal') || 'general'; o.v = a('vertical') || 'bottom'; o.wrap = !!al && (a('wrapText') === '1' || a('wrapText') === 'true'); o.ind = B.num(a('indent'), 0); o.rot = B.num(a('textRotation'), 0); o.ro = a('readingOrder');
    var id = +x.getAttribute('numFmtId') || 0; o.fmt = fmts[id] !== undefined ? fmts[id] : id;
    return (looks[s] = o);
  }
  var made = {};
  function setEl(p, n, attrs, order) {
    var e = B.kid(p, n); if (attrs === null) { if (e) p.removeChild(e); return; }
    if (!e) { e = sel_(n); var i = order.indexOf(n), ref = null; B.kids(p).forEach(function (c) { if (!ref && order.indexOf(c.localName) > i) ref = c; }); p.insertBefore(e, ref); }
    while (e.attributes.length) e.removeAttribute(e.attributes[0].name);
    for (var k in attrs) e.setAttribute(k, attrs[k]);
  }
  function add(g, list, e) {
    var x = new XMLSerializer().serializeToString(e); for (var i = 0; i < list.length; i++) if ((list[i]._x || (list[i]._x = new XMLSerializer().serializeToString(list[i]))) === x) return i;
    var p = group(g); p.appendChild(e); list.push(e); p.setAttribute('count', list.length); return list.length - 1;
  }
  var FO = ['b', 'i', 'strike', 'condense', 'extend', 'outline', 'shadow', 'u', 'vertAlign', 'sz', 'color', 'name', 'family', 'charset', 'scheme'];
  /** Style index that is [s] with some changes: b i u st sz color name fill h v wrap fmt border. */
  function derive(s, ch) {
    s = s || 0; var key = s + JSON.stringify(ch); if (made[key] !== undefined) return made[key];
    var x = (xfs[s] || xfs[0]).cloneNode(true), has = function () { return Array.prototype.some.call(arguments, function (k) { return ch[k] !== undefined; }); };
    if (has('b', 'i', 'u', 'st', 'sz', 'color', 'name')) {
      var f = (fonts[+x.getAttribute('fontId')] || fonts[0]).cloneNode(true);
      if (has('b')) setEl(f, 'b', ch.b ? {} : null, FO); if (has('i')) setEl(f, 'i', ch.i ? {} : null, FO); if (has('u')) setEl(f, 'u', ch.u ? {} : null, FO); if (has('st')) setEl(f, 'strike', ch.st ? {} : null, FO);
      if (has('sz')) setEl(f, 'sz', { val: ch.sz }, FO); if (has('color')) setEl(f, 'color', ch.color ? { rgb: 'FF' + ch.color } : null, FO); if (has('name')) { setEl(f, 'name', { val: ch.name }, FO); setEl(f, 'scheme', null, FO); }
      x.setAttribute('fontId', add('fonts', fonts, f)); x.setAttribute('applyFont', '1');
    }
    if (has('fill')) {
      var fi = 0; if (ch.fill) { var fl = sel_('fill'), p = sel_('patternFill'), c = sel_('fgColor'), c2 = sel_('bgColor'); p.setAttribute('patternType', 'solid'); c.setAttribute('rgb', 'FF' + ch.fill); c2.setAttribute('indexed', '64'); p.appendChild(c); p.appendChild(c2); fl.appendChild(p); fi = add('fills', fills, fl); }
      x.setAttribute('fillId', fi); x.setAttribute('applyFill', '1');
    }
    if (has('border')) {
      var b = (borders[+x.getAttribute('borderId')] || borders[0]).cloneNode(true), BO = ['start', 'left', 'end', 'right', 'top', 'bottom', 'diagonal', 'vertical', 'horizontal'];
      for (var k in ch.border) { setEl(b, k, ch.border[k] ? { style: 'thin' } : {}, BO); var be = B.kid(b, k); while (be.firstChild) be.removeChild(be.firstChild); if (ch.border[k]) { var bc = sel_('color'); bc.setAttribute('auto', '1'); be.appendChild(bc); } }
      x.setAttribute('borderId', add('borders', borders, b)); x.setAttribute('applyBorder', '1');
    }
    if (has('h', 'v', 'wrap')) {
      var al = B.kid(x, 'alignment'); if (!al) { al = sel_('alignment'); x.insertBefore(al, x.firstChild); }
      if (has('h')) { if (ch.h) al.setAttribute('horizontal', ch.h); else al.removeAttribute('horizontal'); } if (has('v')) al.setAttribute('vertical', ch.v); if (has('wrap')) al.setAttribute('wrapText', ch.wrap ? '1' : '0');
      x.setAttribute('applyAlignment', '1');
    }
    if (has('fmt')) {
      var id = null; if (typeof ch.fmt === 'number') id = ch.fmt; else { for (var q in fmts) if (fmts[q] === ch.fmt) id = q; if (id === null) for (q in FX.FMT) if (FX.FMT[q] === ch.fmt && +q !== 14 && +q < 37) id = q; }
      if (id === null) {
        id = 164; for (q in fmts) id = Math.max(id, +q + 1); var g = group('numFmts'); if (!g) { g = sel_('numFmts'); sr.insertBefore(g, sr.firstChild); }
        var n = sel_('numFmt'); n.setAttribute('numFmtId', id); n.setAttribute('formatCode', ch.fmt); g.appendChild(n); g.setAttribute('count', B.kids(g).length); fmts[id] = ch.fmt;
      }
      x.setAttribute('numFmtId', id); x.setAttribute('applyNumberFormat', '1');
    }
    stDirty = true; return (made[key] = add('cellXfs', xfs, x));
  }

  /* ---------------------------------------------------------------- shared strings */
  var sst = [], ssPart = relPart('sharedStrings', null), ssDoc = ssPart && base(ssPart) ? B.parse(base(ssPart)) : null;
  function rich(si) { var t = ''; B.kids(si).forEach(function (e) { if (e.localName === 't') t += e.textContent; else if (e.localName === 'r') t += B.kids(e, 't').map(function (x) { return x.textContent; }).join(''); }); return unx(t); }
  function unx(t) { return t.indexOf('_x') < 0 ? t : t.replace(/_x([0-9A-Fa-f]{4})_/g, function (_, h) { return String.fromCharCode(parseInt(h, 16)); }); }
  if (ssDoc) B.kids(ssDoc.documentElement, 'si').forEach(function (si) {
    var runs = B.kids(si, 'r'), o = { t: rich(si) };
    if (runs.length > 1) o.runs = runs.map(function (r) {
      var p = B.kid(r, 'rPr'), g = function (n) { return p && B.kid(p, n); }, tx = B.kid(r, 't');
      return { t: tx ? unx(tx.textContent) : '', css: (g('b') ? 'font-weight:bold;' : '') + (g('i') ? 'font-style:italic;' : '') + (g('u') ? 'text-decoration:underline;' : '') + (g('color') && clr(g('color')) ? 'color:#' + clr(g('color')) + ';' : '') + (g('sz') ? 'font-size:' + B.num(g('sz').getAttribute('val'), 11) + 'pt;' : '') };
    });
    sst.push(o);
  });

  /* ---------------------------------------------------------------- the model */
  // state: {sheets: [sheet], ops: [structure changes in order]}; sheet: {id, name, rows, merges, cols, ...}
  // row: {a: attributes, c: {column: cell}, raw: original text or null}; cell: {v, f, s, si, ar, x}
  var ST = { sheets: [], ops: [] }, ORIG = {}, HEAD = {}, ep = 0, cur = 0, names = {}, nextId = 1;
  B.kids(B.kid(wbDoc.documentElement, 'sheets'), 'sheet').forEach(function (e, i) {
    var rid = e.getAttributeNS(B.REL, 'id'), rel = wbRels[rid];
    var o = { id: nextId++, name: e.getAttribute('name'), el: i, part: rel ? rel.target : null, hidden: /hidden/i.test(e.getAttribute('state') || ''), chart: !rel || rel.type !== 'worksheet', ep: 0 };
    ST.sheets.push(o); ORIG[o.id] = o;
  });
  B.all(wbDoc, 'definedName').forEach(function (n) { if (!n.hasAttribute('localSheetId')) names[n.getAttribute('name').toLowerCase()] = n.textContent; });
  function sheet() { return need(ST.sheets[cur]); }
  function byName(n) { n = n.toLowerCase(); for (var i = 0; i < ST.sheets.length; i++) if (ST.sheets[i].name.toLowerCase() === n) return ST.sheets[i]; return null; }
  function sheetIdx(id) { for (var i = 0; i < ST.sheets.length; i++) if (ST.sheets[i].id === id) return i; return -1; }

  function need(sh) {
    if (sh.rows) return sh;
    sh.rows = {}; sh.merges = []; sh.cols = []; sh.draw = []; sh.dfh = 20; sh.dfw = 64; sh.grid = true; sh.mr = 0; sh.mc = 0;
    if (sh.chart) return sh;
    var text = base(sh.part), m = /<((?:\w+:)?)sheetData\b[^>]*?(?:\/>|>([\s\S]*?)<\/\1sheetData\s*>)/.exec(text), rootTag = /<(?:\w+:)?worksheet\b[^>]*>/.exec(text)[0], px = m ? m[1] : '', data = m && m[2] || '';
    var head = HEAD[sh.id] = B.parse(m ? text.slice(0, m.index) + '<' + px + 'sheetData/>' + text.slice(m.index + m[0].length) : text), w = head.documentElement;
    sh.px = px;
    var fp = B.kid(w, 'sheetFormatPr'), v = B.path(w, 'sheetViews', 'sheetView');
    if (fp) { sh.dfh = Math.max(8, B.num(fp.getAttribute('defaultRowHeight'), 15)) * 4 / 3; if (fp.hasAttribute('defaultColWidth')) sh.dfw = Math.trunc(B.num(fp.getAttribute('defaultColWidth'), 9.14) * 7); else if (fp.hasAttribute('baseColWidth')) sh.dfw = Math.ceil((B.num(fp.getAttribute('baseColWidth'), 8) * 7 + 5) / 8) * 8; }
    if (v) { sh.rtl = v.getAttribute('rightToLeft') === '1' || v.getAttribute('rightToLeft') === 'true'; sh.grid = v.getAttribute('showGridLines') !== '0'; }
    B.kids(B.kid(w, 'cols'), 'col').forEach(function (c) { var o = {}; Array.prototype.forEach.call(c.attributes, function (a) { if (a.name !== 'min' && a.name !== 'max') o[a.name] = a.value; }); sh.cols.push([+c.getAttribute('min'), +c.getAttribute('max'), o]); });
    B.kids(B.kid(w, 'mergeCells'), 'mergeCell').forEach(function (e) { var q = FX.parseRef(e.getAttribute('ref')); if (q) sh.merges.push(q); });
    if (B.kid(w, 'tableParts')) sh.tables = true;
    var rels = pkg.rels(sh.part); for (var k in rels) if (rels[k].type === 'pivotTable') sh.tables = true;
    var raws = data.match(/<(?:\w+:)?row\b[^>]*?(?:\/>|>[\s\S]*?<\/(?:\w+:)?row\s*>)/g) || [], shared = {}, r = 0;
    B.kids(B.parse(rootTag.replace(/\/>$/, '>') + data + '</' + /^<([\w:]+)/.exec(rootTag)[1] + '>').documentElement, 'row').forEach(function (e, i) {
      r = e.hasAttribute('r') ? +e.getAttribute('r') : r + 1;
      var row = { a: {}, c: {}, raw: raws[i] || null }, c = 0;
      Array.prototype.forEach.call(e.attributes, function (a) { if (a.name !== 'r' && a.name !== 'spans') row.a[a.name] = a.value; });
      for (var n = e.firstChild; n; n = n.nextSibling) if (n.nodeType === 1 && n.localName === 'c') {
        var ref = n.getAttribute('r'); if (ref) c = FX.colNum(ref.replace(/\d+$/, '')); else c++;
        row.c[c] = readCell(n, r, c, shared, row);
      }
      sh.rows[r] = row; if (r > sh.mr) sh.mr = r; if (c > sh.mc) sh.mc = c;
    });
    drawings(sh, rels);
    return sh;
  }
  function readCell(n, r, c, shared, row) {
    var o = { v: null }, t = n.getAttribute('t'), s = n.getAttribute('s'), ve = null, fe = null, is = null;
    for (var k = n.firstChild; k; k = k.nextSibling) { if (k.localName === 'v') ve = k; else if (k.localName === 'f') fe = k; else if (k.localName === 'is') is = k; }
    if (s) o.s = +s;
    ['cm', 'vm', 'ph'].forEach(function (a) { if (n.hasAttribute(a)) (o.x || (o.x = {}))[a] = n.getAttribute(a); });
    if (is) o.v = rich(is);
    else if (ve) { var tx = ve.textContent; if (t === 's') { o.si = +tx; o.v = sst[o.si] ? sst[o.si].t : ''; } else if (t === 'str' || t === 'd') o.v = unx(tx); else if (t === 'b') o.v = tx.trim() === '1' || tx.trim() === 'true'; else if (t === 'e') o.v = { e: tx.trim() }; else { var q = parseFloat(tx); o.v = isNaN(q) ? null : q; } }
    if (fe) {
      var ft = fe.getAttribute('t'), text = unx(fe.textContent);
      if (ft === 'shared') { row.shf = true; var id = fe.getAttribute('si'); if (text) shared[id] = { f: text, r: r, c: c }; var m = shared[id]; if (m) o.f = m.r === r && m.c === c ? m.f : FX.shift(m.f, r - m.r, c - m.c); }
      else if (ft === 'array') { o.f = text; o.ar = fe.getAttribute('ref'); } else if (ft === 'dataTable') o.dt = new XMLSerializer().serializeToString(fe); else if (text) o.f = text;
      if (o.f && (!ve || (t !== 'str' && ve.textContent === ''))) o.nv = true;
    }
    return o;
  }
  function drawings(sh, rels) {
    var part = null; for (var k in rels) if (rels[k].type === 'drawing') part = rels[k].target; if (!part || !pkg.has(part)) return;
    var d = B.parse(base(part)), rr = pkg.rels(part);
    B.kids(d.documentElement).forEach(function (a) {
      var f = B.kid(a, 'from'), t = B.kid(a, 'to'), e = B.kid(a, 'ext'), g = function (x, n) { return x ? B.num(B.kid(x, n).textContent, 0) : 0; }, o = {};
      if (!f) return; o.r = g(f, 'row') + 1; o.c = g(f, 'col') + 1; o.y = g(f, 'rowOff') / 9525; o.x = g(f, 'colOff') / 9525;
      if (t) { o.r2 = g(t, 'row') + 1; o.c2 = g(t, 'col') + 1; o.y2 = g(t, 'rowOff') / 9525; o.x2 = g(t, 'colOff') / 9525; } else if (e) { o.w = +e.getAttribute('cx') / 9525; o.h = +e.getAttribute('cy') / 9525; }
      var b = B.all(a, 'blip')[0], id = b && b.getAttributeNS(B.REL, 'embed'); if (id && rr[id] && !/\.(emf|wmf|tiff?)$/i.test(rr[id].target)) o.src = pkg.url(rr[id].target); else o.obj = B.all(a, 'chart').length ? 'رسم بياني (محفوظ كما هو)' : 'عنصر (محفوظ كما هو)';
      sh.draw.push(o);
    });
  }
  function all() { ST.sheets.forEach(need); }

  /* changing: every step copies only what it touches */
  function own(id) {
    var i = sheetIdx(id), sh = ST.sheets[i]; need(sh);
    if (sh.ep !== ep) { sh = Object.assign({}, sh, { ep: ep, rows: Object.assign({}, sh.rows) }); ST.sheets[i] = sh; }
    return sh;
  }
  function ownRow(sh, r) {
    var w = sh.rows[r];
    if (!w || w.ep !== ep) { w = w ? { a: Object.assign({}, w.a), c: Object.assign({}, w.c), raw: null, shf: w.shf, ep: ep } : { a: {}, c: {}, raw: null, ep: ep }; sh.rows[r] = w; if (r > sh.mr) sh.mr = r; }
    w.ah = null; return w;
  }
  function getCell(sh, r, c) { var w = sh.rows[r]; return w && w.c[c] || null; }
  function styleAt(sh, r, c) { var w = sh.rows[r], x = w && w.c[c]; if (x) return x.s || 0; if (w && w.a.customFormat === '1' && w.a.s) return +w.a.s; var k = colOf(sh, c); return k && k.style ? +k.style : 0; }
  function put(sh, r, c, cell) { var w = ownRow(sh, r); if (cell) { w.c[c] = cell; if (c > sh.mc) sh.mc = c; } else delete w.c[c]; }
  function colOf(sh, c) { for (var i = 0; i < sh.cols.length; i++) if (c >= sh.cols[i][0] && c <= sh.cols[i][1]) return sh.cols[i][2]; return null; }
  function setCol(sh, c1, c2, patch) {
    var out = [], gaps = [[c1, c2]];
    sh.cols.forEach(function (k) {
      if (k[1] < c1 || k[0] > c2) { out.push(k); return; }
      if (k[0] < c1) out.push([k[0], c1 - 1, k[2]]); if (k[1] > c2) out.push([c2 + 1, k[1], k[2]]);
      var a = Math.max(k[0], c1), b = Math.min(k[1], c2); out.push([a, b, Object.assign({}, k[2], patch)]);
      gaps = gaps.reduce(function (g, z) { if (b < z[0] || a > z[1]) g.push(z); else { if (z[0] < a) g.push([z[0], a - 1]); if (z[1] > b) g.push([b + 1, z[1]]); } return g; }, []);
    });
    gaps.forEach(function (g) { out.push([g[0], g[1], Object.assign({ width: String(sh.dfw / 7) }, patch)]); });
    sh.cols = out.sort(function (a, b) { return a[0] - b[0]; }); sh.cv = ep;
  }

  /* undo */
  var hist = [], hp = -1, saved = null, graph = null;
  function mark() { return { st: ST, cur: cur, sel: Object.assign({}, S) }; }
  function act(fn) {
    if (sheet().chart) return; ep++; ST = { sheets: ST.sheets.slice(), ops: ST.ops };
    try { fn(); } catch (e) { ST = hist[hp].st; graph = null; throw e; }
    hist.length = hp + 1; hist.push(mark()); if (hist.length > 150) hist.shift(); hp = hist.length - 1;
    after();
  }
  function after() { if (!sheetOk()) cur = 0; geo(); clampSel(); render(true); tabs(); state(); B.setDirty(ST !== saved); }
  function sheetOk() { return cur >= 0 && cur < ST.sheets.length; }
  function step(d) {
    if (ed) { cancel(); return; }
    if (hp + d < 0 || hp + d >= hist.length) return B.toast(B.t(d < 0 ? 'لا يوجد ما يتم التراجع عنه' : 'لا يوجد ما تتم إعادته'));
    var from = hist[hp]; hp += d; var h = hist[hp], s = d < 0 ? from : h; ST = h.st; graph = null; cur = Math.min(s.cur, ST.sheets.length - 1); S = Object.assign({}, s.sel); after(); show();
  }

  /* ---------------------------------------------------------------- calculation */
  function build() {
    all(); var g = graph = { one: {}, rng: [], ids: [] };
    ST.sheets.forEach(function (sh) {
      for (var r in sh.rows) { var w = sh.rows[r].c; for (var c in w) if (w[c].f) {
        var ast = FX.parse(w[c].f); if (!ast) continue; var id = g.ids.length; g.ids.push([sh.id, +r, +c]);
        deps(ast, sh, id, 0);
      } }
    });
    return g;
  }
  function deps(ast, sh, id, depth) {
    ast.refs.forEach(function (q) {
      var t = q.sh === null ? sh : byName(q.sh); if (!t) return;
      if (q.r1 === q.r2 && q.c1 === q.c2) { var k = t.id + ':' + q.r1 + ':' + q.c1; (graph.one[k] || (graph.one[k] = [])).push(id); } else graph.rng.push([t.id, q.r1, q.c1, q.r2, q.c2, id]);
    });
    if (depth < 4) FX_names(ast).forEach(function (n) { var a = nameAst(n); if (a) deps(a, sh, id, depth + 1); });
  }
  function FX_names(ast) { if (ast.names) return ast.names; var o = []; (function w(n) { if (!n || typeof n !== 'object') return; if (n.o === 'name') o.push(n.n); if (n.a) (Array.isArray(n.a) ? n.a : [n.a]).forEach(w); if (n.b) w(n.b); })(ast.root); return (ast.names = o); }
  var nameMemo = { ops: null };
  /** Meaning of a defined name after the changes made so far. */
  function nameAst(n) {
    if (nameMemo.ops !== ST.ops) nameMemo = { ops: ST.ops, m: {} };
    n = n.toLowerCase(); if (!(n in names)) return null; if (nameMemo.m[n] === undefined) nameMemo.m[n] = opsText(names[n]); return FX.parse(nameMemo.m[n]);
  }
  function opsText(t) { ST.ops.forEach(function (op) { t = op.rename ? FX.rename(t, op.from, op.to) : op.gone ? dropSheet(t, op.sheet) : FX.adjust(t, '', op); }); return t; }
  /** Recalculates what depends on the changed cells ("sheet:row:col"); [also] are formulas to calculate themselves. */
  function recalc(changed, also) {
    var g = graph || build(), dirty = {}, list = [], queue = changed.slice();
    var hit = function (id) { if (dirty[id]) return; dirty[id] = 1; list.push(id); queue.push(g.ids[id].join(':')); };
    if (also && also.length) { var want = {}; also.forEach(function (k) { want[k] = 1; }); g.ids.forEach(function (x, i) { if (want[x.join(':')]) hit(i); }); }
    while (queue.length) {
      var k = queue.pop(), o = g.one[k]; if (o) o.forEach(hit);
      if (g.rng.length) { var p = k.split(':'), s = +p[0], r = +p[1], c = +p[2]; for (var i = 0; i < g.rng.length; i++) { var q = g.rng[i]; if (q[0] === s && r >= q[1] && r <= q[3] && c >= q[2] && c <= q[4]) hit(q[5]); } }
    }
    if (!list.length) return;
    var need_ = {}, done = {}; list.forEach(function (id) { need_[g.ids[id].join(':')] = id; });
    list.sort(function (a, b) { var x = g.ids[a], y = g.ids[b]; return sheetIdx(x[0]) - sheetIdx(y[0]) || x[1] - y[1] || x[2] - y[2]; });
    function calc(key) {
      if (done[key]) return; done[key] = 1; var x = g.ids[need_[key]], sh = ST.sheets[sheetIdx(x[0])], cell = getCell(sh, x[1], x[2]);
      var v = FX.evaluate(FX.parse(cell.f), { r: x[1], c: x[2], range: function (n, r1, c1, r2, c2) { return range(n === null ? sh : byName(n), r1, c1, r2, c2, need_, calc); }, name: nameAst });
      if (v === undefined || cell.ar) return;
      var old = cell.v; if (v === old || (FX.isErr(v) && FX.isErr(old) && v.e === old.e)) { if (!cell.nv) return; }
      sh = own(x[0]); var n = Object.assign({}, cell, { v: v }); delete n.nv; delete n.si; put(sh, x[1], x[2], n);
    }
    list.forEach(function (id) { try { calc(g.ids[id].join(':')); } catch (e) { if (!(e instanceof RangeError)) throw e; } });
  }
  function range(t, r1, c1, r2, c2, need_, calc) {
    if (!t) return null; need(t); var id = t.id, h = Math.max(1, Math.min(r2, Math.max(t.mr, r1)) - r1 + 1), w = Math.max(1, Math.min(c2, Math.max(t.mc, c1)) - c1 + 1);
    if (r2 - r1 < 2000) h = r2 - r1 + 1; if (c2 - c1 < 200) w = c2 - c1 + 1;
    return { rng: 1, h: h, w: w, fullH: r2 - r1 + 1, fullW: c2 - c1 + 1, at: [r1, c1], get: function (i, j) {
      var k = id + ':' + (r1 + i) + ':' + (c1 + j); if (need_[k] !== undefined) calc(k);
      var x = getCell(ST.sheets[sheetIdx(id)], r1 + i, c1 + j); return x ? x.v : null;
    } };
  }

  /* ---------------------------------------------------------------- structure: rows and columns in and out */
  function structure(axis, at, n) {
    var sh0 = sheet(); if (sh0.tables) return B.toast(B.t('هذه الورقة تحوي جدول Excel خاصاً، ولا يمكن إدراج الصفوف أو حذفها فيها هنا'));
    act(function () {
      all(); graph = null; var sh = own(sh0.id), op = { id: sh.id, sheet: sh.name, axis: axis, at: at, n: n }; ST.ops = ST.ops.concat([op]);
      if (axis === 'row') { var rows = {}, mr = 0; for (var r in sh.rows) { var q = FX.move(+r, at, n); if (q !== null) { var w = sh.rows[r]; rows[q] = q === +r ? w : { a: w.a, c: w.c, raw: null, shf: w.shf, ep: 0 }; if (q > mr) mr = q; } } sh.rows = rows; sh.mr = mr;
        if (n > 0 && sh.rows[at - 1]) { var up = sh.rows[at - 1]; for (var k = 0; k < n; k++) { var nr = ownRow(sh, at + k); for (var c in up.c) if (up.c[c].s) nr.c[c] = { v: null, s: up.c[c].s }; } }
      } else {
        for (r in sh.rows) { var o = {}, src = sh.rows[r].c, moved = false; for (c in src) { var z = FX.move(+c, at, n); if (z !== +c) moved = true; if (z !== null) o[z] = src[c]; } if (n > 0 && src[at - 1] && src[at - 1].s) { moved = true; for (k = 0; k < n; k++) o[at + k] = { v: null, s: src[at - 1].s }; } if (moved) ownRow(sh, +r).c = o; }
        sh.mc = Math.max(0, n > 0 ? (sh.mc >= at ? sh.mc + n : sh.mc) : sh.mc >= at ? Math.max(at - 1, sh.mc + n) : sh.mc);
        sh.cols = sh.cols.map(function (k) { var s = FX.span(k[0], k[1], at, n); return s && [s[0], Math.min(MAXC, s[1]), k[2]]; }).filter(Boolean); sh.cv = ep;
      }
      sh.merges = sh.merges.map(function (m) { var s = axis === 'row' ? FX.span(m[0], m[2], at, n) : FX.span(m[1], m[3], at, n); return s && (axis === 'row' ? [s[0], m[1], s[1], m[3]] : [m[0], s[0], m[2], s[1]]); }).filter(function (m) { return m && (m[0] !== m[2] || m[1] !== m[3]); });
      sh.draw = sh.draw.map(function (d) { d = Object.assign({}, d); var k = axis === 'row' ? 'r' : 'c', f = function (v) { var q = FX.move(v, at, n); return q === null ? at : q; }; d[k] = f(d[k]); if (d[k + '2']) d[k + '2'] = f(d[k + '2']); return d; });
      ST.sheets.forEach(function (t) { rewriteAll(t, function (f) { return FX.adjust(f, t.name, op); }); });
      graph = null; var ch = []; build(); graph.ids.forEach(function (x) { ch.push(x.join(':')); }); if (n < 0) recalc([], ch);
    });
  }
  function rewriteAll(t, fn) {
    var id = t.id; for (var r in t.rows) { var w = t.rows[r].c; for (var c in w) if (w[c].f) { var f = fn(w[c].f); if (f !== w[c].f) { var sh = own(id); put(sh, +r, +c, Object.assign({}, w[c], { f: f })); } } }
  }

  /* ---------------------------------------------------------------- geometry */
  var Z = 1, X = [0, 0], Y = [0, 0], NR = 1, NC = 1, more = 0, cv = document.createElement('canvas').getContext('2d'), mcache = {};
  function colPx(sh, c) { var k = colOf(sh, c); if (!k) return sh.dfw; if (k.hidden === '1' || k.hidden === 'true') return 0; return k.width !== undefined ? Math.trunc(B.num(k.width, 9.14) * 7) : sh.dfw; }
  function fontOf(o, z) { return (o.i ? 'italic ' : '') + (o.b ? 'bold ' : '') + o.sz * 4 / 3 * (z || 1) + 'px ' + B.fontCss(o.name); }
  function measure(t, font) { var k = font + '|' + t, w = mcache[k]; if (w === undefined) { if (cv.font_ !== font) { cv.font = font; cv.font_ = font; } if (++mcache._n > 20000) mcache = { _n: 0 }; w = mcache[k] = cv.measureText(t).width; } return w; }
  mcache._n = 0;
  function lines(t, font, width) {
    var n = 0; String(t).split('\n').forEach(function (l) { var x = 0; n++; l.split(/(\s+)/).forEach(function (w) { var m = measure(w, font); if (x + m > width && x > 0) { n++; x = 0; } if (m > width && width > 0) { n += Math.floor(m / width); m %= width; } x += m; }); }); return n;
  }
  function rowPx(sh, r) {
    var w = sh.rows[r]; if (!w) return sh.dfh; if (w.a.hidden === '1' || w.a.hidden === 'true') return 0; if (w.a.ht !== undefined) return B.num(w.a.ht, 15) * 4 / 3;
    if (w.ah && w.ah[0] === (sh.cv || 0)) return w.ah[1];
    var h = sh.dfh; for (var c in w.c) { var x = w.c[c], o = look(x.s || 0); if (o.sz <= 11 && !o.wrap) continue; var lh = o.sz * 4 / 3 * 1.32, n = 1; if (o.wrap && typeof x.v === 'string' && x.v && !merged(sh, +r, +c)) n = lines(x.v, fontOf(o), colPx(sh, +c) - 6); if (x.v !== null || o.sz > 11) h = Math.max(h, n * lh + 2); }
    w.ah = [sh.cv || 0, Math.min(h, 546)]; return w.ah[1];
  }
  function merged(sh, r, c) { for (var i = 0; i < sh.merges.length; i++) { var m = sh.merges[i]; if (r >= m[0] && r <= m[2] && c >= m[1] && c <= m[3]) return m; } return null; }
  function geo() {
    var sh = sheet(), i; NR = Math.min(MAXR, Math.max(sh.mr + 40, 80, S.r2 < MAXR ? S.r2 + 5 : 0) + more); NC = Math.min(MAXC, Math.max(sh.mc + 6, 26, S.c2 < MAXC ? S.c2 + 2 : 0));
    Y = new Float64Array(NR + 2); X = new Float64Array(NC + 2);
    for (i = 1; i <= NR; i++) Y[i + 1] = Y[i] + Math.round(rowPx(sh, i) * Z); for (i = 1; i <= NC; i++) X[i + 1] = X[i] + Math.round(colPx(sh, i) * Z);
    var sp = B.$('space'); sp.style.width = X[NC + 1] + 'px'; sp.style.height = Y[NR + 1] + 'px';
  }
  function find(A, v, n) { var a = 1, b = n; while (a < b) { var m = (a + b + 1) >> 1; if (A[m] <= v) a = m; else b = m - 1; } return a; }
  function left(c1, c2) { return sheet().rtl ? X[NC + 1] - X[c2 + 1] : X[c1]; }

  /* ---------------------------------------------------------------- drawing */
  // on a computer a right-to-left sheet has its scroll bar on the left, where Chrome counts backwards from 0
  var G = { back: false, get sl() { return grid.scrollLeft + (G.back ? grid.scrollWidth - grid.clientWidth : 0); }, set sl(v) { grid.scrollLeft = v - (G.back ? grid.scrollWidth - grid.clientWidth : 0); } };
  var grid, HW = 44, HH = 26, last = '';
  function text(sh, x, o) { if (!x || x.v === null) return { t: '', color: null }; return FX.format(x.v, o.fmt); }
  function render(force) {
    var sh = sheet(), W = grid.clientWidth, H = grid.clientHeight, sl = G.sl, st = grid.scrollTop, T = X[NC + 1];
    var xa = sh.rtl ? T - sl - W : sl, xb = sh.rtl ? T - sl : sl + W, c0 = find(X, Math.max(0, xa), NC), c1 = find(X, Math.max(0, xb), NC), r0 = find(Y, st, NR), r1 = find(Y, st + H, NR);
    r0 = Math.max(1, r0 - 4); r1 = Math.min(NR, r1 + 6); c0 = Math.max(1, c0 - 1); c1 = Math.min(NC, c1 + 1);
    B.$('colh').firstChild.style.transform = 'translateX(' + -sl + 'px)'; B.$('rowh').firstChild.style.transform = 'translateY(' + -st + 'px)';
    var key = [r0, r1, c0, c1].join(); if (!force && key === last) return; last = key;
    var out = document.createDocumentFragment(), i, r, c, vx0 = left(sh.rtl ? c1 : c0, sh.rtl ? c1 : c0), vx1 = left(sh.rtl ? c0 : c1, sh.rtl ? c0 : c1) + X[(sh.rtl ? c0 : c1) + 1] - X[sh.rtl ? c0 : c1];
    var box = function (cls, l, t, w, h, css) { var e = document.createElement('div'); e.className = cls; e.setAttribute('style', 'left:' + l + 'px;top:' + t + 'px;width:' + w + 'px;height:' + h + 'px;' + (css || '')); return e; };
    if (sh.grid) { for (r = r0; r <= r1; r++) if (Y[r + 1] > Y[r]) out.appendChild(box('ln', vx0, Y[r + 1] - 1, vx1 - vx0, 1)); for (c = c0; c <= c1; c++) if (X[c + 1] > X[c]) out.appendChild(box('ln', left(c, c) + (sh.rtl ? 0 : X[c + 1] - X[c] - 1), Y[r0], 1, Y[r1 + 1] - Y[r0])); }
    var cover = {}, ms = sh.merges.filter(function (m) { return m[0] <= r1 && m[2] >= r0 && m[1] <= c1 && m[3] >= c0; });
    ms.forEach(function (m) { for (var a = Math.max(m[0], r0); a <= Math.min(m[2], r1); a++) for (var b = Math.max(m[1], c0 - 12, 1); b <= Math.min(m[3], c1 + 12); b++) cover[a * 16385 + b] = m; });
    for (r = r0; r <= r1; r++) {
      var w = sh.rows[r]; if (Y[r + 1] <= Y[r]) continue;
      if (!w && !(ed && ed.r === r)) continue;
      for (c in w ? w.c : {}) { c = +c; if (c < c0 - 12) continue; if (c > c1 + 12) break; if (X[c + 1] <= X[c] || cover[r * 16385 + c]) continue; cell(sh, r, c, r, c, w.c[c]); }
    }
    ms.forEach(function (m) { cell(sh, m[0], m[1], Math.min(m[2], NR), Math.min(m[3], NC), getCell(sh, m[0], m[1]) || { v: null }, m); });
    if (ed) { var em = merged(sh, ed.r, ed.c) || [ed.r, ed.c, ed.r, ed.c]; cell(sh, em[0], em[1], em[2], em[3], Object.assign({}, getCell(sh, ed.r, ed.c) || { v: null, s: styleAt(sh, ed.r, ed.c) }, { draft: B.$('fx').value }), em); }
    function cell(sh, r, c, re, ce, x, m) {
      var o = look(x.s || 0), l = left(c, ce), t = Y[r], w = X[ce + 1] - X[c], h = Y[re + 1] - Y[r], css = '', d = x.draft !== undefined ? { t: x.draft, color: null } : text(sh, x, o), num = typeof x.v === 'number' && x.draft === undefined, s = d.t;
      if (w <= 0 || h <= 0) return;
      if (!s && !o.fill && !o.left && !o.right && !o.top && !o.bottom && !m) return;
      if (o.fill || m || x.draft !== undefined) css += 'background:#' + (o.fill || 'FFFFFF') + ';';
      var rb = m && getCell(sh, m[2], m[3]) ? look(getCell(sh, m[2], m[3]).s || 0) : o, pick = { left: o.left, top: o.top, right: rb.right || o.right, bottom: rb.bottom || o.bottom };
      if (m && sh.rtl && m[3] !== m[1]) pick.left = rb.left || o.left;
      for (var k in pick) if (pick[k]) css += 'border-' + k + ':' + pick[k] + ';'; else css += 'border-' + k + (m && sh.grid ? ':1px solid #E3DCDC;' : ':0;');
      var e = box('c' + (o.wrap ? ' wrap' : ''), l - 1, t - 1, w + 1, h + 1, css), al = o.h, rtl = o.ro === '2' || (o.ro !== '1' && (B.isRtl(s) || (sh.rtl && !num && !/[A-Za-z]/.test(s))));
      if (al === 'general' || al === 'fill') al = num ? 'right' : typeof x.v === 'boolean' || FX.isErr(x.v) ? 'center' : sh.rtl || rtl ? 'right' : 'left'; else if (al === 'centerContinuous' || al === 'distributed') al = 'center';
      if (s !== '') {
        var font = fontOf(o, Z), pad = 3 * Z + o.ind * 9 * Z, inner = w - 6 * Z, b = document.createElement('b'); b.className = 't';
        if (num && !o.wrap && measure(s, font) > inner + 2) { if (o.fmt === 0 || o.fmt === 'General') { var p = 10; while (p > 0 && measure(s, font) > inner + 2) s = String(Number(x.v.toPrecision(p--))); } if (measure(s, font) > inner + 2) s = '#'.repeat(Math.max(1, Math.floor(inner / measure('#', font)))); }
        else if (!o.wrap && !num && !m && s.indexOf('\n') < 0) {   // long text runs over empty neighbours
          var over = measure(s, font) + 8 * Z - w; if (over > 0) {
            var row = sh.rows[r], ext = function (dirn, want) { var got = 0; for (var q = c + dirn; q >= 1 && q <= NC && got < want; q += dirn) { var nb = row && row.c[q]; if ((nb && nb.v !== null) || cover[r * 16385 + q] || (ed && ed.r === r && ed.c === q)) break; got += X[q + 1] - X[q]; } return got; };
            var toRight = al === 'center' ? over / 2 : al === 'left' ? over : 0, toLeft = al === 'center' ? over / 2 : al === 'right' ? over : 0, er = toRight ? ext(sh.rtl ? -1 : 1, toRight) : 0, elf = toLeft ? ext(sh.rtl ? 1 : -1, toLeft) : 0;
            if (er || elf) { e.style.overflow = 'visible'; b.style.margin = '0 ' + -er + 'px 0 ' + -elf + 'px'; b.style.flex = '0 0 ' + (w - 6 * Z + er + elf) + 'px'; b.style.background = o.fill ? '#' + o.fill : sh.grid ? '#FFFFFF' : ''; }
          }
        }
        var co = d.color || o.color; e.style.color = co ? '#' + co : '#000'; e.style.fontFamily = B.fontCss(o.name); e.style.fontSize = o.sz * 4 / 3 * Z + 'px';
        if (o.b) e.style.fontWeight = 'bold'; if (o.i) e.style.fontStyle = 'italic'; if (o.u || o.st) b.style.textDecoration = (o.u ? 'underline ' : '') + (o.st ? 'line-through' : '');
        e.style.alignItems = o.v === 'top' ? 'flex-start' : o.v === 'center' || o.v === 'distributed' || o.v === 'justify' ? 'center' : 'flex-end';
        e.style.padding = '0 ' + (al === 'right' ? pad : 3 * Z) + 'px 0 ' + (al === 'left' ? pad : 3 * Z) + 'px'; b.style.textAlign = al; b.style.direction = rtl ? 'rtl' : 'ltr';
        if (o.rot && x.draft === undefined) { var deg = o.rot === 255 ? 0 : o.rot <= 90 ? -o.rot : o.rot - 90; if (deg) { e.style.overflow = 'visible'; e.style.justifyContent = 'center'; b.style.flex = 'none'; b.style.transform = 'rotate(' + deg + 'deg)'; } }
        var rs = x.si !== undefined && x.draft === undefined && sst[x.si] && sst[x.si].runs;
        if (rs) rs.forEach(function (q) { var sp = document.createElement('span'); sp.textContent = q.t; if (Z === 1) sp.setAttribute('style', q.css); else sp.setAttribute('style', q.css.replace(/font-size:([\d.]+)pt/, function (_, n) { return 'font-size:' + n * Z + 'pt'; })); b.appendChild(sp); });
        else b.textContent = s;
        e.appendChild(b);
      }
      if (x.draft !== undefined) e.style.zIndex = 2;
      out.appendChild(e);
    }
    sh.draw.forEach(function (d) {
      if (d.r > NR || d.c > NC) return; var x = X[d.c] + d.x * Z, y = Y[d.r] + d.y * Z, x2 = d.r2 ? X[Math.min(d.c2, NC)] + d.x2 * Z : x + d.w * Z, y2 = d.r2 ? Y[Math.min(d.r2, NR)] + d.y2 * Z : y + d.h * Z;
      var e = box('shimg' + (d.obj ? ' obj' : ''), sh.rtl ? T - x2 : x, y, Math.max(4, x2 - x), Math.max(4, y2 - y)); if (d.src) { var im = document.createElement('img'); im.src = d.src; im.alt = ''; im.setAttribute('style', 'width:100%;height:100%'); e.appendChild(im); } else e.textContent = B.t(d.obj); out.appendChild(e);
    });
    var cells = B.$('cells'); cells.innerHTML = ''; cells.appendChild(out);
    heads(sh, r0, r1, c0, c1); selbox();
  }
  function heads(sh, r0, r1, c0, c1) {
    var a = document.createDocumentFragment(), b = document.createDocumentFragment(), e;
    for (var c = c0; c <= c1; c++) { var w = X[c + 1] - X[c]; if (!w) continue; e = document.createElement('div'); e.className = 'hd' + (c >= S.c1 && c <= S.c2 ? ' on' : ''); e.setAttribute('style', 'left:' + left(c, c) + 'px;width:' + w + 'px;top:0;height:' + HH + 'px'); e.setAttribute('data-c', c); e.textContent = FX.colName(c); var z = document.createElement('i'); z.className = 'rz'; z.style[sh.rtl ? 'left' : 'right'] = '0'; e.appendChild(z); a.appendChild(e); }
    for (var r = r0; r <= r1; r++) { var h = Y[r + 1] - Y[r]; if (!h) continue; e = document.createElement('div'); e.className = 'hd' + (r >= S.r1 && r <= S.r2 ? ' on' : ''); e.setAttribute('style', 'top:' + Y[r] + 'px;height:' + h + 'px;left:0;width:' + HW + 'px'); e.setAttribute('data-r', r); e.textContent = r; z = document.createElement('i'); z.className = 'rzr'; e.appendChild(z); b.appendChild(e); }
    var x = B.$('colh').firstChild, y = B.$('rowh').firstChild; x.innerHTML = ''; x.appendChild(a); y.innerHTML = ''; y.appendChild(b);
  }
  function selbox() {
    var q = B.$('selbox'), c2 = Math.min(S.c2, NC), r2 = Math.min(S.r2, NR), c1 = Math.min(S.c1, NC), r1 = Math.min(S.r1, NR);
    q.style.left = left(c1, c2) - 1 + 'px'; q.style.top = Y[r1] - 1 + 'px'; q.style.width = X[c2 + 1] - X[c1] + 1 + 'px'; q.style.height = Y[r2 + 1] - Y[r1] + 1 + 'px'; q.classList.toggle('rtl', !!sheet().rtl);
  }
  function place() {   // headers stand on the side the sheet begins
    var rtl = sheet().rtl; G.back = !!rtl && !!B.info.desktop; grid.style.direction = G.back ? 'rtl' : 'ltr'; var s = rtl ? 'right' : 'left', o = rtl ? 'left' : 'right', dg = String(NR).length; HW = Math.max(38, dg * 9 + 12);
    [['corner', 1, 1], ['colh', 0, 1], ['rowh', 1, 0], ['grid', 0, 0]].forEach(function (q) {
      var e = B.$(q[0]).style; e.top = q[2] ? '0' : HH + 'px'; e.height = q[2] ? HH + 'px' : ''; e.bottom = q[2] ? '' : '0'; e[s] = q[1] ? '0' : HW + 'px'; e[o] = q[1] ? 'auto' : '0'; e.width = q[1] ? HW + 'px' : '';
    });
  }

  /* ---------------------------------------------------------------- selection */
  var S = { r: 1, c: 1, r1: 1, c1: 1, r2: 1, c2: 1, ar: 1, ac: 1 };
  function select(r, c, r2, c2, keep) {   // (r,c) stays the active cell
    var sh = sheet(); r = Math.max(1, Math.min(MAXR, r)); c = Math.max(1, Math.min(MAXC, c)); if (r2 === undefined) { r2 = r; c2 = c; }
    var m = merged(sh, r, c); if (!keep) { S.r = m ? m[0] : r; S.c = m ? m[1] : c; }
    var a = [Math.min(r, r2), Math.min(c, c2), Math.max(r, r2), Math.max(c, c2)], again = true;
    while (again) { again = false; for (var i = 0; i < sh.merges.length; i++) { m = sh.merges[i]; if (m[0] <= a[2] && m[2] >= a[0] && m[1] <= a[3] && m[3] >= a[1] && (m[0] < a[0] || m[1] < a[1] || m[2] > a[2] || m[3] > a[3])) { a = [Math.min(a[0], m[0]), Math.min(a[1], m[1]), Math.max(a[2], m[2]), Math.max(a[3], m[3])]; again = true; } } }
    S.r1 = a[0]; S.c1 = a[1]; S.r2 = a[2]; S.c2 = a[3]; S.ar = r; S.ac = c; S.er = r2; S.ec = c2;
    if ((S.r2 > NR - 3 && S.r2 < MAXR) || (S.c2 > NC && S.c2 < MAXC)) { geo(); render(true); } else heads2(); selbox(); state();
  }
  function heads2() { Array.prototype.forEach.call(document.querySelectorAll('#colh .hd'), function (e) { var c = +e.getAttribute('data-c'); e.classList.toggle('on', c >= S.c1 && c <= S.c2); }); Array.prototype.forEach.call(document.querySelectorAll('#rowh .hd'), function (e) { var r = +e.getAttribute('data-r'); e.classList.toggle('on', r >= S.r1 && r <= S.r2); }); }
  function clampSel() { S.r = Math.min(S.r, MAXR); }
  function area() { var sh = sheet(); return { r1: S.r1, c1: S.c1, r2: S.r2 >= MAXR ? Math.max(sh.mr, S.r1) : S.r2, c2: S.c2 >= MAXC ? Math.max(sh.mc, S.c1) : S.c2 }; }
  function eachCell(fn) { var a = area(); for (var r = a.r1; r <= a.r2; r++) for (var c = a.c1; c <= a.c2; c++) fn(r, c); }
  function show(r, c) {
    r = r || S.r; c = c || S.c; if (r > NR || c > NC) return; var l = left(c, c), w = X[c + 1] - X[c], t = Y[r], h = Y[r + 1] - Y[r];
    if (l < G.sl) G.sl = l; else if (l + w > G.sl + grid.clientWidth) G.sl = Math.min(l, l + w - grid.clientWidth);
    if (t < grid.scrollTop) grid.scrollTop = t; else if (t + h > grid.scrollTop + grid.clientHeight) grid.scrollTop = t + h - grid.clientHeight + 2;
  }
  function moveBy(dr, dc, ext) {
    var sh = sheet(), r = ext ? S.er : S.r, c = ext ? S.ec : S.c, m = !ext && merged(sh, r, c); if (m) { if (dr > 0) r = m[2]; if (dc > 0) c = m[3]; }
    do { r += dr; } while (dr && r > 1 && r < NR && Y[r + 1] === Y[r]); do { c += dc; } while (dc && c > 1 && c < NC && X[c + 1] === X[c]);
    r = Math.max(1, Math.min(MAXR, r)); c = Math.max(1, Math.min(MAXC, c)); if (ext) { select(S.ar, S.ac, r, c, true); show(r, c); } else { select(r, c); show(); }
  }
  function jump(dr, dc, ext) {   // Ctrl+arrow
    var sh = sheet(), r = ext ? S.er : S.r, c = ext ? S.ec : S.c, f = function (a, b) { var x = getCell(sh, a, b); return !!x && x.v !== null; }, inn = function () { return r + dr >= 1 && c + dc >= 1 && r + dr <= Math.max(sh.mr, 1) && c + dc <= Math.max(sh.mc, 1); };
    if (inn()) { var on = f(r, c) && f(r + dr, c + dc); do { r += dr; c += dc; } while (inn() && (on ? f(r + dr, c + dc) : !f(r, c))); }
    if (ext) { select(S.ar, S.ac, r, c, true); show(r, c); } else { select(r, c); show(); }
  }

  /* ---------------------------------------------------------------- typing */
  var ed = null, fx;
  function input(x, o) {   // what the formula bar shows for a cell
    if (!x) return ''; if (x.f) return '=' + FX.shown(x.f); var v = x.v; if (v === null) return ''; if (typeof v === 'boolean') return v ? 'TRUE' : 'FALSE'; if (FX.isErr(v)) return v.e;
    if (typeof v === 'number') { if (FX.isDate(o.fmt)) { var d = v % 1, code = v < 1 && v >= 0 ? 'hh:mm:ss' : d ? 'dd/mm/yyyy hh:mm:ss' : 'dd/mm/yyyy'; return FX.format(v, code).t; } if (/%/.test(typeof o.fmt === 'number' ? FX.FMT[o.fmt] || '' : o.fmt)) return String(Number((v * 100).toPrecision(14))) + '%'; return String(v); }
    return o.fmt !== '@' && o.fmt !== 49 && v && (FX.toNum(v) !== null || /^[=']/.test(v) || /^(true|false)$/i.test(v)) ? "'" + v : v;
  }
  function edit(start) {
    var sh = sheet(); if (sh.chart) return; if (!ed) ed = { id: sh.id, r: S.r, c: S.c, was: fx.value, ref: null };
    if (start !== undefined) fx.value = start;
    fx.focus(); fx.setSelectionRange(fx.value.length, fx.value.length); render(true);
  }
  function cancel() { if (!ed) return; ed = null; fx.blur(); state(); render(true); }
  /** Stores the typed text. Returns false when a formula is wrong and stays open for correction. */
  function commit(all_) {
    if (!ed) return true; var e = ed, t = fx.value, i = sheetIdx(e.id);
    if (t === e.was && !all_) { ed = null; fx.blur(); render(true); return true; }
    if (/^=./.test(t)) { var f = FX.normal(t.slice(1)), ck = FX.check(f); if (ck === 'bad') { B.toast(B.t('الصيغة غير صحيحة، راجعها')); fx.focus(); return false; } if (ck === 'unknown') B.toast(B.t('هذه الدالة تُحسب عند فتح الملف في Excel')); }
    ed = null; fx.blur(); if (i < 0) return true; if (i !== cur) { cur = i; geo(); place(); }
    act(function () { var ch = []; if (all_) eachCell(function (r, c) { type(r, c, t, ch, r - e.r, c - e.c); }); else type(e.r, e.c, t, ch, 0, 0); settle(ch);  });
    return true;
  }
  /** After cells changed: their own formulas and everything that uses them. */
  function settle(ch) { var id = ST.sheets[cur].id, keys = ch.map(function (p) { return id + ':' + p[0] + ':' + p[1]; }); graph = settle.keep ? graph : null; settle.keep = false; recalc(keys, keys); }
  function type(r, c, t, ch, dr, dc) {
    var sh = own(ST.sheets[cur].id), old = getCell(sh, r, c), s = styleAt(sh, r, c), o = look(s), n = { v: null, s: s }, m;
    if (old && (old.ar || old.dt)) { B.toast(B.t('هذه الخلية جزء من صيغة مصفوفة ولا تُعدل هنا')); return; }
    if (t === '') { if (!old && !s) return; } else if (o.fmt === '@' || o.fmt === 49) n.v = t;
    else if (/^=./.test(t)) { n.f = FX.normal(t.slice(1)); if (dr || dc) n.f = FX.shift(n.f, dr, dc); n.nv = true; if (/^(TODAY|NOW)\(\)$/.test(n.f) && o.fmt === 0) n.s = derive(s, { fmt: n.f === 'NOW()' ? 'dd/mm/yyyy hh:mm' : 14 }); }
    else if (t.charAt(0) === "'") n.v = t.slice(1);
    else if (/^(true|false)$/i.test(t)) n.v = /^t/i.test(t); else if (FX.FMT && /^#(N\/A|VALUE!|REF!|DIV\/0!|NUM!|NAME\?|NULL!)$/.test(t)) n.v = { e: t };
    else {
      m = FX.digits(t).trim(); var q = FX.toNum(m), d = FX.toDate(m);
      if (q === null) n.v = t; else { n.v = q; if (o.fmt === 0 || o.fmt === 'General') { if (d) n.s = derive(s, { fmt: d.time ? 20 : d.full ? 'dd/mm/yyyy hh:mm' : 14 }); else if (/%$/.test(m)) n.s = derive(s, { fmt: /\./.test(m) ? 10 : 9 }); else if (/,/.test(m)) n.s = derive(s, { fmt: /\./.test(m) ? 4 : 3 }); } }
    }
    if (!n.s) delete n.s; if (typeof n.v === 'string' && /\n/.test(n.v) && !look(n.s || 0).wrap) n.s = derive(n.s, { wrap: true });
    if (!n.f && !(old && old.f)) { if (graph && !settle.dirty) settle.keep = true; } else { settle.keep = false; settle.dirty = true; setTimeout(function () { settle.dirty = false; }, 0); }
    put(sh, r, c, n.v === null && !n.f && !n.s ? null : n); if (sh.rows[r].a.customHeight !== '1') { delete ownRow(sh, r).a.ht; } ch.push([r, c]);
  }
  /** While a formula is typed, touching cells writes their address. */
  function refMode() { if (!ed || fx.value.charAt(0) !== '=') return false; if (ed.ref) return true; var b = fx.value.slice(0, fx.selectionStart).replace(/\s+$/, ''); return /[=(,+\-*\/^&<>:;\u061B]$/.test(b); }
  function putRef(r, c, r2, c2) {
    var sh = ST.sheets[cur], t = (sh.id !== ed.id ? FX.quote(sh.name) + '!' : '') + addr(Math.min(r, r2), Math.min(c, c2)) + (r !== r2 || c !== c2 ? ':' + addr(Math.max(r, r2), Math.max(c, c2)) : ''), a = ed.ref ? ed.ref[0] : fx.selectionStart, b = ed.ref ? ed.ref[1] : fx.selectionEnd;
    fx.value = fx.value.slice(0, a) + t + fx.value.slice(b); ed.ref = [a, a + t.length]; fx.focus(); fx.setSelectionRange(a + t.length, a + t.length); if (ed.id === sh.id) render(true);
  }

  /* ---------------------------------------------------------------- commands */
  function ready() { if (ed && !commit()) return false; if (sheet().chart) return false; return true; }
  function style(ch) {
    if (!ready()) return; var f = typeof ch === 'function' ? ch : function () { return ch; };
    act(function () {
      var sh = own(sheet().id), a = area(); if ((a.r2 - a.r1 + 1) * (a.c2 - a.c1 + 1) > 200000) throw new Error('too big');
      eachCell(function (r, c) { var x = getCell(sh, r, c), s = derive(styleAt(sh, r, c), f(r, c, a)); put(sh, r, c, Object.assign({ v: null }, x, { s: s })); });
      if (S.r2 >= MAXR) for (var c = a.c1; c <= a.c2; c++) { var k = colOf(sh, c); setCol(sh, c, c, { style: String(derive(k && +k.style || 0, f(2, c, { r1: 1, r2: 3, c1: a.c1, c2: a.c2 }))) }); }
      if (ch.sz || ch.wrap !== undefined) for (var r = a.r1; r <= a.r2; r++) if (sh.rows[r] && sh.rows[r].a.customHeight !== '1') delete ownRow(sh, r).a.ht;
    });
  }
  function toggle(k) { var o = {}; o[k] = !look(styleAt(sheet(), S.r, S.c))[k]; style(o); }
  function clear() { if (!ready()) return; act(function () { var sh = own(sheet().id), ch = []; eachCell(function (r, c) { var x = getCell(sh, r, c); if (x && (x.v !== null || x.f)) { if (x.ar || x.dt) return; put(sh, r, c, x.s ? { v: null, s: x.s } : null); ch.push([r, c]); } }); settle.keep = false; settle(ch); }); }
  function merge() {
    if (!ready()) return; var a = area(), sh0 = sheet(), inside = sh0.merges.filter(function (m) { return m[0] >= a.r1 && m[2] <= a.r2 && m[1] >= a.c1 && m[3] <= a.c2; });
    if (inside.length) return act(function () { var sh = own(sh0.id); sh.merges = sh.merges.filter(function (m) { return inside.indexOf(m) < 0; }); });
    if (a.r1 === a.r2 && a.c1 === a.c2) return B.toast(B.t('حدد أكثر من خلية أولاً'));
    var n = 0; eachCell(function (r, c) { var x = getCell(sh0, r, c); if (x && x.v !== null) n++; });
    var go = function () { act(function () { var sh = own(sh0.id), keep = null, ch = []; eachCell(function (r, c) { var x = getCell(sh, r, c); if (x && x.v !== null) { if (!keep) keep = x; if (r !== a.r1 || c !== a.c1) { put(sh, r, c, x.s ? { v: null, s: x.s } : null); ch.push([r, c]); } } }); var t = getCell(sh, a.r1, a.c1); put(sh, a.r1, a.c1, Object.assign({}, keep || t || { v: null }, { s: derive(styleAt(sh, a.r1, a.c1), { h: 'center', v: 'center' }) })); ch.push([a.r1, a.c1]); sh.merges = sh.merges.concat([[a.r1, a.c1, a.r2, a.c2]]); settle.keep = false; settle(ch); }); };
    if (n > 1) B.confirm('سيبقى محتوى أول خلية فقط. هل تريد الدمج؟', 'دمج', go); else go();
  }
  var clip = null;
  function copy(cut) {
    if (!ready()) return ''; var a = area(), sh = sheet(), rows = [], tsv = [];
    for (var r = a.r1; r <= a.r2; r++) { var l = [], t = []; for (var c = a.c1; c <= a.c2; c++) { var x = getCell(sh, r, c); l.push(x); var s = x ? text(sh, x, look(x.s || 0)).t : ''; t.push(/[\t\n"]/.test(s) ? '"' + s.replace(/"/g, '""') + '"' : s); } rows.push(l); tsv.push(t.join('\t')); }
    clip = { rows: rows, r: a.r1, c: a.c1, id: sh.id, cut: cut, t: tsv.join('\n'), merges: sh.merges.filter(function (m) { return m[0] >= a.r1 && m[2] <= a.r2 && m[1] >= a.c1 && m[3] <= a.c2; }) };
    B.toast(B.t(cut ? 'تم القص، اختر المكان ثم اضغط لصق' : 'تم النسخ')); return clip.t;
  }
  function toClip(t) { var a = document.createElement('textarea'); a.value = t; a.setAttribute('style', 'position:fixed;left:-99px;top:0;width:9px;height:9px'); document.body.appendChild(a); a.select(); copying = true; try { document.execCommand('copy'); } catch (e) { /* stays in the editor's own clipboard */ } copying = false; document.body.removeChild(a); }
  var copying = false;
  function tsvRows(t) {
    var rows = [[]], cell = '', q = false, i = 0; t = t.replace(/\r\n?/g, '\n').replace(/\n$/, '');
    for (; i < t.length; i++) { var ch = t.charAt(i); if (q) { if (ch === '"') { if (t.charAt(i + 1) === '"') { cell += '"'; i++; } else q = false; } else cell += ch; } else if (ch === '"' && cell === '') q = true; else if (ch === '\t') { rows[rows.length - 1].push(cell); cell = ''; } else if (ch === '\n') { rows[rows.length - 1].push(cell); cell = ''; rows.push([]); } else cell += ch; }
    rows[rows.length - 1].push(cell); return rows;
  }
  function paste(t) {
    if (!ready()) return; var mine = clip && (t === undefined || t.replace(/\r\n?/g, '\n').replace(/\n$/, '') === clip.t), src = mine ? clip.rows : t ? tsvRows(t) : null; if (!src) return B.toast(B.t('لا يوجد شيء منسوخ'));
    var a = area(), h = src.length, w = src[0].length, nr = (a.r2 - a.r1 + 1) % h === 0 ? (a.r2 - a.r1 + 1) / h : 1, nc = (a.c2 - a.c1 + 1) % w === 0 ? (a.c2 - a.c1 + 1) / w : 1;
    act(function () {
      var ch = [], sh = own(sheet().id), ck = clip;
      if (mine && ck.cut && sheetIdx(ck.id) >= 0) { var from = own(ck.id), id0 = ck.id; src.forEach(function (l, i) { l.forEach(function (x, j) { if (x) { put(from, ck.r + i, ck.c + j, null); if (id0 === sh.id) ch.push([ck.r + i, ck.c + j]); } }); }); from.merges = from.merges.filter(function (m) { return ck.merges.indexOf(m) < 0; }); }
      for (var y = 0; y < nr; y++) for (var z = 0; z < nc; z++) src.forEach(function (l, i) { for (var j = 0; j < w; j++) {
        var x = l[j], r = a.r1 + y * h + i, c = a.c1 + z * w + j;
        if (!mine) { type(r, c, x === undefined ? '' : x, ch, 0, 0); continue; }
        var n = x ? Object.assign({}, x) : null; if (n) { delete n.ar; delete n.dt; if (n.f && !ck.cut) { n.f = FX.shift(n.f, r - ck.r - i, c - ck.c - j); n.nv = true; } } put(sh, r, c, n); ch.push([r, c]);
      } });
      if (mine && nr === 1 && nc === 1) sh.merges = sh.merges.filter(function (m) { return m[2] < a.r1 || m[0] >= a.r1 + h || m[3] < a.c1 || m[1] >= a.c1 + w; }).concat(ck.merges.map(function (m) { return [m[0] - ck.r + a.r1, m[1] - ck.c + a.c1, m[2] - ck.r + a.r1, m[3] - ck.c + a.c1]; }));
      if (mine && ck.cut) clip = null; settle.keep = false; settle(ch);
      if (nr === 1 && nc === 1) { S.r1 = a.r1; S.c1 = a.c1; S.r2 = a.r1 + h - 1; S.c2 = a.c1 + w - 1; }
    });
  }
  function pasteBtn() { if (clip) return paste(); B.host.call('getclip', '', function (r) { paste(r.text || ''); }); }
  function fillDown() {
    if (!ready()) return; var a = area(), one = a.r1 === a.r2; if (one && a.r1 === 1) return;
    act(function () {
      var sh = own(sheet().id), ch = []; for (var c = a.c1; c <= a.c2; c++) {
        var sr = one ? a.r1 - 1 : a.r1, x = getCell(sh, sr, c), y = !one && a.r2 - a.r1 > 1 ? getCell(sh, a.r1 + 1, c) : null, d = x && y && !x.f && !y.f && typeof x.v === 'number' && typeof y.v === 'number' ? y.v - x.v : null;
        for (var r = d !== null ? sr + 2 : sr + 1; r <= a.r2; r++) { var n = x ? Object.assign({}, x) : null; if (n) { delete n.ar; delete n.dt; if (n.f) { n.f = FX.shift(x.f, r - sr, 0); n.nv = true; } else if (d !== null) n.v = Number((x.v + d * (r - sr)).toPrecision(14)); } put(sh, r, c, n); ch.push([r, c]); }
      } settle.keep = false; settle(ch);
    });
  }
  function autosum() {
    if (!ready()) return; var a = area(), sh0 = sheet(), num = function (r, c) { var x = getCell(sh0, r, c); return !!x && typeof x.v === 'number'; };
    if (a.r1 !== a.r2 || a.c1 !== a.c2) {
      var side = a.r1 === a.r2; act(function () { var sh = own(sh0.id), ch = [], cells = []; if (side) cells.push([a.r1, a.c2 + (num(a.r1, a.c2) ? 1 : 0), addr(a.r1, a.c1) + ':' + addr(a.r1, num(a.r1, a.c2) ? a.c2 : a.c2 - 1)]); else for (var c = a.c1; c <= a.c2; c++) { var free = !getCell(sh, a.r2, c) || getCell(sh, a.r2, c).v === null; cells.push([free ? a.r2 : a.r2 + 1, c, addr(a.r1, c) + ':' + addr(free ? a.r2 - 1 : a.r2, c)]); }
        cells.forEach(function (q) { type(q[0], q[1], '=SUM(' + q[2] + ')', ch, 0, 0); }); settle(ch); }); return;
    }
    var r = S.r - 1, c = S.c; while (r > 0 && num(r, c)) r--; var ref = r < S.r - 1 ? addr(r + 1, c) + ':' + addr(S.r - 1, c) : null;
    if (!ref) { c = S.c - 1; while (c > 0 && num(S.r, c)) c--; ref = c < S.c - 1 ? addr(S.r, c + 1) + ':' + addr(S.r, S.c - 1) : ''; }
    edit('=SUM(' + ref + ')'); if (!ref) fx.setSelectionRange(5, 5);
  }
  function sort(dirn) {
    if (!ready()) return; var a = area(), sh0 = sheet(), key = S.c;
    if (a.r1 === a.r2) {   // the block of filled cells around the active one
      var has = function (r, c1, c2) { for (var c = c1; c <= c2; c++) { var x = getCell(sh0, r, c); if (x && x.v !== null) return true; } return false; }, hasC = function (c, r1, r2) { for (var r = r1; r <= r2; r++) { var x = getCell(sh0, r, c); if (x && x.v !== null) return true; } return false; }, go = true;
      while (go) { go = false; if (a.r1 > 1 && has(a.r1 - 1, a.c1, a.c2)) { a.r1--; go = true; } if (has(a.r2 + 1, a.c1, a.c2)) { a.r2++; go = true; } if (a.c1 > 1 && hasC(a.c1 - 1, a.r1, a.r2)) { a.c1--; go = true; } if (hasC(a.c2 + 1, a.r1, a.r2)) { a.c2++; go = true; } }
      var hd = getCell(sh0, a.r1, key), un = getCell(sh0, a.r1 + 1, key); if (hd && un && typeof hd.v === 'string' && (typeof un.v !== 'string' || (look(hd.s || 0).b && !look(un.s || 0).b))) a.r1++;
    }
    if (a.r2 <= a.r1) return B.toast(B.t('لا توجد صفوف كافية للترتيب'));
    if (sh0.merges.some(function (m) { return m[0] <= a.r2 && m[2] >= a.r1 && m[1] <= a.c2 && m[3] >= a.c1; })) return B.toast(B.t('لا يمكن ترتيب خلايا مدمجة'));
    act(function () {
      var sh = own(sh0.id), rows = [], ch = []; for (var r = a.r1; r <= a.r2; r++) { var l = []; for (var c = a.c1; c <= a.c2; c++) l.push(getCell(sh, r, c)); var k = getCell(sh, r, key); rows.push([k ? k.v : null, r, l]); }
      rows.sort(function (x, y) { if (x[0] === null || y[0] === null) return x[0] === y[0] ? x[1] - y[1] : x[0] === null ? 1 : -1; var q = typeof x[0] === 'string' && typeof y[0] === 'string' ? x[0].localeCompare(y[0], 'ar') : FX.isErr(x[0]) || FX.isErr(y[0]) ? 0 : FX.cmp(x[0], y[0]); return q * dirn || x[1] - y[1]; });
      rows.forEach(function (q, i) { q[2].forEach(function (x, j) { if (x && x.f && q[1] !== a.r1 + i) x = Object.assign({}, x, { f: FX.shift(x.f, a.r1 + i - q[1], 0), nv: true }); put(sh, a.r1 + i, a.c1 + j, x); ch.push([a.r1 + i, a.c1 + j]); }); }); settle.keep = false; settle(ch);
      S.r1 = a.r1; S.r2 = a.r2; S.c1 = a.c1; S.c2 = a.c2;
    });
  }
  function decimals(d) {
    var o = look(styleAt(sheet(), S.r, S.c)), code = typeof o.fmt === 'number' ? FX.FMT[o.fmt] || 'General' : o.fmt; if (FX.isDate(o.fmt)) return;
    if (/^general$/i.test(code)) { var x = getCell(sheet(), S.r, S.c), k = x && typeof x.v === 'number' ? (FX.general(x.v).split('.')[1] || '').length : 0; code = '0' + (k ? '.' + '0'.repeat(k) : ''); }
    code = code.split(';').map(function (s) { var m = /[0#?](\.(0+))?(?![0#?,.])/.exec(s); if (!m) return s; var n = Math.max(0, (m[2] || '').length + d); return s.slice(0, m.index + 1) + (n ? '.' + '0'.repeat(n) : '') + s.slice(m.index + m[0].length); }).join(';'); style({ fmt: code });
  }
  function borderMenu() {
    var run = function (k) { style(function (r, c, a) { if (k === 'none') return { border: { left: 0, right: 0, top: 0, bottom: 0 } }; if (k === 'all') return { border: { left: 1, right: 1, top: 1, bottom: 1 } }; if (k === 'bottom') return r === a.r2 ? { border: { bottom: 1 } } : {}; var b = {}, L = sheet().rtl ? 'right' : 'left', R = sheet().rtl ? 'left' : 'right'; if (r === a.r1) b.top = 1; if (r === a.r2) b.bottom = 1; if (c === a.c1) b[L] = 1; if (c === a.c2) b[R] = 1; return Object.keys(b).length ? { border: b } : {}; }); };
    B.menu('الحدود', [['border', 'كل الحدود', function () { run('all'); }], ['page', 'إطار خارجي', function () { run('out'); }], ['minus', 'خط سفلي', function () { run('bottom'); }], ['eraser', 'بلا حدود', function () { run('none'); }]]);
  }
  function numberMenu() {
    B.menu('تنسيق الأرقام', [[null, 'عام', function () { style({ fmt: 0 }); }], [null, 'رقم  1,234.50', function () { style({ fmt: 4 }); }], [null, 'رقم صحيح  1,235', function () { style({ fmt: 3 }); }], [null, 'محاسبي  (1,234.50)', function () { style({ fmt: '#,##0.00;(#,##0.00);"-"' }); }], [null, 'نسبة مئوية  %', function () { style({ fmt: 10 }); }],
      [null, 'تاريخ  31/12/2026', function () { style({ fmt: 'dd/mm/yyyy' }); }], [null, 'وقت  13:30', function () { style({ fmt: 20 }); }], [null, 'نص', function () { style({ fmt: 49 }); }], ['plus', 'زيادة المنازل العشرية', function () { decimals(1); }], ['minus', 'إنقاص المنازل العشرية', function () { decimals(-1); }]]);
  }
  function rowsMenu() {
    if (!ready()) return; var a = area(), nr = a.r2 - a.r1 + 1, nc = a.c2 - a.c1 + 1;
    B.menu('الصفوف والأعمدة', [['row', 'إدراج صف فوقه', function () { structure('row', a.r1, nr); }], ['row', 'إدراج صف تحته', function () { structure('row', a.r2 + 1, nr); }], ['rowdel', 'حذف الصف', function () { structure('row', a.r1, -nr); }],
      ['col', 'إدراج عمود قبله', function () { structure('col', a.c1, nc); }], ['col', 'إدراج عمود بعده', function () { structure('col', a.c2 + 1, nc); }], ['coldel', 'حذف العمود', function () { structure('col', a.c1, -nc); }],
      ['size', 'عرض العمود', function () { B.ask('عرض العمود', [{ label: 'العرض', type: 'number', value: Math.round(colPx(sheet(), a.c1) / 7 * 10) / 10 }], function (v) { v = Math.max(0, Math.min(255, +v || 0)); width(a.c1, a.c2, v * 7); }); }], ['spacing', 'ارتفاع الصف', function () { B.ask('ارتفاع الصف', [{ label: 'الارتفاع', type: 'number', value: Math.round(rowPx(sheet(), a.r1) * 0.75 * 10) / 10 }], function (v) { height(a.r1, a.r2, Math.max(0, Math.min(409, +v || 0)) * 4 / 3); }); }],
      ['expand', 'ملاءمة العرض للمحتوى', function () { fit(a.c1, a.c2); }], ['eraser', 'إخفاء الأعمدة المحددة', function () { act(function () { setCol(own(sheet().id), a.c1, a.c2, { hidden: '1' }); }); }], ['check', 'إظهار المخفي', function () { act(function () { var sh = own(sheet().id); sh.cols.slice().forEach(function (k) { if (k[2].hidden) setCol(sh, k[0], k[1], { hidden: '0' }); }); for (var r in sh.rows) if (sh.rows[r].a.hidden) delete ownRow(sh, +r).a.hidden; }); }]]);
  }
  function width(c1, c2, px) { act(function () { setCol(own(sheet().id), c1, c2, { width: String(Math.round(px / 7 * 100) / 100), customWidth: '1', hidden: '0' }); }); }
  function height(r1, r2, px) { act(function () { var sh = own(sheet().id); for (var r = r1; r <= Math.min(r2, r1 + 5000); r++) { var w = ownRow(sh, r); w.a.ht = String(Math.round(px * 0.75 * 100) / 100); w.a.customHeight = '1'; delete w.a.hidden; } }); }
  function fit(c1, c2) { act(function () { var sh = own(sheet().id); for (var c = c1; c <= Math.min(c2, sh.mc); c++) { var w = 30; for (var r in sh.rows) { var x = sh.rows[r].c[c]; if (x && x.v !== null && !merged(sh, +r, c)) { var o = look(x.s || 0); text(sh, x, o).t.split('\n').forEach(function (l) { w = Math.max(w, measure(l, fontOf(o)) + 12); }); } } setCol(sh, c, c, { width: String(Math.round(Math.min(w, 600) / 7 * 100) / 100), customWidth: '1' }); } }); }
  function moreMenu() {
    if (!ready()) return;
    B.menu('أوامر الخلايا', [['copy', 'نسخ', function () { toClip(copy()); }], ['cut', 'قص', function () { toClip(copy(true)); }], ['paste', 'لصق', pasteBtn], ['trash', 'مسح المحتوى', clear], ['eraser', 'مسح التنسيق', function () { act(function () { var sh = own(sheet().id); eachCell(function (r, c) { var x = getCell(sh, r, c); if (x && x.s) { x = Object.assign({}, x); delete x.s; put(sh, r, c, x.v === null && !x.f ? null : x); } }); }); }],
      ['down', 'ترتيب تصاعدي', function () { sort(1); }], ['up', 'ترتيب تنازلي', function () { sort(-1); }], ['rtl', 'عكس اتجاه الورقة', function () { act(function () { var sh = own(sheet().id); sh.rtl = !sh.rtl; }); place(); geo(); home(); }]]);
  }

  /* sheets */
  function addSheet() { if (ed && !commit()) return; var n = 1, like = sheet(); while (byName(B.t('ورقة') + n)) n++; ep++; ST = { sheets: ST.sheets.concat([{ id: nextId++, name: B.t('ورقة') + n, isNew: true, rows: {}, merges: [], cols: [], draw: [], dfh: 20, dfw: 64, grid: true, rtl: like.rtl, mr: 0, mc: 0, px: '', ep: 0 }]), ops: ST.ops }; cur = ST.sheets.length - 1; S = { r: 1, c: 1, r1: 1, c1: 1, r2: 1, c2: 1, ar: 1, ac: 1 }; push(); }
  function push() { hist.length = hp + 1; hist.push(mark()); hp = hist.length - 1; graph = null; after(); place(); home(); }
  function renameSheet(i) {
    B.ask('اسم الورقة', [{ label: 'الاسم', value: ST.sheets[i].name }], function (v) {
      v = v.trim(); if (!v || v === ST.sheets[i].name) return; if (/[\\\/?*\[\]:]/.test(v) || v.length > 31 || /^'|'$/.test(v) || (byName(v) && byName(v) !== ST.sheets[i])) return B.toast(B.t('هذا الاسم غير مقبول أو مستخدم'));
      var id = ST.sheets[i].id, from = ST.sheets[i].name; all(); act(function () { own(id).name = v; ST.ops = ST.ops.concat([{ rename: 1, id: id, from: from, to: v }]); ST.sheets.forEach(function (t) { rewriteAll(t, function (f) { return FX.rename(f, from, v); }); }); graph = null; });
    });
  }
  function delSheet(i) { if (ST.sheets.filter(function (s) { return !s.hidden; }).length < 2) return B.toast(B.t('لا يمكن حذف الورقة الوحيدة')); B.confirm('حذف هذه الورقة بكل ما فيها؟', 'حذف', function () { all(); var gone = ST.sheets[i]; ep++; ST = { sheets: ST.sheets.filter(function (s) { return s !== gone; }), ops: ST.ops.concat([{ gone: 1, id: gone.id, sheet: gone.name }]) }; ST.sheets.slice().forEach(function (t) { rewriteAll(t, function (f) { return dropSheet(f, gone.name); }); }); cur = Math.max(0, Math.min(i, ST.sheets.length - 1)); if (ST.sheets[cur].hidden) cur = sheetIdx(ST.sheets.filter(function (s) { return !s.hidden; })[0].id); push(); }); }
  function dropSheet(f, n) { var q = FX.quote(n).replace(/[.*+?^${}()|[\]\\]/g, '\\$&'), u = n.replace(/[.*+?^${}()|[\]\\]/g, '\\$&'); return f.replace(new RegExp("(?:'" + u.replace(/'/g, "''") + "'|" + q + '|\\b' + u + ')!\\$?[A-Za-z]{0,3}\\$?\\d*(?::\\$?[A-Za-z]{0,3}\\$?\\d*)?', 'g'), '#REF!'); }
  function go(i) {
    if (ed) { if (refMode()) { cur = i; geo(); place(); home(); render(true); tabs(); return; } if (!commit()) return; }
    S_[ST.sheets[cur].id] = [Object.assign({}, S), G.sl, grid.scrollTop]; cur = i; more = 0; var o = S_[ST.sheets[i].id]; S = o ? o[0] : { r: 1, c: 1, r1: 1, c1: 1, r2: 1, c2: 1, ar: 1, ac: 1 };
    geo(); place(); if (o) { G.sl = o[1]; grid.scrollTop = o[2]; } else home(); render(true); tabs(); state();
  }
  var S_ = {};
  function home() { grid.scrollTop = 0; G.sl = sheet().rtl ? X[NC + 1] : 0; render(true); }
  function tabs() {
    var t = B.$('tabs'); t.innerHTML = ''; t.appendChild(B.btn('plus', 'ورقة جديدة', addSheet));
    ST.sheets.forEach(function (s, i) { if (s.hidden) return; t.appendChild(B.h('button', { 'class': 'sh' + (i === cur ? ' on' : ''), type: 'button', dir: 'auto', text: s.name, onmousedown: function (e) { e.preventDefault(); }, onclick: function () { if (i !== cur) return go(i); if (ed) return; B.menu(s.name, [['rename', 'إعادة التسمية', function () { renameSheet(i); }], ['trash', 'حذف الورقة', function () { delSheet(i); }]]); } })); });
    t.appendChild(B.h('span', { id: 'sum' })); var on = t.querySelector('.on'); if (on && on.offsetLeft + on.offsetWidth > t.clientWidth) t.scrollLeft = on.offsetLeft - 40;
  }
  function state() {
    var sh = sheet(), s = styleAt(sh, S.r, S.c), o = look(s), a = area();
    if (!ed) { fx.value = input(getCell(sh, S.r, S.c), o); fx.dir = B.isRtl(fx.value) ? 'rtl' : 'ltr'; fx.readOnly = !!sh.chart; }
    B.$('ref').textContent = addr(S.r, S.c);
    ['bold', 'italic', 'underline', 'wrap'].forEach(function (k) { if (BT[k]) BT[k].classList.toggle('on', !!o[{ bold: 'b', italic: 'i', underline: 'u', wrap: 'wrap' }[k]]); });
    if (BT.size) BT.size.querySelector('span').textContent = o.sz;
    var e = B.$('sum'); if (e) { var n = 0, t = 0, k = 0; if ((a.r2 - a.r1) * (a.c2 - a.c1 + 1) < 100000 && (a.r1 !== a.r2 || a.c1 !== a.c2)) eachCell(function (r, c) { var x = getCell(sh, r, c); if (x && x.v !== null) { k++; if (typeof x.v === 'number') { n++; t += x.v; } } }); e.textContent = n > 1 ? B.t('المجموع') + ': ' + FX.format(t, '#,##0.##').t.replace(/\.$/, '') + '   ' + B.t('العدد') + ': ' + k : k > 1 ? B.t('العدد') + ': ' + k : ''; }
  }

  /* ---------------------------------------------------------------- toolbar and events */
  var BT = {};
  function bar() {
    var t = B.$('tools'), b = function (icon, label, run, short) { var e = B.btn(icon, label, run, short); BT[icon] = e; t.appendChild(e); }, sp = function () { t.appendChild(B.sep()); };
    b('bold', 'غامق', function () { toggle('b'); }); b('italic', 'مائل', function () { toggle('i'); }); b('underline', 'تحته خط', function () { toggle('u'); });
    b('size', 'حجم الخط', function () { B.menu('حجم الخط', [8, 9, 10, 11, 12, 14, 16, 18, 20, 24, 28, 36, 48].map(function (n) { return [null, String(n), function () { style({ sz: n }); }, true]; })); }, '11');
    b('font', 'الخط', function () { B.pickFont(function (f) { style({ name: f }); }); });
    b('color', 'لون الخط', function () { B.pickColor('لون الخط', false, function (c) { style({ color: c }); }); }); b('fill', 'لون الخلية', function () { B.pickColor('لون الخلية', true, function (c) { style({ fill: c }); }); }); sp();
    b('aright', 'محاذاة لليمين', function () { style({ h: 'right' }); }); b('acenter', 'توسيط', function () { style({ h: 'center', v: 'center' }); }); b('aleft', 'محاذاة لليسار', function () { style({ h: 'left' }); }); b('wrap', 'التفاف النص', function () { toggle('wrap'); }); b('merge', 'دمج الخلايا / فك الدمج', merge); b('border', 'الحدود', borderMenu); b('number', 'تنسيق الأرقام', numberMenu); sp();
    b('sum', 'جمع تلقائي', autosum); b('filldown', 'تعبئة للأسفل', fillDown); b('row', 'الصفوف والأعمدة', rowsMenu); sp();
    b('copy', 'نسخ', function () { toClip(copy()); }); b('paste', 'لصق', pasteBtn); b('trash', 'مسح المحتوى', clear); b('expand', 'أوامر أخرى', moreMenu); sp();
    b('zoomin', 'تكبير العرض', function () { zoom(Z * 1.15); }); b('zoomout', 'تصغير العرض', function () { zoom(Z / 1.15); });
  }
  function zoom(z) {
    z = Math.max(0.4, Math.min(3, z)); var c = find(X, sheet().rtl ? X[NC + 1] - G.sl - grid.clientWidth : G.sl, NC), r = find(Y, grid.scrollTop, NR); Z = z; geo();
    grid.scrollTop = Y[r]; G.sl = sheet().rtl ? X[NC + 1] - X[c] - grid.clientWidth : X[c]; render(true);
  }
  function at(x, y) { var b = grid.getBoundingClientRect(), px = x - b.left + G.sl, py = y - b.top + grid.scrollTop; if (sheet().rtl) px = X[NC + 1] - px; return [find(Y, Math.max(0, py), NR), find(X, Math.max(0, px), NC)]; }
  function start() {
    var V = B.$('view'); document.body.classList.add('sheeton'); B.$('doc').style.display = 'none';
    [['corner'], ['colh', 1], ['rowh', 1], ['grid']].forEach(function (q) { V.appendChild(B.h('div', { id: q[0] }, q[1] ? B.h('div', {}) : null)); }); grid = B.$('grid');
    grid.appendChild(B.h('div', { id: 'space' }, B.h('div', { id: 'cells' }), B.h('div', { id: 'selbox' }, B.h('i', { 'class': 'a' }), B.h('i', { 'class': 'z' }))));
    fx = B.h('textarea', { id: 'fx', rows: '1', spellcheck: 'false', autocapitalize: 'off', autocomplete: 'off', 'aria-label': B.t('محتوى الخلية') });
    var fb = B.$('fxbar'), no = B.btn('close', 'إلغاء', cancel), ok = B.btn('check', 'موافق', function () { if (commit()) moveBy(1, 0); }); fb.appendChild(B.h('span', { id: 'ref' })); fb.appendChild(fx); fb.appendChild(no); fb.appendChild(ok);
    bar();
    var av = B.path(wbDoc.documentElement, 'bookViews', 'workbookView'), ai = av ? +av.getAttribute('activeTab') || 0 : 0; cur = ST.sheets[ai] && !ST.sheets[ai].hidden ? ai : Math.max(0, ST.sheets.map(function (s) { return !s.hidden; }).indexOf(true));
    if (!B.info.desktop) Z = 1.05; var sh = sheet(), miss = [];
    for (var r in sh.rows) for (var c in sh.rows[r].c) if (sh.rows[r].c[c].nv) miss.push(sh.id + ':' + r + ':' + c);
    if (miss.length) { ep++; ST = { sheets: ST.sheets.slice(), ops: [] }; recalc([], miss); ST.sheets = ST.sheets.map(function (n) { var o = ORIG[n.id]; return n === o ? o : Object.assign(o, { rows: mergeRows(o.rows, n.rows) }); }); }
    geo(); place(); hist = [mark()]; hp = 0; saved = ST; home(); tabs(); state();

    grid.addEventListener('scroll', function () { if (!grid._r) grid._r = requestAnimationFrame(function () { grid._r = 0; if (grid.scrollTop + grid.clientHeight > Y[NR + 1] - 60 && NR < MAXR) { more += 200; geo(); } render(); }); });
    window.addEventListener('resize', function () { render(true); if (ed || document.activeElement === fx) show(ed ? ed.r : S.r, ed ? ed.c : S.c); });
    var drag = null, touched = 0, tap = null;
    document.addEventListener('touchstart', function () { touched = Date.now(); }, true);
    var inside = function (e) { var b = grid.getBoundingClientRect(); return e.clientX - b.left < grid.clientWidth && e.clientY - b.top < grid.clientHeight; };
    grid.addEventListener('mousedown', function (e) {
      if (e.button || !inside(e)) return; e.preventDefault(); var p = at(e.clientX, e.clientY), touch = Date.now() - touched < 1200; tap = null;
      if (refMode()) { drag = { ref: p }; putRef(p[0], p[1], p[0], p[1]); return; }
      var same = p[0] >= S.r && p[1] >= S.c && merged(sheet(), p[0], p[1]) ? (merged(sheet(), p[0], p[1])[0] === S.r && merged(sheet(), p[0], p[1])[1] === S.c) : p[0] === S.r && p[1] === S.c; if (S.r1 !== S.r2 || S.c1 !== S.c2) same = same && !!merged(sheet(), S.r, S.c);
      if (ed) { if (same) return; if (!commit()) return; }
      if (same && touch) { tap = p; return; }
      if (e.shiftKey) select(S.ar, S.ac, p[0], p[1], true); else select(p[0], p[1]); if (!touch) drag = { from: [S.ar, S.ac] };
    });
    document.addEventListener('mousemove', function (e) { if (!drag || !(e.buttons & 1)) { drag = null; return; } if (drag.w) return resize(e.clientX, e.clientY); var p = at(e.clientX, e.clientY); if (drag.ref) putRef(drag.ref[0], drag.ref[1], p[0], p[1]); else select(drag.from[0], drag.from[1], p[0], p[1], true); });
    document.addEventListener('mouseup', function (e) { if (drag && drag.w) resizeEnd(e.clientX, e.clientY); drag = null; });
    grid.addEventListener('click', function () { if (tap) { tap = null; edit(); } });
    grid.addEventListener('dblclick', function (e) { if (inside(e) && !ed) edit(); });
    grid.addEventListener('contextmenu', function (e) { e.preventDefault(); if (ed || !inside(e)) return; var p = at(e.clientX, e.clientY); if (p[0] < S.r1 || p[0] > S.r2 || p[1] < S.c1 || p[1] > S.c2) select(p[0], p[1]); moreMenu(); });
    // selection handles for fingers
    Array.prototype.forEach.call(document.querySelectorAll('#selbox i'), function (h) {
      h.addEventListener('touchstart', function (e) { e.preventDefault(); e.stopPropagation(); if (ed && !commit()) return; var first = h.className === 'a'; if (sheet().rtl) { h._a = first ? [S.r2, S.c1] : [S.r1, S.c2]; } else h._a = first ? [S.r2, S.c2] : [S.r1, S.c1]; }, { passive: false });
      h.addEventListener('touchmove', function (e) {
        e.preventDefault(); if (!h._a) return; var t = e.touches[0], b = grid.getBoundingClientRect(), p = at(t.clientX, t.clientY); select(h._a[0], h._a[1], p[0], p[1], true);
        if (t.clientY > b.bottom - 30) grid.scrollTop += 14; else if (t.clientY < b.top + 24) grid.scrollTop -= 14; if (t.clientX > b.right - 24) G.sl += 14; else if (t.clientX < b.left + 24) G.sl -= 14;
      }, { passive: false });
      h.addEventListener('touchend', function (e) { e.preventDefault(); if (h._a) { S.r = S.r1; S.c = S.c1; S.ar = S.r1; S.ac = S.c1; state(); } h._a = null; }, { passive: false });
    });
    // headers: select a whole row / column, drag the edge to resize
    function resize(x, y) { if (!drag.w) return; drag.now = [x, y]; var d = drag.axis === 'c' ? (x - drag.x) * (sheet().rtl ? -1 : 1) : y - drag.y; drag.size = Math.max(0, drag.was + d); B.$('ref').textContent = Math.round(drag.size / Z); }
    function resizeEnd(x, y) { resize(x, y); if (Math.abs(drag.size - drag.was) < 2) return; if (drag.axis === 'c') width(S.c1 <= drag.w && S.c2 >= drag.w && S.r2 >= MAXR ? S.c1 : drag.w, S.c1 <= drag.w && S.c2 >= drag.w && S.r2 >= MAXR ? S.c2 : drag.w, drag.size / Z); else height(drag.w, drag.w, drag.size / Z); }
    ['colh', 'rowh'].forEach(function (k) {
      var h = B.$(k), ax = k === 'colh' ? 'c' : 'r', attr = 'data-' + ax;
      var grab = function (e, x, y) { var t = e.target.closest('.hd'); if (!t) return false; var n = +t.getAttribute(attr); if (e.target.tagName === 'I') { if (ed && !commit()) return false; drag = { w: n, axis: ax, x: x, y: y, was: ax === 'c' ? X[n + 1] - X[n] : Y[n + 1] - Y[n] }; drag.size = drag.was; return true; } return n; };
      h.addEventListener('mousedown', function (e) { e.preventDefault(); if (e.button) return; var n = grab(e, e.clientX, e.clientY); if (n === false || n === true) return; if (ed && !commit()) return; if (ax === 'c') select(1, e.shiftKey ? S.ac : n, MAXR, n); else select(e.shiftKey ? S.ar : n, 1, n, MAXC); });
      h.addEventListener('dblclick', function (e) { if (ax === 'c' && e.target.tagName === 'I') { var n = +e.target.parentNode.getAttribute(attr); fit(n, n); } });
      h.addEventListener('touchstart', function (e) { if (e.target.tagName === 'I') { e.preventDefault(); grab(e, e.touches[0].clientX, e.touches[0].clientY); } }, { passive: false });
      h.addEventListener('touchmove', function (e) { if (drag && drag.w) { e.preventDefault(); resize(e.touches[0].clientX, e.touches[0].clientY); } }, { passive: false });
      h.addEventListener('touchend', function () { if (drag && drag.w) { resizeEnd(drag.now ? drag.now[0] : drag.x, drag.now ? drag.now[1] : drag.y); drag = null; } });
    });
    B.$('corner').addEventListener('mousedown', function (e) { e.preventDefault(); if (ed && !commit()) return; select(1, 1, Math.max(1, sheet().mr), Math.max(1, sheet().mc)); });
    fx.addEventListener('focus', function () { if (!ed && !sheet().chart) { ed = { id: sheet().id, r: S.r, c: S.c, was: fx.value, ref: null }; if (!B.info.desktop) setTimeout(show, 350); } });
    fx.addEventListener('input', function () { if (!ed) return; ed.ref = null; fx.dir = B.isRtl(fx.value) ? 'rtl' : 'ltr'; render(true); });
    fx.addEventListener('mousedown', function () { if (ed) ed.ref = null; });
    fx.addEventListener('keydown', function (e) {
      var k = e.keyCode; if (k === 229) return;
      if (k === 13 && !e.altKey ) { e.preventDefault(); if (e.ctrlKey) { commit(true); return; } if (commit()) moveBy(e.shiftKey ? -1 : 1, 0); } else if (k === 13) { e.preventDefault(); document.execCommand('insertText', false, '\n'); }
      else if (k === 9) { e.preventDefault(); if (commit()) moveBy(0, e.shiftKey ? -1 : 1); } else if (k === 27) { e.preventDefault(); e.stopPropagation(); cancel(); }
      else if (k >= 37 && k <= 40 && ed && ed.fresh) { e.preventDefault(); var d = arrow(k); if (commit()) moveBy(d[0], d[1]); }
      e.stopPropagation(); if ((e.ctrlKey || e.metaKey) && (k === 83 || k === 80 || k === 70)) { document.dispatchEvent(new KeyboardEvent('keydown', { keyCode: k, ctrlKey: true, shiftKey: e.shiftKey })); e.preventDefault(); }
    });
    function arrow(k) { var x = sheet().rtl ? -1 : 1; return k === 37 ? [0, -x] : k === 39 ? [0, x] : k === 38 ? [-1, 0] : [1, 0]; }
    document.addEventListener('keydown', function (e) {
      if (ed || e.defaultPrevented || /^(INPUT|TEXTAREA)$/.test(e.target.tagName) || B.$('sheet').className) return; var k = e.keyCode, m = e.ctrlKey || e.metaKey;
      if (k >= 37 && k <= 40) { e.preventDefault(); var d = arrow(k); (m ? jump : moveBy)(d[0], d[1], e.shiftKey); }
      else if (k === 13) { e.preventDefault(); moveBy(e.shiftKey ? -1 : 1, 0); } else if (k === 9) { e.preventDefault(); moveBy(0, e.shiftKey ? -1 : 1); } else if (k === 46 || k === 8) { e.preventDefault(); clear(); } else if (k === 113) { e.preventDefault(); edit(); }
      else if (k === 33 || k === 34) { e.preventDefault(); moveBy((k === 33 ? -1 : 1) * Math.max(1, Math.floor(grid.clientHeight / (sheet().dfh * Z)) - 1), 0, e.shiftKey); } else if (k === 36) { e.preventDefault(); select(m ? 1 : S.r, 1); show(); } else if (k === 35 && m) { e.preventDefault(); select(Math.max(1, sheet().mr), Math.max(1, sheet().mc)); show(); }
      else if (m && k === 65) { e.preventDefault(); select(1, 1, Math.max(1, sheet().mr), Math.max(1, sheet().mc)); } else if (m && (k === 66 || k === 73 || k === 85)) { e.preventDefault(); toggle({ 66: 'b', 73: 'i', 85: 'u' }[k]); } else if (m && k === 68) { e.preventDefault(); fillDown(); }
      else if (!m && !e.altKey && e.key && e.key.length === 1) { edit(''); if (ed) ed.fresh = true; } else if (k === 229) { edit(''); }
    });
    document.addEventListener('copy', function (e) { if (copying || ed || /^(INPUT|TEXTAREA)$/.test(e.target.tagName)) return; e.preventDefault(); e.clipboardData.setData('text/plain', copy()); });
    document.addEventListener('cut', function (e) { if (ed || /^(INPUT|TEXTAREA)$/.test(e.target.tagName)) return; e.preventDefault(); e.clipboardData.setData('text/plain', copy(true)); });
    document.addEventListener('paste', function (e) { if (ed || /^(INPUT|TEXTAREA)$/.test(e.target.tagName)) return; e.preventDefault(); paste(e.clipboardData.getData('text/plain')); });
    var pinch = 0, z0 = 1, dist = function (t) { return Math.hypot(t[0].clientX - t[1].clientX, t[0].clientY - t[1].clientY); };
    grid.addEventListener('touchstart', function (e) { if (e.touches.length === 2) { pinch = dist(e.touches); z0 = Z; } }); grid.addEventListener('touchmove', function (e) { if (pinch && e.touches.length === 2) { e.preventDefault(); zoom(z0 * dist(e.touches) / pinch); } }, { passive: false }); grid.addEventListener('touchend', function () { pinch = 0; });
    grid.addEventListener('wheel', function (e) { if (e.ctrlKey) { e.preventDefault(); zoom(Z * (e.deltaY < 0 ? 1.1 : 1 / 1.1)); } }, { passive: false });
  }
  /** Values worked out at opening are shown, but the rows still count as untouched. */
  function mergeRows(a, b) { for (var r in b) if (a[r] !== b[r]) a[r] = { a: a[r].a, c: b[r].c, raw: a[r].raw, shf: a[r].shf }; return a; }

  /* ---------------------------------------------------------------- saving */
  function rowXml(sh, r, w) {
    if (w.raw && !w.shf) return w.raw; var q = sh.px || '', a = '', out = ''; for (var k in w.a) a += ' ' + k + '="' + B.esc(w.a[k]) + '"';
    for (var c in w.c) {
      var x = w.c[c], s = '<' + q + 'c r="' + addr(r, +c) + '"' + (x.s ? ' s="' + x.s + '"' : ''), v = x.v, body = ''; for (k in x.x || {}) s += ' ' + k + '="' + x.x[k] + '"';
      if (x.dt) body += x.dt; else if (x.f) body += '<' + q + 'f' + (x.ar ? ' t="array" ref="' + x.ar + '"' : '') + '>' + B.esc(x.f) + '</' + q + 'f>';
      if (v !== null && !x.nv) {
        if (typeof v === 'number') body += '<' + q + 'v>' + v + '</' + q + 'v>'; else if (typeof v === 'boolean') { s += ' t="b"'; body += '<' + q + 'v>' + (v ? 1 : 0) + '</' + q + 'v>'; } else if (FX.isErr(v)) { s += ' t="e"'; body += '<' + q + 'v>' + B.esc(v.e) + '</' + q + 'v>'; }
        else if (x.f) { s += ' t="str"'; body += '<' + q + 'v>' + B.esc(v) + '</' + q + 'v>'; } else if (x.si !== undefined) { s += ' t="s"'; body += '<' + q + 'v>' + x.si + '</' + q + 'v>'; }
        else { s += ' t="inlineStr"'; body += '<' + q + 'is><' + q + 't xml:space="preserve">' + B.esc(v) + '</' + q + 't></' + q + 'is>'; }
      }
      out += s + (body ? '>' + body + '</' + q + 'c>' : '/>');
    }
    return '<' + q + 'row r="' + r + '"' + a + (out ? '>' + out + '</' + q + 'row>' : '/>');
  }
  var AFTER = ['sheetPr', 'dimension', 'sheetViews', 'sheetFormatPr', 'cols', 'sheetData', 'sheetCalcPr', 'sheetProtection', 'protectedRanges', 'scenarios', 'autoFilter', 'sortState', 'dataConsolidate', 'customSheetViews', 'mergeCells', 'phoneticPr', 'conditionalFormatting', 'dataValidations', 'hyperlinks', 'printOptions', 'pageMargins', 'pageSetup', 'headerFooter', 'rowBreaks', 'colBreaks', 'customProperties', 'cellWatches', 'ignoredErrors', 'smartTags', 'drawing', 'legacyDrawing', 'legacyDrawingHF', 'picture', 'oleObjects', 'controls', 'webPublishItems', 'tableParts', 'extLst'];
  function slot(w, name) { var e = B.kid(w, name); if (e) return e; e = w.ownerDocument.createElementNS(w.namespaceURI, (w.prefix ? w.prefix + ':' : '') + name); var i = AFTER.indexOf(name), ref = null; B.kids(w).forEach(function (c) { if (!ref && AFTER.indexOf(c.localName) > i) ref = c; }); w.insertBefore(e, ref); return e; }
  function sqref(s, op) { return s.split(/\s+/).map(function (x) { var q = FX.adjust(x, op.sheet, op); return /#REF!/.test(q) ? '' : q; }).filter(Boolean).join(' '); }
  /** Moves what refers to cells outside the cells themselves: rules, links, breaks. */
  function opsHead(w, id) {
    var nm = ORIG[id].name;
    ST.ops.forEach(function (op) {
      var fix = op.rename ? function (f) { return FX.rename(f, op.from, op.to); } : op.gone ? function (f) { return dropSheet(f, op.sheet); } : function (f) { return FX.adjust(f, nm, op); };
      ['formula', 'formula1', 'formula2', 'f'].forEach(function (t) { B.all(w, t).forEach(function (e) { if (e.localName === 'f' && !/excel\/2006\/main/.test(e.namespaceURI)) return; var n = fix(e.textContent); if (n !== e.textContent) e.textContent = n; }); });
      B.all(w, 'hyperlink').forEach(function (e) { var l = e.getAttribute('location'); if (l) { var n = fix(l); if (n !== l) e.setAttribute('location', n); } });
      if (op.rename && op.id === id) nm = op.to; if (op.id !== id || op.rename || op.gone) return;
      ['conditionalFormatting', 'dataValidation', 'protectedRange', 'ignoredError'].forEach(function (t) { B.all(w, t).forEach(function (e) { if (!e.hasAttribute('sqref')) return; var s = sqref(e.getAttribute('sqref'), op); if (s) e.setAttribute('sqref', s); else drop(e); }); });
      B.all(w, 'sqref').forEach(function (e) { e.textContent = sqref(e.textContent, op) || 'A1'; });
      ['autoFilter', 'sortState', 'sortCondition', 'hyperlink'].forEach(function (t) { B.all(w, t).forEach(function (e) { if (!e.hasAttribute('ref')) return; var s = sqref(e.getAttribute('ref'), op); if (s) e.setAttribute('ref', s); else drop(e); }); });
      B.kids(B.kid(w, op.axis === 'row' ? 'rowBreaks' : 'colBreaks'), 'brk').forEach(function (e) { var q = FX.move(+e.getAttribute('id') + 1, op.at, op.n); if (q === null) drop(e); else e.setAttribute('id', q - 1); });
    });
    ['hyperlinks', 'dataValidations', 'protectedRanges', 'ignoredErrors'].forEach(function (t) { var e = B.kid(w, t); if (e) { if (!B.kids(e).length) w.removeChild(e); else if (e.hasAttribute('count')) e.setAttribute('count', B.kids(e).length); } });
  }
  function drop(e) { if (e.parentNode) e.parentNode.removeChild(e); }
  function other(part, fn) { var t = base(part); if (!t) return; var d = B.parse(t); if (fn(d) === false) { delete pkg.text[part]; return; } pkg.text[part] = B.ser(d); }
  function sheetXml(sh) {
    var d, w; if (sh.isNew) d = B.parse('<worksheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main" xmlns:r="' + B.REL + '"><sheetViews><sheetView workbookViewId="0"/></sheetViews><sheetFormatPr defaultRowHeight="15"/><sheetData/></worksheet>'); else { need(ORIG[sh.id]); d = HEAD[sh.id].cloneNode(true); }
    w = d.documentElement; if (!sh.isNew) opsHead(w, sh.id);
    var sv = B.path(w, 'sheetViews', 'sheetView'); if (sv) { if (sh.rtl) sv.setAttribute('rightToLeft', '1'); else sv.removeAttribute('rightToLeft'); B.kids(sv, 'selection').forEach(function (e) { if (ST.ops.length) drop(e); }); }
    if (sh.cols.length) { var cs = slot(w, 'cols'); while (cs.firstChild) cs.removeChild(cs.firstChild); sh.cols.forEach(function (k) { var e = d.createElementNS(w.namespaceURI, (w.prefix ? w.prefix + ':' : '') + 'col'); e.setAttribute('min', k[0]); e.setAttribute('max', k[1]); for (var a in k[2]) e.setAttribute(a, k[2][a]); cs.appendChild(e); }); } else if (B.kid(w, 'cols')) drop(B.kid(w, 'cols'));
    if (sh.merges.length) { var mc = slot(w, 'mergeCells'); while (mc.firstChild) mc.removeChild(mc.firstChild); mc.setAttribute('count', sh.merges.length); sh.merges.forEach(function (m) { var e = d.createElementNS(w.namespaceURI, (w.prefix ? w.prefix + ':' : '') + 'mergeCell'); e.setAttribute('ref', addr(m[0], m[1]) + ':' + addr(m[2], m[3])); mc.appendChild(e); }); } else if (B.kid(w, 'mergeCells')) drop(B.kid(w, 'mergeCells'));
    var dm = B.kid(w, 'dimension'); if (dm) dm.setAttribute('ref', 'A1' + (sh.mr > 1 || sh.mc > 1 ? ':' + addr(Math.max(1, sh.mr), Math.max(1, sh.mc)) : ''));
    slot(w, 'sheetData'); var rows = ''; for (var r in sh.rows) rows += rowXml(sh, +r, sh.rows[r]); var q = sh.px || '';
    return B.ser(d).replace(new RegExp('<' + q + 'sheetData\\s*/>'), function () { return '<' + q + 'sheetData>' + rows + '</' + q + 'sheetData>'; });
  }
  var REG = {}, wrote = [];
  function collect() {
    wrote.forEach(function (p) { delete pkg.text[p]; }); wrote = [];
    var keep = function (p) { if (wrote.indexOf(p) < 0) wrote.push(p); };
    var same = ST.sheets.length === Object.keys(ORIG).length && ST.sheets.every(function (s) { return s === ORIG[s.id]; }) && !ST.ops.length;
    if (same) { if (Object.keys(REG).length === 0) return; }
    if (ST.ops.length) all();
    ST.sheets.forEach(function (sh) { if (sh.chart || (sh === ORIG[sh.id] && !ST.ops.length)) return;
      if (sh.isNew && !REG[sh.id]) { var n = 1; while (pkg.parts[dir + '/worksheets/sheet' + n + '.xml'] || pkg.del[dir + '/worksheets/sheet' + n + '.xml']) n++; var p = dir + '/worksheets/sheet' + n + '.xml'; pkg.setType(p, 'application/vnd.openxmlformats-officedocument.spreadsheetml.worksheet+xml'); REG[sh.id] = { part: p, rid: pkg.addRel(wbPart, 'worksheet', 'worksheets/sheet' + n + '.xml') }; }
      var part = sh.isNew ? REG[sh.id].part : sh.part; pkg.put(part, sheetXml(sh)); if (!sh.isNew) keep(part);
    });
    for (var id in REG) if (sheetIdx(+id) < 0) { pkg.removeRel(wbPart, REG[id].rid); pkg.setType(REG[id].part, null); pkg.remove(REG[id].part); delete pkg.del[REG[id].part]; delete REG[id]; }
    if (stDirty) { pkg.text[stPart] = B.ser(SD); pkg.parts[stPart] = true; }
    if (ST.ops.length) ST.sheets.forEach(function (sh) {   // pictures, charts and comments that hang on cells
      if (sh.isNew || sh.chart) return; var rels = pkg.rels(sh.part), mine = ST.ops.filter(function (o) { return o.id === sh.id && o.axis; });
      for (var k in rels) { var t = rels[k];
        if (t.type === 'drawing') {
          if (mine.length) { keep(t.target); other(t.target, function (d) { mine.forEach(function (op) { ['from', 'to'].forEach(function (g) { B.all(d, g).forEach(function (e) { var x = B.kid(e, op.axis); if (!x) return; var q = FX.move(+x.textContent + 1, op.at, op.n); x.textContent = (q === null ? op.at : q) - 1; }); }); }); }); }
          var rr = pkg.rels(t.target); for (var j in rr) if (rr[j].type === 'chart') { keep(rr[j].target); other(rr[j].target, function (d) { var hit = false; B.all(d, 'f').forEach(function (e) { var n = opsText(e.textContent); if (n !== e.textContent) { e.textContent = n; hit = true; } }); return hit; }); }
        } else if (t.type === 'comments' && mine.length) { keep(t.target); other(t.target, function (d) { mine.forEach(function (op) { B.all(d, 'comment').forEach(function (e) { var s = sqref(e.getAttribute('ref'), op); if (s) e.setAttribute('ref', s); else drop(e); }); }); }); }
        else if (t.type === 'vmlDrawing' && mine.length && base(t.target)) { keep(t.target); var x = base(t.target); mine.forEach(function (op) { x = x.replace(op.axis === 'row' ? /(<x:Row>)(\d+)(?=<\/x:Row>)/g : /(<x:Column>)(\d+)(?=<\/x:Column>)/g, function (_, a, v) { var q = FX.move(+v + 1, op.at, op.n); return a + ((q === null ? op.at : q) - 1); }); }); pkg.text[t.target] = x; }
      }
    });
    for (id in GONE) if (sheetIdx(+id) >= 0) {   // deleted, saved, then brought back by undo
      var g = ORIG[id]; if (pkg.text[g.part] === undefined) { pkg.put(g.part, base(g.part)); keep(g.part); } pkg.setType(g.part, 'application/vnd.openxmlformats-officedocument.spreadsheetml.worksheet+xml'); RID[id] = pkg.addRel(wbPart, 'worksheet', g.part.slice(dir.length + 1)); delete GONE[id];
    }
    var wd = B.parse(wbText), wr = wd.documentElement, list = B.kid(wr, 'sheets'), els = B.kids(list, 'sheet'), maxId = els.reduce(function (m, e) { return Math.max(m, +e.getAttribute('sheetId')); }, 0);
    els.forEach(drop);
    ST.sheets.forEach(function (sh) {
      var e; if (sh.isNew) { e = wd.createElementNS(wr.namespaceURI, (wr.prefix ? wr.prefix + ':' : '') + 'sheet'); e.setAttribute('sheetId', ++maxId); e.setAttributeNS(B.REL, 'r:id', REG[sh.id].rid); } else { e = els[sh.el]; if (RID[sh.id]) e.setAttributeNS(B.REL, 'r:id', RID[sh.id]); }
      e.setAttribute('name', sh.name); list.appendChild(e);
    });
    var pos = {}; ST.sheets.forEach(function (s, i) { if (!s.isNew) pos[s.el] = i; });
    B.all(wr, 'definedName').forEach(function (e) {
      var l = e.getAttribute('localSheetId'), t = e.textContent; if (l !== null) { if (pos[l] === undefined) return drop(e); e.setAttribute('localSheetId', pos[l]); }
      t = opsText(t); if (t !== e.textContent) e.textContent = t;
    });
    var dn = B.kid(wr, 'definedNames'); if (dn && !B.kids(dn).length) drop(dn);
    B.all(wr, 'workbookView').forEach(function (v) { if (+v.getAttribute('activeTab') >= ST.sheets.length) v.setAttribute('activeTab', '0'); if (+v.getAttribute('firstSheet') >= ST.sheets.length) v.removeAttribute('firstSheet'); });
    var cp = B.kid(wr, 'calcPr'); if (!cp) { cp = wd.createElementNS(wr.namespaceURI, (wr.prefix ? wr.prefix + ':' : '') + 'calcPr'); var ref = null; B.kids(wr).forEach(function (c) { if (!ref && ['oleSize', 'customWorkbookViews', 'pivotCaches', 'smartTagPr', 'smartTagTypes', 'webPublishing', 'fileRecoveryPr', 'webPublishObjects', 'extLst'].indexOf(c.localName) >= 0) ref = c; }); wr.insertBefore(cp, ref); }
    cp.setAttribute('fullCalcOnLoad', '1'); keep(wbPart); pkg.text[wbPart] = B.ser(wd);
    var chain = relPart('calcChain', null); if (chain && pkg.has(chain)) { for (var c in wbRels) if (wbRels[c].type === 'calcChain') pkg.removeRel(wbPart, c); pkg.setType(chain, null); pkg.remove(chain); }
    for (id in ORIG) { var o = ORIG[id]; if (sheetIdx(+id) < 0 && !GONE[id]) { base(o.part); pkg.removeRel(wbPart, RID[id] || els[o.el].getAttributeNS(B.REL, 'id')); pkg.setType(o.part, null); pkg.remove(o.part); GONE[id] = 1; } }
  }
  var GONE = {}, RID = {};

  function findNext(t) {
    var sh = sheet(), f = t.toLowerCase(), hit = null, first = null;
    for (var r in sh.rows) for (var c in sh.rows[r].c) { var x = sh.rows[r].c[c]; if (x.v === null) continue; if (text(sh, x, look(x.s || 0)).t.toLowerCase().indexOf(f) < 0 && String(x.v).toLowerCase().indexOf(f) < 0) continue; if (!first) first = [+r, +c]; if (!hit && (+r > S.r || (+r === S.r && +c > S.c))) hit = [+r, +c]; }
    hit = hit || first; if (!hit) return false; select(hit[0], hit[1]); show(); return true;
  }
  function replaceAll(f, t) {
    var n = 0, rx = new RegExp(f.replace(/[.*+?^${}()|[\]\\]/g, '\\$&'), 'gi'), sh0 = sheet(), todo = [];
    for (var r in sh0.rows) for (var c in sh0.rows[r].c) { var x = sh0.rows[r].c[c]; if (x.v === null || x.f || x.ar || x.dt || typeof x.v === 'object') continue; var s = String(x.v), k = s.replace(rx, function () { n++; return t; }); if (k !== s) todo.push([+r, +c, typeof x.v === 'string' && FX.toNum(k) !== null ? "'" + k : k]); }
    if (todo.length) act(function () { var ch = []; todo.forEach(function (q) { type(q[0], q[1], q[2], ch, 0, 0); }); settle(ch); }); return n;
  }
  return {
    start: start, commit: function () { if (ed && !commit()) throw new Error(B.t('الصيغة غير صحيحة، راجعها')); }, collect: function () { collect(); saved = ST; }, undo: function () { step(-1); }, redo: function () { step(1); },
    back: function () { if (ed) { cancel(); return true; } return false; }, find: findNext, replaceAll: replaceAll,
    test: { get: function (r, c) { return getCell(sheet(), r, c); }, sel: select, type: function (r, c, t) { select(r, c); edit(t); return commit(); }, structure: structure, go: go, style: style, st: function () { return ST; } }
  };
};
