/* Live stacking: the phone only sends frames; detection, alignment and stacking all happen here on the PC. */
const Stack = (() => {
  const median = (a) => { a.sort(); return a[a.length >> 1] || 0; };

  /** Stars inside roi {x,y,w,h} of a luma image: local background, noise threshold, sub-pixel centroid. */
  function detect(L, W, H, roi, k, floor = 1) {
    const T = 32, nx = Math.ceil(roi.w / T), ny = Math.ceil(roi.h / T), bg = new Float32Array(nx * ny), sg = new Float32Array(nx * ny);
    for (let j = 0; j < ny; j++) for (let i = 0; i < nx; i++) {
      const v = [];
      for (let y = roi.y + j * T; y < Math.min(roi.y + (j + 1) * T, roi.y + roi.h); y += 2)
        for (let x = roi.x + i * T; x < Math.min(roi.x + (i + 1) * T, roi.x + roi.w); x += 2) v.push(L[y * W + x]);
      const s = Float32Array.from(v), m = median(s);
      bg[j * nx + i] = m;
      sg[j * nx + i] = Math.max(floor, 1.4826 * median(s.map((p) => Math.abs(p - m))));
    }
    const stars = [], R = 4;
    for (let y = Math.max(roi.y, R); y < Math.min(roi.y + roi.h, H - R); y++)
      for (let x = Math.max(roi.x, R); x < Math.min(roi.x + roi.w, W - R); x++) {
        const t = ((y - roi.y) / T | 0) * nx + ((x - roi.x) / T | 0), p = y * W + x, v = L[p];
        if (v < bg[t] + k * sg[t]) continue;
        if (v < L[p - 1] || v <= L[p + 1] || v < L[p - W] || v <= L[p + W] || v < L[p - W - 1] || v < L[p - W + 1] || v <= L[p + W - 1] || v <= L[p + W + 1]) continue;
        let sx = 0, sy = 0, f = 0, n = 0;
        for (let dy = -R; dy <= R; dy++) for (let dx = -R; dx <= R; dx++) {
          const d = L[p + dy * W + dx] - bg[t] - 1.5 * sg[t];
          if (d > 0) { sx += dx * d; sy += dy * d; f += d; n++; }
        }
        if (n < 4 || n > 60) continue;              // hot pixel, or a big light / cloud
        stars.push({ x: x + sx / f, y: y + sy / f, f });
      }
    stars.sort((a, b) => b.f - a.f);
    const out = [];
    for (const s of stars) { if (out.every((o) => Math.hypot(o.x - s.x, o.y - s.y) > 5)) out.push(s); if (out.length >= 60) break; }
    return out;
  }

  const apply = (h, p) => { const w = h[6] * p.x + h[7] * p.y + 1; return { x: (h[0] * p.x + h[1] * p.y + h[2]) / w, y: (h[3] * p.x + h[4] * p.y + h[5]) / w }; };
  function pairs(T, ref, cur, tol = 2.5) {
    const m = [];
    for (const r of ref) {
      const q = apply(T, r); let best = null, bd = tol;
      for (const c of cur) { const d = Math.hypot(c.x - q.x, c.y - q.y); if (d < bd) { bd = d; best = c; } }
      if (best) m.push([r, best, bd]);
    }
    return m;
  }
  /** Least-squares rotation + shift from matched pairs. */
  function rigid(m) {
    let ax = 0, ay = 0, bx = 0, by = 0, sc = 0, ss = 0;
    for (const [a, b] of m) { ax += a.x; ay += a.y; bx += b.x; by += b.y; }
    ax /= m.length; ay /= m.length; bx /= m.length; by /= m.length;
    for (const [a, b] of m) {
      const x = a.x - ax, y = a.y - ay, u = b.x - bx, v = b.y - by;
      sc += x * u + y * v; ss += x * v - y * u;
    }
    const th = Math.atan2(ss, sc), c = Math.cos(th), s = Math.sin(th);
    return [c, -s, bx - (c * ax - s * ay), s, c, by - (s * ax + c * ay), 0, 0];
  }
  /** Perspective fit: the correct model when the camera is turned to follow the sky. */
  function homography(m) {
    const K = 1000, A = [...Array(8)].map(() => new Float64Array(9));
    for (const [a, b] of m) {
      const x = a.x / K, y = a.y / K, u = b.x / K, v = b.y / K;
      for (const [row, t] of [[[x, y, 1, 0, 0, 0, -u * x, -u * y], u], [[0, 0, 0, x, y, 1, -v * x, -v * y], v]])
        for (let i = 0; i < 8; i++) { for (let j = 0; j < 8; j++) A[i][j] += row[i] * row[j]; A[i][8] += row[i] * t; }
    }
    for (let i = 0; i < 8; i++) {
      let p = i;
      for (let r = i + 1; r < 8; r++) if (Math.abs(A[r][i]) > Math.abs(A[p][i])) p = r;
      [A[i], A[p]] = [A[p], A[i]];
      if (Math.abs(A[i][i]) < 1e-12) return null;
      for (let r = 0; r < 8; r++) if (r !== i) { const q = A[r][i] / A[i][i]; for (let j = i; j < 9; j++) A[r][j] -= q * A[i][j]; }
    }
    const h = A.map((r, i) => r[8] / r[i]);
    return [h[0], h[1], h[2] * K, h[3], h[4], h[5] * K, h[6] / K, h[7] / K];
  }
  /** Finds the transform reference -> current frame by testing star pairs of equal separation. */
  function search(ref, cur) {
    const R = ref.slice(0, 30), C = cur.slice(0, 30);
    let best = null, n = 0;
    for (let i = 0; i < Math.min(12, R.length); i++) for (let j = i + 1; j < Math.min(16, R.length); j++) {
      const dx = R[j].x - R[i].x, dy = R[j].y - R[i].y, d = Math.hypot(dx, dy);
      if (d < 20) continue;
      for (const a of C) for (const b of C) {
        if (a === b || Math.abs(Math.hypot(b.x - a.x, b.y - a.y) - d) > 2) continue;
        const th = Math.atan2(b.y - a.y, b.x - a.x) - Math.atan2(dy, dx), c = Math.cos(th), s = Math.sin(th);
        const T = [c, -s, a.x - (c * R[i].x - s * R[i].y), s, c, a.y - (s * R[i].x + c * R[i].y), 0, 0];
        const k = pairs(T, R, C).length;
        if (k > n) { n = k; best = T; }
      }
    }
    if (!best || n < Math.max(4, Math.ceil(Math.min(R.length, C.length) * 0.3))) return null;
    return best;
  }
  const mul = (a, b) => {
    const A = [...a, 1], B = [...b, 1], C = [];
    for (let i = 0; i < 3; i++) for (let j = 0; j < 3; j++) C.push(A[i * 3] * B[j] + A[i * 3 + 1] * B[3 + j] + A[i * 3 + 2] * B[6 + j]);
    return C.slice(0, 8).map((x) => x / C[8]);
  };
  function refine(T, ref, cur) {
    let m = pairs(T, ref, cur, 8);
    for (let it = 0; it < 8 && m.length >= 4; it++) {
      T = (m.length >= 10 && homography(m)) || rigid(m);
      m = pairs(T, ref, cur, it < 4 ? 8 : 2.5);
    }
    if (m.length < 4) return null;
    const rms = Math.sqrt(m.reduce((a, p) => a + p[2] * p[2], 0) / m.length);
    return rms <= 1.3 ? { T, matched: m.length, rms } : null;
  }
  /** prior = {T, stars} of the last good frame: small steps are easy to follow, then lock back to the reference. */
  function align(ref, cur, prior) {
    if (prior) {
      const step = search(prior.stars, cur), r = step && refine(mul(step, prior.T), ref, cur);
      if (r) return r;
    }
    const T = search(ref, cur);
    return T && refine(T, ref, cur);
  }

  /** Running weighted mean with sigma clipping (removes planes, satellites, random hot pixels). */
  function create(out) {
    const n = out.w * out.h * 3;
    return { out, mean: new Float32Array(n), m2: new Float32Array(n), wsum: new Float32Array(n), cnt: new Uint16Array(n) };
  }
  function add(S, rgb, W, H, T, weight, clip, floor = 4) {
    const o = S.out;
    for (let y = 0; y < o.h; y++) for (let x = 0; x < o.w; x++) {
      const gx = x + o.x, gy = y + o.y;
      const q = T[6] * gx + T[7] * gy + 1, u = (T[0] * gx + T[1] * gy + T[2]) / q, v = (T[3] * gx + T[4] * gy + T[5]) / q;
      const x0 = Math.floor(u), y0 = Math.floor(v);
      if (x0 < 0 || y0 < 0 || x0 >= W - 1 || y0 >= H - 1) continue;
      const fx = u - x0, fy = v - y0, p = (y0 * W + x0) * 3, row = W * 3;
      for (let c = 0; c < 3; c++) {
        const val = (rgb[p + c] * (1 - fx) + rgb[p + 3 + c] * fx) * (1 - fy) + (rgb[p + row + c] * (1 - fx) + rgb[p + row + 3 + c] * fx) * fy;
        const i = (y * o.w + x) * 3 + c, d = val - S.mean[i];
        if (clip && S.cnt[i] >= 5 && d * d > 9 * Math.max(floor, S.m2[i] / S.wsum[i])) continue;
        S.wsum[i] += weight; S.cnt[i]++;
        S.mean[i] += d * weight / S.wsum[i];
        S.m2[i] += weight * d * (val - S.mean[i]);
      }
    }
  }
  const bytes = (str) => Uint8Array.from(str, (c) => c.charCodeAt(0));
  /** Colour planes one after another, as FITS and XISF want them. */
  function planes(S, little) {
    const { w, h } = S.out, v = new DataView(new ArrayBuffer(w * h * 12));
    for (let c = 0; c < 3; c++) for (let p = 0; p < w * h; p++) v.setFloat32((c * w * h + p) * 4, S.mean[p * 3 + c] / 255, little);
    return v.buffer;
  }
  function fits(S, frames) {
    const card = (k, val) => (k.padEnd(8) + '= ' + String(val).padStart(20)).padEnd(80);
    let h = card('SIMPLE', 'T') + card('BITPIX', -32) + card('NAXIS', 3) + card('NAXIS1', S.out.w) + card('NAXIS2', S.out.h) + card('NAXIS3', 3)
      + card('STACKCNT', frames) + card('ROWORDER', "'TOP-DOWN'") + 'END'.padEnd(80);
    h = h.padEnd(Math.ceil(h.length / 2880) * 2880);
    const len = S.out.w * S.out.h * 12;
    return [bytes(h), planes(S, false), new Uint8Array((2880 - len % 2880) % 2880)];
  }
  function xisf(S) {
    const size = S.out.w * S.out.h * 12, start = 4096;
    const xml = '<?xml version="1.0" encoding="UTF-8"?><xisf version="1.0" xmlns="http://www.pixinsight.com/xisf"><Image geometry="' + S.out.w + ':' + S.out.h + ':3" sampleFormat="Float32" bounds="0:1" colorSpace="RGB" location="attachment:' + start + ':' + size + '"/></xisf>';
    const head = new Uint8Array(start), v = new DataView(head.buffer);
    head.set(bytes('XISF0100')); v.setUint32(8, xml.length, true); head.set(bytes(xml), 16);
    return [head, planes(S, true)];
  }
  function tiff(S, float) {
    const { w, h } = S.out, bps = float ? 4 : 2, tags = [[256, 4, 1, w], [257, 4, 1, h], [258, 3, 3, 0], [259, 3, 1, 1], [262, 3, 1, 2], [273, 4, 1, 0], [277, 3, 1, 3], [278, 4, 1, h], [279, 4, 1, w * h * 3 * bps], [284, 3, 1, 1], [339, 3, 3, 0]];
    const bits = 8 + 2 + tags.length * 12 + 4, fmt = bits + 6, data = fmt + 6, v = new DataView(new ArrayBuffer(data + w * h * 3 * bps));
    tags[2][3] = bits; tags[5][3] = data; tags[10][3] = fmt;
    v.setUint16(0, 0x4949); v.setUint16(2, 42, true); v.setUint32(4, 8, true); v.setUint16(8, tags.length, true);
    tags.forEach(([t, ty, n, val], i) => { const o = 10 + i * 12; v.setUint16(o, t, true); v.setUint16(o + 2, ty, true); v.setUint32(o + 4, n, true); v.setUint32(o + 8, val, true); });
    for (let c = 0; c < 3; c++) { v.setUint16(bits + c * 2, bps * 8, true); v.setUint16(fmt + c * 2, float ? 3 : 1, true); }
    for (let i = 0; i < w * h * 3; i++) float ? v.setFloat32(data + i * 4, S.mean[i] / 255, true) : v.setUint16(data + i * 2, Math.round(S.mean[i] * 257), true);
    return [v.buffer];
  }
  return { detect, align, create, add, apply, fits, xisf, tiff };
})();
if (typeof module !== 'undefined') module.exports = Stack;

