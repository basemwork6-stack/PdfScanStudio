/* Slides editor. The XML tree of each slide is the document itself: drawing reads it, editing changes it,
 * and undo keeps the earlier text of the slides that changed. */
'use strict';
B.pptx = function () {
  var pkg = B.pkg, E = 9525, main = 'ppt/presentation.xml';
  B.kids((pkg.xml('_rels/.rels') || {}).documentElement, 'Relationship').forEach(function (r) { if (/\/officeDocument$/.test(r.getAttribute('Type'))) main = r.getAttribute('Target').replace(/^\//, ''); });
  var BASE = {}; function base(n) { if (!(n in BASE)) BASE[n] = pkg.read(n); return BASE[n]; }
  var mainText = base(main), pres = B.parse(mainText), mainRels = pkg.rels(main), dir = main.slice(0, main.lastIndexOf('/')), sz = B.kid(pres.documentElement, 'sldSz');
  var W = (sz ? +sz.getAttribute('cx') : 12192000) / E, H = (sz ? +sz.getAttribute('cy') : 6858000) / E, seq = 0;

  /* ---------------------------------------------------------------- slides, layouts, masters */
  // slide: {id, part, doc, xml, links: [{id, type, target, ext}], el: index in the original list}; replaced, never changed
  var ST = [], ORIG = {}, nextId = 1, cur = 0, LAY = {};
  function linksOf(part) { var r = pkg.rels(part), o = []; for (var k in r) o.push({ id: k, type: r[k].type, target: r[k].target, ext: r[k].ext }); return o; }
  B.kids(B.kid(pres.documentElement, 'sldIdLst'), 'sldId').forEach(function (e, i) {
    var rel = mainRels[e.getAttributeNS(B.REL, 'id')]; if (!rel || !pkg.has(rel.target)) return;
    var s = { id: nextId++, part: rel.target, xml: base(rel.target), links: linksOf(rel.target), el: i, sid: e.getAttribute('id') }; ST.push(s); ORIG[s.id] = s;
  });
  function docOf(s) { return s.doc || (s.doc = B.parse(s.xml)); }
  function link(s, id) { for (var i = 0; i < s.links.length; i++) if (s.links[i].id === id) return s.links[i]; return null; }
  function byType(links, t) { for (var i = 0; i < links.length; i++) if (links[i].type === t) return links[i].target; return null; }
  /** Layout with its master and theme. */
  function lay(part) {
    if (LAY[part]) return LAY[part];
    var links = linksOf(part), mp = byType(links, 'slideMaster'), ml = mp ? linksOf(mp) : [], tp = byType(ml, 'theme'), o = { part: part, doc: pkg.xml(part), links: links, mdoc: mp && pkg.xml(mp), mlinks: ml, mpart: mp };
    var th = B.theme(tp), map = o.mdoc && B.kid(o.mdoc.documentElement, 'clrMap'), c = {}; for (var k in th) c[k] = th[k];
    if (map) Array.prototype.forEach.call(map.attributes, function (a) { if (th[a.value]) c[a.name] = th[a.value]; }); o.clr = c;
    var fs = tp && B.path(pkg.xml(tp).documentElement, 'themeElements', 'fontScheme'), ff = function (g, n) { var e = B.path(fs, g, n); return e && e.getAttribute('typeface') || ''; }, ar = function (g) { return B.kids(B.kid(fs, g), 'font').filter(function (e) { return e.getAttribute('script') === 'Arab'; }).map(function (e) { return e.getAttribute('typeface'); })[0] || ''; };
    o.font = { '+mj-lt': ff('majorFont', 'latin'), '+mn-lt': ff('minorFont', 'latin'), '+mj-cs': ff('majorFont', 'cs') || ar('majorFont'), '+mn-cs': ff('minorFont', 'cs') || ar('minorFont') };
    o.sp = { layout: phs(o.doc), master: phs(o.mdoc) }; return (LAY[part] = o);
  }
  function phs(d) { return d ? B.all(d, 'sp').filter(phOf) : []; }
  function phOf(sp) { return B.path(sp, 'nvSpPr', 'nvPr', 'ph') || B.path(sp, 'nvPicPr', 'nvPr', 'ph') || B.path(sp, 'nvGraphicFramePr', 'nvPr', 'ph'); }
  function kindOf(ph) { var t = ph.getAttribute('type') || 'obj'; return t === 'ctrTitle' ? 'title' : /^(subTitle|obj|body)$/.test(t) ? 'body' : t; }
  /** The placeholders a shape inherits from: [layout's, master's]. */
  function parents(sp, L) {
    var ph = phOf(sp); if (!ph || !L) return []; var k = kindOf(ph), idx = ph.getAttribute('idx') || '0', a = null, m = null;
    L.sp.layout.forEach(function (x) { var q = phOf(x); if (!a && (q.getAttribute('idx') || '0') === idx && (kindOf(q) === k || idx !== '0')) a = x; }); if (!a) L.sp.layout.forEach(function (x) { if (!a && kindOf(phOf(x)) === k) a = x; });
    var k2 = a ? kindOf(phOf(a)) : k; L.sp.master.forEach(function (x) { if (!m && kindOf(phOf(x)) === (/^(title|dt|ftr|sldNum)$/.test(k2) ? k2 : 'body')) m = x; });
    return [a, m].filter(Boolean);
  }

  /* ---------------------------------------------------------------- colours, fills, lines */
  function hsl(hex, fn) {
    var c = B.rgb(hex).map(function (v) { return v / 255; }), mx = Math.max.apply(0, c), mn = Math.min.apply(0, c), l = (mx + mn) / 2, d = mx - mn, s = d ? d / (1 - Math.abs(2 * l - 1)) : 0, h = !d ? 0 : mx === c[0] ? ((c[1] - c[2]) / d + 6) % 6 : mx === c[1] ? (c[2] - c[0]) / d + 2 : (c[0] - c[1]) / d + 4;
    var q = fn(h, s, l); l = Math.max(0, Math.min(1, q[2])); s = Math.max(0, Math.min(1, q[1])); var C = (1 - Math.abs(2 * l - 1)) * s, X = C * (1 - Math.abs(h % 2 - 1)), m = l - C / 2, r = [[C, X, 0], [X, C, 0], [0, C, X], [0, X, C], [X, 0, C], [C, 0, X]][Math.floor(h) % 6]; return B.hex(r.map(function (v) { return (v + m) * 255; }));
  }
  var PRST = { black: '000000', white: 'FFFFFF', red: 'FF0000', green: '008000', blue: '0000FF', yellow: 'FFFF00', gray: '808080', orange: 'FFA500' };
  /** {c: RRGGBB, a: opacity} of an element that holds a colour. */
  function clr(box, L, phc) {
    var e = box && B.kids(box).filter(function (x) { return /Clr$/.test(x.localName); })[0]; if (!e) return null; var v = e.getAttribute('val'), c, a = 1;
    if (e.localName === 'srgbClr') c = v; else if (e.localName === 'sysClr') c = e.getAttribute('lastClr') || '000000'; else if (e.localName === 'schemeClr') c = v === 'phClr' ? phc || '000000' : L.clr[v] || '000000'; else if (e.localName === 'prstClr') c = PRST[v] || '808080'; else c = '808080';
    B.kids(e).forEach(function (m) { var k = B.num(m.getAttribute('val'), 0) / 100000; switch (m.localName) { case 'lumMod': c = hsl(c, function (h, s, l) { return [h, s, l * k]; }); break; case 'lumOff': c = hsl(c, function (h, s, l) { return [h, s, l + k]; }); break; case 'satMod': c = hsl(c, function (h, s, l) { return [h, s * k, l]; }); break; case 'tint': c = B.mix(c, 255, 1 - k); break; case 'shade': c = B.mix(c, 0, 1 - k); break; case 'alpha': a = k; } });
    return { c: c.toUpperCase(), a: a };
  }
  function css(c) { return c.a < 1 ? 'rgba(' + B.rgb(c.c).join(',') + ',' + c.a + ')' : '#' + c.c; }
  /** Fill of a property element: {css}, {img}, {none} or null when it says nothing. */
  function fill(pr, L, links, phc) {
    var f = pr && B.kids(pr).filter(function (x) { return /Fill$/.test(x.localName); })[0]; if (!f) return null;
    if (f.localName === 'noFill') return { none: 1 }; if (f.localName === 'solidFill') { var c = clr(f, L, phc); return c ? { css: css(c) } : null; }
    if (f.localName === 'gradFill') { var st = B.kids(B.kid(f, 'gsLst'), 'gs').map(function (g) { return [B.num(g.getAttribute('pos'), 0) / 1000, clr(g, L, phc)]; }).filter(function (g) { return g[1]; }).sort(function (a, b) { return a[0] - b[0]; }), ang = B.kid(f, 'lin') ? B.num(B.kid(f, 'lin').getAttribute('ang'), 0) / 60000 : 90; if (st.length) return { css: css(st[0][1]), grad: st, ang: ang }; }
    if (f.localName === 'blipFill') { var b = B.kid(f, 'blip'), id = b && b.getAttributeNS(B.REL, 'embed'), r = id && links.filter(function (x) { return x.id === id; })[0]; if (r && !r.ext) return { img: pkg.url(r.target) }; }
    if (f.localName === 'pattFill') { var p = clr(B.kid(f, 'fgClr'), L, phc); return p ? { css: css(p) } : null; } return null;
  }
  function gradCss(f) { return 'linear-gradient(' + (f.ang + 90) + 'deg,' + f.grad.map(function (g) { return css(g[1]) + ' ' + g[0] + '%'; }).join(',') + ')'; }
  function bg(s, L) {
    var from = [[docOf(s), s.links], [L.doc, L.links], [L.mdoc, L.mlinks]];
    for (var i = 0; i < from.length; i++) { var b = from[i][0] && B.path(from[i][0].documentElement, 'cSld', 'bg'); if (!b) continue; var p = B.kid(b, 'bgPr'), r = B.kid(b, 'bgRef'), f = p ? fill(p, L, from[i][1]) : r && clr(r, L) ? { css: css(clr(r, L)) } : null; if (f) return f.img ? 'center/100% 100% url("' + f.img + '")' : f.grad ? gradCss(f) : f.css || '#FFFFFF'; }
    return '#FFFFFF';
  }

  /* ---------------------------------------------------------------- shapes: outline */
  function path(sp, w, h) {
    var pr = B.kid(sp, 'spPr'), g = B.kid(pr, 'prstGeom'), cu = B.kid(pr, 'custGeom'), n = g && g.getAttribute('prst'), av = {}, p = function (a) { return 'M' + a.map(function (q) { return q[0] * w + ' ' + q[1] * h; }).join('L') + 'Z'; }, m = Math.min(w, h);
    if (cu) {
      var d = ''; B.kids(B.kid(cu, 'pathLst'), 'path').forEach(function (e) {
        var kx = w / (B.num(e.getAttribute('w'), 0) || w * E), ky = h / (B.num(e.getAttribute('h'), 0) || h * E), last = [0, 0]; if (!isFinite(kx)) kx = 1 / E; if (!isFinite(ky)) ky = 1 / E;
        B.kids(e).forEach(function (c) {
          var pt = B.kids(c, 'pt').map(function (q) { return (last = [B.num(q.getAttribute('x'), 0) * kx, B.num(q.getAttribute('y'), 0) * ky]).join(' '); });
          if (c.localName === 'moveTo') d += 'M' + pt[0]; else if (c.localName === 'lnTo') d += 'L' + pt[0]; else if (c.localName === 'cubicBezTo') d += 'C' + pt.join(' '); else if (c.localName === 'quadBezTo') d += 'Q' + pt.join(' '); else if (c.localName === 'close') d += 'Z';
          else if (c.localName === 'arcTo') { var rx = B.num(c.getAttribute('wR'), 0) * kx, ry = B.num(c.getAttribute('hR'), 0) * ky, a = B.num(c.getAttribute('stAng'), 0) / 60000 * Math.PI / 180, sw = B.num(c.getAttribute('swAng'), 0) / 60000 * Math.PI / 180, cx = last[0] - rx * Math.cos(a), cy = last[1] - ry * Math.sin(a), parts = Math.abs(sw) > 3.1 ? 2 : 1; for (var i = 1; i <= parts; i++) { var z = a + sw * i / parts; last = [cx + rx * Math.cos(z), cy + ry * Math.sin(z)]; d += 'A' + rx + ' ' + ry + ' 0 ' + (Math.abs(sw / parts) > Math.PI ? 1 : 0) + ' ' + (sw > 0 ? 1 : 0) + ' ' + last.join(' '); } }
        });
      }); return d;
    }
    B.kids(B.kid(g, 'avLst'), 'gd').forEach(function (e) { av[e.getAttribute('name')] = B.num((e.getAttribute('fmla') || '').replace('val ', ''), 0) / 100000; }); var A = function (k, z) { return av[k] !== undefined ? av[k] : z; };
    switch (n) {
      case 'ellipse': case 'flowChartConnector': return 'M0 ' + h / 2 + 'A' + w / 2 + ' ' + h / 2 + ' 0 1 1 ' + w + ' ' + h / 2 + 'A' + w / 2 + ' ' + h / 2 + ' 0 1 1 0 ' + h / 2 + 'Z';
      case 'roundRect': case 'flowChartAlternateProcess': case 'flowChartTerminator': case 'wedgeRoundRectCallout': { var r = n === 'flowChartTerminator' ? m / 2 : m * Math.min(0.5, A('adj', 0.16667)); return 'M' + r + ' 0H' + (w - r) + 'A' + r + ' ' + r + ' 0 0 1 ' + w + ' ' + r + 'V' + (h - r) + 'A' + r + ' ' + r + ' 0 0 1 ' + (w - r) + ' ' + h + 'H' + r + 'A' + r + ' ' + r + ' 0 0 1 0 ' + (h - r) + 'V' + r + 'A' + r + ' ' + r + ' 0 0 1 ' + r + ' 0Z'; }
      case 'triangle': { var t = A('adj', 0.5); return p([[t, 0], [1, 1], [0, 1]]); } case 'rtTriangle': return p([[0, 0], [1, 1], [0, 1]]); case 'diamond': case 'flowChartDecision': return p([[0.5, 0], [1, 0.5], [0.5, 1], [0, 0.5]]);
      case 'parallelogram': { var q = Math.min(1, A('adj', 0.25) * m / w); return p([[q, 0], [1, 0], [1 - q, 1], [0, 1]]); } case 'trapezoid': { q = Math.min(0.5, A('adj', 0.25) * m / w); return p([[q, 0], [1 - q, 0], [1, 1], [0, 1]]); }
      case 'rightArrow': case 'leftArrow': { var b = (1 - A('adj1', 0.5)) / 2, k = 1 - Math.min(1, A('adj2', 0.5) * m / w), x = [[0, b], [k, b], [k, 0], [1, 0.5], [k, 1], [k, 1 - b], [0, 1 - b]]; return p(n === 'leftArrow' ? x.map(function (y) { return [1 - y[0], y[1]]; }) : x); }
      case 'downArrow': case 'upArrow': { b = (1 - A('adj1', 0.5)) / 2; k = 1 - Math.min(1, A('adj2', 0.5) * m / h); x = [[b, 0], [b, k], [0, k], [0.5, 1], [1, k], [1 - b, k], [1 - b, 0]]; return p(n === 'upArrow' ? x.map(function (y) { return [y[0], 1 - y[1]]; }) : x); }
      case 'homePlate': { k = 1 - Math.min(1, A('adj', 0.5) * m / w); return p([[0, 0], [k, 0], [1, 0.5], [k, 1], [0, 1]]); } case 'chevron': { k = Math.min(1, A('adj', 0.5) * m / w); return p([[0, 0], [1 - k, 0], [1, 0.5], [1 - k, 1], [0, 1], [k, 0.5]]); }
      case 'hexagon': { k = Math.min(0.5, A('adj', 0.25) * m / w); return p([[k, 0], [1 - k, 0], [1, 0.5], [1 - k, 1], [k, 1], [0, 0.5]]); } case 'pentagon': return p([[0.5, 0], [1, 0.382], [0.809, 1], [0.191, 1], [0, 0.382]]);
      case 'star5': return p([[0.5, 0], [0.618, 0.382], [1, 0.382], [0.691, 0.618], [0.809, 1], [0.5, 0.764], [0.191, 1], [0.309, 0.618], [0, 0.382], [0.382, 0.382]]);
      case 'line': case 'straightConnector1': return 'M0 0L' + w + ' ' + h; case 'bentConnector3': return 'M0 0H' + w * A('adj1', 0.5) + 'V' + h + 'H' + w; case 'bentConnector2': return 'M0 0H' + w + 'V' + h; case 'curvedConnector3': return 'M0 0C' + w / 2 + ' 0 ' + w / 2 + ' ' + h + ' ' + w + ' ' + h;
    }
    return 'M0 0H' + w + 'V' + h + 'H0Z';
  }
  function xf(sp, L) {
    var src = [sp].concat(parents(sp, L)); for (var i = 0; i < src.length; i++) { var x = B.path(src[i], 'spPr', 'xfrm') || B.kid(src[i], 'xfrm') || B.path(src[i], 'grpSpPr', 'xfrm'), o = B.kid(x, 'off'), e = B.kid(x, 'ext'); if (o && e) return { x: +o.getAttribute('x') / E, y: +o.getAttribute('y') / E, w: +e.getAttribute('cx') / E, h: +e.getAttribute('cy') / E, rot: B.num(x.getAttribute('rot'), 0) / 60000, fh: B.on(x, 'flipH') && x.hasAttribute('flipH'), fv: B.on(x, 'flipV') && x.hasAttribute('flipV') }; } return null;
  }

  /* ---------------------------------------------------------------- drawing a slide */
  var N = {}, R = {}, P = {}, EL = {};   // ids written into the page -> XML nodes
  function reg(node, extra) { var i = 'n' + (++seq); N[i] = Object.assign({ node: node }, extra); return i; }
  function layoutOf(s) { var l = byType(s.links, 'slideLayout'); return l ? lay(l) : { clr: B.theme(null), font: {}, sp: { layout: [], master: [] }, links: [], mlinks: [] }; }
  function draw(s) {
    var L = layoutOf(s), st = B.h('div', { 'class': 'stage', style: 'width:' + W + 'px;height:' + H + 'px;background:' + bg(s, L) }), d = docOf(s).documentElement, tree = B.path(d, 'cSld', 'spTree');
    if (d.getAttribute('showMasterSp') !== '0') {
      if (L.mdoc && L.doc.documentElement.getAttribute('showMasterSp') !== '0') group(B.path(L.mdoc.documentElement, 'cSld', 'spTree'), st, { L: L, links: L.mlinks, deco: true, sx: 1, sy: 1, ox: 0, oy: 0 });
      if (L.doc) group(B.path(L.doc.documentElement, 'cSld', 'spTree'), st, { L: L, links: L.links, deco: true, sx: 1, sy: 1, ox: 0, oy: 0 });
    }
    group(tree, st, { L: L, links: s.links, s: s, sx: 1, sy: 1, ox: 0, oy: 0 }); return st;
  }
  function group(g, out, c) {
    B.kids(g).forEach(function (n) {
      if (n.localName === 'AlternateContent') n = B.kids(B.kid(n, 'Choice')).concat(B.kids(B.kid(n, 'Fallback')))[0] || n;
      if (c.deco && phOf(n)) return; var hid = B.path(n, 'nvSpPr', 'cNvPr') || B.path(n, 'nvPicPr', 'cNvPr'); if (hid && hid.getAttribute('hidden') === '1') return;
      switch (n.localName) {
        case 'sp': case 'cxnSp': case 'pic': shape(n, out, c); break; case 'graphicFrame': frame(n, out, c); break;
        case 'grpSp': { var x = B.path(n, 'grpSpPr', 'xfrm'), t = xf(n, c.L), co = B.kid(x, 'chOff'), ce = B.kid(x, 'chExt'); if (!t) { group(n, out, c); break; } var cw = ce ? +ce.getAttribute('cx') / E || 1 : t.w || 1, ch = ce ? +ce.getAttribute('cy') / E || 1 : t.h || 1, cx = co ? +co.getAttribute('x') / E : t.x, cy = co ? +co.getAttribute('y') / E : t.y, kx = t.w / cw, ky = t.h / ch, host = out;
          if (t.rot || t.fh || t.fv) { host = B.h('div', { 'class': 'sp', style: 'left:' + (c.ox + t.x * c.sx) + 'px;top:' + (c.oy + t.y * c.sy) + 'px;width:' + t.w * c.sx + 'px;height:' + t.h * c.sy + 'px;transform:' + turn(t) }); out.appendChild(host); group(n, host, Object.assign({}, c, { sx: c.sx * kx, sy: c.sy * ky, ox: -cx * c.sx * kx, oy: -cy * c.sy * ky, turned: true })); }
          else group(n, out, Object.assign({}, c, { sx: c.sx * kx, sy: c.sy * ky, ox: c.ox + (t.x - cx * kx) * c.sx, oy: c.oy + (t.y - cy * ky) * c.sy })); }
      }
    });
  }
  function turn(t) { return (t.rot ? 'rotate(' + t.rot + 'deg) ' : '') + (t.fh ? 'scaleX(-1) ' : '') + (t.fv ? 'scaleY(-1)' : ''); }
  function place(n, c, cls) {
    var t = xf(n, c.L); if (!t) t = { x: 0, y: 0, w: W, h: 60, rot: 0 }; var e = B.h('div', { 'class': 'sp ' + (cls || ''), style: 'left:' + (c.ox + t.x * c.sx) + 'px;top:' + (c.oy + t.y * c.sy) + 'px;width:' + t.w * c.sx + 'px;height:' + t.h * c.sy + 'px;' + (t.rot ? 'transform:rotate(' + t.rot + 'deg);' : '') });
    if (!c.deco) { var id = reg(n, { t: t, sx: c.sx, sy: c.sy, L: c.L, s: c.s }); e.setAttribute('data-n', id); EL[id] = e; } e._t = t; return e;
  }
  function shape(n, out, c) {
    var e = place(n, c), t = e._t, w = Math.max(t.w * c.sx, 0.01), h = Math.max(t.h * c.sy, 0.01), pr = B.kid(n, 'spPr'), sty = B.kid(n, 'style'), par = parents(n, c.L), f = fill(pr, c.L, c.links), i;
    if (B.kid(pr, 'grpFill')) f = null; for (i = 0; !f && i < par.length; i++) f = fill(B.kid(par[i], 'spPr'), c.L, i ? c.L.mlinks : c.L.links);
    var fr = B.kid(sty, 'fillRef'); if (!f && fr && fr.getAttribute('idx') !== '0') { var fc = clr(fr, c.L); if (fc) f = { css: css(fc) }; }
    var ln = B.kid(pr, 'ln'); for (i = 0; !ln && i < par.length; i++) ln = B.path(par[i], 'spPr', 'ln'); var lf = fill(ln, c.L, c.links), lr = B.kid(sty, 'lnRef'), lw = ln && ln.hasAttribute('w') ? +ln.getAttribute('w') / E : 1; if (!lf && lr && lr.getAttribute('idx') !== '0' && clr(lr, c.L)) { lf = { css: css(clr(lr, c.L)) }; if (!ln || !ln.hasAttribute('w')) lw = 1.33; }
    if (n.localName === 'pic') {
      var bf = B.kid(n, 'blipFill'), b = B.kid(bf, 'blip'), id = b && b.getAttributeNS(B.REL, 'embed'), r = id && c.links.filter(function (x) { return x.id === id; })[0], cr = B.kid(bf, 'srcRect'), flip = (t.fh ? 'scaleX(-1) ' : '') + (t.fv ? 'scaleY(-1)' : '');
      if (r && !r.ext && !/\.(emf|wmf|tiff?)$/i.test(r.target)) { var im = B.h('img', { src: pkg.url(r.target), alt: '', draggable: 'false' }), g = function (k) { return cr ? B.num(cr.getAttribute(k), 0) / 100000 : 0; }, box = B.h('div', { style: 'position:absolute;left:0;top:0;width:100%;height:100%;overflow:hidden;' + (flip ? 'transform:' + flip : '') }, im), iw = 1 - g('l') - g('r'), ih = 1 - g('t') - g('b'); if (cr && iw > 0 && ih > 0) im.setAttribute('style', 'width:' + 100 / iw + '%;height:' + 100 / ih + '%;left:' + -g('l') / iw * 100 + '%;top:' + -g('t') / ih * 100 + '%'); e.appendChild(box); }
      else e.appendChild(B.h('span', { 'class': 'hint', text: B.t('عنصر (محفوظ كما هو)') })); f = null;
    }
    if ((f && !f.none) || (lf && !lf.none)) {
      var NSs = 'http://www.w3.org/2000/svg', svg = document.createElementNS(NSs, 'svg'), p = document.createElementNS(NSs, 'path'), d = path(n, w, h), open = n.localName === 'cxnSp' || /line|Connector/.test((B.kid(pr, 'prstGeom') || { getAttribute: function () { return ''; } }).getAttribute('prst'));
      svg.setAttribute('viewBox', '0 0 ' + w + ' ' + h); svg.setAttribute('preserveAspectRatio', 'none'); if (t.fh || t.fv) svg.style.transform = turn({ fh: t.fh, fv: t.fv }); p.setAttribute('d', d);
      if (f && f.img && !open) { e.style.background = 'center/100% 100% url("' + f.img + '")'; p.setAttribute('fill', 'none'); }
      else if (f && f.grad && !open) { var df = document.createElementNS(NSs, 'linearGradient'), gid = 'g' + (++seq), an = f.ang * Math.PI / 180; df.setAttribute('id', gid); df.setAttribute('x1', 0.5 - Math.cos(an) / 2); df.setAttribute('y1', 0.5 - Math.sin(an) / 2); df.setAttribute('x2', 0.5 + Math.cos(an) / 2); df.setAttribute('y2', 0.5 + Math.sin(an) / 2); f.grad.forEach(function (q) { var so = document.createElementNS(NSs, 'stop'); so.setAttribute('offset', q[0] + '%'); so.setAttribute('stop-color', '#' + q[1].c); so.setAttribute('stop-opacity', q[1].a); df.appendChild(so); }); svg.appendChild(df); p.setAttribute('fill', 'url(#' + gid + ')'); }
      else p.setAttribute('fill', f && f.css && !open ? f.css : 'none');
      if (lf && lf.css) { p.setAttribute('stroke', lf.css); p.setAttribute('stroke-width', lw); var ds = B.kid(ln, 'prstDash'); if (ds && ds.getAttribute('val') !== 'solid') p.setAttribute('stroke-dasharray', /dot/i.test(ds.getAttribute('val')) ? lw + ' ' + lw * 2 : lw * 4 + ' ' + lw * 3); }
      svg.appendChild(p);
      ['headEnd', 'tailEnd'].forEach(function (k) { var q = B.kid(ln, k); if (!q || !open || !lf || !lf.css || (q.getAttribute('type') || 'none') === 'none') return; var a = document.createElementNS(NSs, 'path'), ang = Math.atan2(h, w) + (k === 'headEnd' ? Math.PI : 0), x = k === 'headEnd' ? 0 : w, y = k === 'headEnd' ? 0 : h, z = Math.max(6, lw * 4), pt = function (o) { return x - z * Math.cos(ang + o) + ' ' + (y - z * Math.sin(ang + o)); }; a.setAttribute('d', 'M' + x + ' ' + y + 'L' + pt(0.45) + 'L' + pt(-0.45) + 'Z'); a.setAttribute('fill', lf.css); svg.appendChild(a); });
      e.appendChild(svg);
    }
    if (n.localName === 'sp') {
      var tb = B.kid(n, 'txBody'), has = tb && B.all(tb, 't').some(function (x) { return x.textContent !== ''; });
      if (tb && (has || !c.deco)) e.appendChild(textBox(n, tb, c, par, sty));
      if (!c.deco && phOf(n) && !has) { e.className += ' ph'; e.appendChild(B.h('span', { 'class': 'hint', text: B.t(kindOf(phOf(n)) === 'title' ? 'انقر لإضافة عنوان' : /^(pic|chart|tbl|media)$/.test(kindOf(phOf(n))) ? 'مكان صورة أو جدول' : 'انقر لإضافة نص') })); }
    }
    out.appendChild(e);
  }
  function frame(n, out, c) {
    var e = place(n, c), tbl = B.all(n, 'tbl')[0]; if (!tbl) { if (c.deco) return; e.style.background = 'rgba(244,239,239,.9)'; e.style.border = '1px dashed #B9A9A9'; e.appendChild(B.h('span', { 'class': 'hint', text: B.t(B.all(n, 'chart').length ? 'رسم بياني (محفوظ كما هو)' : 'عنصر (محفوظ كما هو)') })); out.appendChild(e); return; }
    var pr = B.kid(tbl, 'tblPr'), rtl = pr && pr.getAttribute('rtl') === '1', t = B.h('table', { dir: rtl ? 'rtl' : 'ltr' }), cg = B.h('colgroup', {}), styled = pr && B.kid(pr, 'tableStyleId'), first = pr && pr.getAttribute('firstRow') === '1', band = pr && pr.getAttribute('bandRow') === '1';
    B.kids(B.kid(tbl, 'tblGrid'), 'gridCol').forEach(function (g) { cg.appendChild(B.h('col', { style: 'width:' + +g.getAttribute('w') / E * c.sx + 'px' })); }); t.appendChild(cg); e.style.height = 'auto'; var tbd = B.h('tbody', {});
    B.kids(tbl, 'tr').forEach(function (r, ri) {
      var tr = B.h('tr', { style: 'height:' + B.num(r.getAttribute('h'), 0) / E * c.sy + 'px' });
      B.kids(r, 'tc').forEach(function (k) {
        if (k.getAttribute('hMerge') === '1' || k.getAttribute('vMerge') === '1') return; var p = B.kid(k, 'tcPr'), td = B.h('td', {}), f = fill(p, c.L, c.links), hd = first && ri === 0 && styled, st = '';
        if (k.hasAttribute('gridSpan')) td.colSpan = +k.getAttribute('gridSpan'); if (k.hasAttribute('rowSpan')) td.rowSpan = +k.getAttribute('rowSpan');
        if (f && f.css) st += 'background:' + f.css + ';'; else if (hd) st += 'background:#' + (c.L.clr.accent1 || '4472C4') + ';'; else if (styled && band && (ri - (first ? 1 : 0)) % 2 === 0 && !f) st += 'background:#' + B.mix(c.L.clr.accent1 || '4472C4', 255, 0.8) + ';';
        [['lnL', 'left'], ['lnR', 'right'], ['lnT', 'top'], ['lnB', 'bottom']].forEach(function (q) { var l = B.kid(p, q[0]), lf = fill(l, c.L, c.links); if (lf) st += 'border-' + q[1] + ':' + (lf.none ? '0' : Math.max(1, B.num(l.getAttribute('w'), 12700) / E) + 'px solid ' + lf.css) + ';'; else if (styled) st += 'border-' + q[1] + ':1px solid #fff;'; });
        var an = p && p.getAttribute('anchor'); if (an) st += 'vertical-align:' + ({ ctr: 'middle', b: 'bottom' }[an] || 'top') + ';'; ['L', 'T', 'R', 'B'].forEach(function (q, i) { if (p && p.hasAttribute('mar' + q)) st += 'padding-' + ['left', 'top', 'right', 'bottom'][i] + ':' + +p.getAttribute('mar' + q) / E + 'px;'; });
        td.setAttribute('style', st); var tb = B.kid(k, 'txBody'); if (tb) td.appendChild(body(tb, c, [], hd ? { color: c.L.clr.lt1 || 'FFFFFF', b: true } : {}, null, 1)); tr.appendChild(td);
      }); tbd.appendChild(tr);
    }); t.appendChild(tbd); e.appendChild(t); out.appendChild(e);
  }

  /* text ------------------------------------------------------------ */
  function textBox(n, tb, c, par, sty) {
    var bp = [B.kid(tb, 'bodyPr')].concat(par.map(function (x) { return B.path(x, 'txBody', 'bodyPr'); })), g = function (k, d) { for (var i = 0; i < bp.length; i++) if (bp[i] && bp[i].hasAttribute(k)) return bp[i].getAttribute(k); return d; }, fit = B.kid(bp[0], 'normAutofit'), k = fit && fit.hasAttribute('fontScale') ? B.num(fit.getAttribute('fontScale').replace('%', ''), 100000) / (/%/.test(fit.getAttribute('fontScale')) ? 100 : 100000) : 1;
    var anc = g('anchor', 't'), vert = g('vert', 'horz'), box = B.h('div', { 'class': 'tx', style: 'padding:' + ['tIns', 'rIns', 'bIns', 'lIns'].map(function (q, i) { return +g(q, i % 2 ? 91440 : 45720) / E + 'px'; }).join(' ') + ';justify-content:' + ({ ctr: 'center', b: 'flex-end' }[anc] || 'flex-start') + ';' + (vert === 'vert' || vert === 'eaVert' ? 'writing-mode:vertical-rl;' : vert === 'vert270' ? 'writing-mode:vertical-rl;transform:rotate(180deg);' : '') });
    var fr = B.kid(sty, 'fontRef'), fc = fr && clr(fr, c.L), dflt = fc ? { color: fc.c } : {}; box.appendChild(body(tb, c, par, dflt, n, k)); if (g('wrap', 'square') === 'none') box.lastChild.style.whiteSpace = 'nowrap'; return box;
  }
  function body(tb, c, par, dflt, n, k) {
    var ph = n && phOf(n), ms = c.L.mdoc && B.kid(c.L.mdoc.documentElement, 'txStyles'), kd = ph && kindOf(ph), lists = [B.kid(pres.documentElement, 'defaultTextStyle')]; if (ph) lists = [B.kid(ms, kd === 'title' ? 'titleStyle' : /^(dt|ftr|sldNum)$/.test(kd) ? 'otherStyle' : 'bodyStyle')];
    par.slice().reverse().forEach(function (x) { lists.push(B.path(x, 'txBody', 'lstStyle')); }); lists.push(B.kid(tb, 'lstStyle')); lists = lists.filter(Boolean);
    var id = reg(tb, { L: c.L, lists: lists, dflt: dflt, k: k }), e = B.h('div', { 'class': 'ed', 'data-tb': id }), num = {}; if (c.deco) e.removeAttribute('data-tb');
    B.kids(tb, 'p').forEach(function (p) { e.appendChild(para(p, N[id], num)); }); if (!e.firstChild) e.appendChild(blank(N[id])); return e;
  }
  function rp(el, L, cs) {
    var p = {}; if (!el) return p; if (el.hasAttribute('b')) p.b = B.on(el, 'b'); if (el.hasAttribute('i')) p.i = B.on(el, 'i'); if (el.hasAttribute('u')) p.u = el.getAttribute('u') !== 'none'; if (el.hasAttribute('strike')) p.s = el.getAttribute('strike') !== 'noStrike';
    if (el.hasAttribute('sz')) p.size = +el.getAttribute('sz') / 100; var bl = B.num(el.getAttribute('baseline'), 0); if (bl) p.vert = bl > 0 ? 'super' : 'sub'; var f = B.kid(el, 'solidFill'), c = f && clr(f, L); if (!c && B.kid(el, 'gradFill')) { var gs = B.path(el, 'gradFill', 'gsLst', 'gs'); c = gs && clr(gs, L); } if (c) p.color = c.c;
    var hl = B.kid(el, 'highlight'), hc = hl && clr(hl, L); if (hc) p.bg = hc.c; if (B.kid(el, 'hlinkClick')) { p.color = L.clr.hlink || '0563C1'; p.u = true; } var ft = (cs && B.kid(el, 'cs')) || B.kid(el, 'latin'), tf = ft && ft.getAttribute('typeface'); if (tf) p.font = tf.charAt(0) === '+' ? L.font[tf] || undefined : tf; return p;
  }
  function pp(el) {
    var p = {}; if (!el) return p; ['algn', 'rtl', 'marL', 'marR', 'indent'].forEach(function (k) { if (el.hasAttribute(k)) p[k] = el.getAttribute(k); });
    B.kids(el).forEach(function (e) { var v = function () { var a = B.kid(e, 'spcPct'), b = B.kid(e, 'spcPts'); return a ? { pct: parseFloat(a.getAttribute('val')) / (/%/.test(a.getAttribute('val')) ? 100 : 100000) } : b ? { pt: +b.getAttribute('val') / 100 } : null; }; if (e.localName === 'lnSpc') p.ln = v(); else if (e.localName === 'spcBef') p.bef = v(); else if (e.localName === 'spcAft') p.aft = v(); else if (/^bu(None|Char|AutoNum|Blip)$/.test(e.localName)) { p.bu = e.localName; p.ch = e.getAttribute('char') || '•'; p.an = e.getAttribute('type'); } });
    return p;
  }
  function over() { var o = {}; for (var i = 0; i < arguments.length; i++) for (var k in arguments[i]) if (arguments[i][k] !== undefined) o[k] = arguments[i][k]; return o; }
  /** Look of a paragraph and of its runs before their own formatting. */
  function levels(info, ppr, cs) { var l = 'lvl' + ((ppr ? B.num(ppr.getAttribute('lvl'), 0) : 0) + 1) + 'pPr', p = {}, r = { size: 18, color: info.L.clr.tx1 || '000000', font: (cs && info.L.font['+mn-cs']) || info.L.font['+mn-lt'] }; r = over(r, {}); info.lists.forEach(function (x, i) { var e = B.kid(x, l) || (i === 0 ? null : null); p = over(p, pp(e)); r = over(r, rp(B.kid(e, 'defRPr'), info.L, cs)); }); return { p: over(p, pp(ppr)), r: over(r, info.dflt) }; }
  function dress(d, info, v, num) {
    var p = v.p, r = v.r, rtl = p.rtl === '1' || p.rtl === 'true', al = { ctr: 'center', r: 'right', just: 'justify', dist: 'justify' }[p.algn] || 'left', sp = function (q, z) { return q ? (q.pt !== undefined ? q.pt : q.pct * r.size * 1.2) * info.k + 'pt' : z; }, m = B.num(p.marL, 0) / E, ind = B.num(p.indent, 0) / E;
    if (!p.algn && rtl) al = 'left'; var s = 'direction:' + (rtl ? 'rtl' : 'ltr') + ';text-align:' + al + ';margin:' + sp(p.bef, '0') + ' ' + (rtl ? m : 0) + 'px ' + sp(p.aft, '0') + ' ' + (rtl ? 0 : m) + 'px;text-indent:' + ind + 'px;line-height:' + (p.ln ? (p.ln.pt ? p.ln.pt + 'pt' : Math.round(p.ln.pct * 120) / 100) : 1.2) + ';';
    s += B.propsCss(over(r, { size: r.size * info.k })); d.setAttribute('style', s); d.removeAttribute('data-lbl');
    var lv = +d.getAttribute('data-lvl') || 0; if (p.bu === 'buChar') { d.setAttribute('data-lbl', /[\uE000-\uF8FF]/.test(p.ch) ? '•' : { '§': '▪', 'Ø': '➢', 'ü': '✓', 'q': '❑', 'v': '❖' }[p.ch] || p.ch); }
    else if (p.bu === 'buAutoNum') { num[lv] = (num[lv] || 0) + 1; for (var k in num) if (+k > lv) delete num[k]; var nn = num[lv]; d.setAttribute('data-lbl', (/alpha/i.test(p.an) ? String.fromCharCode((/Uc/.test(p.an) ? 64 : 96) + nn) : nn) + (/ParenR/.test(p.an) ? ')' : /ParenBoth/.test(p.an) ? ')' : '.')); } else { for (k in num) if (+k >= lv) delete num[k]; }
    if (d.hasAttribute('data-lbl')) d.style.setProperty('--w', Math.max(12, Math.abs(ind)) + 'px');
  }
  function para(p, info, num) {
    var ppr = B.kid(p, 'pPr'), cs = B.AR.test(p.textContent), v = levels(info, ppr, cs), d = B.h('div', { 'class': 'p' }), id = 'p' + (++seq), lv = ppr && ppr.getAttribute('lvl'); if (lv) d.setAttribute('data-lvl', lv); d.setAttribute('data-p', id); dress(d, info, v, num);
    B.kids(p).forEach(function (r) {
      if (r.localName === 'r' || r.localName === 'fld') { var rr = B.kid(r, 'rPr'), t = B.kid(r, 't'), tx = t ? t.textContent : '', i = 'r' + (++seq), q = rp(rr, info.L, B.AR.test(tx)); if (q.size) q.size *= info.k; if (r.localName === 'fld') { d.appendChild(B.h('span', { 'data-x': reg(r), 'class': 'x fld', contenteditable: 'false', style: B.propsCss(q), text: tx })); return; } var s = B.h('span', { 'data-r': i, style: B.propsCss(q) }); s.textContent = tx; d.appendChild(s); R[i] = { rPr: rr, base: B.eff(s, d) }; }
      else if (r.localName === 'br') d.appendChild(B.h('br', { 'data-b': '1' })); else if (r.localName !== 'pPr' && r.localName !== 'endParaRPr') d.appendChild(B.h('span', { 'data-x': reg(r), 'class': 'x', contenteditable: 'false', text: r.textContent }));
    });
    if (!d.textContent) { var ep = B.kid(p, 'endParaRPr'), z = rp(ep, info.L, false); if (z.size) z.size *= info.k; if (ep) { d.setAttribute('style', d.getAttribute('style') + ';' + B.propsCss(z)); var er = 'r' + (++seq); R[er] = { rPr: ep, base: {} }; d.setAttribute('data-er', er); } d.appendChild(B.h('br', {})); }
    P[id] = { node: p, at: at_(d), sig: null }; P[id].sig = d.innerHTML; return d;
  }
  var ATT = ['data-al', 'data-rtl', 'data-bu', 'data-lvl']; function at_(d) { return ATT.map(function (a) { return d.getAttribute(a); }).join('|'); }
  function blank(info) { var d = B.h('div', { 'class': 'p' }, B.h('br', {})); dress(d, info, levels(info, null, false), {}); return d; }

  /* ---------------------------------------------------------------- page text -> XML */
  var RC = ['ln', 'noFill', 'solidFill', 'gradFill', 'blipFill', 'pattFill', 'grpFill', 'effectLst', 'effectDag', 'highlight', 'uLnTx', 'uLn', 'uFillTx', 'uFill', 'latin', 'ea', 'cs', 'sym', 'hlinkClick', 'hlinkMouseOver', 'rtl', 'extLst'], PC = ['lnSpc', 'spcBef', 'spcAft', 'buClrTx', 'buClr', 'buSzTx', 'buSzPct', 'buSzPts', 'buFontTx', 'buFont', 'buNone', 'buAutoNum', 'buChar', 'buBlip', 'tabLst', 'defRPr', 'extLst'];
  function insert(p, e, order) { var i = order.indexOf(e.localName), ref = null; B.kids(p).forEach(function (c) { if (!ref && order.indexOf(c.localName) > i) ref = c; }); p.insertBefore(e, ref); }
  function drop(p, re) { B.kids(p).forEach(function (c) { if (re.test(c.localName)) p.removeChild(c); }); }
  function makeR(d, p, info, tag) {
    var src = p.rid && R[p.rid], e = src && src.rPr ? d.importNode(src.rPr, true) : B.el(d, 'a:rPr'), was = src ? src.base : {}; if (e.localName !== tag) { var n = B.el(d, 'a:' + tag); Array.prototype.forEach.call(e.attributes, function (a) { n.setAttribute(a.name, a.value); }); while (e.firstChild) n.appendChild(e.firstChild); e = n; }
    var df = function (k) { return (p[k] === undefined ? '' : p[k]) !== (was[k] === undefined ? '' : was[k]); };
    if (df('b')) { if (p.b === undefined) e.removeAttribute('b'); else e.setAttribute('b', p.b ? '1' : '0'); } if (df('i')) { if (p.i === undefined) e.removeAttribute('i'); else e.setAttribute('i', p.i ? '1' : '0'); }
    if (!!p.u !== !!was.u) e.setAttribute('u', p.u ? 'sng' : 'none'); if (!!p.s !== !!was.s) e.setAttribute('strike', p.s ? 'sngStrike' : 'noStrike'); if (df('size') && p.size) e.setAttribute('sz', Math.max(100, Math.round(p.size / info.k * 2) * 50)); if (df('vert')) { if (p.vert) e.setAttribute('baseline', p.vert === 'super' ? 30000 : -25000); else e.removeAttribute('baseline'); }
    if (df('color') && p.color) { drop(e, /^(noFill|solidFill|gradFill|blipFill|pattFill|grpFill)$/); insert(e, B.frag(d, '<a:solidFill><a:srgbClr val="' + p.color + '"/></a:solidFill>'), RC); }
    if (df('font') && p.font) { drop(e, /^(latin|cs)$/); insert(e, B.frag(d, '<a:latin typeface="' + B.esc(p.font) + '"/>'), RC); insert(e, B.frag(d, '<a:cs typeface="' + B.esc(p.font) + '"/>'), RC); }
    return e;
  }
  /** Writes an edited text box back into its a:txBody. Returns true when something changed. */
  function store(ed) {
    var info = N[ed.getAttribute('data-tb')], tb = info.node, d = tb.ownerDocument, used = {}, list = [], hit = false, ps = Array.prototype.slice.call(ed.querySelectorAll('.p')), loose = Array.prototype.filter.call(ed.childNodes, function (n) { return n.nodeType === 3 && n.data.trim(); });
    if (loose.length && !ps.length) { var w = blank(info); w.textContent = ed.textContent; ps = [w]; }
    ps.forEach(function (div) {
      var o = P[div.getAttribute('data-p')], id = div.getAttribute('data-p'); if (o && !used[id] && o.sig === div.innerHTML && o.at === at_(div)) { used[id] = 1; list.push(o.node); return; }
      hit = true; used[id] = 1; var p = B.el(d, 'a:p'), op = o && B.kid(o.node, 'pPr'), pr = op ? d.importNode(op, true) : B.el(d, 'a:pPr'), al = div.getAttribute('data-al'), rt = div.getAttribute('data-rtl'), bu = div.getAttribute('data-bu'), lv = div.getAttribute('data-lvl');
      if (al) pr.setAttribute('algn', al); if (rt !== null) pr.setAttribute('rtl', rt); if (lv !== null) { if (+lv) pr.setAttribute('lvl', lv); else pr.removeAttribute('lvl'); }
      if (bu !== null) { drop(pr, /^bu(None|Char|AutoNum|Blip|Font|FontTx)$/); if (bu === 'none') { insert(pr, B.frag(d, '<a:buNone/>'), PC); pr.setAttribute('marL', '0'); pr.setAttribute('indent', '0'); } else { insert(pr, B.frag(d, '<a:buFont typeface="Arial"/>'), PC); insert(pr, B.frag(d, bu === 'ol' ? '<a:buAutoNum type="arabicPeriod"/>' : '<a:buChar char="•"/>'), PC); pr.setAttribute('marL', 342900 + (+lv || 0) * 457200); pr.setAttribute('indent', '-342900'); } }
      if (pr.attributes.length || pr.firstChild) p.appendChild(pr); var last = div.getAttribute('data-er');
      B.segments(div).forEach(function (s) {
        if (s.x) { if (N[s.x]) p.appendChild(d.importNode(N[s.x].node, true)); return; } if (!s.p.rid && last) s.p.rid = last; if (s.p.rid) last = s.p.rid; var r = B.el(d, s.br ? 'a:br' : 'a:r'), e = makeR(d, s.p, info, 'rPr'); if (!e.hasAttribute('lang')) e.setAttribute('lang', B.AR.test(s.t || '') ? 'ar-SA' : 'en-US'); r.appendChild(e); if (s.br) { p.appendChild(r); return; }
        var t = B.el(d, 'a:t'); t.textContent = s.t.replace(/\u00A0/g, ' '); r.appendChild(t); p.appendChild(r);
      });
      var ep = o && B.kid(o.node, 'endParaRPr'); if (ep) p.appendChild(d.importNode(ep, true)); else if (last && !B.kid(p, 'r')) p.appendChild(makeR(d, { rid: last }, info, 'endParaRPr')); list.push(p);
    });
    if (!hit && list.length === B.kids(tb, 'p').length) return false; if (!list.length) list.push(B.el(d, 'a:p')); drop(tb, /^p$/); list.forEach(function (x) { tb.appendChild(x); }); return true;
  }

  /* ---------------------------------------------------------------- the list of slides on screen */
  var root = B.$('doc'), view = B.$('view'), Z = 1, zf = 1, shown = {}, sel = null, ed = null;
  function fitZ() { Z = Math.max(0.05, Math.min((view.clientWidth - 20) / W, B.info.desktop ? 1.2 : 9)) * zf; }
  function rebuild() {   // keeps the slides that did not change
    var keep = {}; ST.forEach(function (s, i) {
      var h = shown[s.id]; if (!h || h.s !== s) { var n = { s: s, no: B.h('div', { 'class': 'sno', dir: 'ltr' }), box: B.h('div', { 'class': 'slide', 'data-s': s.id }) }; n.box.appendChild(draw(s)); if (h) { h.no.remove(); h.box.remove(); } h = n; }
      keep[s.id] = h; h.no.textContent = (i + 1) + ' / ' + ST.length; h.box.classList.toggle('on', i === cur); size(h);
      var at = root.children[i * 2]; if (at !== h.no) { root.insertBefore(h.no, at || null); root.insertBefore(h.box, h.no.nextSibling); }
    });
    for (var id in shown) if (!keep[id]) { shown[id].no.remove(); shown[id].box.remove(); } shown = keep; while (root.children.length > ST.length * 2) root.lastChild.remove();
  }
  function size(h) { h.box.style.width = W * Z + 'px'; h.box.style.height = H * Z + 'px'; h.box.firstChild.style.transform = 'scale(' + Z + ')'; }
  function sizes() { fitZ(); root.style.width = zf > 1 ? W * Z + 20 + 'px' : ''; ST.forEach(function (s) { size(shown[s.id]); }); if (sel) handles(); }
  function setCur(i) { if (i === cur || i < 0) return; cur = i; ST.forEach(function (s, k) { shown[s.id].box.classList.toggle('on', k === cur); }); }
  function idx(id) { for (var i = 0; i < ST.length; i++) if (ST[i].id === id) return i; return -1; }
  function scrollTo() { if (ST[cur]) shown[ST[cur].id].box.scrollIntoView({ block: 'center' }); }

  /* undo */
  var hist = [], hp = 0, saved = null;
  function push() { hist.length = hp + 1; hist.push([ST, cur]); if (hist.length > 100) hist.shift(); hp = hist.length - 1; B.setDirty(ST !== saved); }
  /** One step on a slide: [fn] changes its XML tree; the selection is found again by its place in the tree. */
  function act(fn, links) {
    var s = ST[cur]; if (!s) return; var d = docOf(s), pathOf = sel && N[sel] ? where(N[sel].node) : null; fn(d, B.path(d.documentElement, 'cSld', 'spTree'));
    // the old slide keeps its text, the new one takes the changed tree
    var n = Object.assign({}, s, { doc: d, xml: B.ser(d), links: links || s.links }); s.doc = null; ST = ST.slice(); ST[cur] = n; var had = sel; sel = null; ed = null; rebuild(); push(); if (had && pathOf) reselect(pathOf); bar();
  }
  function where(n) { var a = []; while (n && n.parentNode && n.parentNode.nodeType === 1) { a.unshift(B.kids(n.parentNode).indexOf(n)); n = n.parentNode; } return a; }
  function reselect(a) { var n = docOf(ST[cur]).documentElement; a.forEach(function (i) { n = n && B.kids(n)[i]; }); if (!n) return; for (var k in EL) if (N[k].node === n && document.contains(EL[k])) { pick(k); return; } }
  function step(d) { finish(); if (hp + d < 0 || hp + d >= hist.length) return B.toast(B.t(d < 0 ? 'لا يوجد ما يتم التراجع عنه' : 'لا يوجد ما تتم إعادته')); pick(null); hp += d; ST = hist[hp][0]; cur = Math.min(d < 0 ? hist[hp + 1][1] : hist[hp][1], ST.length - 1); rebuild(); scrollTo(); B.setDirty(ST !== saved); }

  /* ---------------------------------------------------------------- selecting, moving, writing */
  function pick(id) {
    if (sel === id) return; if (sel && EL[sel]) { finish(); if (sel && EL[sel]) { EL[sel].classList.remove('sel'); EL[sel].querySelectorAll('.hn').forEach(function (h) { h.remove(); }); } } sel = id && EL[id] ? id : null;
    if (sel) { EL[sel].classList.add('sel'); handles(); } bar();
  }
  function handles() { var e = EL[sel], k = 20 / Z; Array.prototype.forEach.call(e.querySelectorAll('.hn'), function (h) { h.remove(); }); if (N[sel].node.localName === 'graphicFrame' && !B.all(N[sel].node, 'tbl').length) { /* resizes like a picture */ } ['nw', 'ne', 'sw', 'se', 'n', 's', 'w', 'e'].forEach(function (q) { var x = /w/.test(q) ? 0 : /e/.test(q) ? 100 : 50, y = /n/.test(q) ? 0 : /s/.test(q) ? 100 : 50, z = q.length === 1 ? k * 0.75 : k; e.appendChild(B.h('i', { 'class': 'hn x', contenteditable: 'false', 'data-h': q, style: 'left:' + x + '%;top:' + y + '%;width:' + z + 'px;height:' + z + 'px;margin:' + -z / 2 + 'px;border-width:' + 2.5 / Z + 'px;cursor:' + q + '-resize' })); }); }
  function write(box) {   // opens a text box for typing
    if (!box) return; if (ed && ed !== box) finish(); if (ed) return; ed = box; ed.setAttribute('contenteditable', 'true'); var h = ed.closest('.sp'), hint = h.querySelector('.hint'); if (hint) hint.style.display = 'none'; ed.focus(); bar();
  }
  function finish() {
    if (!ed) return false; var e = ed; ed = null; e.removeAttribute('contenteditable'); e.blur(); var h = e.closest('.sp'), hint = h && h.querySelector('.hint'); if (hint) hint.style.display = ''; var bi = h && h.closest('.slide') ? idx(+h.closest('.slide').getAttribute('data-s')) : -1; if (bi < 0) return false;
    var hit = store(e); if (hit) { var c = cur; cur = bi; act(function () {}); if (c !== bi) setCur(c); } else if (sel && EL[sel] && N[sel]) handles(); return hit;
  }
  function setX(id, t) {   // new place of a shape, in its own parent's units
    var o = N[id], n = o.node, d = n.ownerDocument, host = n.localName === 'graphicFrame' ? n : B.kid(n, 'spPr'), x = B.kid(host, 'xfrm'); if (!x) { x = B.el(d, 'a:xfrm'); host.insertBefore(x, host.firstChild); }
    var of = B.kid(x, 'off'), ex = B.kid(x, 'ext'); if (!of) { of = B.el(d, 'a:off'); x.insertBefore(of, x.firstChild); } if (!ex) { ex = B.el(d, 'a:ext'); x.insertBefore(ex, of.nextSibling); }
    of.setAttribute('x', Math.round(t.x * E)); of.setAttribute('y', Math.round(t.y * E)); ex.setAttribute('cx', Math.max(0, Math.round(t.w * E))); ex.setAttribute('cy', Math.max(0, Math.round(t.h * E)));
    if (n.localName === 'graphicFrame') { var tb = B.all(n, 'tbl')[0]; if (tb && (t.w !== o.t.w || t.h !== o.t.h)) { B.kids(B.kid(tb, 'tblGrid'), 'gridCol').forEach(function (g) { g.setAttribute('w', Math.round(+g.getAttribute('w') * t.w / o.t.w)); }); B.kids(tb, 'tr').forEach(function (r) { r.setAttribute('h', Math.round(+r.getAttribute('h') * t.h / (o.t.h || t.h))); }); } }
  }
  var drag = null;
  function down(target, x, y) {   // true = the editor takes this gesture
    var h = target.closest && target.closest('.hn'), sp = target.closest && target.closest('.sp[data-n]'); drag = null;
    if (h && sel) { drag = { id: sel, h: h.getAttribute('data-h'), x: x, y: y }; return true; }
    if (sp && sp.getAttribute('data-n') === sel && !(ed && sp.contains(ed))) { drag = { id: sel, x: x, y: y }; return true; } return false;
  }
  function moveTo(x, y, square) {
    if (!drag) return; var o = N[drag.id], e = EL[drag.id], dx = (x - drag.x) / Z / o.sx, dy = (y - drag.y) / Z / o.sy, t = Object.assign({}, o.t); if (!drag.on && Math.hypot(x - drag.x, y - drag.y) < 5) return; drag.on = true;
    if (!drag.h) { t.x += dx; t.y += dy; var mx = W / o.sx / 2 - t.w / 2, near = 6 / Z; if (o.sx === 1 && Math.abs(t.x - mx) < near) t.x = mx; }
    else {
      var a = (t.rot || 0) * Math.PI / 180, lx = dx * Math.cos(a) + dy * Math.sin(a), ly = -dx * Math.sin(a) + dy * Math.cos(a), q = drag.h, w = t.w, hh = t.h; if (/e/.test(q)) t.w = Math.max(4, w + lx); if (/w/.test(q)) t.w = Math.max(4, w - lx); if (/s/.test(q)) t.h = Math.max(4, hh + ly); if (/n/.test(q)) t.h = Math.max(4, hh - ly);
      if (q.length === 2 && (o.node.localName === 'pic' || square) && w && hh) { var k = Math.max(t.w / w, t.h / hh); t.w = w * k; t.h = hh * k; }
      var cx = (/w/.test(q) ? w - t.w : /e/.test(q) ? t.w - w : 0) / 2, cy = (/n/.test(q) ? hh - t.h : /s/.test(q) ? t.h - hh : 0) / 2; t.x = o.t.x + w / 2 + cx * Math.cos(a) - cy * Math.sin(a) - t.w / 2; t.y = o.t.y + hh / 2 + cx * Math.sin(a) + cy * Math.cos(a) - t.h / 2;
    }
    drag.t = t; var l0 = parseFloat(e._l === undefined ? (e._l = e.style.left) : e._l), t0 = parseFloat(e._tp === undefined ? (e._tp = e.style.top) : e._tp); e.style.left = l0 + (t.x - o.t.x) * o.sx + 'px'; e.style.top = t0 + (t.y - o.t.y) * o.sy + 'px'; e.style.width = t.w * o.sx + 'px'; if (e.style.height !== 'auto') e.style.height = t.h * o.sy + 'px';
  }
  function up() { var g = drag; drag = null; if (!g || !g.on || !g.t) return false; finish(); act(function () { setX(g.id, g.t); }); return true; }
  function tap(target, x, y) {
    var box = target.closest('.slide'); if (!box) { finish(); pick(null); return; } var i = idx(+box.getAttribute('data-s')); if (i !== cur) { finish(); pick(null); setCur(i); }
    var sp = target.closest('.sp[data-n]'); if (!sp) { finish(); pick(null); bar(); return; } if (ed && sp.contains(ed) && ed.contains(target)) return;
    var id = sp.getAttribute('data-n'), tds = sp.querySelectorAll('td .ed'), box2 = tds.length ? (target.closest('td') ? target.closest('td').querySelector('.ed') : null) : sp.querySelector('.ed');
    if (id !== sel) { finish(); pick(id); return; } if (box2) { write(box2); caretAt(x, y, box2); }
  }
  function caretAt(x, y, box) { var r = document.caretRangeFromPoint ? document.caretRangeFromPoint(x, y) : null; if (!r || !box.contains(r.startContainer)) { r = document.createRange(); r.selectNodeContents(box); r.collapse(false); var l = box.lastElementChild; if (l) { r.selectNodeContents(l); r.collapse(!l.textContent); } } var s = getSelection(); s.removeAllRanges(); s.addRange(r); }

  /* ---------------------------------------------------------------- commands */
  /** Runs a text command on the words being edited, or on the whole selected shape. */
  function onText(fn) {
    if (ed) { fn(); return; } if (!sel) return B.toast(B.t('اختر نصاً أو شكلاً أولاً')); var boxes = Array.prototype.slice.call(EL[sel].querySelectorAll('.ed')); if (!boxes.length) return B.toast(B.t('اختر نصاً أو شكلاً أولاً'));
    var hit = false; boxes.forEach(function (b) { b.setAttribute('contenteditable', 'true'); b.focus(); var r = document.createRange(); r.selectNodeContents(b); var s = getSelection(); s.removeAllRanges(); s.addRange(r); fn(); b.removeAttribute('contenteditable'); if (store(b)) hit = true; }); getSelection().removeAllRanges(); if (hit) act(function () {});
  }
  function sizeText(d) { onText(function () { B.setSize(typeof d === 'number' ? d : 18); }); }
  function eachP(fn) { onText(function () { var b = B.selBlocks(); if (!b.length && ed) b = [ed.querySelector('.p')].filter(Boolean); b.forEach(fn); }); }
  function align(a) { eachP(function (p) { p.setAttribute('data-al', a); p.style.textAlign = { l: 'left', r: 'right', ctr: 'center', just: 'justify' }[a]; }); }
  function dirn() { eachP(function (p) { var r = getComputedStyle(p).direction !== 'rtl', al = getComputedStyle(p).textAlign; p.setAttribute('data-rtl', r ? '1' : '0'); p.style.direction = r ? 'rtl' : 'ltr'; if (al !== 'center') { p.setAttribute('data-al', r ? 'r' : 'l'); p.style.textAlign = r ? 'right' : 'left'; } }); }
  function bullets(k) { var on = null; eachP(function (p) { if (on === null) on = !(p.hasAttribute('data-lbl') && /\d|[a-z]/i.test(p.getAttribute('data-lbl')) === (k === 'ol')); p.setAttribute('data-bu', on ? k : 'none'); if (on) p.setAttribute('data-lbl', k === 'ol' ? '1.' : '•'); else p.removeAttribute('data-lbl'); }); if (ed) { finish(); } }
  function nid(d) { return B.all(d, 'cNvPr').reduce(function (m, e) { return Math.max(m, +e.getAttribute('id') || 0); }, 1) + 1; }
  function addShape(xml, links) { finish(); pick(null); act(function (d, tree) { var e = B.frag(d, xml.replace('@ID@', nid(d)).replace('@ID@', nid(d))), x = B.kid(tree, 'extLst'); tree.insertBefore(e, x); }, links); var t = B.path(docOf(ST[cur]).documentElement, 'cSld', 'spTree'), l = B.kids(t).filter(function (e) { return e.localName !== 'extLst'; }).pop(); for (var k in EL) if (N[k].node === l) { pick(k); return k; } return null; }
  function textbox() { if (!ST.length) return; var w = Math.round(W * 0.5 * E), h = 60 * E, ar = B.lang === 'ar'; var id = addShape('<p:sp><p:nvSpPr><p:cNvPr id="@ID@" name="TextBox @ID@"/><p:cNvSpPr txBox="1"/><p:nvPr/></p:nvSpPr><p:spPr><a:xfrm><a:off x="' + Math.round((W * E - w) / 2) + '" y="' + Math.round((H * E - h) / 2) + '"/><a:ext cx="' + w + '" cy="' + h + '"/></a:xfrm><a:prstGeom prst="rect"><a:avLst/></a:prstGeom><a:noFill/></p:spPr><p:txBody><a:bodyPr wrap="square" rtlCol="' + (ar ? 1 : 0) + '"><a:spAutoFit/></a:bodyPr><a:lstStyle/><a:p><a:pPr algn="' + (ar ? 'r' : 'l') + '" rtl="' + (ar ? 1 : 0) + '"/><a:endParaRPr lang="' + (ar ? 'ar-SA' : 'en-US') + '" sz="2400"/></a:p></p:txBody></p:sp>'); if (id) write(EL[id].querySelector('.ed')); }
  function picture() { if (!ST.length) return; finish(); B.pickImage(function (url, w, h) { var n = pkg.addMedia(dir, url), s = ST[cur], i = 1; while (link(s, 'rIdP' + i)) i++; var k = Math.min(1, W * 0.6 / w, H * 0.6 / h), cx = Math.round(w * k * E), cy = Math.round(h * k * E); addShape('<p:pic><p:nvPicPr><p:cNvPr id="@ID@" name="Picture @ID@"/><p:cNvPicPr><a:picLocks noChangeAspect="1"/></p:cNvPicPr><p:nvPr/></p:nvPicPr><p:blipFill><a:blip r:embed="rIdP' + i + '"/><a:stretch><a:fillRect/></a:stretch></p:blipFill><p:spPr><a:xfrm><a:off x="' + Math.round((W * E - cx) / 2) + '" y="' + Math.round((H * E - cy) / 2) + '"/><a:ext cx="' + cx + '" cy="' + cy + '"/></a:xfrm><a:prstGeom prst="rect"><a:avLst/></a:prstGeom></p:spPr></p:pic>', s.links.concat([{ id: 'rIdP' + i, type: 'image', target: n }])); }); }
  function shapes() { if (!ST.length) return; var mk = function (p) { return function () { var a = Math.round(H * 0.25 * E), w = p === 'line' ? a * 2 : a * 1.5, h = p === 'line' ? 0 : a; w = Math.round(w); addShape('<p:sp><p:nvSpPr><p:cNvPr id="@ID@" name="Shape @ID@"/><p:cNvSpPr/><p:nvPr/></p:nvSpPr><p:spPr><a:xfrm><a:off x="' + Math.round((W * E - w) / 2) + '" y="' + Math.round((H * E - h) / 2) + '"/><a:ext cx="' + w + '" cy="' + h + '"/></a:xfrm><a:prstGeom prst="' + p + '"><a:avLst/></a:prstGeom>' + (p === 'line' ? '' : '<a:solidFill><a:srgbClr val="B3121B"/></a:solidFill>') + '<a:ln w="' + (p === 'line' ? 28575 : 9525) + '"><a:solidFill><a:srgbClr val="7E0C13"/></a:solidFill></a:ln></p:spPr>' + (p === 'line' ? '' : '<p:txBody><a:bodyPr rtlCol="0" anchor="ctr"/><a:lstStyle/><a:p><a:pPr algn="ctr"/><a:endParaRPr lang="ar-SA"><a:solidFill><a:srgbClr val="FFFFFF"/></a:solidFill></a:endParaRPr></a:p></p:txBody>') + '</p:sp>'); }; }; B.menu('إدراج شكل', [[null, 'مستطيل', mk('rect')], [null, 'مستطيل مستدير الزوايا', mk('roundRect')], [null, 'دائرة', mk('ellipse')], [null, 'مثلث', mk('triangle')], [null, 'سهم', mk('rightArrow')], [null, 'نجمة', mk('star5')], [null, 'خط', mk('line')]]); }
  function del() { if (ed || !sel) return B.toast(B.t('اختر عنصراً أولاً')); var n = N[sel].node; pick(null); act(function () { n.parentNode.removeChild(n); }); }
  function copyShape() { if (!sel) return; finish(); var id = sel, n = N[id].node, t = N[id].t; pick(null); var c; act(function (d) { c = n.cloneNode(true); var q = nid(d); B.all(c, 'cNvPr').forEach(function (e) { e.setAttribute('id', q++); }); n.parentNode.insertBefore(c, n.nextSibling); if (n.localName !== 'grpSp') { N[id] = Object.assign({}, N[id], { node: c }); setX(id, Object.assign({}, t, { x: t.x + 20, y: t.y + 20 })); } }); for (var k in EL) if (N[k].node === c && document.contains(EL[k])) pick(k); }
  function layer(top) { if (!sel) return; finish(); var n = N[sel].node, p = n.parentNode; pick(null); act(function () { var k = B.kids(p).filter(function (e) { return !/^(nvGrpSpPr|grpSpPr|extLst)$/.test(e.localName); }); if (top) p.insertBefore(n, k[k.length - 1].nextSibling); else if (k[0] !== n) p.insertBefore(n, k[0]); }); for (var q in EL) if (N[q].node === n && document.contains(EL[q])) pick(q); }
  function paint() {
    if (!sel) return B.pickColor('لون خلفية الشريحة', false, function (c) { if (!ST.length) return; act(function (d) { var cs = B.kid(d.documentElement, 'cSld'), b = B.kid(cs, 'bg'); if (b) cs.removeChild(b); cs.insertBefore(B.frag(d, '<p:bg><p:bgPr><a:solidFill><a:srgbClr val="' + c + '"/></a:solidFill><a:effectLst/></p:bgPr></p:bg>'), cs.firstChild); }); });
    finish(); var n = N[sel].node; if (n.localName !== 'sp') return B.toast(B.t('اختر شكلاً أو مربع نص')); B.pickColor('لون الشكل', true, function (c) { act(function (d) { var pr = B.kid(n, 'spPr'); drop(pr, /^(noFill|solidFill|gradFill|blipFill|pattFill|grpFill)$/); var f = B.frag(d, c ? '<a:solidFill><a:srgbClr val="' + c + '"/></a:solidFill>' : '<a:noFill/>'), ref = null; B.kids(pr).forEach(function (e) { if (!ref && !/^(xfrm|custGeom|prstGeom)$/.test(e.localName)) ref = e; }); pr.insertBefore(f, ref); }); });
  }
  /* slides */
  function slideOp(list, at) { finish(); pick(null); ST = list; cur = Math.max(0, Math.min(at, ST.length - 1)); rebuild(); push(); scrollTo(); bar(); }
  function layouts() { var o = []; for (var k in mainRels) if (mainRels[k].type === 'slideMaster') linksOf(mainRels[k].target).forEach(function (l) { if (l.type === 'slideLayout') o.push(l.target); }); return o; }
  function newSlide() {
    B.menu('شريحة جديدة', layouts().map(function (p) { var nm = B.path(lay(p).doc.documentElement, 'cSld').getAttribute('name') || p; return [null, LN[nm] ? B.t(LN[nm]) : nm, function () { addSlide(p); }, true]; }));
  }
  var LN = { 'Title Slide': 'شريحة عنوان', 'Title and Content': 'عنوان ومحتوى', 'Section Header': 'عنوان قسم', 'Two Content': 'محتويان', 'Comparison': 'مقارنة', 'Title Only': 'عنوان فقط', 'Blank': 'فارغة', 'Content with Caption': 'محتوى مع تعليق', 'Picture with Caption': 'صورة مع تعليق', 'Title and Vertical Text': 'عنوان ونص عمودي', 'Vertical Title and Text': 'عنوان عمودي ونص' };
  function addSlide(p) {
    var L = lay(p), x = '', i = 2, ar = B.lang === 'ar'; L.sp.layout.forEach(function (sp) { var ph = phOf(sp), t = ph.getAttribute('type'); if (/^(dt|ftr|sldNum)$/.test(t || '')) return; var nm = B.path(sp, 'nvSpPr', 'cNvPr'); x += '<p:sp><p:nvSpPr><p:cNvPr id="' + i++ + '" name="' + B.esc(nm ? nm.getAttribute('name') : 'Placeholder') + '"/><p:cNvSpPr><a:spLocks noGrp="1"/></p:cNvSpPr><p:nvPr><p:ph' + (t ? ' type="' + t + '"' : '') + (ph.hasAttribute('idx') ? ' idx="' + ph.getAttribute('idx') + '"' : '') + '/></p:nvPr></p:nvSpPr><p:spPr/><p:txBody><a:bodyPr/><a:lstStyle/><a:p>' + (ar && !/title/i.test(t || '') ? '<a:pPr algn="r" rtl="1"/>' : ar ? '<a:pPr rtl="1"/>' : '') + '<a:endParaRPr lang="' + (ar ? 'ar-SA' : 'en-US') + '"/></a:p></p:txBody></p:sp>'; });
    var xml = '<?xml version="1.0" encoding="UTF-8" standalone="yes"?>\n<p:sld xmlns:a="' + B.NS.a + '" xmlns:r="' + B.REL + '" xmlns:p="' + B.NS.p + '"><p:cSld><p:spTree><p:nvGrpSpPr><p:cNvPr id="1" name=""/><p:cNvGrpSpPr/><p:nvPr/></p:nvGrpSpPr><p:grpSpPr><a:xfrm><a:off x="0" y="0"/><a:ext cx="0" cy="0"/><a:chOff x="0" y="0"/><a:chExt cx="0" cy="0"/></a:xfrm></p:grpSpPr>' + x + '</p:spTree></p:cSld><p:clrMapOvr><a:masterClrMapping/></p:clrMapOvr></p:sld>';
    finish(); var l = ST.slice(), at = l.length ? cur + 1 : 0; l.splice(at, 0, { id: nextId++, xml: xml, links: [{ id: 'rId1', type: 'slideLayout', target: p }] }); slideOp(l, at);
  }
  function dupSlide() { if (!ST.length) return; finish(); var s = ST[cur], l = ST.slice(); l.splice(cur + 1, 0, { id: nextId++, xml: s.xml, links: s.links.filter(function (x) { return x.type !== 'notesSlide' && !/comment/i.test(x.type); }) }); slideOp(l, cur + 1); }
  function delSlide() { if (ST.length < 2) return B.toast(B.t('لا يمكن حذف الشريحة الوحيدة')); finish(); var l = ST.slice(); l.splice(cur, 1); slideOp(l, cur); B.toast(B.t('حُذفت الشريحة، ويمكنك التراجع')); }
  function shiftSlide(d) { finish(); if (cur + d < 0 || cur + d >= ST.length) return; var l = ST.slice(), s = l.splice(cur, 1)[0]; l.splice(cur + d, 0, s); slideOp(l, cur + d); }

  function bar() {
    var t = B.$('tools'), sc = t.scrollLeft, mode = ed ? 'text' : sel ? 'shape' : 'slide'; if (t._m === mode) return; t._m = mode; t.innerHTML = '';
    var b = function (icon, label, run, short) { t.appendChild(B.btn(icon, label, run, short)); }, sp = function () { t.appendChild(B.sep()); };
    if (mode === 'slide') { b('newslide', 'شريحة جديدة', newSlide, 'شريحة'); b('textbox', 'مربع نص', textbox, 'نص'); b('image', 'إدراج صورة', picture, 'صورة'); b('shape', 'إدراج شكل', shapes, 'شكل'); b('bg', 'لون خلفية الشريحة', paint, 'خلفية'); sp(); b('dup', 'تكرار الشريحة', dupSlide); b('up', 'نقل الشريحة للأعلى', function () { shiftSlide(-1); }); b('down', 'نقل الشريحة للأسفل', function () { shiftSlide(1); }); b('trash', 'حذف الشريحة', delSlide); }
    else {
      if (mode === 'text') { b('check', 'تم', function () { finish(); bar(); }); sp(); } else { b('trash', 'حذف العنصر', del); b('dup', 'تكرار العنصر', copyShape); b('fill', 'لون الشكل', paint); b('front', 'تقديم / تأخير', function () { B.menu('ترتيب العنصر', [['up', 'إحضار إلى الأمام', function () { layer(true); }], ['down', 'إرسال إلى الخلف', function () { layer(false); }]]); }); sp(); }
      b('bold', 'غامق', function () { onText(function () { B.exec('bold'); }); }); b('italic', 'مائل', function () { onText(function () { B.exec('italic'); }); }); b('underline', 'تحته خط', function () { onText(function () { B.exec('underline'); }); });
      b('size', 'حجم الخط', function () { var c = ed ? Math.round(B.curSize()) : null; B.menu('حجم الخط', (c && [8, 10, 12, 14, 16, 18, 20, 24, 28, 32, 36, 40, 44, 54, 60, 72, 96].indexOf(c) < 0 ? [c] : []).concat([10, 12, 14, 16, 18, 20, 24, 28, 32, 36, 40, 44, 54, 60, 72, 96]).map(function (n) { return [null, String(n), function () { sizeText(n); }, true]; })); });
      b('font', 'الخط', function () { B.pickFont(function (f) { onText(function () { B.exec('fontName', f); }); }); }); b('color', 'لون الخط', function () { B.pickColor('لون الخط', false, function (c) { onText(function () { B.exec('foreColor', '#' + c); }); }); }); sp();
      b('aright', 'محاذاة لليمين', function () { align('r'); }); b('acenter', 'توسيط', function () { align('ctr'); }); b('aleft', 'محاذاة لليسار', function () { align('l'); }); b('rtl', 'اتجاه الفقرة: يمين / يسار', dirn); b('ul', 'قائمة نقطية', function () { bullets('ul'); }); b('ol', 'قائمة مرقمة', function () { bullets('ol'); });
    }
    t.scrollLeft = sc && mode !== 'slide' ? sc : 0;
  }

  function start() {
    fitZ(); hist = [[ST, 0]]; saved = ST; rebuild(); bar(); if (!ST.length) B.toast(B.t('الملف لا يحوي شرائح، أضف شريحة جديدة'));
    window.addEventListener('resize', function () { var w = view.clientWidth; if (w === start.w) { if (ed) ed.scrollIntoView({ block: 'nearest' }); return; } start.w = w; sizes(); }); start.w = view.clientWidth;
    var touched = 0, g = null, pinch = 0, z0 = 1, dist = function (t) { return Math.hypot(t[0].clientX - t[1].clientX, t[0].clientY - t[1].clientY); };
    view.addEventListener('touchstart', function (e) { touched = Date.now(); if (e.touches.length === 2) { drag = null; pinch = dist(e.touches); z0 = zf; return; } var t = e.touches[0]; g = down(e.target, t.clientX, t.clientY); }, { passive: true });
    view.addEventListener('touchmove', function (e) { if (pinch && e.touches.length === 2) { e.preventDefault(); zoom(z0 * dist(e.touches) / pinch); return; } if (g && drag) { e.preventDefault(); moveTo(e.touches[0].clientX, e.touches[0].clientY); } }, { passive: false });
    view.addEventListener('touchend', function (e) { touched = Date.now(); if (pinch) { pinch = 0; return; } if (g && up()) e.preventDefault(); g = null; });
    view.addEventListener('mousedown', function (e) { if (e.button || Date.now() - touched < 1200) return; if (down(e.target, e.clientX, e.clientY)) e.preventDefault(); });
    document.addEventListener('mousemove', function (e) { if (drag && Date.now() - touched > 1200) { if (!(e.buttons & 1)) { drag = null; return; } moveTo(e.clientX, e.clientY, e.shiftKey); } }); var moved = false; document.addEventListener('mouseup', function () { if (Date.now() - touched > 1200) moved = up(); });
    view.addEventListener('click', function (e) { if (moved) { moved = false; return; } tap(e.target, e.clientX, e.clientY); });
    root.addEventListener('input', function (e) { if (!ed) return; var p = B.selBlocks()[0]; if (p && /^insert/.test(e.inputType || '') && p.textContent.trim().length <= 2 && B.isRtl(p.textContent) && getComputedStyle(p).direction !== 'rtl') { p.setAttribute('data-rtl', '1'); p.style.direction = 'rtl'; if (getComputedStyle(p).textAlign !== 'center') { p.setAttribute('data-al', 'r'); p.style.textAlign = 'right'; } } B.setDirty(true); });
    root.addEventListener('paste', B.plainPaste); root.addEventListener('drop', function (e) { e.preventDefault(); });
    document.addEventListener('keydown', function (e) {
      if (/^(INPUT|TEXTAREA)$/.test(e.target.tagName) || B.$('sheet').className) return; var k = e.keyCode; if (k === 27) { if (ed) { finish(); bar(); } else pick(null); return; } if (ed || !sel) { if (!ed && ST.length && (k === 33 || k === 34)) { e.preventDefault(); setCur(Math.max(0, Math.min(ST.length - 1, cur + (k === 33 ? -1 : 1)))); scrollTo(); } return; }
      if (k === 46 || k === 8) { e.preventDefault(); del(); } else if (k >= 37 && k <= 40) { e.preventDefault(); var d = e.shiftKey ? 10 : 2, t = Object.assign({}, N[sel].t); if (k === 37) t.x -= d; if (k === 39) t.x += d; if (k === 38) t.y -= d; if (k === 40) t.y += d; var id = sel; act(function () { setX(id, t); }); } else if (k === 68 && e.ctrlKey) { e.preventDefault(); copyShape(); }
    });
    view.addEventListener('wheel', function (e) { if (e.ctrlKey) { e.preventDefault(); zoom(zf * (e.deltaY < 0 ? 1.1 : 1 / 1.1)); } }, { passive: false });
  }
  function zoom(z) { zf = Math.max(0.3, Math.min(5, z)); sizes(); }

  /* ---------------------------------------------------------------- saving */
  var CT = 'application/vnd.openxmlformats-officedocument.presentationml.slide+xml', REG = {}, GONE = {}, RID = {};
  function rel(from, to) { var a = from.split('/').slice(0, -1), b = to.split('/'); while (a.length && b.length > 1 && a[0] === b[0]) { a.shift(); b.shift(); } return a.map(function () { return '..'; }).join('/') + (a.length ? '/' : '') + b.join('/'); }
  function relsXml(s, part) { return '<?xml version="1.0" encoding="UTF-8" standalone="yes"?>\n<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">' + s.links.map(function (l) { return '<Relationship Id="' + l.id + '" Type="' + (l.url || B.REL + '/' + l.type) + '" Target="' + B.esc(l.ext ? l.target : rel(part, l.target)) + '"' + (l.ext ? ' TargetMode="External"' : '') + '/>'; }).join('') + '</Relationships>'; }
  function collect() {
    var order = ST.length !== Object.keys(ORIG).length || !ST.every(function (s, i) { return ORIG[s.id] && !RID[s.id] && (!i || ST[i - 1].el < s.el); });
    ST.forEach(function (s) {
      var o = ORIG[s.id]; if (o) { if (GONE[s.id]) { pkg.put(o.part, s.xml); pkg.setType(o.part, CT); var rn = pkg.relsName(o.part); pkg.put(rn, base(rn)); RID[s.id] = pkg.addRel(main, 'slide', o.part.slice(dir.length + 1)); delete GONE[s.id]; } if (s === o) delete pkg.text[o.part]; else pkg.text[o.part] = s.xml; var r = pkg.relsName(o.part); if (s.links !== o.links) { base(r); var d = B.parse(base(r) || '<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships"/>'); s.links.forEach(function (l) { if (o.links.some(function (x) { return x.id === l.id; })) return; var e = d.createElementNS(d.documentElement.namespaceURI, 'Relationship'); e.setAttribute('Id', l.id); e.setAttribute('Type', B.REL + '/' + l.type); e.setAttribute('Target', rel(o.part, l.target)); d.documentElement.appendChild(e); }); pkg.put(r, B.ser(d)); } else if (pkg.text[r] !== undefined) pkg.text[r] = base(r); return; }
      if (!REG[s.id]) { var n = 1; while (pkg.parts[dir + '/slides/slide' + n + '.xml'] || pkg.del[dir + '/slides/slide' + n + '.xml']) n++; var p = dir + '/slides/slide' + n + '.xml'; pkg.put(p, s.xml); pkg.setType(p, CT); REG[s.id] = p; RID[s.id] = pkg.addRel(main, 'slide', 'slides/slide' + n + '.xml'); }
      pkg.put(REG[s.id], s.xml); pkg.put(pkg.relsName(REG[s.id]), relsXml(s, REG[s.id]));
    });
    var gone = function (part, rid) { pkg.removeRel(main, rid); pkg.setType(part, null); var r = pkg.relsName(part); pkg.remove(part); pkg.remove(r); };
    for (var id in REG) if (idx(+id) < 0) { gone(REG[id], RID[id]); delete pkg.del[REG[id]]; delete pkg.del[pkg.relsName(REG[id])]; delete REG[id]; }
    var pd = B.parse(mainText), lst = B.kid(pd.documentElement, 'sldIdLst'), els = B.kids(lst, 'sldId');
    for (id in ORIG) if (idx(+id) < 0 && !GONE[id]) { base(ORIG[id].part); base(pkg.relsName(ORIG[id].part)); gone(ORIG[id].part, RID[id] || els[ORIG[id].el].getAttributeNS(B.REL, 'id')); GONE[id] = 1; }
    if (!order) { delete pkg.text[main]; return; }
    if (!lst) { lst = B.el(pd, 'p:sldIdLst'); var ref = null; B.kids(pd.documentElement).forEach(function (c) { if (!ref && !/^(sldMasterIdLst|notesMasterIdLst|handoutMasterIdLst)$/.test(c.localName)) ref = c; }); pd.documentElement.insertBefore(lst, ref); }
    var max = els.reduce(function (m, e) { return Math.max(m, +e.getAttribute('id')); }, 255), ids = []; els.forEach(function (e) { lst.removeChild(e); });
    ST.forEach(function (s) { var e = ORIG[s.id] ? els[s.el] : B.el(pd, 'p:sldId'); if (!ORIG[s.id]) e.setAttribute('id', ++max); if (RID[s.id]) e.setAttributeNS(B.REL, 'r:id', RID[s.id]); lst.appendChild(e); ids.push(e.getAttribute('id')); });
    // sections list every slide once
    var secs = B.all(pd, 'section'); if (secs.length) { var home = {}, cur_ = 0; secs.forEach(function (q, i) { B.all(q, 'sldId').forEach(function (e) { home[e.getAttribute('id')] = i; }); var l = B.kid(q, 'sldIdLst'); while (l && l.firstChild) l.removeChild(l.firstChild); }); ids.forEach(function (i) { if (home[i] !== undefined) cur_ = home[i]; var l = B.kid(secs[cur_], 'sldIdLst'); if (!l) return; var e = pd.createElementNS(l.namespaceURI, (l.prefix ? l.prefix + ':' : '') + 'sldId'); e.setAttribute('id', i); l.appendChild(e); }); }
    pkg.text[main] = B.ser(pd);
  }
  function replaceAll(f, t) { finish(); pick(null); var n = 0; ST.slice().forEach(function (s, i) { var hit = 0; Array.prototype.forEach.call(shown[s.id].box.querySelectorAll('.ed[data-tb]'), function (e) { var k = 0; Array.prototype.forEach.call(e.querySelectorAll('.p'), function (p) { k += B.replaceIn(p, f, t); }); if (k && store(e)) hit += k; }); if (hit) { n += hit; var d = docOf(s); ST = ST.slice(); ST[i] = Object.assign({}, s, { doc: d, xml: B.ser(d) }); s.doc = null; } }); if (n) { rebuild(); push(); } return n; }
  function find(t) { var ok = B.findText(t); if (ok) { var n = getSelection().anchorNode, b = n && (n.nodeType === 1 ? n : n.parentNode).closest('.slide'); if (b) setCur(idx(+b.getAttribute('data-s'))); } return ok; }
  return { start: start, commit: function () { finish(); bar(); }, collect: function () { collect(); saved = ST; }, undo: function () { step(-1); }, redo: function () { step(1); }, back: function () { if (ed) { finish(); bar(); return true; } if (sel) { pick(null); return true; } return false; }, find: find, replaceAll: replaceAll };
};
