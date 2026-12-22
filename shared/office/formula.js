/* Spreadsheet formulas and number formats: reading, moving references, calculating.
 * A formula that uses something unknown here is never guessed: it keeps the value stored in the file. */
'use strict';
B.fx = (function () {
  var ERR = function (e) { return { e: e }; }, NA = ERR('#N/A'), VAL = ERR('#VALUE!'), REF = ERR('#REF!'), DIV = ERR('#DIV/0!'), NUM = ERR('#NUM!'), NAME = ERR('#NAME?');
  var isE = function (v) { return v !== null && typeof v === 'object' && v.e !== undefined; };
  var isR = function (v) { return v !== null && typeof v === 'object' && v.rng === 1; };

  function colNum(s) { var n = 0; for (var i = 0; i < s.length; i++) n = n * 26 + s.charCodeAt(i) - 64; return n; }
  function colName(n) { var s = ''; while (n > 0) { var m = (n - 1) % 26; s = String.fromCharCode(65 + m) + s; n = (n - 1 - m) / 26; } return s; }
  function addr(r, c) { return colName(c) + r; }
  function parseRef(s) {   // "A1", "A1:B3", "A:B", "2:5" -> [r1,c1,r2,c2]
    var m = /^\$?([A-Z]{1,3})\$?(\d+)(?::\$?([A-Z]{1,3})\$?(\d+))?$/.exec(s);
    if (m) { var a = [+m[2], colNum(m[1])], b = m[3] ? [+m[4], colNum(m[3])] : a; return [Math.min(a[0], b[0]), Math.min(a[1], b[1]), Math.max(a[0], b[0]), Math.max(a[1], b[1])]; }
    m = /^\$?([A-Z]{1,3}):\$?([A-Z]{1,3})$/.exec(s); if (m) return [1, colNum(m[1]), 1048576, colNum(m[2])];
    m = /^\$?(\d+):\$?(\d+)$/.exec(s); if (m) return [+m[1], 1, +m[2], 16384];
    return null;
  }

  /* ---------------------------------------------------------------- tokens */
  var RX = [
    ['ws', /^\s+/], ['str', /^"(?:[^"]|"")*"/], ['err', /^#(?:N\/A|VALUE!|REF!|DIV\/0!|NUM!|NAME\?|NULL!)/],
    ['sheet', /^(?:'(?:[^']|'')+'|[A-Za-z_\u00C0-\uFFFF][\w.\u00C0-\uFFFF]*)!/],
    ['cols', /^\$?[A-Za-z]{1,3}:\$?[A-Za-z]{1,3}(?![\w.(])/], ['rows', /^\$?\d+:\$?\d+(?![\w.])/],
    ['cell', /^\$?[A-Za-z]{1,3}\$?\d{1,7}(?![\w.(\u00C0-\uFFFF])/],
    ['num', /^(?:\d+\.?\d*|\.\d+)(?:[eE][+-]?\d+)?/],
    ['fn', /^[A-Za-z_\u00C0-\uFFFF][\w.\u00C0-\uFFFF]*(?=\()/], ['name', /^[A-Za-z_\\\u00C0-\uFFFF][\w.\u00C0-\uFFFF]*/],
    ['op', /^(?:<=|>=|<>|[-+*\/^&=<>%(),:;{}\[\]@#!])/]
  ];
  function tokens(f) {
    var out = [], s = f;
    while (s) {
      var hit = null;
      for (var i = 0; i < RX.length; i++) { var m = RX[i][1].exec(s); if (m) { hit = { k: RX[i][0], s: m[0] }; break; } }
      if (!hit) hit = { k: 'bad', s: s.charAt(0) };
      out.push(hit); s = s.slice(hit.s.length);
    }
    return out;
  }
  function rewrite(f, cell, line) {
    var sh = null, t = tokens(f);
    for (var i = 0; i < t.length; i++) {
      var k = t[i];
      if (k.k === 'sheet') { sh = k.s.slice(0, -1); if (sh.charAt(0) === "'") sh = sh.slice(1, -1).replace(/''/g, "'"); continue; }
      if (k.k === 'cell') {
        // A1:B2 is moved as one range, so that inserting inside it stretches it
        if (t[i + 1] && t[i + 1].s === ':' && t[i + 2] && t[i + 2].k === 'cell') { var ab = cell(split(k.s), split(t[i + 2].s), sh); if (ab) { k.s = ab[0]; t[i + 2].s = ab[1]; } else { k.s = '#REF!'; t[i + 1].s = ''; t[i + 2].s = ''; } i += 2; }
        else { var a = cell(split(k.s), null, sh); k.s = a ? a[0] : '#REF!'; }
      } else if (k.k === 'cols' || k.k === 'rows') { var z = line(k.k, k.s.split(':'), sh); k.s = z || '#REF!'; }
      sh = null;
    }
    return t.map(function (x) { return x.s; }).join('');
  }
  function split(s) { var m = /^(\$?)([A-Za-z]{1,3})(\$?)(\d+)$/.exec(s); return { ac: m[1], c: colNum(m[2].toUpperCase()), ar: m[3], r: +m[4] }; }
  function join(p) { return p.ac + colName(p.c) + p.ar + p.r; }
  /** The formula as it reads after being copied [dr] rows and [dc] columns away. */
  function shift(f, dr, dc) {
    var mv = function (p) { if (!p.ac) p.c += dc; if (!p.ar) p.r += dr; return p.c < 1 || p.r < 1 || p.c > 16384 || p.r > 1048576 ? null : p; };
    return rewrite(f, function (a, b) { a = mv(a); if (!a) return null; if (!b) return [join(a)]; b = mv(b); return b && [join(a), join(b)]; },
      function (k, p) {
        var q = p.map(function (x) { if (x.charAt(0) === '$') return x; if (k === 'rows') { var r = +x + dr; return r < 1 ? null : String(r); } var c = colNum(x.toUpperCase()) + dc; return c < 1 ? null : colName(c); });
        return q[0] && q[1] ? q.join(':') : null;
      });
  }
  /** Position after an insert (n > 0) or a delete (n < 0) at [at]; null = it was deleted. */
  function move(v, at, n) { if (v < at) return v; if (n > 0) return v + n; return v < at - n ? null : v + n; }
  function span(a, b, at, n) {
    if (n > 0) return [a >= at ? a + n : a, b >= at ? b + n : b];
    var e = at - n - 1, x = a < at ? a : a <= e ? at : a + n, y = b < at ? b : b <= e ? at - 1 : b + n;
    return y < x ? null : [x, y];
  }
  /** Adjusts a formula standing on sheet [home] after rows/columns changed on sheet op.sheet. */
  function adjust(f, home, op) {
    var row = op.axis === 'row', mine = function (sh) { return (sh === null ? home : sh).toLowerCase() === op.sheet.toLowerCase(); };
    return rewrite(f, function (a, b, sh) {
      if (!mine(sh)) return b ? [join(a), join(b)] : [join(a)];
      var k = row ? 'r' : 'c';
      if (!b) { var v = move(a[k], op.at, op.n); if (v === null) return null; a[k] = v; return [join(a)]; }
      var s = span(a[k], b[k], op.at, op.n); if (!s) return null; a[k] = s[0]; b[k] = s[1]; return [join(a), join(b)];
    }, function (k, p, sh) {
      if (!mine(sh) || (k === 'rows') !== row) return p.join(':');
      var d = p.map(function (x) { return x.charAt(0) === '$' ? '$' : ''; }), v = p.map(function (x) { x = x.replace('$', ''); return row ? +x : colNum(x.toUpperCase()); });
      var s = span(v[0], v[1], op.at, op.n); return s ? d[0] + (row ? s[0] : colName(s[0])) + ':' + d[1] + (row ? s[1] : colName(s[1])) : null;
    });
  }
  /** Renames a sheet inside a formula. */
  function rename(f, from, to) {
    return tokens(f).map(function (k) {
      if (k.k !== 'sheet') return k.s;
      var n = k.s.slice(0, -1); if (n.charAt(0) === "'") n = n.slice(1, -1).replace(/''/g, "'");
      return n.toLowerCase() === from.toLowerCase() ? quote(to) + '!' : k.s;
    }).join('');
  }
  function quote(n) { return /^[A-Za-z_\u0600-\u06FF][\w\u0600-\u06FF]*$/.test(n) && !/^[A-Za-z]{1,3}\d+$/.test(n) ? n : "'" + n.replace(/'/g, "''") + "'"; }

  /* ---------------------------------------------------------------- parser: precedence climbing */
  var cache = {}, cacheN = 0;
  function parse(f) {
    var hit = cache[f]; if (hit !== undefined) return hit;
    if (++cacheN > 60000) { cache = {}; cacheN = 0; }
    var ast; try { ast = parse0(f); } catch (e) { ast = null; }
    return (cache[f] = ast);
  }
  /** 'ok', 'unknown' (well formed, but uses a function this editor can't calculate) or 'bad'. */
  function check(f) { if (parse(f)) return 'ok'; try { parse0(f, true); return 'unknown'; } catch (e) { return 'bad'; } }
  var NEWER = { IFNA: 1, IFS: 1, SWITCH: 1, CONCAT: 1, TEXTJOIN: 1, XLOOKUP: 1, MINIFS: 1, MAXIFS: 1, DAYS: 1, XOR: 1, NUMBERVALUE: 1, 'CEILING.MATH': 1, 'FLOOR.MATH': 1, 'STDEV.S': 1, 'STDEV.P': 1, 'VAR.S': 1, 'VAR.P': 1, 'RANK.EQ': 1, 'MODE.SNGL': 1 };
  /** A typed formula as the file stores it: capitals, commas, closed brackets, prefixes of newer functions. */
  function normal(f) {
    var open = 0, brace = 0, o = tokens(f.trim()).map(function (k) {
      if (k.k === 'fn') { var n = k.s.toUpperCase(); return (NEWER[n] ? '_xlfn.' : '') + n; }
      if (k.k === 'cell' || k.k === 'cols') return k.s.toUpperCase();
      if (k.s === '(') open++; else if (k.s === ')') open--; else if (k.s === '{') brace++; else if (k.s === '}') brace--;
      if (k.s === ';' && !brace) return ',';
      if (k.k === 'bad' && k.s === '\u061B') return ','; if (k.k === 'bad' && k.s === '\u060C') return ',';
      if (k.k === 'bad' && /[\u00D7\u00F7]/.test(k.s)) return k.s === '\u00D7' ? '*' : '/';
      return k.s;
    }).join('');
    while (open-- > 0) o += ')'; return o;
  }
  function shown(f) { return f.replace(/_xlfn\.(_xlws\.)?/g, ''); }
  var PREC = { '=': 1, '<': 1, '>': 1, '<=': 1, '>=': 1, '<>': 1, '&': 2, '+': 3, '-': 3, '*': 4, '/': 4, '^': 5 };
  function parse0(f, lax) {
    var t = tokens(f).filter(function (x) { return x.k !== 'ws'; }), i = 0, refs = [], fns = [];
    function peek() { return t[i] ? t[i].s : null; }
    function need(s) { if (peek() !== s) throw new Error('want ' + s); i++; }
    function expr(p) {
      var a = unary();
      for (;;) {
        var o = t[i] && t[i].k === 'op' ? t[i].s : null, q = o && PREC[o]; if (!q || q < p) break;
        i++; a = { o: 'bin', op: o, a: a, b: expr(q + 1) };
      }
      return a;
    }
    function unary() {
      if (peek() === '-') { i++; return { o: 'neg', a: unary() }; }   // Excel: -2^2 is 4
      if (peek() === '+') { i++; return unary(); }
      var a = prim();
      while (peek() === '%') { i++; a = { o: 'pct', a: a }; }
      return a;
    }
    function prim() {
      var k = t[i++]; if (!k) throw new Error('end');
      if (k.k === 'num') return { o: 'v', v: parseFloat(k.s) };
      if (k.k === 'str') return { o: 'v', v: k.s.slice(1, -1).replace(/""/g, '"') };
      if (k.k === 'err') return { o: 'v', v: ERR(k.s) };
      if (k.s === '(') { var e = expr(1); need(')'); return e; }
      var sh = null;
      if (k.k === 'sheet') { sh = k.s.slice(0, -1); if (sh.charAt(0) === "'") sh = sh.slice(1, -1).replace(/''/g, "'"); if (/[\[\]:]/.test(sh) && !lax) throw new Error('external'); k = t[i++]; if (!k) throw new Error('end'); if (k.k === 'err') return { o: 'v', v: REF }; if (k.k === 'name') throw new Error('name'); }
      if (k.k === 'cell') {
        var a = split(k.s), b = a;
        if (peek() === ':' && t[i + 1] && t[i + 1].k === 'cell') { b = split(t[i + 1].s); i += 2; }
        if (peek() === ':') throw new Error('range');
        var r = { o: 'ref', sh: sh, r1: Math.min(a.r, b.r), c1: Math.min(a.c, b.c), r2: Math.max(a.r, b.r), c2: Math.max(a.c, b.c), one: b === a }; refs.push(r); return r;
      }
      if (k.k === 'cols' || k.k === 'rows') { var z = parseRef(k.s.toUpperCase()), q = { o: 'ref', sh: sh, r1: Math.min(z[0], z[2]), c1: Math.min(z[1], z[3]), r2: Math.max(z[0], z[2]), c2: Math.max(z[1], z[3]) }; refs.push(q); return q; }
      if (k.k === 'fn') {
        var n = k.s.toUpperCase().replace(/^_XLFN\.(_XLWS\.)?/, ''), args = []; need('(');
        if (peek() === ')') i++;
        else for (;;) { if (peek() === ',' || peek() === ')') args.push({ o: 'v', v: null, miss: 1 }); else args.push(expr(1)); if (peek() === ',') { i++; continue; } need(')'); break; }
        if (!F[n] && !LAZY[n] && !lax) throw new Error('fn ' + n);
        fns.push(n); return { o: 'fn', n: n, a: args };
      }
      if (k.k === 'name') { var u = k.s.toUpperCase(); if (u === 'TRUE' || u === 'FALSE') return { o: 'v', v: u === 'TRUE' }; return { o: 'name', n: k.s }; }
      if (k.s === '{') {
        var rows = [[]];
        for (;;) { var neg = peek() === '-'; if (neg) i++; var c = t[i++]; if (!c) throw new Error('end'); rows[rows.length - 1].push(c.k === 'num' ? parseFloat(c.s) * (neg ? -1 : 1) : c.k === 'str' ? c.s.slice(1, -1).replace(/""/g, '"') : /^true$/i.test(c.s) ? true : /^false$/i.test(c.s) ? false : ERR(c.s)); var d = t[i++]; d = d && d.s; if (d === '}') break; if (d === ';') rows.push([]); else if (d !== ',') throw new Error('array'); }
        return { o: 'v', v: { rng: 1, h: rows.length, w: rows[0].length, get: function (r, c) { var x = rows[r][c]; return x === undefined ? NA : x; } } };
      }
      throw new Error('token ' + k.s);
    }
    var root = expr(1); if (i !== t.length) throw new Error('rest');
    return { root: root, refs: refs, fns: fns };
  }

  /* ---------------------------------------------------------------- values */
  function n_(v) {
    if (isR(v)) v = one(v); if (isE(v)) throw v;
    if (v === null || v === '') { if (v === '') throw VAL; return 0; }
    if (typeof v === 'number') return v; if (typeof v === 'boolean') return v ? 1 : 0;
    var x = toNum(v); if (x === null) throw VAL; return x;
  }
  function s_(v) { if (isR(v)) v = one(v); if (isE(v)) throw v; if (v === null) return ''; if (typeof v === 'boolean') return v ? 'TRUE' : 'FALSE'; if (typeof v === 'number') return general(v); return v; }
  function b_(v) { if (isR(v)) v = one(v); if (isE(v)) throw v; if (typeof v === 'string') { if (/^true$/i.test(v)) return true; if (/^false$/i.test(v)) return false; throw VAL; } return !!v; }
  function one(v) { if (!isR(v)) return v; if (v.h === 1 && v.w === 1) return v.get(0, 0); throw VAL; }
  function toNum(s) {
    s = digits(String(s)).trim(); var pct = /%$/.test(s); if (pct) s = s.slice(0, -1).trim();
    if (/^[-+]?\d{1,3}(,\d{3})+(\.\d+)?$/.test(s)) s = s.replace(/,/g, '');
    if (/^[-+]?(\d+\.?\d*|\.\d+)(e[-+]?\d+)?$/i.test(s)) return parseFloat(s) / (pct ? 100 : 1);
    var d = pct ? null : toDate(s); return d ? d.v : null;
  }
  function digits(s) { return s.replace(/[\u0660-\u0669]/g, function (c) { return c.charCodeAt(0) - 0x660; }).replace(/[\u06F0-\u06F9]/g, function (c) { return c.charCodeAt(0) - 0x6F0; }).replace(/\u066B/g, '.').replace(/\u066C/g, ','); }
  function serial(y, m, d) { var t = Date.UTC(y, m - 1, d); if (y < 100) { var q = new Date(t); q.setUTCFullYear(y); t = q.getTime(); } var n = Math.round(t / 864e5) + 25569; return n < 61 ? n - 1 : n; }
  /** "31/12/2026", "2026-12-31", "12:30" -> {v: serial, time} or null */
  function toDate(s) {
    var m = /^(\d{4})[-\/.](\d{1,2})[-\/.](\d{1,2})(?:[ T](\d{1,2}):(\d{2})(?::(\d{2}))?)?$/.exec(s), y, mo, d;
    if (m) { y = +m[1]; mo = +m[2]; d = +m[3]; }
    else if ((m = /^(\d{1,2})[-\/](\d{1,2})[-\/](\d{4})(?:[ T](\d{1,2}):(\d{2})(?::(\d{2}))?)?$/.exec(s))) { d = +m[1]; mo = +m[2]; y = +m[3]; if (mo > 12 && d <= 12) { var x = mo; mo = d; d = x; } }
    else { m = /^(\d{1,2}):(\d{2})(?::(\d{2}))?$/.exec(s); return m && +m[1] < 24 && +m[2] < 60 ? { v: (+m[1] * 3600 + m[2] * 60 + (+m[3] || 0)) / 86400, time: 1 } : null; }
    if (mo < 1 || mo > 12 || d < 1 || d > new Date(Date.UTC(y, mo, 0)).getUTCDate() || y < 1900) return null;
    return { v: serial(y, mo, d) + (m[4] ? (+m[4] * 3600 + m[5] * 60 + (+m[6] || 0)) / 86400 : 0), full: !!m[4] };
  }
  function ymd(v) { v = Math.floor(v); if (v < 0) throw NUM; if (v === 60) return { y: 1900, m: 2, d: 29, w: 3 }; var t = new Date((v - 25569 + (v < 60 ? 1 : 0)) * 864e5); return { y: t.getUTCFullYear(), m: t.getUTCMonth() + 1, d: t.getUTCDate(), w: (v - 1) % 7 }; }
  function today() { var t = new Date(); return serial(t.getFullYear(), t.getMonth() + 1, t.getDate()); }
  function nowS() { var t = new Date(); return today() + (t.getHours() * 3600 + t.getMinutes() * 60 + t.getSeconds()) / 86400; }
  function flat(args, fn) {   // every value; from ranges, blanks come as null
    args.forEach(function (a) { if (isR(a)) { for (var r = 0; r < a.h; r++) for (var c = 0; c < a.w; c++) fn(a.get(r, c), true); } else fn(a, false); });
  }
  function nums(args) {
    var o = []; flat(args, function (v, rng) { if (isE(v)) throw v; if (typeof v === 'number') o.push(v); else if (!rng && v !== null) o.push(n_(v)); }); return o;
  }
  function cmp(a, b) {
    if (a === null) a = typeof b === 'string' ? '' : typeof b === 'boolean' ? false : 0; if (b === null) b = typeof a === 'string' ? '' : typeof a === 'boolean' ? false : 0;
    var k = function (v) { return typeof v === 'number' ? 0 : typeof v === 'string' ? 1 : 2; };
    if (k(a) !== k(b)) return k(a) - k(b);
    if (typeof a === 'string') { a = a.toLowerCase(); b = b.toLowerCase(); }
    return a < b ? -1 : a > b ? 1 : 0;
  }
  function wild(p) { return new RegExp('^' + p.replace(/~([*?~])|([*?])|([.+^${}()|[\]\\\/])/g, function (_, e, w, x) { return e ? '\\' + e : w ? (w === '*' ? '[\\s\\S]*' : '[\\s\\S]') : '\\' + x; }) + '$', 'i'); }
  function crit(c) {
    if (isR(c)) c = one(c); if (isE(c)) return function (v) { return isE(v) && v.e === c.e; };
    var op = '=', x = c;
    if (typeof c === 'string') { var m = /^(<=|>=|<>|<|>|=)?([\s\S]*)$/.exec(c); op = m[1] || '='; x = m[2]; var z = toNum(x); if (z !== null && x !== '') x = z; }
    if (x === null) x = 0;
    if (typeof x === 'number') return function (v) {
      if (typeof v === 'string' && (op === '=' || op === '<>')) { var q = toNum(v); if (q !== null) v = q; }
      if (typeof v !== 'number') return op === '<>'; return op === '=' ? v === x : op === '<>' ? v !== x : op === '<' ? v < x : op === '>' ? v > x : op === '<=' ? v <= x : v >= x;
    };
    if (op === '=' || op === '<>') {
      if (x === '') return function (v) { return (v === null || (v === '' && c === '')) === (op === '='); };
      var rx = wild(String(x)); return function (v) { return (typeof v === 'string' ? rx.test(v) : typeof v === 'boolean' && String(v).toUpperCase() === String(x).toUpperCase()) === (op === '='); };
    }
    return function (v) { if (typeof v !== 'string') return false; var k = cmp(v, x); return op === '<' ? k < 0 : op === '>' ? k > 0 : op === '<=' ? k <= 0 : k >= 0; };
  }
  function each2(r, fn) { for (var i = 0; i < r.h; i++) for (var j = 0; j < r.w; j++) fn(r.get(i, j), i, j); }
  function multi(args, from) {   // SUMIFS style: positions where every condition holds
    var ps = []; for (var i = from; i + 1 < args.length; i += 2) { if (!isR(args[i])) throw VAL; ps.push([args[i], crit(args[i + 1])]); }
    var out = [], h = ps[0][0].h, w = ps[0][0].w;
    ps.forEach(function (p) { if (p[0].fullH !== ps[0][0].fullH || p[0].fullW !== ps[0][0].fullW) throw VAL; h = Math.max(h, p[0].h); w = Math.max(w, p[0].w); });
    for (var r = 0; r < h; r++) for (var c = 0; c < w; c++) if (ps.every(function (p) { return p[1](p[0].get(r, c)); })) out.push([r, c]);
    return out;
  }
  function pick(rng, pos) { var o = []; pos.forEach(function (p) { var v = rng.get(p[0], p[1]); if (isE(v)) throw v; if (typeof v === 'number') o.push(v); }); return o; }
  var sum = function (a) { var s = 0, c = 0; for (var i = 0; i < a.length; i++) { var y = a[i] - c, t = s + y; c = (t - s) - y; s = t; } return s; };
  function round(x, d, how) {
    var k = Math.pow(10, d), a = Math.abs(x), y = d > 0 ? Number(Number(a + 'e' + d).toPrecision(15)) : Number((a * k).toPrecision(15)); if (isNaN(y)) y = a * k;
    y = how === 'up' ? Math.ceil(y) : how === 'down' ? Math.floor(y) : Math.floor(y + 0.5);
    return (x < 0 ? -1 : 1) * (d > 0 ? Number(y + 'e-' + d) || y / k : y / k);
  }
  function vari(a, p) { var n = a.length; if (n - (p ? 0 : 1) <= 0) throw DIV; var m = sum(a) / n; return sum(a.map(function (x) { return (x - m) * (x - m); })) / (n - (p ? 0 : 1)); }
  function lookIn(v, list, approx) {   // list: function(i) with .n
    var i, best = -1;
    if (isE(v)) throw v;
    if (!approx) { var rx = typeof v === 'string' && /[*?~]/.test(v) ? wild(v) : null; for (i = 0; i < list.n; i++) { var x = list(i); if (x === null || isE(x)) continue; if (rx ? typeof x === 'string' && rx.test(x) : typeof x === typeof v && cmp(x, v) === 0) return i; } return -1; }
    for (i = 0; i < list.n; i++) { var y = list(i); if (y === null || isE(y) || typeof y !== typeof v) continue; if (approx > 0 ? cmp(y, v) <= 0 : cmp(y, v) >= 0) best = i; else break; }
    return best;
  }
  function line(r) { var col = r.w === 1, f = function (i) { return col ? r.get(i, 0) : r.get(0, i); }; f.n = col ? r.h : r.w; return f; }
  function sub(r, y, x, h, w) { return { rng: 1, h: h, w: w, fullH: h, fullW: w, get: function (i, j) { return r.get(y + i, x + j); }, at: r.at && [r.at[0] + y, r.at[1] + x] }; }
  function eom(v, k) { var q = ymd(v), m = q.m - 1 + k, y = q.y + Math.floor(m / 12); m = (m % 12 + 12) % 12; return [y, m + 1, new Date(Date.UTC(y, m + 1, 0)).getUTCDate(), q.d]; }
  function opt(a, i, d) { return a.length > i && a[i] !== null ? a[i] : d; }

  /* ---------------------------------------------------------------- functions */
  var F = {
    SUM: function (a) { return sum(nums(a)); }, PRODUCT: function (a) { return nums(a).reduce(function (x, y) { return x * y; }, 1); },
    AVERAGE: function (a) { var n = nums(a); if (!n.length) throw DIV; return sum(n) / n.length; },
    COUNT: function (a) { var n = 0; flat(a, function (v, r) { if (typeof v === 'number' || (!r && typeof v === 'string' && toNum(v) !== null)) n++; }); return n; },
    COUNTA: function (a) { var n = 0; flat(a, function (v) { if (v !== null) n++; }); return n; },
    COUNTBLANK: function (a) { var n = 0, r = a[0]; flat(a, function (v) { if (v !== null && v !== '') n++; }); return isR(r) ? r.fullH * r.fullW - n : 1 - n; },
    MIN: function (a) { var n = nums(a); return n.length ? n.reduce(function (x, y) { return Math.min(x, y); }) : 0; }, MAX: function (a) { var n = nums(a); return n.length ? n.reduce(function (x, y) { return Math.max(x, y); }) : 0; },
    MEDIAN: function (a) { var n = nums(a).sort(function (x, y) { return x - y; }), m = n.length >> 1; if (!n.length) throw NUM; return n.length % 2 ? n[m] : (n[m - 1] + n[m]) / 2; },
    MODE: function (a) { var c = {}, b = null; nums(a).forEach(function (x) { c[x] = (c[x] || 0) + 1; if (c[x] > 1 && (b === null || c[x] > c[b])) b = x; }); if (b === null) throw NA; return b; },
    STDEV: function (a) { return Math.sqrt(vari(nums(a))); }, STDEVP: function (a) { return Math.sqrt(vari(nums(a), 1)); }, VAR: function (a) { return vari(nums(a)); }, VARP: function (a) { return vari(nums(a), 1); },
    LARGE: function (a) { var n = nums([a[0]]).sort(function (x, y) { return y - x; }), k = n_(a[1]); if (k < 1 || k > n.length) throw NUM; return n[Math.ceil(k) - 1]; },
    SMALL: function (a) { var n = nums([a[0]]).sort(function (x, y) { return x - y; }), k = n_(a[1]); if (k < 1 || k > n.length) throw NUM; return n[Math.ceil(k) - 1]; },
    RANK: function (a) { var x = n_(a[0]), up = a.length > 2 && n_(a[2]), n = nums([a[1]]); if (n.indexOf(x) < 0) throw NA; return 1 + n.filter(function (y) { return up ? y < x : y > x; }).length; },
    SUBTOTAL: function (a) { var f = { 1: 'AVERAGE', 2: 'COUNT', 3: 'COUNTA', 4: 'MAX', 5: 'MIN', 6: 'PRODUCT', 7: 'STDEV', 8: 'STDEVP', 9: 'SUM', 10: 'VAR', 11: 'VARP' }[n_(a[0]) % 100]; if (!f) throw VAL; return F[f](a.slice(1)); },
    SUMSQ: function (a) { return sum(nums(a).map(function (x) { return x * x; })); },
    AND: function (a) { var r = true; flat(a, function (v, g) { if (isE(v)) throw v; if (g && (v === null || typeof v === 'string')) return; if (!b_(v)) r = false; }); return r; },
    OR: function (a) { var r = false; flat(a, function (v, g) { if (isE(v)) throw v; if (g && (v === null || typeof v === 'string')) return; if (b_(v)) r = true; }); return r; },
    XOR: function (a) { var r = 0; flat(a, function (v, g) { if (g && (v === null || typeof v === 'string')) return; if (b_(v)) r++; }); return r % 2 === 1; },
    NOT: function (a) { return !b_(a[0]); }, TRUE: function () { return true; }, FALSE: function () { return false; },
    ROUND: function (a) { return round(n_(a[0]), Math.trunc(n_(opt(a, 1, 0)))); }, ROUNDUP: function (a) { return round(n_(a[0]), Math.trunc(n_(opt(a, 1, 0))), 'up'); }, ROUNDDOWN: function (a) { return round(n_(a[0]), Math.trunc(n_(opt(a, 1, 0))), 'down'); },
    TRUNC: function (a) { return round(n_(a[0]), Math.trunc(n_(opt(a, 1, 0))), 'down'); }, INT: function (a) { return Math.floor(n_(a[0])); }, ABS: function (a) { return Math.abs(n_(a[0])); }, SIGN: function (a) { return Math.sign(n_(a[0])); },
    MROUND: function (a) { var m = n_(a[1]); return m ? Math.round(n_(a[0]) / m) * m : 0; },
    CEILING: function (a) { var s = n_(opt(a, 1, 1)); return s ? round(Math.ceil(Number((n_(a[0]) / s).toPrecision(14))) * s, 10) : 0; }, FLOOR: function (a) { var s = n_(opt(a, 1, 1)); if (!s) throw DIV; return round(Math.floor(Number((n_(a[0]) / s).toPrecision(14))) * s, 10); },
    SQRT: function (a) { var x = n_(a[0]); if (x < 0) throw NUM; return Math.sqrt(x); }, POWER: function (a) { return pow(n_(a[0]), n_(a[1])); }, EXP: function (a) { return Math.exp(n_(a[0])); },
    LN: function (a) { var x = n_(a[0]); if (x <= 0) throw NUM; return Math.log(x); }, LOG: function (a) { var x = n_(a[0]); if (x <= 0) throw NUM; var b = n_(opt(a, 1, 10)); return b === 10 ? Math.log10(x) : Math.log(x) / Math.log(b); }, LOG10: function (a) { var x = n_(a[0]); if (x <= 0) throw NUM; return Math.log10(x); },
    MOD: function (a) { var x = n_(a[0]), y = n_(a[1]); if (!y) throw DIV; return Number((x - y * Math.floor(x / y)).toPrecision(15)); }, QUOTIENT: function (a) { var y = n_(a[1]); if (!y) throw DIV; return Math.trunc(n_(a[0]) / y); },
    PI: function () { return Math.PI; }, SIN: function (a) { return Math.sin(n_(a[0])); }, COS: function (a) { return Math.cos(n_(a[0])); }, TAN: function (a) { return Math.tan(n_(a[0])); }, RADIANS: function (a) { return n_(a[0]) * Math.PI / 180; }, DEGREES: function (a) { return n_(a[0]) * 180 / Math.PI; },
    FACT: function (a) { var n = Math.floor(n_(a[0])), r = 1; if (n < 0 || n > 170) throw NUM; for (var i = 2; i <= n; i++) r *= i; return r; },
    GCD: function (a) { return nums(a).reduce(function (x, y) { while (y) { var t = x % y; x = y; y = t; } return x; }, 0); },
    RAND: function () { return Math.random(); }, RANDBETWEEN: function (a) { var x = Math.ceil(n_(a[0])), y = Math.floor(n_(a[1])); return x + Math.floor(Math.random() * (y - x + 1)); },
    ISEVEN: function (a) { return Math.trunc(n_(a[0])) % 2 === 0; }, ISODD: function (a) { return Math.trunc(n_(a[0])) % 2 !== 0; },
    SUMIF: function (a) { var c = crit(a[1]), t = a.length > 2 && isR(a[2]) ? a[2] : a[0], o = []; if (!isR(a[0])) throw VAL; each2(a[0], function (v, i, j) { if (c(v)) { var x = t.get(i, j); if (isE(x)) throw x; if (typeof x === 'number') o.push(x); } }); return sum(o); },
    COUNTIF: function (a) { var c = crit(a[1]), n = 0; if (!isR(a[0])) throw VAL; each2(a[0], function (v) { if (c(v)) n++; }); if (c(null)) n += a[0].fullH * a[0].fullW - a[0].h * a[0].w; return n; },
    AVERAGEIF: function (a) { var c = crit(a[1]), t = a.length > 2 && isR(a[2]) ? a[2] : a[0], o = []; each2(a[0], function (v, i, j) { if (c(v)) { var x = t.get(i, j); if (typeof x === 'number') o.push(x); } }); if (!o.length) throw DIV; return sum(o) / o.length; },
    SUMIFS: function (a) { return sum(pick(a[0], multi(a, 1))); }, COUNTIFS: function (a) { return multi(a, 0).length; },
    AVERAGEIFS: function (a) { var o = pick(a[0], multi(a, 1)); if (!o.length) throw DIV; return sum(o) / o.length; },
    MINIFS: function (a) { var o = pick(a[0], multi(a, 1)); return o.length ? F.MIN(o) : 0; }, MAXIFS: function (a) { var o = pick(a[0], multi(a, 1)); return o.length ? F.MAX(o) : 0; },
    SUMPRODUCT: function (a) {
      var o = [], h = 1, w = 1; a.forEach(function (r) { if (isR(r)) { h = Math.max(h, r.h); w = Math.max(w, r.w); } });
      for (var i = 0; i < h; i++) for (var j = 0; j < w; j++) { var p = 1; a.forEach(function (r) { var v = isR(r) ? r.get(i, j) : r; if (isE(v)) throw v; p *= typeof v === 'number' ? v : 0; }); o.push(p); } return sum(o);
    },
    VLOOKUP: function (a) { var t = a[1], k = Math.floor(n_(a[2])), ap = a.length > 3 ? b_(a[3]) : true; if (!isR(t)) throw VAL; if (k < 1) throw VAL; if (k > t.fullW) throw REF; var f = function (i) { return t.get(i, 0); }; f.n = t.h; var i = lookIn(one(a[0]), f, ap ? 1 : 0); if (i < 0) throw NA; return nz(t.get(i, k - 1)); },
    HLOOKUP: function (a) { var t = a[1], k = Math.floor(n_(a[2])), ap = a.length > 3 ? b_(a[3]) : true; if (!isR(t)) throw VAL; if (k < 1) throw VAL; if (k > t.fullH) throw REF; var f = function (i) { return t.get(0, i); }; f.n = t.w; var i = lookIn(one(a[0]), f, ap ? 1 : 0); if (i < 0) throw NA; return nz(t.get(k - 1, i)); },
    MATCH: function (a) { var i = lookIn(one(a[0]), line(a[1]), n_(opt(a, 2, 1))); if (i < 0) throw NA; return i + 1; },
    LOOKUP: function (a) { var i = lookIn(one(a[0]), line(a[1]), 1); if (i < 0) throw NA; return nz(line(a[2] || a[1])(i)); },
    XLOOKUP: function (a) { var m = n_(opt(a, 4, 0)), i = lookIn(one(a[0]), line(a[1]), 0); if (m === 1 || m === -1) throw NAME; if (i < 0) { if (a.length > 3 && a[3] !== null) return a[3]; throw NA; } var t = a[2]; return a[1].w === 1 ? (t.w === 1 ? nz(t.get(i, 0)) : sub(t, i, 0, 1, t.w)) : (t.h === 1 ? nz(t.get(0, i)) : sub(t, 0, i, t.h, 1)); },
    INDEX: function (a) {
      var t = a[0]; if (!isR(t)) { if (isE(t)) throw t; return t; } var r = n_(opt(a, 1, 0)), c = n_(opt(a, 2, 0));
      if (a.length < 3 && t.fullH === 1) { c = r; r = 1; }
      if (r < 0 || c < 0 || r > t.fullH || c > t.fullW) throw REF; if (t.fullH === 1 && !r) r = 1; if (t.fullW === 1 && !c) c = 1;
      if (!r) return sub(t, 0, c - 1, t.h, 1); if (!c) return sub(t, r - 1, 0, 1, t.w); return nz(t.get(r - 1, c - 1));
    },
    ROWS: function (a) { return isR(a[0]) ? a[0].fullH : 1; }, COLUMNS: function (a) { return isR(a[0]) ? a[0].fullW : 1; },
    LEN: function (a) { return s_(a[0]).length; }, LEFT: function (a) { return s_(a[0]).slice(0, n_(opt(a, 1, 1))); }, RIGHT: function (a) { var n = n_(opt(a, 1, 1)), s = s_(a[0]); return n <= 0 ? '' : s.slice(-n); }, MID: function (a) { var i = n_(a[1]); if (i < 1) throw VAL; return s_(a[0]).substr(i - 1, n_(a[2])); },
    UPPER: function (a) { return s_(a[0]).toUpperCase(); }, LOWER: function (a) { return s_(a[0]).toLowerCase(); }, PROPER: function (a) { return s_(a[0]).toLowerCase().replace(/(^|[^a-z\u00C0-\u024F])([a-z\u00E0-\u024F])/g, function (_, p, c) { return p + c.toUpperCase(); }); },
    TRIM: function (a) { return s_(a[0]).replace(/ +/g, ' ').replace(/^ | $/g, ''); }, CLEAN: function (a) { return s_(a[0]).replace(/[\u0000-\u001F]/g, ''); },
    CONCATENATE: function (a) { return a.map(s_).join(''); }, CONCAT: function (a) { var o = ''; flat(a, function (v) { o += s_(v); }); return o; },
    TEXTJOIN: function (a) { var d = s_(a[0]), sk = b_(a[1]), o = []; flat(a.slice(2), function (v) { var s = s_(v); if (s !== '' || !sk) o.push(s); }); return o.join(d); },
    TEXT: function (a) { var v = one(a[0]); if (isE(v)) throw v; if (v === null) v = 0; if (typeof v === 'string') { var x = toNum(v); if (x !== null) v = x; } return format(v, s_(a[1])).t; },
    VALUE: function (a) { return n_(a[0]); }, NUMBERVALUE: function (a) { return n_(a[0]); },
    FIND: function (a) { var i = s_(a[1]).indexOf(s_(a[0]), n_(opt(a, 2, 1)) - 1); if (i < 0) throw VAL; return i + 1; },
    SEARCH: function (a) { var st = n_(opt(a, 2, 1)) - 1, src = wild(s_(a[0])).source.slice(1, -1), m = new RegExp(src, 'i').exec(s_(a[1]).slice(st)); if (!m) throw VAL; return m.index + st + 1; },
    SUBSTITUTE: function (a) { var s = s_(a[0]), f = s_(a[1]), r = s_(a[2]); if (!f) return s; if (a.length < 4) return s.split(f).join(r); var k = n_(a[3]), i = -1; while (k-- > 0) { i = s.indexOf(f, i + 1); if (i < 0) return s; } return s.slice(0, i) + r + s.slice(i + f.length); },
    REPLACE: function (a) { var s = s_(a[0]), i = n_(a[1]) - 1; return s.slice(0, i) + s_(a[3]) + s.slice(i + n_(a[2])); }, REPT: function (a) { var n = n_(a[1]); if (n < 0 || n > 32767) throw VAL; return s_(a[0]).repeat(Math.floor(n)); },
    EXACT: function (a) { return s_(a[0]) === s_(a[1]); }, CHAR: function (a) { return String.fromCharCode(n_(a[0])); }, CODE: function (a) { return s_(a[0]).charCodeAt(0); }, T: function (a) { var v = one(a[0]); return typeof v === 'string' ? v : ''; }, N: function (a) { var v = one(a[0]); return typeof v === 'number' ? v : v === true ? 1 : 0; },
    DATE: function (a) { var y = Math.trunc(n_(a[0])), v = serial(y < 1900 ? y + 1900 : y, Math.trunc(n_(a[1])), Math.trunc(n_(a[2]))); if (v < 0) throw NUM; return v; }, TIME: function (a) { return ((n_(a[0]) * 3600 + n_(a[1]) * 60 + n_(a[2])) / 86400) % 1; },
    DATEVALUE: function (a) { return Math.floor(n_(a[0])); }, YEAR: function (a) { return ymd(n_(a[0])).y; }, MONTH: function (a) { return ymd(n_(a[0])).m; }, DAY: function (a) { return ymd(n_(a[0])).d; },
    HOUR: function (a) { return Math.floor(Math.round(n_(a[0]) % 1 * 86400) / 3600) % 24; }, MINUTE: function (a) { return Math.floor(Math.round(n_(a[0]) % 1 * 86400) / 60) % 60; }, SECOND: function (a) { return Math.round(n_(a[0]) % 1 * 86400) % 60; },
    TODAY: function () { return today(); }, NOW: function () { return nowS(); },
    WEEKDAY: function (a) { var w = ymd(n_(a[0])).w, t = n_(opt(a, 1, 1)); w = (w + 7) % 7; return t === 1 ? w + 1 : t === 2 ? (w + 6) % 7 + 1 : t === 3 ? (w + 6) % 7 : (w + 1 + 17 - t + 6) % 7 + 1; },
    EDATE: function (a) { var e = eom(n_(a[0]), Math.trunc(n_(a[1]))); return serial(e[0], e[1], Math.min(e[2], e[3])); }, EOMONTH: function (a) { var e = eom(n_(a[0]), Math.trunc(n_(a[1]))); return serial(e[0], e[1], e[2]); }, DAYS: function (a) { return Math.floor(n_(a[0])) - Math.floor(n_(a[1])); },
    DATEDIF: function (a) { var x = n_(a[0]), y = n_(a[1]), u = s_(a[2]).toUpperCase(), p = ymd(x), q = ymd(y); if (y < x) throw NUM; var m = (q.y - p.y) * 12 + q.m - p.m - (q.d < p.d ? 1 : 0); if (u === 'D') return Math.floor(y) - Math.floor(x); if (u === 'M') return m; if (u === 'Y') return Math.floor(m / 12); if (u === 'YM') return m % 12; throw NAME; },
    ISBLANK: function (a) { return one(a[0]) === null; }, ISNUMBER: function (a) { return typeof one(a[0]) === 'number'; }, ISTEXT: function (a) { return typeof one(a[0]) === 'string'; }, ISNONTEXT: function (a) { return typeof one(a[0]) !== 'string'; }, ISLOGICAL: function (a) { return typeof one(a[0]) === 'boolean'; },
    ISERROR: function (a) { return isE(one(a[0])); }, ISERR: function (a) { var v = one(a[0]); return isE(v) && v.e !== '#N/A'; }, ISNA: function (a) { var v = one(a[0]); return isE(v) && v.e === '#N/A'; }, NA: function () { throw NA; },
    PMT: function (a) { var r = n_(a[0]), n = n_(a[1]), pv = n_(a[2]), fv = n_(opt(a, 3, 0)), t = n_(opt(a, 4, 0)); if (!r) return -(pv + fv) / n; var q = Math.pow(1 + r, n); return -(pv * q + fv) * r / ((q - 1) * (1 + r * t)); },
    PV: function (a) { var r = n_(a[0]), n = n_(a[1]), p = n_(a[2]), fv = n_(opt(a, 3, 0)), t = n_(opt(a, 4, 0)); if (!r) return -(p * n + fv); var q = Math.pow(1 + r, n); return -(p * (1 + r * t) * (q - 1) / r + fv) / q; },
    FV: function (a) { var r = n_(a[0]), n = n_(a[1]), p = n_(a[2]), pv = n_(opt(a, 3, 0)), t = n_(opt(a, 4, 0)); if (!r) return -(pv + p * n); var q = Math.pow(1 + r, n); return -(pv * q + p * (1 + r * t) * (q - 1) / r); }
  };
  F['STDEV.S'] = F.STDEV; F['STDEV.P'] = F.STDEVP; F['VAR.S'] = F.VAR; F['VAR.P'] = F.VARP; F['RANK.EQ'] = F.RANK; F['MODE.SNGL'] = F.MODE; F['CEILING.MATH'] = F.CEILING; F['FLOOR.MATH'] = F.FLOOR;
  function nz(v) { return v === null ? 0 : v; }
  function pow(x, y) { if (x === 0 && y === 0) throw NUM; var r = Math.pow(x, y); if (!isFinite(r)) throw x === 0 ? DIV : NUM; if (isNaN(r)) throw NUM; return r; }
  // functions that do not evaluate all their arguments, or that need the reference itself
  var LAZY = {
    IF: function (a, ev) { var c = b_(ev(a[0])); return c ? (a[1] ? nz(ev(a[1])) : true) : a[2] ? nz(ev(a[2])) : false; },
    IFS: function (a, ev) { for (var i = 0; i + 1 < a.length; i += 2) if (b_(ev(a[i]))) return ev(a[i + 1]); throw NA; },
    IFERROR: function (a, ev) { var v; try { v = one(ev(a[0])); } catch (e) { if (!isE(e)) throw e; v = e; } return isE(v) ? ev(a[1]) : nz(v); },
    IFNA: function (a, ev) { var v; try { v = one(ev(a[0])); } catch (e) { if (!isE(e)) throw e; v = e; } return isE(v) && v.e === '#N/A' ? ev(a[1]) : nz(v); },
    CHOOSE: function (a, ev) { var i = Math.floor(n_(ev(a[0]))); if (i < 1 || i >= a.length) throw VAL; return ev(a[i]); },
    SWITCH: function (a, ev) { var v = one(ev(a[0])), i; for (i = 1; i + 1 < a.length; i += 2) { var x = one(ev(a[i])); if (typeof x === typeof v && cmp(x, v) === 0) return ev(a[i + 1]); } if (i < a.length) return ev(a[i]); throw NA; },
    ROW: function (a, ev, env) { if (!a.length) return env.r; if (a[0].o !== 'ref') throw VAL; return a[0].r1; },
    COLUMN: function (a, ev, env) { if (!a.length) return env.c; if (a[0].o !== 'ref') throw VAL; return a[0].c1; }
  };
  ['ISERROR', 'ISERR', 'ISNA', 'ISBLANK', 'ISNUMBER', 'ISTEXT', 'ISNONTEXT', 'ISLOGICAL'].forEach(function (n) {
    var g = F[n]; delete F[n]; LAZY[n] = function (a, ev) { var v; try { v = one(ev(a[0])); } catch (e) { if (!isE(e)) throw e; v = e; } return g([v]); };
  });

  /** env: {r, c, range(sheet, r1, c1, r2, c2) -> range value, name(n) -> ast or undefined}.
   *  Returns a value, or undefined when the formula can't be calculated here. */
  function evaluate(ast, env) {
    function ev(n) {
      switch (n.o) {
        case 'v': return n.v;
        case 'ref': { var g = env.range(n.sh, n.r1, n.c1, n.r2, n.c2); if (!g) throw REF; return g; }
        case 'neg': return map(ev(n.a), function (x) { return -n_(x); });
        case 'pct': return map(ev(n.a), function (x) { return n_(x) / 100; });
        case 'name': { var d = env.name(n.n); if (!d) throw new Error('name'); return ev(d.root); }
        case 'bin': return bin(n.op, ev(n.a), ev(n.b));
        case 'fn': {
          if (LAZY[n.n]) return LAZY[n.n](n.a, ev, env);
          return F[n.n](n.a.map(function (x) { try { return ev(x); } catch (e) { if (isE(e)) return e; throw e; } }));
        }
      }
    }
    try {
      var v = ev(ast.root);
      if (isR(v)) { if (v.h * v.w !== 1 && !(v.fullH === 1 && v.fullW === 1)) { if (v.w === 1 && v.at && env.r >= v.at[0] && env.r < v.at[0] + v.fullH) v = v.get(env.r - v.at[0], 0); else if (v.h === 1 && v.at && env.c >= v.at[1] && env.c < v.at[1] + v.fullW) v = v.get(0, env.c - v.at[1]); else return undefined; } else v = v.get(0, 0); }
      if (v === null) v = 0; if (typeof v === 'number' && !isFinite(v)) return NUM;
      return v;
    } catch (e) { if (isE(e)) return e; return undefined; }
  }
  function map(v, fn) { if (!isR(v) || (v.h === 1 && v.w === 1)) return fn(one(v)); return arr(v.h, v.w, function (i, j) { return fn(v.get(i, j)); }); }
  function arr(h, w, fn) { return { rng: 1, h: h, w: w, fullH: h, fullW: w, get: function (i, j) { try { return fn(i, j); } catch (e) { if (isE(e)) return e; throw e; } } }; }
  function bin(op, a, b) {
    var big = function (x) { return isR(x) && x.h * x.w !== 1; };
    if (big(a) || big(b)) {
      var h = Math.max(big(a) ? a.h : 1, big(b) ? b.h : 1), w = Math.max(big(a) ? a.w : 1, big(b) ? b.w : 1), at = function (x, i, j) { return isR(x) ? x.get(x.h === 1 ? 0 : i, x.w === 1 ? 0 : j) : x; };
      return arr(h, w, function (i, j) { return bin(op, at(a, i, j), at(b, i, j)); });
    }
    a = one(a); b = one(b); if (isE(a)) throw a; if (isE(b)) throw b;
    switch (op) {
      case '+': return tidy(n_(a) + n_(b), a, b); case '-': return tidy(n_(a) - n_(b), a, b); case '*': return n_(a) * n_(b);
      case '/': { var d = n_(b), x = n_(a); if (!d) throw DIV; return x / d; } case '^': return pow(n_(a), n_(b)); case '&': return s_(a) + s_(b);
      case '=': return cmp(a, b) === 0; case '<>': return cmp(a, b) !== 0; case '<': return cmp(a, b) < 0; case '>': return cmp(a, b) > 0; case '<=': return cmp(a, b) <= 0; case '>=': return cmp(a, b) >= 0;
    }
  }
  function tidy(v, a, b) { return Math.abs(v) < 1e-15 * Math.max(Math.abs(a), Math.abs(b)) ? 0 : v; }

  /* ---------------------------------------------------------------- number formats */
  var FMT = { 1: '0', 2: '0.00', 3: '#,##0', 4: '#,##0.00', 9: '0%', 10: '0.00%', 11: '0.00E+00', 12: '# ?/?', 13: '# ??/??', 14: 'dd/mm/yyyy', 15: 'd-mmm-yy', 16: 'd-mmm', 17: 'mmm-yy', 18: 'h:mm AM/PM', 19: 'h:mm:ss AM/PM', 20: 'h:mm', 21: 'h:mm:ss', 22: 'dd/mm/yyyy h:mm', 37: '#,##0;(#,##0)', 38: '#,##0;[Red](#,##0)', 39: '#,##0.00;(#,##0.00)', 40: '#,##0.00;[Red](#,##0.00)', 41: '#,##0;-#,##0;"-"', 42: '#,##0;-#,##0;"-"', 43: '#,##0.00;-#,##0.00;"-"', 44: '#,##0.00;-#,##0.00;"-"', 45: 'mm:ss', 46: '[h]:mm:ss', 47: 'mm:ss.0', 48: '##0.0E+0', 49: '@' };
  function general(v) {
    if (v === 0) return '0'; var a = Math.abs(v);
    if (a >= 1e15 || a < 1e-9) { var m = v.toExponential(5).split('e'); return m[0].replace(/\.?0+$/, '') + 'E' + (m[1].charAt(0) === '-' ? '-' : '+') + (m[1].slice(1).length < 2 ? '0' : '') + m[1].slice(1); }
    var s = String(Number(v.toPrecision(a >= 1 ? 11 : 10))); return /e/.test(s) ? v.toFixed(12).replace(/\.?0+$/, '') : s;
  }
  var MON = ['Jan', 'Feb', 'Mar', 'Apr', 'May', 'Jun', 'Jul', 'Aug', 'Sep', 'Oct', 'Nov', 'Dec'], MONL = ['January', 'February', 'March', 'April', 'May', 'June', 'July', 'August', 'September', 'October', 'November', 'December'];
  var MONA = ['يناير', 'فبراير', 'مارس', 'أبريل', 'مايو', 'يونيو', 'يوليو', 'أغسطس', 'سبتمبر', 'أكتوبر', 'نوفمبر', 'ديسمبر'], DAYL = ['Sunday', 'Monday', 'Tuesday', 'Wednesday', 'Thursday', 'Friday', 'Saturday'], DAYA = ['الأحد', 'الاثنين', 'الثلاثاء', 'الأربعاء', 'الخميس', 'الجمعة', 'السبت'];
  var fcache = {};
  function compile(code) {
    if (fcache[code]) return fcache[code];
    var secs = [], cur = { t: [], color: null, cond: null, date: false }, i = 0; secs.push(cur);
    while (i < code.length) {
      var c = code.charAt(i), m, rest = code.slice(i);
      if (c === ';') { cur = { t: [], color: null, cond: null, date: false }; secs.push(cur); i++; }
      else if (c === '"') { var e = code.indexOf('"', i + 1); if (e < 0) e = code.length; cur.t.push(['s', code.slice(i + 1, e)]); i = e + 1; }
      else if (c === '\\') { cur.t.push(['s', code.charAt(i + 1)]); i += 2; }
      else if (c === '_') { cur.t.push(['s', ' ']); i += 2; }
      else if (c === '*') i += 2;
      else if (c === '[') {
        var z = code.indexOf(']', i), q = code.slice(i + 1, z);
        if ((m = /^(black|blue|cyan|green|magenta|red|white|yellow)$/i.exec(q))) cur.color = { black: '000000', blue: '0000FF', cyan: '00FFFF', green: '008000', magenta: 'FF00FF', red: 'FF0000', white: 'FFFFFF', yellow: 'FFFF00' }[q.toLowerCase()];
        else if ((m = /^\$([^-]*)(?:-(.*))?$/.exec(q))) { if (m[1]) cur.t.push(['s', m[1]]); if (/01$/.test(m[2] || '') && /^([0-9A-F]*)?[0-9A-F]{2}01$/i.test(m[2])) cur.ar = true; }
        else if ((m = /^(<=|>=|<>|<|>|=)(-?[\d.]+)$/.exec(q))) cur.cond = [m[1], +m[2]];
        else if (/^(h+|m+|s+)$/i.test(q)) { cur.t.push(['e', q.toLowerCase()]); cur.date = true; }
        i = z + 1;
      }
      else if ((m = /^(AM\/PM|A\/P)/i.exec(rest))) { cur.t.push(['ap', m[0]]); cur.ampm = true; cur.date = true; i += m[0].length; }
      else if ((m = /^General/i.exec(rest))) { cur.t.push(['g', '']); i += 7; }
      else if ((m = /^(y+|m+|d+|h+|s+|b+)/i.exec(rest))) { cur.t.push(['d', m[0].toLowerCase()]); cur.date = true; i += m[0].length; }
      else if (cur.date && (m = /^\.0+/.exec(rest))) { cur.t.push(['fr', m[0].length - 1]); i += m[0].length; }
      else if ((m = /^E[+-]/i.exec(rest))) { cur.t.push(['E', m[0].charAt(1)]); cur.exp = true; i += 2; }
      else if (/[0#?.,]/.test(c)) { cur.t.push(['n', c]); i++; }
      else if (c === '%') { cur.t.push(['%', '%']); cur.pct = (cur.pct || 0) + 1; i++; }
      else if (c === '@') { cur.t.push(['@', '@']); cur.text = true; i++; }
      else { if (c === '/' && !cur.date && cur.t.some(function (x) { return x[0] === 'n'; })) { cur.frac = true; } cur.t.push(['s', c]); i++; }
    }
    secs.forEach(function (s) {   // "m" next to hours or seconds is minutes
      var last = null; s.t.forEach(function (x, k) { if (x[0] !== 'd' && x[0] !== 'e') return; if (x[1].charAt(0) === 'm' && x[1].length < 3 && x[0] === 'd') { var nx = s.t.slice(k + 1).filter(function (y) { return y[0] === 'd'; })[0]; if ((last && last.charAt(0) === 'h') || (nx && nx[1].charAt(0) === 's')) x[0] = 'mi'; } last = x[1]; });
    });
    return (fcache[code] = secs);
  }
  function pad(n, w) { n = String(n); while (n.length < w) n = '0' + n; return n; }
  /** Displays a value with a format code -> {t: text, color: RRGGBB|null} */
  function format(v, code) {
    if (typeof code === 'number') code = FMT[code] || 'General';
    if (typeof v === 'boolean') return { t: v ? 'TRUE' : 'FALSE', color: null }; if (isE(v)) return { t: v.e, color: null }; if (v === null) return { t: '', color: null };
    if (!code || /^general$/i.test(code)) return { t: typeof v === 'number' ? general(v) : v, color: null };
    var S = compile(code), s;
    if (typeof v === 'string') { s = S.length > 3 ? S[3] : S.filter(function (x) { return x.text; })[0]; return s ? { t: s.t.map(function (x) { return x[0] === '@' ? v : x[0] === 's' ? x[1] : ''; }).join(''), color: s.color } : { t: v, color: null }; }
    var neg = v < 0, test = function (c) { return c[0] === '<' ? v < c[1] : c[0] === '>' ? v > c[1] : c[0] === '=' ? v === c[1] : c[0] === '<=' ? v <= c[1] : c[0] === '>=' ? v >= c[1] : v !== c[1]; }, minus = false;
    if (S[0].cond) { s = S.filter(function (x) { return x.cond && test(x.cond); })[0] || S.filter(function (x) { return !x.cond; })[0] || S[S.length - 1]; minus = neg; }
    else if (S.length === 1 || (S.length === 2 && S[1].text)) { s = S[0]; minus = neg; }
    else if (neg) s = S[1]; else s = v === 0 && S[2] ? S[2] : S[0];
    if (s.date) { if (v < 0) return { t: '########', color: null }; return { t: dateText(v, s), color: s.color }; }
    if (s.t.some(function (x) { return x[0] === 'g'; })) return { t: (minus ? '-' : '') + s.t.map(function (x) { return x[0] === 'g' ? general(Math.abs(v)) : x[1]; }).join(''), color: s.color };
    if (s.text && !s.t.some(function (x) { return x[0] === 'n'; })) return { t: s.t.map(function (x) { return x[0] === '@' ? general(v) : x[1]; }).join(''), color: s.color };
    return { t: numText(Math.abs(v), s, minus), color: s.color };
  }
  function numText(a, s, minus) {
    a *= Math.pow(100, s.pct || 0);
    var t = s.t, ns = []; t.forEach(function (x, i) { if (x[0] === 'n') ns.push(i); });
    if (!ns.length) return (minus ? '-' : '') + t.map(function (x) { return x[1]; }).join('');
    if (s.frac) return (minus ? '-' : '') + fraction(a, s);
    var chars = ns.map(function (i) { return t[i][1]; }).join(''), ei = -1; t.forEach(function (x, i) { if (x[0] === 'E') ei = i; });
    var man = ei < 0 ? chars : ns.filter(function (i) { return i < ei; }).map(function (i) { return t[i][1]; }).join('');
    var dot = man.indexOf('.'), ip = dot < 0 ? man : man.slice(0, dot), fp = dot < 0 ? '' : man.slice(dot + 1), tail = /,+$/.exec(ip);
    var scale = tail ? tail[0].length : (/,+$/.exec(fp) || [''])[0].length; if (tail) ip = ip.slice(0, -tail[0].length); fp = fp.replace(/,/g, '');
    for (var k = 0; k < scale; k++) a /= 1000;
    var group = ip.indexOf(',') >= 0; ip = ip.replace(/,/g, '');
    var ex = 0;
    if (ei >= 0) { ex = a ? Math.floor(Math.log10(a)) : 0; var w = Math.max(1, ip.length); if (w > 1) ex = Math.floor(ex / w) * w; a = a / Math.pow(10, ex); if (Number(a.toFixed(fp.length)) >= Math.pow(10, w)) { a /= 10; ex++; } }
    var txt = fixed(a, Math.min(fp.length, 20)), pi = txt.split('.'), I = pi[0], D = pi[1] || '';
    if (minus && !Number(txt)) minus = false;
    for (var q = fp.length - 1; q >= 0 && D.charAt(q) === '0' && fp.charAt(q) !== '0'; q--) D = D.slice(0, q) + (fp.charAt(q) === '?' ? ' ' : '');
    var min = (ip.match(/0/g) || []).length; if (I === '0' && !min) I = ''; I = pad(I, min);
    // digits are laid into the placeholders from the right; text between them stays in place
    var out = '', order = ns.filter(function (i) { return ei < 0 || i < ei; }), ph = order.filter(function (i) { return t[i][1] !== '.' && t[i][1] !== ','; });
    var dotAt = order.filter(function (i) { return t[i][1] === '.'; })[0], nI = ph.filter(function (i) { return dotAt === undefined || i < dotAt; }), map = {};
    nI.forEach(function (i, j) { var r = nI.length - 1 - j; map[i] = r === nI.length - 1 ? I.slice(0, Math.max(0, I.length - r)) : I.charAt(I.length - 1 - r); if (r < nI.length - 1 && I.length - 1 - r < 0) map[i] = ''; });
    if (group) { var g = I.length, done = 0; nI.forEach(function (i) { var z = map[i], o = ''; for (var u = 0; u < z.length; u++) { o += z.charAt(u); done++; var lf = g - done; if (lf > 0 && lf % 3 === 0) o += ','; } map[i] = o; }); }
    ph.filter(function (i) { return dotAt !== undefined && i > dotAt; }).forEach(function (i, j) { map[i] = D.charAt(j); });
    t.forEach(function (x, i) {
      if (x[0] === 'n') { if (ei >= 0 && i > ei) return; if (x[1] === '.') { if (D.length || /[0?]/.test(fp) || !fp) out += '.'; } else if (x[1] !== ',') out += map[i] || ''; }
      else if (x[0] === 'E') out += 'E' + (ex < 0 ? '-' : x[1] === '+' ? '+' : '') + pad(Math.abs(ex), ns.filter(function (n) { return n > i; }).length);
      else out += x[1];
    });
    return (minus ? '-' : '') + out;
  }
  function fixed(a, d) { if (a >= 1e21) return String(a); var n = round(a, d); return n.toFixed(d); }
  function fraction(a, s) {
    var code = s.t.map(function (x) { return x[1]; }).join(''), den = (/\/\s*(\S+)/.exec(code) || ['', '?'])[1], whole = /[#0?]\s+[#0?]/.test(code), w = whole ? Math.floor(a) : 0, f = a - w, bn = 0, bd = 1;
    if (/^\d+$/.test(den) && +den) { bd = +den; bn = Math.round(f * bd); } else { var mx = Math.pow(10, den.length) - 1, be = 2; for (var d = 1; d <= mx; d++) { var n = Math.round(f * d), e = Math.abs(f - n / d); if (e < be - 1e-12) { be = e; bn = n; bd = d; } } }
    if (whole && bn === bd) { w++; bn = 0; } return whole ? (bn ? (w ? w + ' ' : '') + bn + '/' + bd : String(w)) : bn + '/' + bd;
  }
  function dateText(v, s) {
    var frd = 0; s.t.forEach(function (x) { if (x[0] === 'fr') frd = x[1]; });
    var k = Math.pow(10, frd), sec = Math.round((v % 1) * 86400 * k) / k, day = Math.floor(v); if (sec >= 86400) { sec -= 86400; day++; }
    var q = ymd(day), H = Math.floor(sec / 3600), M = Math.floor(sec / 60) % 60, Sx = Math.floor(sec % 60 + 1e-9), ar = s.ar;
    return s.t.map(function (x) {
      var y = x[1], n = y.length;
      switch (x[0]) {
        case 'e': return y.charAt(0) === 'h' ? pad(Math.floor(day * 24 + H), n) : y.charAt(0) === 'm' ? pad(Math.floor(day * 1440 + sec / 60), n) : pad(Math.floor(day * 86400 + sec), n);
        case 'mi': return n > 1 ? pad(M, 2) : M;
        case 'ap': return ar ? (H < 12 ? 'ص' : 'م') : H < 12 ? 'AM' : 'PM';
        case 'fr': return '.' + pad(Math.round((sec % 1) * k), frd);
        case 'd': switch (y.charAt(0)) {
          case 'y': return n > 2 ? q.y : pad(q.y % 100, 2); case 'b': return q.y + 543;
          case 'm': return n === 1 ? q.m : n === 2 ? pad(q.m, 2) : ar ? MONA[q.m - 1] : n === 3 ? MON[q.m - 1] : n === 5 ? MON[q.m - 1].charAt(0) : MONL[q.m - 1];
          case 'd': return n === 1 ? q.d : n === 2 ? pad(q.d, 2) : ar ? DAYA[(q.w + 7) % 7] : n === 3 ? DAYL[(q.w + 7) % 7].slice(0, 3) : DAYL[(q.w + 7) % 7];
          case 'h': { var h = s.ampm ? H % 12 || 12 : H; return n > 1 ? pad(h, 2) : h; } case 's': return n > 1 ? pad(Sx, 2) : Sx;
        } return '';
        case 'n': case '%': case 's': return y;
      }
      return '';
    }).join('');
  }
  function isDate(code) { if (typeof code === 'number') code = FMT[code] || ''; return !!code && !/^general$/i.test(code) && compile(code)[0].date; }

  return { colNum: colNum, colName: colName, addr: addr, parseRef: parseRef, shift: shift, adjust: adjust, rename: rename, check: check, normal: normal, shown: shown, quote: quote, move: move, span: span, parse: parse, evaluate: evaluate, format: format, isDate: isDate, FMT: FMT, digits: digits, toNum: toNum, toDate: toDate, isErr: isE, cmp: cmp, F: F, general: general };
})();