if (typeof document !== 'undefined') (() => {
  const el = (id) => document.getElementById(id);
  const EXPS = [0.4, 0.5, 0.6, 0.8, 1, 2, 4, 8, 16, 32], I = [1, 0, 0, 0, 1, 0, 0, 0];
  let running = false, paused = false, frame = null, sel = null, drag = null, S = null, ref = null, last = null, stars = [];
  let used = 0, skipped = 0, seq = 0, dso = null, track = [], vel = null, target = null, beeped = 0, audio = null;
  const exposure = () => EXPS[+el('lvexp').value];

  const reset = () => { S = null; ref = null; last = null; dso = null; track = []; vel = null; target = null; used = skipped = 0; el('lvalert').hidden = true; el('lvinfo').textContent = 'Waiting for frames…'; };
  const stop = () => { running = paused = false; el('lvstart').textContent = 'Start live stacking'; el('lvpause').textContent = 'Pause stacking'; };
  window.liveEnable = (on) => {
    el('lvstart').disabled = !on; el('lvpause').disabled = !on;
    el('lvhint').hidden = on;
    if (!on && running) stop();
  };

  /** Phone frame -> upright RGB and luma on a 0..255 scale. Format 1 is linear RAW. */
  function decode(buf) {
    const h = new DataView(buf);
    if (h.getUint32(0) !== 0x41434c32) throw new Error('update the phone app to the new version');
    const w = h.getInt32(8), ht = h.getInt32(12), rot = h.getInt32(16), raw = h.getInt32(20) === 1, ms = h.getInt32(24);
    const d = raw ? new Uint16Array(buf, 28) : new Uint8Array(buf, 28);
    const swap = rot === 90 || rot === 270, W = swap ? ht : w, H = swap ? w : ht;
    const rgb = new Float32Array(W * H * 3), L = new Float32Array(W * H), cw = w >> 1, uo = w * ht, vo = uo + cw * (ht >> 1);
    for (let y = 0; y < H; y++) for (let x = 0; x < W; x++) {
      let sx = x, sy = y;
      if (rot === 90) { sx = y; sy = ht - 1 - x; } else if (rot === 270) { sx = w - 1 - y; sy = x; } else if (rot === 180) { sx = w - 1 - x; sy = ht - 1 - y; }
      const p = y * W + x, i = sy * w + sx;
      if (raw) {
        const r = d[i * 3] / 257, g = d[i * 3 + 1] / 257, b = d[i * 3 + 2] / 257;
        rgb[p * 3] = r; rgb[p * 3 + 1] = g; rgb[p * 3 + 2] = b; L[p] = (r + 2 * g + b) / 4;
      } else {
        const Y = d[i], c = (sy >> 1) * cw + (sx >> 1), U = d[uo + c] - 128, V = d[vo + c] - 128;
        rgb[p * 3] = Math.max(0, Math.min(255, Y + 1.402 * V));
        rgb[p * 3 + 1] = Math.max(0, Math.min(255, Y - 0.344 * U - 0.714 * V));
        rgb[p * 3 + 2] = Math.max(0, Math.min(255, Y + 1.772 * U));
        L[p] = Y;
      }
    }
    return { seq: h.getUint32(4), W, H, rgb, L, raw, ms };
  }

  function area(f) {
    if (!sel) return { x: 0, y: 0, w: f.W, h: f.H };
    const x = Math.floor(sel.x * f.W), y = Math.floor(sel.y * f.H);
    return { x, y, w: Math.max(64, Math.min(f.W - x, Math.round(sel.w * f.W))), h: Math.max(64, Math.min(f.H - y, Math.round(sel.h * f.H))) };
  }
  const corners = (r) => [{ x: r.x, y: r.y }, { x: r.x + r.w, y: r.y }, { x: r.x + r.w, y: r.y + r.h }, { x: r.x, y: r.y + r.h }];
  function follow(f) {
    const p = corners(ref.roi).map((q) => Stack.apply(last.T, q)), xs = p.map((q) => q.x), ys = p.map((q) => q.y), M = 80;
    const x = Math.max(0, Math.floor(Math.min(...xs) - M)), y = Math.max(0, Math.floor(Math.min(...ys) - M));
    const w = Math.min(f.W, Math.ceil(Math.max(...xs) + M)) - x, h = Math.min(f.H, Math.ceil(Math.max(...ys) + M)) - y;
    return w > 64 && h > 64 ? { x, y, w, h } : { x: 0, y: 0, w: f.W, h: f.H };
  }
  function invert(h) {
    const [a, b, c, d, e, f, g, k] = h, n = e - f * k;
    const m = [n, c * k - b, b * f - c * e, f * g - d, a - c * g, c * d - a * f, d * k - e * g, b * g - a * k, a * e - b * d];
    return m.slice(0, 8).map((v) => v / m[8]);
  }
  const dsoNow = () => Stack.apply(last ? last.T : I, dso);

  /** Draws linear or preview data with an automatic sky level, so it is never just black or blown out. */
  function paint(cv, rgb, W, H, strength, step, mask) {
    const black = [], scale = [];
    for (let c = 0; c < 3; c++) {
      const v = [];
      for (let i = c; i < rgb.length; i += 3 * 97) if (!mask || mask[i]) v.push(rgb[i]);
      v.sort((a, b) => a - b);
      const m = v[v.length >> 1] || 0, sg = Math.max(0.05, m - (v[v.length * 0.16 | 0] || 0));
      black[c] = m - 1.5 * sg; scale[c] = strength / (sg * 30);
    }
    const w = Math.floor(W / step), h = Math.floor(H / step);
    cv.width = w; cv.height = h;
    const g = cv.getContext('2d'), im = g.createImageData(w, h);
    for (let y = 0; y < h; y++) for (let x = 0; x < w; x++) {
      const p = y * w + x, q = (y * step * W + x * step) * 3;
      for (let c = 0; c < 3; c++) im.data[p * 4 + c] = 255 * Math.asinh(Math.max(0, rgb[q + c] - black[c]) * scale[c]) / Math.asinh((255 - black[c]) * scale[c]);
      im.data[p * 4 + 3] = 255;
    }
    g.putImageData(im, 0, 0);
    return g;
  }

  function drawPreview() {
    if (!frame) return;
    const { W, H, rgb } = frame, step = Math.max(1, Math.ceil(W / 1000));
    const g = paint(el('lvprev'), rgb, W, H, +el('lvbright').value * 5, step);
    g.scale(1 / step, 1 / step);
    g.lineWidth = 2 * step; g.strokeStyle = '#34d399';
    const ring = (p, r) => { g.beginPath(); g.arc(p.x, p.y, r * step, 0, 7); g.stroke(); };
    for (const s of stars) ring(s, 6);
    if (sel || ref) {
      g.strokeStyle = '#ffc23d'; g.beginPath();
      const pts = ref && last ? corners(ref.roi).map((p) => Stack.apply(last.T, p)) : corners(area(frame));
      pts.forEach((p, i) => (i ? g.lineTo(p.x, p.y) : g.moveTo(p.x, p.y)));
      g.closePath(); g.stroke();
    }
    if (dso) { const p = dsoNow(); g.strokeStyle = '#ff453a'; ring(p, 14); ring(p, 2); }
    if (target) {
      g.strokeStyle = '#00e5ff'; g.setLineDash([8 * step, 5 * step]); ring(target, 22); g.setLineDash([]);
      g.fillStyle = '#00e5ff'; g.font = 14 * step + 'px system-ui'; g.fillText('PUT DSO HERE', target.x - 50 * step, target.y - 28 * step);
    }
  }

  function drawStack() {
    if (S) paint(el('lvstack'), S.mean, S.out.w, S.out.h, +el('lvstretch').value, Math.max(1, Math.ceil(S.out.w / 1000)), S.cnt);
  }

  function beep() {
    if (!el('lvsound').checked || Date.now() - beeped < 10000) return;
    beeped = Date.now();
    audio = audio || new AudioContext();
    const o = audio.createOscillator(), g = audio.createGain();
    o.frequency.value = 880; g.gain.value = 0.2; o.connect(g); g.connect(audio.destination);
    o.start(); o.stop(audio.currentTime + 0.4);
  }

  /** Measures how fast the DSO drifts, picks the best place to put it and warns before it leaves. */
  function guide(f) {
    const p = dsoNow(), t = performance.now() / 1000, prev = track[track.length - 1];
    if (prev) {
      const dt = t - prev.t, ex = prev.x + (vel ? vel.x * dt : 0), ey = prev.y + (vel ? vel.y * dt : 0);
      if (Math.hypot(p.x - ex, p.y - ey) > 0.05 * f.W) track = [];   // moved by hand, not drift
    }
    if (paused) track = [];
    else track.push({ t, x: p.x, y: p.y });
    while (track.length > 2 && t - track[0].t > Math.max(90, 6 * exposure())) track.shift();
    if (track.length >= 4 && t - track[0].t >= 12) {
      const n = track.length, m = (k) => track.reduce((a, q) => a + q[k], 0) / n, mt = m('t'), mx = m('x'), my = m('y');
      let tt = 0, tx = 0, ty = 0;
      for (const q of track) { tt += (q.t - mt) ** 2; tx += (q.t - mt) * (q.x - mx); ty += (q.t - mt) * (q.y - my); }
      vel = { x: tx / tt, y: ty / tt };
    }
    const M = 0.1 * Math.min(f.W, f.H), speed = vel ? Math.hypot(vel.x, vel.y) : 0;
    let left = Infinity, lasts = 0;
    if (speed > 0.05) {
      const ux = vel.x / speed, uy = vel.y / speed;
      const s = Math.min((f.W / 2 - M) / Math.abs(ux || 1e-9), (f.H / 2 - M) / Math.abs(uy || 1e-9));
      target = { x: f.W / 2 - ux * s, y: f.H / 2 - uy * s };     // upstream edge: the longest path across the view
      lasts = 2 * s / speed;
      const edge = (pos, v, size) => v > 0 ? (size - M - pos) / v : v < 0 ? (M - pos) / v : Infinity;
      left = Math.max(0, Math.min(edge(p.x, vel.x, f.W), edge(p.y, vel.y, f.H)));
    }
    const out = p.x < M || p.y < M || p.x > f.W - M || p.y > f.H - M;
    const goal = target || { x: f.W / 2, y: f.H / 2 };
    const side = ((goal.y < f.H * 0.38 ? 'top ' : goal.y > f.H * 0.62 ? 'bottom ' : '') + (goal.x < f.W * 0.38 ? 'left' : goal.x > f.W * 0.62 ? 'right' : '')).trim() || 'centre';
    const on = target && Math.hypot(p.x - target.x, p.y - target.y) < 0.06 * f.W;
    const warn = !on && (out || left < Math.max(20, 3 * exposure()));
    el('lvalert').hidden = !(warn || paused);
    el('lvalert').textContent = paused
      ? (on ? '✔ DSO is on the target. Press Resume stacking.' : 'Paused. Move the DSO (red) to ' + (target ? 'the blue target' : 'the centre') + ' (' + side + ').')
      : '⚠ Recentre the DSO: ' + (out ? 'it is at the edge. ' : 'about ' + Math.round(left) + ' s left. ') + 'Pause, then move it to the ' + side + '.';
    if (warn && !paused) beep();
    return speed > 0.05 ? ' · drift ' + speed.toFixed(1) + ' px/s · from the target it stays about ' + Math.round(lasts) + ' s' : ' · measuring drift…';
  }

  function process(f) {
    frame = f;
    const floor = f.raw ? 0.03 : 1, k = +el('lvsens').value;
    let roi = ref ? follow(f) : area(f);
    stars = Stack.detect(f.L, f.W, f.H, roi, k, floor);
    let note = '', a = null;
    if (ref && ref.W === f.W && ref.H === f.H) {
      a = stars.length >= 4 ? Stack.align(ref.stars, stars, last) : null;
      if (!a) {
        roi = { x: 0, y: 0, w: f.W, h: f.H };
        stars = Stack.detect(f.L, f.W, f.H, roi, k, floor);
        a = Stack.align(ref.stars, stars, last);
      }
    } else if (!paused && stars.length >= 5) {
      reset();
      a = { T: I, matched: stars.length, rms: 0 };
      ref = { stars, roi, W: f.W, H: f.H };
      S = Stack.create(el('lvcrop').checked ? roi : { x: 0, y: 0, w: f.W, h: f.H });
      if (!dso) dso = { x: roi.x + roi.w / 2, y: roi.y + roi.h / 2 };
    }
    if (!a) { if (!paused) skipped++; note = ref ? 'frame not matched (blur, cloud, or the target is out of view)' : 'too few stars (lower the threshold or raise exposure/ISO)'; }
    else {
      last = { T: a.T, stars };
      note = a.matched + ' stars matched';
      if (!paused) {
        const diffs = new Float32Array(2000);
        for (let i = 0; i < 2000; i++) { const p = (roi.y + (i * 131 % (roi.h - 1))) * f.W + roi.x + (i * 71 % (roi.w - 1)); diffs[i] = Math.abs(f.L[p] - f.L[p + 1]); }
        diffs.sort();
        const noise = Math.max(floor, diffs[1000]);
        Stack.add(S, f.rgb, f.W, f.H, a.T, 1 / (noise * noise), el('lvclip').checked, floor * floor * 4);
        used++;
        drawStack();
      }
      if (dso) note += guide(f);
    }
    drawPreview();
    el('lvinfo').textContent = (paused ? 'PAUSED · ' : '') + 'Stacked ' + used + ' · rejected ' + skipped + ' · ' + (f.raw ? 'RAW ' : 'preview (no RAW) ') + f.W + '×' + f.H
      + (f.ms ? ' · ' + f.ms / 1000 + ' s' : '') + ' · ' + note;
  }

  async function loop() {
    while (running) {
      try {
        const r = await fetch(url('/live', { after: seq, exp: exposure() }));
        if (r.status === 204) { el('lvinfo').textContent = 'Waiting for the phone’s exposure… keep AstroCam open with the camera running.'; continue; }
        if (!r.ok) throw new Error(r.status === 404 ? 'update the phone app to the new version' : 'phone said ' + r.status);
        const f = decode(await r.arrayBuffer());
        seq = f.seq;
        if (running) process(f);
        await new Promise((z) => setTimeout(z, 0));
      } catch (e) {
        el('lvinfo').textContent = 'Live stacking stopped: ' + e.message;
        stop();
      }
    }
  }

  el('lvstart').onclick = () => {
    if (running) return stop();
    running = true; el('lvstart').textContent = 'Stop';
    audio = audio || new AudioContext();
    reset(); seq = 0; loop();
  };
  el('lvpause').onclick = () => {
    if (!running) return;
    paused = !paused; track = [];
    el('lvpause').textContent = paused ? 'Resume stacking' : 'Pause stacking';
    if (!paused) el('lvalert').hidden = true;
  };
  el('lvreset').onclick = reset;
  el('lvall').onclick = () => { sel = null; reset(); drawPreview(); };
  el('lvexp').oninput = () => { el('lvexpv').textContent = exposure() + ' s'; };
  el('lvexp').onchange = el('lvcrop').onchange = reset;
  el('lvstretch').oninput = drawStack;
  el('lvbright').oninput = drawPreview;

  const cv = el('lvprev');
  const at = (e) => { const b = cv.getBoundingClientRect(); return { x: Math.min(1, Math.max(0, (e.clientX - b.left) / b.width)), y: Math.min(1, Math.max(0, (e.clientY - b.top) / b.height)) }; };
  cv.onpointerdown = (e) => { drag = at(e); cv.setPointerCapture(e.pointerId); };
  cv.onpointerup = (e) => {
    if (!drag || !frame) return;
    const a = drag, p = at(e);
    drag = null;
    if (Math.abs(p.x - a.x) < 0.02 && Math.abs(p.y - a.y) < 0.02) {          // click: mark the DSO
      dso = Stack.apply(last ? invert(last.T) : I, { x: p.x * frame.W, y: p.y * frame.H });
      track = [];
    } else {
      sel = { x: Math.min(p.x, a.x), y: Math.min(p.y, a.y), w: Math.abs(p.x - a.x), h: Math.abs(p.y - a.y) };
      stars = []; reset();
    }
    drawPreview();
  };

  function save(blob, name) {
    const a = document.createElement('a');
    a.href = URL.createObjectURL(blob); a.download = name; a.click();
    setTimeout(() => URL.revokeObjectURL(a.href), 4000);
  }
  el('lvsave').onclick = () => {
    if (!S) return;
    const f = el('lvfmt').value, name = 'stack_' + Date.now() + '.';
    if (f === 'png' || f === 'jpg') {
      const full = document.createElement('canvas');
      paint(full, S.mean, S.out.w, S.out.h, +el('lvstretch').value, 1, S.cnt);
      full.toBlob((b) => save(b, name + f), f === 'png' ? 'image/png' : 'image/jpeg', 0.95);
    } else {
      const parts = f === 'fits' ? Stack.fits(S, used) : f === 'xisf' ? Stack.xisf(S) : Stack.tiff(S, f === 'tif32');
      save(new Blob(parts), name + (f.startsWith('tif') ? 'tif' : f));
    }
  };
})();
