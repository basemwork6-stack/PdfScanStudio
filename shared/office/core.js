/* BSM Scanner office editor: shared helpers (XML, package, host, UI, rich text).
 * The same files run in the Android WebView (Chrome 52+) and in the Windows app (WebView2),
 * so the code keeps to ES2015 and old DOM/CSS features. */
'use strict';
var B = window.B || (window.B = {});

/* ------------------------------------------------------------------ language */
B.lang = 'ar';
B.STR = {};
B.t = function (ar) {
  var s = B.lang === 'ar' ? ar : (B.STR[ar] || ar);
  for (var i = 1; i < arguments.length; i++) s = s.replace('{' + i + '}', arguments[i]);
  return s;
};

/* ------------------------------------------------------------------ xml */
B.parse = function (text) {
  var d = new DOMParser().parseFromString(text.replace(/^\uFEFF/, ''), 'application/xml');
  if (d.getElementsByTagName('parsererror').length) throw new Error('XML');
  return d;
};
B.ser = function (doc) {
  var s = new XMLSerializer().serializeToString(doc).replace(/^<\?xml[^>]*\?>\s*/, '');
  return '<?xml version="1.0" encoding="UTF-8" standalone="yes"?>\n' + s;
};
B.kids = function (el, name) {
  var out = [];
  for (var c = el ? el.firstChild : null; c; c = c.nextSibling)
    if (c.nodeType === 1 && (!name || c.localName === name)) out.push(c);
  return out;
};
B.kid = function (el, name) {
  for (var c = el ? el.firstChild : null; c; c = c.nextSibling)
    if (c.nodeType === 1 && c.localName === name) return c;
  return null;
};
B.path = function (el) {
  for (var i = 1; i < arguments.length && el; i++) el = B.kid(el, arguments[i]);
  return el || null;
};
/** All descendants with this local name, in document order. */
B.all = function (el, name) { return el ? Array.prototype.slice.call(el.getElementsByTagNameNS('*', name)) : []; };
B.at = function (el, name) { return el && el.hasAttribute(name) ? el.getAttribute(name) : null; };
B.num = function (v, d) { var n = parseFloat(v); return isNaN(n) ? (d === undefined ? null : d) : n; };
B.on = function (el, attr) { if (!el) return null; var v = el.getAttribute(attr || 'w:val'); return !(v === '0' || v === 'false' || v === 'off'); };
B.esc = function (s) {
  return String(s).replace(/[\u0000-\u0008\u000B\u000C\u000E-\u001F\uFFFE\uFFFF]/g, '')
    .replace(/&/g, '&amp;').replace(/</g, '&lt;').replace(/>/g, '&gt;').replace(/"/g, '&quot;');
};
B.clean = function (s) { return String(s).replace(/[\u0000-\u0008\u000B\u000C\u000E-\u001F\uFFFE\uFFFF]/g, ''); };
/** Builds one element from xml text; the prefixes come from B.NS. */
B.NS = {
  w: 'http://schemas.openxmlformats.org/wordprocessingml/2006/main',
  r: 'http://schemas.openxmlformats.org/officeDocument/2006/relationships',
  a: 'http://schemas.openxmlformats.org/drawingml/2006/main',
  p: 'http://schemas.openxmlformats.org/presentationml/2006/main',
  wp: 'http://schemas.openxmlformats.org/drawingml/2006/wordprocessingDrawing',
  pic: 'http://schemas.openxmlformats.org/drawingml/2006/picture',
  p14: 'http://schemas.microsoft.com/office/powerpoint/2010/main'
};
B.REL = B.NS.r;
B.frag = function (doc, xml) {
  var ns = '';
  for (var k in B.NS) ns += ' xmlns:' + k + '="' + B.NS[k] + '"';
  var d = B.parse('<x' + ns + '>' + xml + '</x>');
  return doc.importNode(d.documentElement.firstChild, true);
};
B.el = function (doc, q) { return doc.createElementNS(B.NS[q.split(':')[0]], q); };

/* ------------------------------------------------------------------ package (the zip's parts live on the host) */
B.pkg = {
  parts: {},       // name -> true
  docs: {},        // name -> parsed xml
  text: {},        // changed parts: name -> xml text (written on save)
  bin: {},         // new binary parts: name -> base64
  del: {},
  has: function (n) { return !!this.parts[n] && !this.del[n]; },
  url: function (n) {
    if (this.bin[n]) return 'data:' + B.mimeOf(n) + ';base64,' + this.bin[n];
    return 'part/' + n.split('/').map(encodeURIComponent).join('/');
  },
  read: function (n) {
    if (this.text[n] !== undefined) return this.text[n];
    if (!this.has(n)) return null;
    var x = new XMLHttpRequest();
    x.open('GET', this.url(n), false);
    x.overrideMimeType('text/plain; charset=utf-8');
    x.send();
    return x.responseText;
  },
  xml: function (n) {
    if (this.docs[n]) return this.docs[n];
    var t = this.read(n);
    if (t === null || t === '') return null;
    return (this.docs[n] = B.parse(t));
  },
  put: function (n, text) { this.parts[n] = true; delete this.del[n]; this.text[n] = text; delete this.docs[n]; },
  putBin: function (n, b64) { this.parts[n] = true; delete this.del[n]; this.bin[n] = b64; },
  remove: function (n) { delete this.text[n]; delete this.bin[n]; delete this.docs[n]; if (this.parts[n]) { this.del[n] = true; delete this.parts[n]; } },
  relsName: function (part) { var i = part.lastIndexOf('/'); return part.slice(0, i + 1) + '_rels/' + part.slice(i + 1) + '.rels'; },
  /** id -> {target (full part name or url), type, ext} */
  rels: function (part) {
    var d = this.xml(this.relsName(part)), out = {}, dir = part.split('/').slice(0, -1);
    if (d) B.kids(d.documentElement, 'Relationship').forEach(function (r) {
      var t = r.getAttribute('Target') || '', ext = r.getAttribute('TargetMode') === 'External';
      if (!ext) {
        if (t.charAt(0) === '/') t = t.slice(1);
        else {
          var p = dir.slice();
          t.split('/').forEach(function (s) { if (s === '..') p.pop(); else if (s !== '.' && s !== '') p.push(s); });
          t = p.join('/');
        }
      }
      out[r.getAttribute('Id')] = { target: t, type: (r.getAttribute('Type') || '').split('/').pop(), ext: ext };
    });
    return out;
  },
  /** Adds a relationship; [target] is relative to the part's folder. Returns the id. */
  addRel: function (part, type, target, ext) {
    var n = this.relsName(part);
    var d = this.xml(n) || B.parse('<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships"/>');
    var used = {}; B.kids(d.documentElement).forEach(function (r) { used[r.getAttribute('Id')] = 1; });
    var i = 1; while (used['rIdB' + i]) i++;
    var e = d.createElementNS(d.documentElement.namespaceURI, 'Relationship');
    e.setAttribute('Id', 'rIdB' + i);
    e.setAttribute('Type', type.indexOf('http') === 0 ? type : B.REL + '/' + type);
    e.setAttribute('Target', target);
    if (ext) e.setAttribute('TargetMode', 'External');
    d.documentElement.appendChild(e);
    this.put(n, B.ser(d));
    return 'rIdB' + i;
  },
  removeRel: function (part, id) {
    var n = this.relsName(part), d = this.xml(n); if (!d) return;
    B.kids(d.documentElement).forEach(function (r) { if (r.getAttribute('Id') === id) r.parentNode.removeChild(r); });
    this.put(n, B.ser(d));
  },
  setType: function (part, type) {
    var d = this.xml('[Content_Types].xml'), ns = d.documentElement.namespaceURI, found = null;
    B.kids(d.documentElement, 'Override').forEach(function (o) { if (o.getAttribute('PartName') === '/' + part) found = o; });
    if (type === null) { if (found) d.documentElement.removeChild(found); }
    else {
      if (!found) { found = d.createElementNS(ns, 'Override'); found.setAttribute('PartName', '/' + part); d.documentElement.appendChild(found); }
      found.setAttribute('ContentType', type);
    }
    this.put('[Content_Types].xml', B.ser(d));
  },
  setDefault: function (ext, type) {
    var d = this.xml('[Content_Types].xml'), ok = false;
    B.kids(d.documentElement, 'Default').forEach(function (o) { if (o.getAttribute('Extension').toLowerCase() === ext) ok = true; });
    if (ok) return;
    var e = d.createElementNS(d.documentElement.namespaceURI, 'Default');
    e.setAttribute('Extension', ext); e.setAttribute('ContentType', type);
    d.documentElement.insertBefore(e, d.documentElement.firstChild);
    this.put('[Content_Types].xml', B.ser(d));
  },
  /** Stores a new picture next to the others and returns its part name. */
  addMedia: function (folder, dataUrl) {
    var m = /^data:([^;,]+);base64,(.*)$/.exec(dataUrl), ext = m[1] === 'image/png' ? 'png' : 'jpeg', i = 1;
    while (this.parts[folder + '/media/bsm' + i + '.' + ext]) i++;
    var n = folder + '/media/bsm' + i + '.' + ext;
    this.setDefault(ext, m[1]);
    this.putBin(n, m[2]);
    return n;
  }
};
B.mimeOf = function (n) {
  var e = n.split('.').pop().toLowerCase();
  return { png: 'image/png', gif: 'image/gif', svg: 'image/svg+xml', bmp: 'image/bmp', webp: 'image/webp' }[e] || 'image/jpeg';
};

/* ------------------------------------------------------------------ theme colours */
B.theme = function (part) {
  var d = part && B.pkg.xml(part), m = {}, s = d && B.path(d.documentElement, 'themeElements', 'clrScheme');
  if (s) B.kids(s).forEach(function (c) {
    var k = B.kids(c)[0]; if (k) m[c.localName] = (k.getAttribute('lastClr') || k.getAttribute('val') || '000000').toUpperCase();
  });
  m.tx1 = m.dk1 || '000000'; m.bg1 = m.lt1 || 'FFFFFF'; m.tx2 = m.dk2 || '444444'; m.bg2 = m.lt2 || 'DDDDDD';
  m.text1 = m.tx1; m.text2 = m.tx2; m.background1 = m.bg1; m.background2 = m.bg2; m.dark1 = m.tx1; m.light1 = m.bg1; m.dark2 = m.tx2; m.light2 = m.bg2;
  m.hyperlink = m.hlink; m.followedHyperlink = m.folHlink;
  return m;
};
B.rgb = function (hex) { return [parseInt(hex.substr(0, 2), 16), parseInt(hex.substr(2, 2), 16), parseInt(hex.substr(4, 2), 16)]; };
B.hex = function (c) { return c.map(function (v) { v = Math.max(0, Math.min(255, Math.round(v))); return (v < 16 ? '0' : '') + v.toString(16); }).join('').toUpperCase(); };
B.mix = function (hex, to, k) { var a = B.rgb(hex); return B.hex(a.map(function (v) { return v + (to - v) * k; })); };
/** css colour (rgb(), #hex, name) -> RRGGBB, or null when it is transparent */
B.cssHex = function (s) {
  if (!s || s === 'transparent' || s === 'inherit' || s === 'initial') return null;
  var m = /^rgba?\((\d+),\s*(\d+),\s*(\d+)(?:,\s*([\d.]+))?\)/.exec(s);
  if (m) return m[4] !== undefined && parseFloat(m[4]) === 0 ? null : B.hex([+m[1], +m[2], +m[3]]);
  m = /^#([0-9a-f]{6})$/i.exec(s); if (m) return m[1].toUpperCase();
  var c = document.createElement('canvas').getContext('2d'); c.fillStyle = '#000'; c.fillStyle = s;
  return /^#/.test(c.fillStyle) ? c.fillStyle.slice(1).toUpperCase() : null;
};

/* ------------------------------------------------------------------ text helpers */
B.AR = /[\u0590-\u08FF\uFB1D-\uFDFF\uFE70-\uFEFC]/;
B.isRtl = function (s) {
  var r = 0, l = 0;
  for (var i = 0; i < s.length; i++) { var c = s.charAt(i); if (B.AR.test(c) && !/[\u0660-\u0669]/.test(c)) r++; else if (/[A-Za-z\u00C0-\u024F]/.test(c)) l++; }
  return r > l;
};
B.fontCss = function (f) { return "'" + String(f).replace(/['"\\;]/g, '') + "', 'BSM Content', sans-serif"; };

/* ------------------------------------------------------------------ rich inline text (Word paragraphs and slide text) */
/** Explicit formatting of a node inside its paragraph [stop]: only what inline styles / tags say. */
B.eff = function (node, stop) {
  var p = {};
  for (var n = node.nodeType === 1 ? node : node.parentNode; n && n !== stop; n = n.parentNode) {
    var s = n.style, t = n.tagName;
    if (s) {
      if (p.b === undefined) { if (s.fontWeight) p.b = /bold|[6-9]00/.test(s.fontWeight); else if (t === 'B' || t === 'STRONG') p.b = true; }
      if (p.i === undefined) { if (s.fontStyle) p.i = s.fontStyle === 'italic'; else if (t === 'I' || t === 'EM') p.i = true; }
      var td = s.textDecorationLine || s.textDecoration || s.webkitTextDecorationsInEffect || '';
      if (/underline/.test(td) || t === 'U') p.u = true;
      if (/line-through/.test(td) || t === 'S' || t === 'STRIKE') p.s = true;
      if (p.color === undefined) { if (s.color) p.color = B.cssHex(s.color); else if (t === 'FONT' && n.color) p.color = B.cssHex(n.color); }
      if (p.bg === undefined && s.backgroundColor) p.bg = B.cssHex(s.backgroundColor) || '';
      if (p.size === undefined && s.fontSize) { var z = parseFloat(s.fontSize); if (!isNaN(z)) p.size = Math.round((/px/.test(s.fontSize) ? z * 0.75 : z) * 2) / 2; }
      if (p.font === undefined) { var ff = s.fontFamily || (t === 'FONT' ? n.face : ''); if (ff) p.font = ff.split(',')[0].replace(/["']/g, '').trim(); }
      if (p.vert === undefined) { var va = s.verticalAlign; if (va === 'super' || t === 'SUP') p.vert = 'super'; else if (va === 'sub' || t === 'SUB') p.vert = 'sub'; else if (va === 'baseline') p.vert = ''; }
    }
    if (p.rid === undefined && n.getAttribute && n.getAttribute('data-r')) p.rid = n.getAttribute('data-r');
    if (p.link === undefined && n.getAttribute && n.getAttribute('data-h')) p.link = n.getAttribute('data-h');
  }
  return p;
};
B.PROPS = ['b', 'i', 'u', 's', 'color', 'bg', 'size', 'font', 'vert'];
B.sameProps = function (a, b) { return B.PROPS.every(function (k) { return (a[k] || '') === (b[k] || '') && (a[k] === undefined) === (b[k] === undefined); }); };
/** Splits a paragraph element into segments: {t:text, p:props} | {br:1, p} | {x:id, el}. */
B.segments = function (div) {
  var out = [], last = null;
  (function lastLeaf(n) { for (var c = n.lastChild; c; c = c.previousSibling) { if (c.nodeType === 3) { if (c.data) { last = c; return true; } } else if (c.tagName === 'BR' || c.hasAttribute('data-x')) { last = c; return true; } else if (lastLeaf(c)) return true; } return false; })(div);
  (function walk(n) {
    for (var c = n.firstChild; c; c = c.nextSibling) {
      if (c.nodeType === 3) {
        var t = B.clean(c.data).replace(/\u200B/g, ''); if (!t) continue;
        var p = B.eff(c, div), l = out[out.length - 1];
        if (l && l.t !== undefined && l.p.rid === p.rid && l.p.link === p.link && B.sameProps(l.p, p)) l.t += t; else out.push({ t: t, p: p });
      } else if (c.nodeType === 1) {
        if (c.hasAttribute('data-x')) out.push({ x: c.getAttribute('data-x'), el: c, p: B.eff(c, div) });
        else if (c.tagName === 'BR') { if (c.hasAttribute('data-b') || c !== last) out.push({ br: 1, p: B.eff(c, div) }); }
        else walk(c);
      }
    }
  })(div);
  return out;
};
B.propsCss = function (p) {
  var s = '';
  if (p.b !== undefined) s += 'font-weight:' + (p.b ? 'bold' : 'normal') + ';';
  if (p.i !== undefined) s += 'font-style:' + (p.i ? 'italic' : 'normal') + ';';
  if (p.u || p.s) s += 'text-decoration:' + (p.u ? 'underline ' : '') + (p.s ? 'line-through' : '') + ';';
  if (p.color) s += 'color:#' + p.color + ';';
  if (p.bg) s += 'background-color:#' + p.bg + ';';
  if (p.size) s += 'font-size:' + p.size + 'pt;';
  if (p.font) s += 'font-family:' + B.fontCss(p.font) + ';';
  if (p.vert) s += 'vertical-align:' + p.vert + ';';
  return s;
};

/* selection helpers ------------------------------------------------ */
B.block = function (n, root) {  // nearest paragraph element
  while (n && n !== root && n !== document.body) { if (n.nodeType === 1 && n.classList.contains('p')) return n; n = n.parentNode; }
  return null;
};
B.selBlocks = function () {
  var s = getSelection(); if (!s.rangeCount) return [];
  var r = s.getRangeAt(0), a = B.block(r.startContainer), b = B.block(r.endContainer);
  if (!a) {
    var host = r.startContainer.nodeType === 1 ? r.startContainer : r.startContainer.parentNode;
    if (!host || !host.closest('[contenteditable=true]')) return [];
    return Array.prototype.filter.call(host.querySelectorAll('.p'), function (p) { return s.containsNode(p, true); });
  }
  if (a === b || !b) return [a];
  var root = a; while (root && !root.contains(b)) root = root.parentNode;
  return Array.prototype.filter.call(root.querySelectorAll('.p'), function (p) { return r.intersectsNode(p); });
};
B.saveSel = function () { var s = getSelection(); return s.rangeCount && s.anchorNode && s.anchorNode.parentNode ? s.getRangeAt(0).cloneRange() : null; };
B.loadSel = function (r) {
  if (!r) return;
  var h = r.startContainer.nodeType === 1 ? r.startContainer : r.startContainer.parentNode; h = h && h.closest('[contenteditable=true]');
  if (h) h.focus();
  var s = getSelection(); s.removeAllRanges(); s.addRange(r);
};
B.exec = function (cmd, val) { document.execCommand('styleWithCSS', false, true); document.execCommand(cmd, false, val); };
/** Font size in points for the selected text (or for what is typed next). */
B.setSize = function (pt) {
  var s = getSelection(); if (!s.rangeCount) return;
  var host = s.anchorNode.nodeType === 1 ? s.anchorNode : s.anchorNode.parentNode; host = host.closest('[contenteditable=true]'); if (!host) return;
  if (s.isCollapsed) {
    var sp = document.createElement('span'); sp.style.fontSize = pt + 'pt'; sp.appendChild(document.createTextNode('\u200B'));
    var near = s.anchorNode.nodeType === 3 ? s.anchorNode.parentNode : null, r0 = near && near.closest('[data-r]'); if (r0) sp.setAttribute('data-r', r0.getAttribute('data-r'));
    s.getRangeAt(0).insertNode(sp);
    var r = document.createRange(); r.setStart(sp.firstChild, 1); r.collapse(true); s.removeAllRanges(); s.addRange(r); return;
  }
  B.exec('fontSize', 7);
  Array.prototype.forEach.call(host.querySelectorAll('[style*="xxx-large"],font[size="7"]'), function (e) {
    e.removeAttribute('size'); e.style.fontSize = pt + 'pt';
    Array.prototype.forEach.call(e.querySelectorAll('[style*="font-size"]'), function (c) { c.style.fontSize = ''; });
  });
};
B.curSize = function () {
  var s = getSelection(); if (!s.anchorNode) return 12;
  var n = s.anchorNode.nodeType === 1 ? s.anchorNode : s.anchorNode.parentNode, r = s.rangeCount && s.getRangeAt(0);
  if (r && !r.collapsed) { var x = r.startContainer; if (x.nodeType === 1 && x.childNodes[r.startOffset]) { x = x.childNodes[r.startOffset]; while (x.firstChild) x = x.firstChild; } n = x.nodeType === 1 ? x : x.parentNode; }
  return Math.round(parseFloat(getComputedStyle(n).fontSize) * 0.75 * 2) / 2;
};
/** Replaces text inside one paragraph, also when it runs over differently formatted pieces. Returns the count. */
B.replaceIn = function (p, find, rep) {
  var count = 0, from = 0, f = find.toLowerCase();
  while (count < 5000) {
    var nodes = [], txt = '', w = document.createTreeWalker(p, NodeFilter.SHOW_TEXT, null, false), n;
    while ((n = w.nextNode())) { if (B.block(n) !== p) continue; nodes.push([n, txt.length]); txt += n.data; }
    var i = txt.toLowerCase().indexOf(f, from); if (i < 0) break;
    var end = i + find.length, first = true;
    nodes.forEach(function (q) {
      var a = Math.max(i - q[1], 0), b = Math.min(end - q[1], q[0].data.length);
      if (q[1] + q[0].data.length <= i || q[1] >= end || b <= a) return;
      q[0].data = q[0].data.slice(0, a) + (first ? rep : '') + q[0].data.slice(b); first = false;
    });
    from = i + rep.length; count++;
  }
  return count;
};
B.plainPaste = function (e) {
  var d = e.clipboardData; if (!d) return;
  e.preventDefault();
  var t = d.getData('text/plain').replace(/\r\n?/g, '\n').replace(/\n$/, '');
  if (t) document.execCommand('insertText', false, t);
};

/* ------------------------------------------------------------------ UI */
B.$ = function (id) { return document.getElementById(id); };
B.h = function (tag, attrs) {
  var e = document.createElement(tag);
  for (var k in attrs || {}) {
    if (k === 'text') e.textContent = attrs[k];
    else if (k.slice(0, 2) === 'on') e.addEventListener(k.slice(2), attrs[k]);
    else if (attrs[k] !== null && attrs[k] !== undefined) e.setAttribute(k, attrs[k]);
  }
  for (var i = 2; i < arguments.length; i++) if (arguments[i]) e.appendChild(typeof arguments[i] === 'string' ? document.createTextNode(arguments[i]) : arguments[i]);
  return e;
};
B.icon = function (name) {
  var s = document.createElementNS('http://www.w3.org/2000/svg', 'svg'), p = document.createElementNS('http://www.w3.org/2000/svg', 'path');
  s.setAttribute('viewBox', '0 0 24 24'); p.setAttribute('d', B.ICONS[name] || ''); s.appendChild(p); return s;
};
/** Toolbar button. Pressing it never takes the focus away from the text. */
B.btn = function (icon, label, run, short) {
  var b = B.h('button', { 'class': 'tb', type: 'button', title: B.t(label), 'aria-label': B.t(label), onmousedown: function (e) { e.preventDefault(); } });
  b.appendChild(B.icon(icon));
  if (short) b.appendChild(B.h('span', { text: B.t(short) }));
  b.addEventListener('click', function (e) { e.preventDefault(); run(b); });
  return b;
};
B.sep = function () { return B.h('i', { 'class': 'sep' }); };
B.toast = function (msg) {
  var t = B.$('toast'); t.textContent = msg; t.className = 'on';
  clearTimeout(B._tt); B._tt = setTimeout(function () { t.className = ''; }, 2600);
};
B.closeSheet = function () { var s = B.$('sheet'); if (!s.className) return false; s.className = ''; s.innerHTML = ''; return true; };
/** Bottom sheet with any content; the text selection is kept. */
B.sheet = function (title, fill) {
  var sel = B.saveSel(), s = B.$('sheet'); s.innerHTML = '';
  var box = B.h('div', { 'class': 'box', role: 'dialog' }, B.h('h3', { text: B.t(title) }));
  s.appendChild(box); s.className = 'on';
  s.onclick = function (e) { if (e.target === s) B.closeSheet(); };
  fill(box, function (fn) { B.closeSheet(); B.loadSel(sel); if (fn) fn(); });
};
B.menu = function (title, items) {
  B.sheet(title, function (box, done) {
    items.forEach(function (it) {
      if (!it) return;
      var b = B.h('button', { 'class': 'mi', type: 'button', onclick: function () { done(it[2]); } });
      if (it[0]) b.appendChild(B.icon(it[0]));
      var sp = B.h('span', { text: it[3] ? it[1] : B.t(it[1]) }); if (it[4]) sp.setAttribute('style', it[4]);
      b.appendChild(sp); box.appendChild(b);
    });
  });
};
B.ask = function (title, fields, ok) {
  B.sheet(title, function (box, done) {
    var ins = fields.map(function (f) {
      var i = B.h('input', { type: f.type || 'text', value: f.value === undefined ? '' : f.value, dir: 'auto', inputmode: f.type === 'number' ? 'decimal' : null });
      box.appendChild(B.h('label', {}, B.h('span', { text: B.t(f.label) }), i)); return i;
    });
    var go = function () { var v = ins.map(function (i) { return i.value; }); done(function () { ok.apply(null, v); }); };
    ins[ins.length - 1].addEventListener('keydown', function (e) { if (e.keyCode === 13) { e.preventDefault(); go(); } });
    box.appendChild(B.h('div', { 'class': 'act' }, B.h('button', { type: 'button', text: B.t('إلغاء'), onclick: function () { done(); } }),
      B.h('button', { type: 'button', 'class': 'pri', text: B.t('موافق'), onclick: go })));
    setTimeout(function () { ins[0].focus(); ins[0].select(); }, 60);
  });
};
B.confirm = function (msg, yes, run) {
  B.sheet(msg, function (box, done) {
    box.appendChild(B.h('div', { 'class': 'act' }, B.h('button', { type: 'button', text: B.t('إلغاء'), onclick: function () { done(); } }),
      B.h('button', { type: 'button', 'class': 'pri', text: B.t(yes), onclick: function () { done(run); } })));
  });
};
B.PALETTE = ['000000', '424242', '757575', 'BDBDBD', 'FFFFFF', 'B3121B', 'E53935', 'F57C00', 'FBC02D', 'FFEB3B', '388E3C', '81C784',
  '00897B', '1976D2', '64B5F6', '0D47A1', '7B1FA2', 'CE93D8', 'C2185B', '5D4037'];
B.pickColor = function (title, none, run) {
  B.sheet(title, function (box, done) {
    var g = B.h('div', { 'class': 'pal' });
    B.PALETTE.forEach(function (c) { g.appendChild(B.h('button', { type: 'button', style: 'background:#' + c, 'aria-label': '#' + c, onclick: function () { done(function () { run(c); }); } })); });
    box.appendChild(g);
    var i = B.h('input', { type: 'color', value: '#b3121b' });
    box.appendChild(B.h('label', {}, B.h('span', { text: B.t('لون آخر') }), i, B.h('button', { type: 'button', 'class': 'pri', text: B.t('اختيار'), onclick: function () { done(function () { run(i.value.slice(1).toUpperCase()); }); } })));
    if (none) box.appendChild(B.h('button', { 'class': 'mi', type: 'button', onclick: function () { done(function () { run(null); }); } }, B.icon('eraser'), B.h('span', { text: B.t('بلا لون') })));
  });
};
B.FONTS = ['Arial', 'Times New Roman', 'Calibri', 'Tahoma', 'Traditional Arabic', 'Simplified Arabic', 'Sakkal Majalla', 'Cairo', 'Tajawal', 'Markazi Text', 'Amiri', 'Courier New', 'Georgia', 'Verdana'];
B.pickFont = function (run) {
  B.menu('الخط', B.FONTS.map(function (f) { return [null, f, function () { run(f); }, true, 'font-family:' + B.fontCss(f)]; }));
};
/** Asks for a picture and hands over a data URL (scaled down when it is huge) with its size in px. */
B.pickImage = function (then) {
  var sel = B.saveSel(), i = B.$('pick'); i.value = '';
  i.onchange = function () {
    var f = i.files && i.files[0]; if (!f) return;
    var rd = new FileReader();
    rd.onload = function () {
      var im = new Image();
      im.onload = function () {
        var k = Math.min(1, 2000 / Math.max(im.width, im.height)), url = rd.result;
        if (k < 1 || !/^data:image\/(png|jpeg);/.test(url)) {
          var c = document.createElement('canvas'); c.width = Math.round(im.width * k); c.height = Math.round(im.height * k);
          c.getContext('2d').drawImage(im, 0, 0, c.width, c.height);
          url = c.toDataURL(/png|webp|gif|svg/.test(f.type) ? 'image/png' : 'image/jpeg', 0.9);
        }
        B.loadSel(sel); then(url, im.width * k, im.height * k);
      };
      im.onerror = function () { B.toast(B.t('تعذر فتح الصورة')); };
      im.src = rd.result;
    };
    rd.readAsDataURL(f);
  };
  i.click();
};

/* ------------------------------------------------------------------ host: Android bridge or the Windows app's local server */
B.host = {
  call: function (what, body, then) {
    if (window.BsmHost) {
      var id = 'c' + (++B.host.n); B.host.cb[id] = then || function () {};
      window.BsmHost.call(id, what, body || '');
      return;
    }
    var x = new XMLHttpRequest(); x.open('POST', 'call/' + what, true);
    x.onload = function () { var r; try { r = JSON.parse(x.responseText); } catch (e) { r = { ok: false, msg: 'HTTP ' + x.status }; } if (then) then(r); };
    x.onerror = function () { if (then) then({ ok: false, msg: B.t('انقطع الاتصال بالبرنامج') }); };
    x.send(body || '');
  },
  n: 0, cb: {}
};
window.bsmReply = function (id, json) { var f = B.host.cb[id]; delete B.host.cb[id]; if (f) f(typeof json === 'string' ? JSON.parse(json) : json); };

/* ------------------------------------------------------------------ document state */
B.dirty = false;
B.setDirty = function (v) {
  if (B.dirty === v) return;
  B.dirty = v; document.body.classList.toggle('dirty', v);
  B.host.call('dirty', v ? '1' : '0');
};
/** Writes the file, then lets the host do [what]: save, saveas, pdf, print, share. */
B.save = function (what) {
  if (B.saving) return;
  var o;
  try { B.app.commit(); B.app.collect(); o = { files: B.pkg.text, bin: B.pkg.bin, del: Object.keys(B.pkg.del) }; }
  catch (e) { console.error(e); B.toast(B.t('تعذر الحفظ') + ': ' + e.message); return; }
  B.saving = true; B.$('busy').className = 'on';
  setTimeout(function () {
    B.host.call(what || 'save', JSON.stringify(o), function (r) {
      B.saving = false; B.$('busy').className = '';
      if (r.name) B.$('name').textContent = r.name;
      if (r.ok && r.saved) B.setDirty(false);
      if (r.msg) B.toast(r.msg);
    });
  }, 30);
};
/** Android's back button: closes what is open. Returns true when it was used. */
window.bsmBack = function () { return !!(B.closeSheet() || (B.app && B.app.back && B.app.back())); };
window.bsmSave = function (what) { B.save(what); };

B.fileMenu = function () {
  B.menu('الملف', [
    ['save', 'حفظ', function () { B.save('save'); }],
    ['saveas', 'حفظ باسم', function () { B.save('saveas'); }],
    ['pdf', 'تحويل إلى PDF', function () { B.save('pdf'); }],
    ['print', 'طباعة', function () { B.save('print'); }],
    ['share', 'مشاركة', function () { B.save('share'); }],
    ['find', 'بحث واستبدال', B.findDialog]
  ]);
};
B.findDialog = function () {
  B.sheet('بحث واستبدال', function (box, done) {
    var a = B.h('input', { type: 'text', dir: 'auto', value: B._f || '' }), b = B.h('input', { type: 'text', dir: 'auto', value: B._r || '' });
    box.appendChild(B.h('label', {}, B.h('span', { text: B.t('ابحث عن') }), a));
    box.appendChild(B.h('label', {}, B.h('span', { text: B.t('استبدله بـ') }), b));
    var go = function (fn) { B._f = a.value; B._r = b.value; if (a.value) done(fn); };
    box.appendChild(B.h('div', { 'class': 'act' },
      B.h('button', { type: 'button', text: B.t('استبدال الكل'), onclick: function () { go(function () { var n = B.app.replaceAll(B._f, B._r); B.toast(n ? B.t('تم استبدال {1}', n) : B.t('لم يتم العثور على النص')); }); } }),
      B.h('button', { type: 'button', 'class': 'pri', text: B.t('بحث'), onclick: function () { go(function () { if (!B.app.find(B._f)) B.toast(B.t('لم يتم العثور على النص')); }); } })));
    setTimeout(function () { a.focus(); }, 60);
  });
};
B.findText = function (t) {
  var ok = window.find(t, false, false, true, false, false, false);
  if (ok) { var n = getSelection().anchorNode; n = n && (n.nodeType === 1 ? n : n.parentNode); if (n) n.scrollIntoView({ block: 'center' }); }
  return ok;
};

B.boot = function () {
  var x = new XMLHttpRequest(); x.open('GET', 'info.json', false); x.send();
  var info = JSON.parse(x.responseText); B.info = info;
  B.lang = info.lang === 'ar' ? 'ar' : 'en';
  document.documentElement.lang = B.lang; document.documentElement.dir = B.lang === 'ar' ? 'rtl' : 'ltr';
  document.body.classList.toggle('dark', !!info.dark);
  document.body.classList.toggle('desk', !!info.desktop);
  info.parts.forEach(function (p) { B.pkg.parts[p] = true; });
  B.$('name').textContent = info.name;
  var top = B.$('top');
  if (!info.desktop) top.insertBefore(B.btn('back', 'رجوع', function () { B.host.call('close'); }), top.firstChild);
  if (B.lang !== 'ar') top.classList.add('flip');
  B.$('acts').appendChild(B.btn('undo', 'تراجع', function () { B.app.undo(); }));
  B.$('acts').appendChild(B.btn('redo', 'إعادة', function () { B.app.redo(); }));
  B.$('acts').appendChild(B.btn('save', 'حفظ', function () { B.save('save'); }));
  B.$('acts').appendChild(B.btn('menu', 'المزيد', B.fileMenu));
  document.addEventListener('keydown', function (e) {
    if (e.keyCode === 27 && B.closeSheet()) { e.preventDefault(); return; }
    if (!(e.ctrlKey || e.metaKey) || e.altKey) return;
    var k = e.keyCode;
    if (k === 83) { e.preventDefault(); B.save(e.shiftKey ? 'saveas' : 'save'); }
    else if (k === 80) { e.preventDefault(); B.save('print'); }
    else if (k === 70 || k === 72) { e.preventDefault(); B.findDialog(); }
    else if (/^(INPUT|TEXTAREA)$/.test(e.target.tagName) && e.target.id !== 'fx') return;
    else if (k === 90) { e.preventDefault(); if (e.shiftKey) B.app.redo(); else B.app.undo(); }
    else if (k === 89) { e.preventDefault(); B.app.redo(); }
  });
  try {
    B.app = info.kind === 'docx' ? B.docx() : info.kind === 'xlsx' ? B.xlsx() : B.pptx();
    B.app.start();
    B.$('load').className = '';
    B.host.call('ready', info.kind);
  } catch (e) {
    console.error(e && e.stack);
    B.$('load').className = 'err'; B.$('load').textContent = B.t('تعذر فتح الملف') + ' (' + (e.message || e) + ')';
    B.host.call('failed', String(e && e.stack || e));
  }
};
