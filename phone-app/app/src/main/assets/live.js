/* Live stacking: the phone only sends frames; detection, alignment and stacking all happen here on the PC. */
const Stack = (() => {
  const median = (a) => { a.sort(); return a[a.length >> 1] || 0; };

  /** Stars inside roi {x,y,w,h} of a luma image: local background, noise threshold, sub-pixel centroid. */
  function detect(src, W, H, roi, k, floor = 1, keep) {
    const C = new Float32Array(W * H), L = new Float32Array(W * H);
    const x0 = Math.max(1, roi.x - 6), y0 = Math.max(1, roi.y - 6), x1 = Math.min(W - 1, roi.x + roi.w + 6), y1 = Math.min(H - 1, roi.y + roi.h + 6);
    for (let y = y0; y < y1; y++) for (let x = x0, p = y * W + x0; x < x1; x++, p++)
      C[p] = Math.min(src[p], Math.max(src[p - 1], src[p + 1], src[p - W], src[p + W], src[p - W - 1], src[p - W + 1], src[p + W - 1], src[p + W + 1]));
    for (let y = y0 + 1; y < y1 - 1; y++) for (let x = x0 + 1, p = y * W + x; x < x1 - 1; x++, p++)
      L[p] = (4 * C[p] + 2 * (C[p - 1] + C[p + 1] + C[p - W] + C[p + W]) + C[p - W - 1] + C[p - W + 1] + C[p + W - 1] + C[p + W + 1]) / 16;
    const T = 32, nx = Math.ceil(roi.w / T), ny = Math.ceil(roi.h / T), bg = new Float32Array(nx * ny), sg = new Float32Array(nx * ny);
    for (let j = 0; j < ny; j++) for (let i = 0; i < nx; i++) {
      const v = [];
      for (let y = roi.y + j * T; y < Math.min(roi.y + (j + 1) * T, roi.y + roi.h); y += 2)
        for (let x = roi.x + i * T; x < Math.min(roi.x + (i + 1) * T, roi.x + roi.w); x += 2) v.push(L[y * W + x]);
      const s = Float32Array.from(v), m = median(s);
      bg[j * nx + i] = m;
      sg[j * nx + i] = Math.max(floor, 1.4826 * median(s.map((p) => Math.abs(p - m))));
    }
    const stars = [], R = 6, E = 14;
    for (let y = Math.max(roi.y, R); y < Math.min(roi.y + roi.h, H - R); y++)
      for (let x = Math.max(roi.x, R); x < Math.min(roi.x + roi.w, W - R); x++) {
        const t = ((y - roi.y) / T | 0) * nx + ((x - roi.x) / T | 0), p = y * W + x, v = L[p];
        if (v < bg[t] + k * sg[t] || (keep && !keep(x, y))) continue;
        if (v < L[p - 1] || v <= L[p + 1] || v < L[p - W] || v <= L[p + W] || v < L[p - W - 1] || v < L[p - W + 1] || v <= L[p + W - 1] || v <= L[p + W + 1]) continue;
        let sx = 0, sy = 0, f = 0, n = 0, xx = 0, yy = 0, xy = 0;
        for (let dy = -R; dy <= R; dy++) for (let dx = -R; dx <= R; dx++) {
          const d = L[p + dy * W + dx] - bg[t] - 1.5 * sg[t];
          if (d > 0) { sx += dx * d; sy += dy * d; f += d; n++; xx += dx * dx * d; yy += dy * dy * d; xy += dx * dy * d; }
        }
        if (n < 4 || n > 150) continue;
        const ring = [L[p - Math.min(E, x - x0 - 1)], L[p + Math.min(E, x1 - 2 - x)], L[p - W * Math.min(E, y - y0 - 1)], L[p + W * Math.min(E, y1 - 2 - y)]];
        const hi = Math.max(...ring), dark = Math.min(...ring);
        if (dark < 0.6 * hi && hi - dark > 6 * sg[t]) continue;       // step edge (eyepiece rim, roof, tree)              // hot pixel, or a big light / cloud
        const a = xx / f - (sx / f) ** 2, b = yy / f - (sy / f) ** 2, c = xy / f - (sx * sy) / (f * f);
        const mid = (a + b) / 2, dif = Math.hypot((a - b) / 2, c);
        stars.push({ x: x + sx / f, y: y + sy / f, f, fwhm: 2.355 * Math.sqrt(Math.max(0.05, mid)), elong: Math.sqrt((mid + dif) / Math.max(0.05, mid - dif)) });
      }
    stars.sort((a, b) => b.f - a.f);
    const out = [];
    for (const s of stars) { if (out.every((o) => Math.hypot(o.x - s.x, o.y - s.y) > 8)) out.push(s); if (out.length >= 60) break; }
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
  /** Visits every output pixel/channel that the frame covers, with the interpolated, sky-levelled value. */
  const cubic = (t, k) => {
    k[0] = ((-0.5 * t + 1) * t - 0.5) * t; k[1] = (1.5 * t - 2.5) * t * t + 1;
    k[2] = ((-1.5 * t + 2) * t + 0.5) * t; k[3] = (0.5 * t - 0.5) * t * t;
  };
  const kx = new Float64Array(4), ky = new Float64Array(4);
  function warp(S, r, visit) {
    const o = S.out, { data, W, H, T, off, gain = [1, 1, 1] } = r, row = W * 3;
    for (let y = 0; y < o.h; y++) for (let x = 0; x < o.w; x++) {
      const gx = x + o.x, gy = y + o.y, q = T[6] * gx + T[7] * gy + 1;
      const u = (T[0] * gx + T[1] * gy + T[2]) / q, v = (T[3] * gx + T[4] * gy + T[5]) / q;
      if (r.keep && !r.keep(u, v)) continue;       // outside the eyepiece area
      const x0 = Math.floor(u), y0 = Math.floor(v);
      if (x0 < 1 || y0 < 1 || x0 >= W - 2 || y0 >= H - 2) continue;
      const fx = u - x0, fy = v - y0, p = (y0 * W + x0) * 3;
      cubic(fx, kx); cubic(fy, ky);
      for (let c = 0; c < 3; c++) {
        let sum = 0;
        for (let j = 0; j < 4; j++) {
          const q = p + (j - 1) * row + c;
          sum += ky[j] * (kx[0] * data[q - 3] + kx[1] * data[q] + kx[2] * data[q + 3] + kx[3] * data[q + 6]);
        }
        const a = data[p + c], b = data[p + 3 + c], d = data[p + row + c], e = data[p + row + 3 + c];
        sum = Math.max(Math.min(a, b, d, e), Math.min(Math.max(a, b, d, e), sum));
        visit((y * o.w + x) * 3 + c, sum / 257 * gain[c] + off[c]);
      }
    }
  }
  /** r = {data (16-bit RGB), W, H, T, off, weight}. Records which pixels were accepted so it can be undone. */
  function add(S, r, clip, floor = 4) {
    const w = r.weight;
    r.used = new Uint8Array(S.mean.length);
    warp(S, r, (i, val) => {
      const d = val - S.mean[i];
      if (clip && S.cnt[i] >= 5) {
        const signal = S.sky0 ? Math.max(0, S.mean[i] - S.sky0[i % 3]) : 0;
        if (d * d > Math.max(6.25 * Math.max(floor, S.m2[i] / S.wsum[i]), 0.25 * signal * signal)) return;
      }   // kappa-sigma, kappa 2.5
      r.used[i] = 1; S.wsum[i] += w; S.cnt[i]++;
      S.mean[i] += d * w / S.wsum[i];
      S.m2[i] += w * d * (val - S.mean[i]);
    });
  }
  function remove(S, r) {
    const w = r.weight;
    warp(S, r, (i, val) => {
      if (!r.used[i]) return;
      if (--S.cnt[i] === 0) { S.mean[i] = S.m2[i] = S.wsum[i] = 0; return; }
      const left = S.wsum[i] - w, old = (S.mean[i] * S.wsum[i] - w * val) / left;
      S.m2[i] = Math.max(0, S.m2[i] - w * (val - old) * (val - S.mean[i]));
      S.mean[i] = old; S.wsum[i] = left;
    });
  }
  function sky(data, step = 101) {
    const t = field(data);
    const out = [0, 1, 2].map((c) => { const v = []; for (let i = 0; i + 2 < data.length; i += 3 * step) if (data[i + 1] > t) v.push(data[i + c]); return Float32Array.from(v).sort()[v.length >> 1]; });
    out.field = t > 0;
    out.ped = t ? Float32Array.from(data.filter((q, i) => i % 3003 === 1)).sort()[data.length / 3003 * 0.02 | 0] : 0;
    return out;
  }
  /** Fits a flat tilt to the sky (light pollution) and returns it per channel; dust and nebulae are left alone. */
  function gradient(d, w, h, c) {
    let pts = [];
    for (let j = 0; j < 12; j++) for (let i = 0; i < 16; i++) {
      const v = [];
      for (let y = j * h / 12 | 0; y < (j + 1) * h / 12; y += 4) for (let x = i * w / 16 | 0; x < (i + 1) * w / 16; x += 4) { const q = d[(y * w + x) * 3 + c]; if (q > 0) v.push(q); }
      if (v.length > 8) pts.push([(i + 0.5) / 16 - 0.5, (j + 0.5) / 12 - 0.5, v.sort((a, b) => a - b)[v.length >> 1]]);
    }
    let a = 0, b = 0, m = 0;
    for (let it = 0; it < 3 && pts.length > 6; it++) {
      m = pts.reduce((t, p) => t + p[2], 0) / pts.length;
      let xx = 0, yy = 0, xv = 0, yv = 0;
      for (const [x, y, v] of pts) { xx += x * x; yy += y * y; xv += x * (v - m); yv += y * (v - m); }
      a = xv / (xx || 1); b = yv / (yy || 1);
      const res = pts.map(([x, y, v]) => v - m - a * x - b * y), sd = Math.sqrt(res.reduce((t, e) => t + e * e, 0) / res.length);
      pts = pts.filter((p, i) => res[i] < 1.5 * sd + 1e-6);
    }
    return (x, y) => a * (x / w - 0.5) + b * (y / h - 0.5);
  }
  /** Eyepiece views: the circle (or rectangle), and a smooth surface fitted to its glow (stars and nebula are rejected). */
  function eyepiece(d, w, h, t) {
    let n = 0, cx = 0, cy = 0, x0 = w, x1 = -1, y0 = h, y1 = -1;
    for (let p = 0; p < w * h; p++) if (d[p * 3 + 1] > t) { const x = p % w, y = p / w | 0; n++; cx += x; cy += y; if (x < x0) x0 = x; if (x > x1) x1 = x; if (y < y0) y0 = y; if (y > y1) y1 = y; }
    cx /= n; cy /= n;
    // a circle fills about 79% of its bounding box, a rectangular area nearly all of it
    const rect = n > 0.93 * (x1 - x0 + 1) * (y1 - y0 + 1);
    let R = 0.965 * Math.sqrt(n / Math.PI), inside = (x, y) => (x - cx) ** 2 + (y - cy) ** 2 < R * R;
    if (rect) { cx = (x0 + x1) / 2; cy = (y0 + y1) / 2; R = Math.max(x1 - x0 + 1, y1 - y0 + 1) / 2; inside = (x, y) => x > x0 && x < x1 && y > y0 && y < y1; }
    const terms = (x, y) => { const u = (x - cx) / R, v = (y - cy) / R, a = []; for (let i = 0; i <= 4; i++) for (let j = 0; i + j <= 4; j++) a.push(u ** i * v ** j); return a; };
    const step = Math.max(4, R / 30 | 0);
    const surface = (c) => {
      let pts = [];
      for (let y = Math.max(0, cy - R | 0); y < Math.min(h - step, cy + R); y += step)
        for (let x = Math.max(0, cx - R | 0); x < Math.min(w - step, cx + R); x += step) {
          if (!inside(x, y) || !inside(x + step, y + step)) continue;
          const v = [];
          for (let j = 0; j < step; j += 2) for (let i = 0; i < step; i += 2) v.push(d[((y + j) * w + x + i) * 3 + c]);
          pts.push([terms(x + step / 2, y + step / 2), v.sort((a, b) => a - b)[v.length >> 1]]);
        }
      let k = new Array(15).fill(0);
      for (let it = 0; it < 6; it++) {
        const A = [...Array(15)].map(() => new Float64Array(16));
        for (const [q, v] of pts) for (let i = 0; i < 15; i++) { for (let j = 0; j < 15; j++) A[i][j] += q[i] * q[j]; A[i][15] += q[i] * v; }
        for (let i = 0; i < 15; i++) for (let r = 0; r < 15; r++) if (r !== i) { const m = A[r][i] / (A[i][i] || 1e-9); for (let j = i; j < 16; j++) A[r][j] -= m * A[i][j]; }
        k = A.map((r, i) => r[15] / (r[i] || 1e-9));
        const res = pts.map(([q, v]) => v - q.reduce((a, x, i) => a + x * k[i], 0)), sd = Math.sqrt(res.reduce((a, e) => a + e * e, 0) / res.length);
        if (it < 5) pts = pts.filter((p, i) => res[i] < 1.8 * sd && res[i] > -3 * sd);
      }
      return (x, y) => terms(x, y).reduce((a, q, i) => a + q * k[i], 0);
    };
    return { inside, surface };
  }
  /** PixInsight-style auto stretch (midtones transfer function), each channel on its own to neutralise colour. */
  function stretch(d, w, h, target, opt = {}) {
    const out = new Uint8ClampedArray(w * h * 4).fill(255), mtf = (m, x) => ((m - 1) * x) / ((2 * m - 1) * x - m), t = field(d);
    const eye = t ? eyepiece(d, w, h, t) : null, keep = (p) => !eye || eye.inside(p % w, p / w | 0);
    for (let c = 0; c < 3; c++) {
      const g = !opt.flat ? () => 0 : eye ? eye.surface(c) : gradient(d, w, h, c), v = [];
      for (let p = 0; p < w * h; p += 37) if (d[p * 3 + c] > 0 && keep(p)) v.push(d[p * 3 + c] - g(p % w, p / w | 0));
      const a = Float32Array.from(v).sort(), med = a[a.length >> 1] || 0;
      const sg = Math.max(0.02, 1.4826 * (Float32Array.from(a, (q) => Math.abs(q - med)).sort()[a.length >> 1] || 0));
      const lo = med - 2.8 * sg, range = Math.max(1, 255 - lo), m = mtf(target, Math.min(0.99, Math.max(1e-6, (med - lo) / range)));
      for (let y = 0, p = 0; y < h; y++) for (let x = 0; x < w; x++, p++) {
        let q = d[p * 3 + c] - g(x, y);
        if (opt.smooth && x && y && x < w - 1 && y < h - 1 && q < med + 4 * sg) {     // denoise only the faint parts
          let t = 0;
          for (let j = -1; j <= 1; j++) for (let i = -1; i <= 1; i++) t += d[(p + j * w + i) * 3 + c];
          q = t / 9 - g(x, y);
        }
        const n = Math.min(1, Math.max(0, (q - lo) / range));
        out[p * 4 + c] = keep(p) ? 255 * mtf(m, n) : 0;
      }
    }
    return out;
  }
  /** Cosmetic correction: a lone pixel far above or below all 8 neighbours is a sensor defect, not a star. */
  function cosmetic(rgb, W, H) {
    const src = rgb.slice(), row = W * 3, around = [-row - 3, -row, -row + 3, -3, 3, row - 3, row, row + 3], v = new Array(8);
    let fixed = 0;
    for (let c = 0; c < 3; c++) {
      const d = [];
      for (let i = c; i < src.length - 3; i += 3 * 101) d.push(Math.abs(src[i + 3] - src[i]));
      const sg = Math.max(0.02, d.sort((a, b) => a - b)[d.length >> 1]);
      for (let y = 1; y < H - 1; y++) for (let x = 1, i = (y * W + 1) * 3 + c; x < W - 1; x++, i += 3) {
        let max = -1e9, min = 1e9;
        for (let k = 0; k < 8; k++) { const q = src[i + around[k]]; v[k] = q; if (q > max) max = q; if (q < min) min = q; }
        if (src[i] > max + 4 * sg || src[i] < min - 4 * sg) {
          v.sort((a, b) => a - b);
          const med = (v[3] + v[4]) / 2, jump = src[i] - med, near = jump > 0 ? max - med : min - med;
          if (Math.abs(near) < 0.25 * Math.abs(jump) + 2 * sg) { rgb[i] = med; fixed++; }   // a star's neighbours are lit too
        }
      }
    }
    return fixed;
  }
  /** Threshold separating an eyepiece circle from the black around it; 0 when the whole frame is sky. */
  function field(d) {
    const v = [];
    for (let i = 0; i + 2 < d.length; i += 3 * 101) v.push(d[i + 1]);
    v.sort((a, b) => a - b);
    const ped = v[v.length * 0.02 | 0], t = ped + 0.25 * (v[v.length * 0.95 | 0] - ped), inside = v.filter((q) => q > t), out = v.length - inside.length;
    return out > 0.15 * v.length && inside.length > 0.08 * v.length && v[out >> 1] - ped < 0.2 * (inside[inside.length >> 1] - ped) ? t : 0;
  }
  /** Moves red and blue onto green, measured on the stars (removes coloured edges). */
  function rgbAlign(d, w, h, stars) {
    const out = d.slice(), R = 5;
    const centre = (c, x, y) => {
      const v = [];
      for (let j = -R; j <= R; j++) for (let i = -R; i <= R; i++) v.push(d[((y + j) * w + x + i) * 3 + c]);
      const base = [...v].sort((a, b) => a - b)[v.length >> 1], cut = base + 0.2 * (Math.max(...v) - base);
      let sx = 0, sy = 0, f = 0, k = 0;
      for (let j = -R; j <= R; j++) for (let i = -R; i <= R; i++) { const q = v[k++] - cut; if (q > 0) { sx += q * i; sy += q * j; f += q; } }
      return f ? [sx / f, sy / f] : null;
    };
    const pts = stars.map((p) => [Math.round(p.x), Math.round(p.y)]).filter(([x, y]) => x > R + 1 && y > R + 1 && x < w - R - 2 && y < h - R - 2).slice(0, 20);
    for (const c of [0, 2]) {
      const dx = [], dy = [];
      for (const [x, y] of pts) { const a = centre(c, x, y), g = centre(1, x, y); if (a && g) { dx.push(a[0] - g[0]); dy.push(a[1] - g[1]); } }
      if (dx.length < 5) continue;
      const mid = (v) => Math.max(-1.5, Math.min(1.5, v.sort((a, b) => a - b)[v.length >> 1])), ox = mid(dx), oy = mid(dy);
      for (let y = 2; y < h - 2; y++) for (let x = 2; x < w - 2; x++) {
        const u = x + ox, v = y + oy, x0 = Math.floor(u), y0 = Math.floor(v), fx = u - x0, fy = v - y0, p = (y0 * w + x0) * 3 + c, row = w * 3;
        out[(y * w + x) * 3 + c] = (d[p] * (1 - fx) + d[p + 3] * fx) * (1 - fy) + (d[p + row] * (1 - fx) + d[p + row + 3] * fx) * fy;
      }
    }
    return out;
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
  return { refine, rgbAlign, cosmetic, field, detect, align, create, add, remove, sky, stretch, apply, fits, xisf, tiff };
})();
if (typeof module !== 'undefined') module.exports = Stack;

if (typeof document !== 'undefined') (() => {
  const el = (id) => document.getElementById(id);
  const EXPS = [1 / 1000, 1 / 500, 1 / 250, 1 / 125, 1 / 100, 1 / 60, 1 / 30, 1 / 15, 1 / 8, 1 / 4, 0.4, 0.5, 0.6, 0.8, 1, 2, 4, 8, 16, 32, 60, 120], I = [1, 0, 0, 0, 1, 0, 0, 0];
  const fmtExp = (s) => (s < 0.35 ? '1/' + Math.round(1 / s) : String(+s.toFixed(2))) + ' s';
  let phase = 'idle', token = 0, paused = false, frame = null, area = null, base = null, tool = 'move', areaShape = 'circle', drag = null, pic = null, marks = [], count = 0, S = null, ref = null, last = null, stars = [];
  let history = [], fwhms = [], used = 0, skipped = 0, seq = 0, dso = null, track = [], vel = null, target = null, beeped = 0, audio = null;
  // held = the person left this panel/app: stop asking the camera for frames. saving/modal also freeze the loop.
  let held = false, heldWhy = '', pauseWhy = '', saving = false, modal = null, lastFrameAt = 0, lastAuto = Date.now(), autoUsed = 0, prevExp = '1';
  const exposure = () => EXPS[+el('lvexp').value];

  const clear = () => { history = []; fwhms = []; marks = []; S = null; ref = null; last = null; track = []; vel = null; target = null; used = skipped = count = 0; el('lvalert').hidden = true; el('lvundo').disabled = true; el('lvlog').textContent = ''; el('lvstack').width = 0; };
  function log(cls, label, text) {
    const d = document.createElement('div'), b = document.createElement('b');
    b.className = cls; b.textContent = label + ' · '; d.append(b, text); el('lvlog').prepend(d);
    while (el('lvlog').children.length > 300) el('lvlog').lastChild.remove();
  }
  /** idle -> grab (waiting for the base image) -> setup (tweaking) -> stack. */
  function setPhase(p) {
    phase = p; const setup = p === 'setup';
    el('lvstart').textContent = p === 'idle' ? 'Start live stacking' : 'Stop';
    el('lvgo').hidden = !setup; el('lvtools').hidden = !setup; el('lvrebase').hidden = p === 'idle' || p === 'grab';
    el('lvpause').disabled = p !== 'stack'; el('lvbasebox').hidden = p !== 'stack' && !S;
    el('lvprevcap').textContent = setup ? 'Base image: tweak it, then press Start stacking' : 'Camera preview (green = found, red dashed = missed)';
    el('lvprev').parentNode.parentNode.style.flexBasis = setup ? '100%' : '0';
    el('lvprev').style.maxHeight = setup ? '70vh' : '38vh';
    if (!setup) { el('lvzoom').value = '1'; el('lvprev').style.width = ''; el('lvprev').style.maxWidth = '100%'; pickTool('move'); }
  }
  function pickTool(t, shape) {
    tool = t; if (shape) areaShape = shape;
    el('lvprev').style.touchAction = t === 'move' ? 'auto' : 'none';
    document.querySelectorAll('[data-tool]').forEach((b) => b.setAttribute('aria-pressed', b.dataset.tool === t && (!b.dataset.shape || b.dataset.shape === areaShape)));
  }
  const stop = () => { token++; paused = false; pauseWhy = ''; el('lvpause').textContent = 'Pause stacking'; setPhase('idle'); };
  window.liveEnable = (on) => {
    el('lvstart').disabled = !on; el('lvpause').disabled = !on || phase !== 'stack';
    el('lvhint').hidden = on;
    if (!on && phase !== 'idle') stop();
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
    if (raw) { Stack.cosmetic(rgb, W, H); for (let p = 0; p < W * H; p++) L[p] = (rgb[p * 3] + 2 * rgb[p * 3 + 1] + rgb[p * 3 + 2]) / 4; }
    return { seq: h.getUint32(4), W, H, rgb, L, raw, ms };
  }

  const inside = (x, y) => !area || (area.shape === 'rect' ? x >= area.x && x <= area.x + area.w && y >= area.y && y <= area.y + area.h : Math.hypot(x - area.x, y - area.y) <= area.r);
  const areaMid = () => area.shape === 'rect' ? { x: area.x + area.w / 2, y: area.y + area.h / 2 } : { x: area.x, y: area.y };
  const near = (a, b, d) => Math.hypot(a.x - b.x, a.y - b.y) <= d;
  function bounds(f) {
    if (!area) return { x: 0, y: 0, w: f.W, h: f.H };
    const rect = area.shape === 'rect', rx = rect ? area.w : area.r, ry = rect ? area.h : area.r, ox = rect ? area.x : area.x - area.r, oy = rect ? area.y : area.y - area.r;
    const x = Math.max(0, Math.floor(ox)), y = Math.max(0, Math.floor(oy));
    return { x, y, w: Math.min(f.W, Math.ceil(ox + (rect ? rx : 2 * rx))) - x, h: Math.min(f.H, Math.ceil(oy + (rect ? ry : 2 * ry))) - y };
  }
  const detectIn = (f) => Stack.detect(f.L, f.W, f.H, bounds(f), +el('lvsens').value, f.raw ? 0.03 : 1, inside);
  const baseStars = () => [...base.added.filter((p) => inside(p.x, p.y)), ...base.auto.filter((s) => !base.erased.some((e) => near(e, s, 6)) && !base.added.some((m) => near(m, s, 6)))];
  /** Brightest spot within r of (x, y), or null if nothing stands out from the sky there. */
  function snap(f, x, y, r) {
    x = Math.round(x); y = Math.round(y);
    if (!(x > r + 5 && y > r + 5 && x < f.W - r - 6 && y < f.H - r - 6)) return null;
    const v = []; let best = -1, bx = x, by = y;
    for (let j = y - r; j <= y + r; j++) for (let i = x - r; i <= x + r; i++) {
      const p = j * f.W + i, m = (f.L[p] * 2 + f.L[p - 1] + f.L[p + 1] + f.L[p - f.W] + f.L[p + f.W]) / 6;
      v.push(m); if (m > best) { best = m; bx = i; by = j; }
    }
    v.sort((a, b) => a - b);
    const bg = v[v.length >> 1], sg = Math.max(f.raw ? 0.03 : 1, 1.4826 * (bg - v[v.length * 0.16 | 0]));
    if (best - bg < 4 * sg) return null;
    let sx = 0, sy = 0, w = 0;
    for (let j = -4; j <= 4; j++) for (let i = -4; i <= 4; i++) { const q = f.L[(by + j) * f.W + bx + i] - bg - 1.5 * sg; if (q > 0) { sx += i * q; sy += j * q; w += q; } }
    return w ? { x: bx + sx / w, y: by + sy / w } : null;
  }
  const med = (list, k) => { const v = list.slice(0, 25).map((s) => s[k]).filter((q) => q !== undefined).sort((a, b) => a - b); return v[v.length >> 1] || 0; };

  function invert(h) {
    const [a, b, c, d, e, f, g, k] = h, n = e - f * k;
    const m = [n, c * k - b, b * f - c * e, f * g - d, a - c * g, c * d - a * f, d * k - e * g, b * g - a * k, a * e - b * d];
    return m.slice(0, 8).map((v) => v / m[8]);
  }
  const dsoNow = () => Stack.apply(last ? last.T : I, dso);

  /** Draws data with an automatic stretch; step downsamples large frames for display. */
  function paint(cv, data, W, H, target, step, opt) {
    const w = Math.floor(W / step), h = Math.floor(H / step);
    let d = data;
    if (step > 1) {                       // average blocks, which also lowers noise in the view
      d = new Float32Array(w * h * 3);
      for (let y = 0; y < h * step; y++) for (let x = 0; x < w * step; x++)
        for (let c = 0; c < 3; c++) d[((y / step | 0) * w + (x / step | 0)) * 3 + c] += data[(y * W + x) * 3 + c] / (step * step);
    }
    cv.width = w; cv.height = h;
    const g = cv.getContext('2d'), im = g.createImageData(w, h);
    im.data.set(Stack.stretch(d, w, h, target, opt));
    g.putImageData(im, 0, 0);
    return g;
  }
  const level = () => 0.06 + +el('lvstretch').value / 150;
  const look = () => ({ flat: el('lvflat').checked, smooth: el('lvsmooth').checked });

  function ring(g, p, r, colour, step, dash) {
    g.strokeStyle = colour; g.setLineDash(dash ? [6 * step, 4 * step] : []); g.beginPath(); g.arc(p.x, p.y, r, 0, 7); g.stroke(); g.setLineDash([]);
  }
  function drawPreview() {
    if (!frame) return;
    const cv = el('lvprev'), { W, H, rgb } = frame, step = Math.max(1, Math.ceil(W / 1400)), bright = +el('lvbright').value;
    let g = cv.getContext('2d');
    if (!pic || pic.f !== frame || pic.bright !== bright) {
      g = paint(cv, rgb, W, H, 0.05 + bright * 0.05, step);
      pic = { f: frame, bright, step, im: g.getImageData(0, 0, cv.width, cv.height) };
    } else g.putImageData(pic.im, 0, 0);
    g.save(); g.scale(1 / step, 1 / step);
    const u = (cv.width / (cv.clientWidth || cv.width)) * step;
    g.lineWidth = 1.5 * u;
    if (area && area.shape === 'rect') { g.strokeStyle = '#fff'; g.setLineDash([6 * u, 4 * u]); g.strokeRect(area.x, area.y, area.w, area.h); g.setLineDash([]); }
    else if (area) ring(g, area, area.r, '#fff', u, true);
    if (phase === 'setup') {
      const list = baseStars();
      for (const s of list) ring(g, s, 8 * u, base.added.includes(s) ? '#4cc9ff' : '#ffc23d', u);
      el('lvgo').disabled = list.length < 5;
      el('lvinfo').textContent = list.length + ' stars on the base image' + (list.length < 5 ? '. At least 5 are needed: lower the threshold or mark more.' : '. Press Start stacking when ready.');
    } else for (const m of marks) ring(g, m, 8 * u, m.found ? '#34d399' : '#ff453a', u, !m.found);
    if (dso) { const p = dsoNow(); ring(g, p, 14 * u, '#ff453a', u); ring(g, p, 2 * u, '#ff453a', u); }
    if (target && dso) {
      if (paused) { const q = dsoNow(); g.strokeStyle = '#00e5ff'; g.setLineDash([4 * u, 6 * u]); g.beginPath(); g.moveTo(q.x, q.y); g.lineTo(target.x, target.y); g.stroke(); g.setLineDash([]); }
      ring(g, target, 22 * u, '#00e5ff', u, true);
      g.fillStyle = '#00e5ff'; g.font = 14 * u + 'px system-ui';
      const tx = Math.max(4 * u, Math.min(frame.W - 110 * u, target.x - 50 * u)), ty = target.y - 28 * u > 16 * u ? target.y - 28 * u : target.y + 40 * u;
      g.fillText('PUT DSO HERE', tx, ty);
    }
    g.restore();
  }
  function drawBase() {
    const f = base.f, step = Math.max(1, Math.ceil(f.W / 1000)), g = paint(el('lvbase'), f.rgb, f.W, f.H, 0.05 + +el('lvbright').value * 0.05, step);
    g.scale(1 / step, 1 / step); g.lineWidth = 2 * step;
    for (const s of ref.stars) ring(g, s, 8 * step, '#34d399', step);
  }

  /** The stack with its colour channels registered; used for the screen and saved files. */
  const finished = () => ({ out: S.out, cnt: S.cnt, mean: Stack.rgbAlign(S.mean, S.out.w, S.out.h, ref.stars.map((p) => ({ x: p.x - S.out.x, y: p.y - S.out.y }))) });
  function drawStack() {
    if (S) paint(el('lvstack'), finished().mean, S.out.w, S.out.h, level(), Math.max(1, Math.ceil(S.out.w / (el('lvsize').value === 'small' ? 1000 : 2100))), look());
  }

  function beep() {
    if (!el('lvsound').checked || Date.now() - beeped < 10000) return;
    beeped = Date.now();
    audio = audio || new AudioContext();
    const o = audio.createOscillator(), g = audio.createGain();
    o.frequency.value = 880; g.gain.value = 0.2; o.connect(g); g.connect(audio.destination);
    o.start(); o.stop(audio.currentTime + 0.4);
  }

  /** The area the DSO must stay in: the eyepiece circle / rectangle chosen with area select, else the whole frame. */
  function region(f) {
    if (!area) return { cx: f.W / 2, cy: f.H / 2, hw: f.W / 2, hh: f.H / 2, round: false };
    if (area.shape === 'rect') return { cx: area.x + area.w / 2, cy: area.y + area.h / 2, hw: area.w / 2, hh: area.h / 2, round: false };
    return { cx: area.x, cy: area.y, hw: area.r, hh: area.r, round: true };
  }

  /** Measures how fast the DSO drifts, picks the best place INSIDE the chosen area to put it and warns before it leaves. */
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
    const g = region(f), M = Math.min(0.2 * Math.min(g.hw, g.hh), Math.min(g.hw, g.hh) - 6), ihw = g.hw - Math.max(0, M), ihh = g.hh - Math.max(0, M);   // safe zone = area minus a margin
    const speed = vel ? Math.hypot(vel.x, vel.y) : 0;
    let left = Infinity, lasts = 0;
    if (speed > 0.05) {
      const ux = vel.x / speed, uy = vel.y / speed;
      // upstream edge of the safe zone: the longest path across the area, so the DSO crosses it as slowly as possible
      const s = g.round ? ihw : Math.min(ihw / Math.abs(ux || 1e-9), ihh / Math.abs(uy || 1e-9));
      target = { x: g.cx - ux * s, y: g.cy - uy * s };
      lasts = 2 * s / speed;
      if (g.round) {                    // time until the DSO leaves the safe circle
        const dx = p.x - g.cx, dy = p.y - g.cy, qa = vel.x ** 2 + vel.y ** 2, qb = 2 * (dx * vel.x + dy * vel.y), qc = dx * dx + dy * dy - ihw * ihw;
        left = qc >= 0 ? 0 : Math.max(0, (-qb + Math.sqrt(qb * qb - 4 * qa * qc)) / (2 * qa));
      } else {
        const edge = (pos, c, half, v) => v > 0 ? (c + half - pos) / v : v < 0 ? (c - half - pos) / v : Infinity;
        left = Math.max(0, Math.min(edge(p.x, g.cx, ihw, vel.x), edge(p.y, g.cy, ihh, vel.y)));
      }
    } else if (!target) target = { x: g.cx, y: g.cy };
    const out = g.round ? Math.hypot(p.x - g.cx, p.y - g.cy) > ihw : Math.abs(p.x - g.cx) > ihw || Math.abs(p.y - g.cy) > ihh;
    const goal = target, dxn = (goal.x - g.cx) / g.hw, dyn = (goal.y - g.cy) / g.hh;
    const side = ((dyn < -0.25 ? 'top ' : dyn > 0.25 ? 'bottom ' : '') + (dxn < -0.25 ? 'left' : dxn > 0.25 ? 'right' : '')).trim() || 'centre';
    const on = Math.hypot(p.x - target.x, p.y - target.y) < Math.max(10, 0.12 * Math.min(g.hw, g.hh));
    const where = area ? 'the ' + (g.round ? 'circle' : 'rectangle') : 'the view';
    const warn = !on && (out || left < Math.max(20, 3 * exposure()));
    el('lvalert').hidden = !(warn || paused);
    if (!warn && !paused) return speed > 0.05 ? ' · drift ' + speed.toFixed(1) + ' px/s · from the target it stays about ' + Math.round(lasts) + ' s' : ' · measuring drift…';
    el('lvalert').textContent = paused
      ? 'Paused' + (pauseWhy ? ' (' + pauseWhy + ')' : '') + '. ' + (on ? '✔ DSO is on the target. Press Resume stacking.' : 'Move the DSO (red) onto the cyan circle in ' + where + ' (' + side + ').')
      : '⚠ Recentre the DSO: ' + (out ? 'it is at the edge of ' + where + '. ' : 'about ' + Math.round(left) + ' s left in ' + where + '. ') + 'Pause, then move it to the cyan circle (' + side + ').';
    if (warn && !paused) beep();
    return speed > 0.05 ? ' · drift ' + speed.toFixed(1) + ' px/s · from the target it stays about ' + Math.round(lasts) + ' s' : ' · measuring drift…';
  }

  /** Adds one aligned frame to the stack and returns its noise. */
  function addFrame(f, T, fwhm) {
    const floor = f.raw ? 0.03 : 1, roi = bounds(f), diffs = new Float32Array(2000);
    for (let i = 0; i < 2000; i++) { const p = (roi.y + (i * 131 % (roi.h - 1))) * f.W + roi.x + (i * 71 % (roi.w - 1)); diffs[i] = Math.abs(f.L[p] - f.L[p + 1]); }
    diffs.sort();
    const noise = Math.max(floor, diffs[1000]), level0 = Stack.sky(f.rgb);
    ref.sky = ref.sky || level0;
    S.sky0 = ref.sky;
    const data = new Uint16Array(f.rgb.length);
    for (let i = 0; i < data.length; i++) data[i] = f.rgb[i] * 257 + 0.5;
    const rec = { data, W: f.W, H: f.H, T, keep: area ? inside : null,
      off: ref.sky.map((v, c) => level0.field ? level0.ped * (1 - (v - level0.ped) / (level0[c] - level0.ped)) : v - level0[c]),
      gain: ref.sky.map((v, c) => level0.field ? (v - level0.ped) / (level0[c] - level0.ped) : 1), weight: 1 / (noise * noise * fwhm * fwhm) };
    Stack.add(S, rec, el('lvclip').checked, floor * floor * 4);
    history.push(rec); fwhms.push(fwhm);
    if (history.length > (window.liveUndo || 8)) history.shift();
    el('lvundo').disabled = false; used++;
    drawStack();
    return noise;
  }

  /** Start (or restart) the stack from the base image and the stars chosen on it. */
  function startStack() {
    const f = base.f, list = baseStars();
    if (list.length < 5) return;
    clear(); setPhase('stack'); lastFrameAt = 0;
    ref = { stars: list, W: f.W, H: f.H, raw: f.raw };
    last = { T: I, stars: list };
    S = Stack.create(el('lvcrop').checked ? bounds(f) : { x: 0, y: 0, w: f.W, h: f.H });
    dso = dso || (area ? areaMid() : { x: f.W / 2, y: f.H / 2 });
    marks = list.map((p) => ({ ...p, found: true }));
    addFrame(f, I, med(list, 'fwhm') || 3);
    drawBase(); drawPreview();
    log('ok', 'Base', 'stacked with ' + list.length + ' stars' + (med(list, 'elong') > 2 ? '. Its stars look trailed; take a new base image if the result is soft' : ''));
    el('lvinfo').textContent = 'Stacking… waiting for the next frame.';
  }

  function process(f) {
    frame = f;
    const n = 'Frame ' + (++count);
    if (f.W !== ref.W || f.H !== ref.H || f.raw !== ref.raw) { skipped++; marks = []; log('warn', n, 'skipped: frame size or type changed. Take a new base image'); drawPreview(); return; }
    let stars = detectIn(f), note = '';
    // Look for each base star where it is expected, including faint ones the detector missed.
    const expected = (T, r) => ref.stars.map((s) => { const p = Stack.apply(T, s); return snap(f, p.x, p.y, r); }).filter((q) => q && inside(q.x, q.y));
    const plus = (extra) => [...extra.filter((q) => !stars.some((s) => near(s, q, 6))), ...stars];
    let a = stars.length >= 4 ? Stack.align(ref.stars, stars, last) : null;
    if (!a) { const all = plus(expected(last.T, 12)); a = Stack.align(ref.stars, all, last); if (a) stars = all; }
    if (a) { stars = plus(expected(a.T, 4)); a = Stack.refine(a.T, ref.stars, stars) || a; }
    const T = a ? a.T : last.T;
    marks = ref.stars.map((s) => { const p = Stack.apply(T, s); return { ...p, found: !!a && stars.some((c) => near(c, p, 2.5)) }; });
    const found = marks.filter((m) => m.found).length;
    if (!a) {
      if (!paused) skipped++;
      note = 'stars did not match (' + stars.length + ' seen): blur, cloud or moved out of view';
      log('warn', n, (paused ? 'paused: ' : 'skipped: ') + note);
    } else {
      last = { T: a.T, stars };
      note = found + ' of ' + ref.stars.length + ' base stars found';
      const fwhm = med(stars, 'fwhm') || 3, elong = med(stars, 'elong'), sorted = [...fwhms].sort((x, y) => x - y), usual = sorted[sorted.length >> 1] || fwhm;
      if (paused) log('mute', n, 'paused, not stacked: ' + note);
      else if (elong > 2 || fwhm > 1.5 * usual) { skipped++; log('warn', n, 'skipped, blurred or trailed: width ' + fwhm.toFixed(1) + ' px, elongation ' + elong.toFixed(2)); }
      else {
        const noise = addFrame(f, a.T, fwhm);
        log('ok', n, 'stacked: ' + note + ', error ' + a.rms.toFixed(2) + ' px, noise ' + noise.toFixed(2));
      }
      if (dso) note += guide(f);
    }
    drawPreview();
    el('lvinfo').textContent = (paused ? 'PAUSED' + (pauseWhy ? ' (' + pauseWhy + ')' : '') + ' · ' : '') + 'Stacked ' + used + ' · rejected ' + skipped + ' · ' + (f.raw ? 'RAW ' : 'preview (no RAW) ') + f.W + '×' + f.H
      + (f.ms ? ' · ' + f.ms / 1000 + ' s' : '') + ' · ' + note;
  }

  const sleep = (ms) => new Promise((z) => setTimeout(z, ms));
  const hasStack = () => !!S && !!ref && used > 1;
  /** Pauses stacking by itself (the person did not press Pause) and says why. */
  function autoPause(why) {
    if (phase !== 'stack' || paused) return;
    paused = true; pauseWhy = why; track = [];
    el('lvpause').textContent = 'Resume stacking';
    log('warn', 'Auto-pause', why + '. Your stack is kept: check the DSO, then press Resume stacking');
    el('lvalert').hidden = false;
    el('lvalert').textContent = 'Paused (' + why + '). Put the DSO (red) on the cyan circle, then press Resume stacking.';
  }

  /** Fetches frames: just one for the base image, then continuously while stacking. */
  async function loop(mine) {
    let stale = phase === 'grab';   // the phone can answer first with a leftover frame: never use it as the base
    while (mine === token && phase !== 'setup') {
      if (held || saving || modal) { await sleep(250); continue; }   // left the panel/app, writing a file or asking: do not take frames
      try {
        const r = await fetch(url('/live', { after: seq, exp: exposure() }));
        if (mine !== token) return;
        if (held || saving || modal) continue;
        if (r.status === 204) { el('lvinfo').textContent = 'Waiting for the phone’s exposure… keep AstroCam open with the camera running.'; await sleep(200); continue; }
        if (!r.ok) throw new Error(r.status === 404 ? 'update the phone app to the new version' : 'phone said ' + r.status);
        const f = decode(await r.arrayBuffer());
        if (mine !== token) return;
        seq = f.seq;
        if (stale) { stale = false; continue; }
        const now = Date.now();
        // Frames stopped for a long time (app in the background, phone slept, camera restarted): do not silently add the sky that moved meanwhile
        if (phase === 'stack' && !paused && lastFrameAt && now - lastFrameAt > Math.max(25000, 4000 * exposure() + 15000)) autoPause('frames stopped for ' + Math.round((now - lastFrameAt) / 1000) + ' s');
        lastFrameAt = now;
        if (phase === 'grab') {
          frame = f; base = { f, auto: detectIn(f), added: [], erased: [] };
          setPhase('setup'); drawPreview();
        } else process(f);
        if (phase === 'stack' && !paused && used > 1 && used !== autoUsed && Date.now() - lastAuto > 600000) await saveSession('autosave', true);
        await sleep(0);
      } catch (e) {
        if (mine !== token) return;
        log('err', 'Error', e.message);
        if (phase !== 'stack' || /update the phone app/.test(e.message)) { el('lvinfo').textContent = 'Live stacking stopped: ' + e.message; stop(); return; }
        // A hiccup must not end the session: keep the stack, pause and try again
        autoPause('problem: ' + e.message);
        el('lvinfo').textContent = 'Problem: ' + e.message + ' · paused, trying again…';
        await sleep(1500);
      }
    }
  }

  function grab() {
    token++; clear(); base = null; dso = null; paused = false; pauseWhy = ''; held = false; heldWhy = ''; lastFrameAt = 0; el('lvpause').textContent = 'Pause stacking';
    setPhase('grab'); el('lvinfo').textContent = 'Taking the base image…'; loop(token);
  }

  // ---------- small dialog (the WebView has no confirm()) ----------
  function ask(title, text, buttons) {
    return new Promise((done) => {
      if (modal) modal.close(0);
      const wrap = document.createElement('div'), box = document.createElement('div'), h = document.createElement('b'), p = document.createElement('p'), row = document.createElement('div');
      wrap.style.cssText = 'position:fixed;inset:0;background:rgba(0,0,0,.75);z-index:99;display:flex;align-items:center;justify-content:center;padding:18px';
      box.style.cssText = 'background:#14171e;border:1px solid #232734;border-radius:14px;padding:16px;max-width:460px;width:100%;max-height:90vh;overflow:auto';
      h.textContent = title; h.style.fontSize = '17px';
      p.textContent = text; p.style.cssText = 'color:#eceef2;line-height:1.45;margin:10px 0 14px';
      row.style.cssText = 'display:flex;gap:8px;flex-wrap:wrap;justify-content:flex-end';
      const close = (i) => { wrap.remove(); modal = null; lastFrameAt = 0; done(i); };
      buttons.forEach((label, i) => { const b = document.createElement('button'); b.textContent = label; if (i === 0) b.className = 'primary'; b.onclick = () => close(i); row.append(b); });
      box.append(h, p, row); wrap.append(box); document.body.append(wrap);
      modal = { close };
    });
  }
  const say = (t) => { const n = el('saved'); if (n) n.textContent = t; };
  const stamp = () => { const d = new Date(), z = (n) => String(n).padStart(2, '0'); return d.getFullYear() + z(d.getMonth() + 1) + z(d.getDate()) + '_' + z(d.getHours()) + z(d.getMinutes()) + z(d.getSeconds()); };
  const b64 = (u8) => new Promise((done, fail) => { const r = new FileReader(); r.onload = () => done(r.result.split(',')[1]); r.onerror = fail; r.readAsDataURL(new Blob([u8])); });

  /** Writes a Blob to the phone's save folder through Android and waits until it is really saved. */
  async function writeBlob(blob, name) {
    const b = window.AndroidBridge;
    if (!b || !b.beginSave) { save(blob, name); return name; }
    if (!b.beginSave(name, blob.type || 'application/octet-stream')) throw new Error('cannot create the file');
    for (let o = 0; o < blob.size; o += 786432) {
      const data = await new Promise((done, fail) => { const r = new FileReader(); r.onload = () => done(r.result.split(',')[1]); r.onerror = fail; r.readAsDataURL(blob.slice(o, o + 786432)); });
      if (!b.appendSave(data)) throw new Error('write failed');
    }
    const res = b.finishSave();
    if (!res.startsWith('SAVED:')) throw new Error(res);
    return res.slice(6);
  }
  /** Safety copy of the current stack as FITS (32-bit float), saved in the normal save folder. */
  async function backupFits() {
    if (!S || !ref) return false;
    try {
      el('lvinfo').textContent = 'Saving a FITS backup of your stack…';
      const name = await writeBlob(new Blob(Stack.fits(finished(), used)), 'stack_backup_' + stamp() + '.fits');
      say('Backup saved: ' + name); log('ok', 'Backup', 'FITS backup saved as ' + name);
      return true;
    } catch (e) { log('err', 'Backup', 'FITS backup failed: ' + e.message); return false; }
  }
  /** Asks before anything that would end or erase the stack. Returns true when the action may go ahead (backup done first). */
  async function guard(what, effect) {
    if (!hasStack()) return true;
    const c = await ask('This will ' + what, used + ' frames are stacked. ' + effect + ' If you continue, a FITS backup of your stack is saved first.', ['Cancel', 'Continue']);
    if (c !== 1) return false;
    if (await backupFits()) return true;
    return (await ask('The FITS backup failed', 'Your stack could not be saved as FITS (check the save folder and free space). Continue without a backup?', ['Cancel', 'Continue without backup'])) === 1;
  }

  // ---------- sessions: save the stack to the phone and carry on another night ----------
  const MAGIC = 'ACSESS01';
  const sessionApi = () => { const b = window.AndroidBridge; return b && b.sessionBegin ? b : null; };
  /** File: "ACSESS01", header length, header JSON, then mean, m2, wsum (float32) and cnt (uint16) of the stack. */
  async function saveSession(name, quiet) {
    const b = sessionApi();
    if (!S || !ref || !b) { if (!quiet) say('Nothing to save yet.'); return false; }
    if (saving) return false;
    saving = true;
    try {
      if (!quiet) el('lvinfo').textContent = 'Saving the session… (stacking is paused while it is written)';
      const sky = ref.sky ? { v: Array.from(ref.sky), field: !!ref.sky.field, ped: ref.sky.ped || 0 } : null;
      const head = { v: 1, saved: Date.now(), frames: used, skipped, count, out: S.out, ref: { stars: ref.stars, W: ref.W, H: ref.H, raw: ref.raw, sky },
        last: last ? { T: last.T, stars: last.stars } : null, area, dso, fwhms: fwhms.slice(-60),
        ui: { exp: exposure(), sens: el('lvsens').value, clip: el('lvclip').checked, crop: el('lvcrop').checked, flat: el('lvflat').checked, smooth: el('lvsmooth').checked, bright: el('lvbright').value, stretch: el('lvstretch').value } };
      const enc = new TextEncoder().encode(JSON.stringify(head)), pre = new Uint8Array(12 + enc.length + ((4 - (12 + enc.length) % 4) % 4));
      pre.set(new TextEncoder().encode(MAGIC)); new DataView(pre.buffer).setUint32(8, enc.length, true); pre.set(enc, 12);
      if (!b.sessionBegin(name)) throw new Error('cannot create the session file');
      const put = async (u8) => { for (let o = 0; o < u8.length; o += 786432) if (!b.sessionAppend(await b64(u8.subarray(o, o + 786432)))) throw new Error('write failed (is the phone full?)'); };
      await put(pre);
      for (const a of [S.mean, S.m2, S.wsum, S.cnt]) await put(new Uint8Array(a.buffer, a.byteOffset, a.byteLength));
      const res = b.sessionFinish(JSON.stringify({ saved: head.saved, frames: used, w: S.out.w, h: S.out.h, exp: exposure() }));
      if (res !== 'OK') throw new Error(res);
      if (name === 'autosave') { lastAuto = Date.now(); autoUsed = used; }
      log('ok', 'Session', (name === 'autosave' ? 'autosaved' : 'saved as ' + name) + ' with ' + used + ' frames');
      if (!quiet) say('Session saved (' + used + ' frames). You can close the app and load it later from Sessions.');
      return true;
    } catch (e) {
      log('err', 'Session', 'could not save: ' + e.message);
      if (!quiet) say('Session NOT saved: ' + e.message);
      return false;
    } finally { saving = false; lastFrameAt = 0; if (phase === 'stack') el('lvinfo').textContent = 'Stacked ' + used + (paused ? ' · paused' : ' · stacking…'); }
  }
  const sessionList = () => { try { return JSON.parse(sessionApi().sessionList()); } catch (e) { return []; } };

  async function loadSession(name) {
    const b = sessionApi(), CH = 786432;
    if (!b) return;
    saving = true;
    try {
      const size = b.sessionSize(name), read = async (off, len, into) => {
        const out = into || new Uint8Array(len);
        for (let o = 0; o < len; o += CH) {
          const part = b.sessionRead(name, off + o, Math.min(CH, len - o)), bin = part ? atob(part) : '';
          if (bin.length !== Math.min(CH, len - o)) throw new Error('the session file cannot be read');
          for (let i = 0; i < bin.length; i++) out[o + i] = bin.charCodeAt(i);
          if (len > 4 * CH) { el('lvinfo').textContent = 'Loading session… ' + Math.round(100 * (off + o) / size) + '%'; await sleep(0); }
        }
        return out;
      };
      const pre = await read(0, 12);
      if (String.fromCharCode(...pre.subarray(0, 8)) !== MAGIC) throw new Error('this is not an AstroCam session');
      const hl = new DataView(pre.buffer).getUint32(8, true), head = JSON.parse(new TextDecoder().decode(await read(12, hl)));
      const n = head.out.w * head.out.h * 3, start = 12 + hl + ((4 - (12 + hl) % 4) % 4);
      if (size !== start + n * 14) throw new Error('the session file is incomplete');
      const mean = new Float32Array(n), m2 = new Float32Array(n), wsum = new Float32Array(n), cnt = new Uint16Array(n);
      let off = start;
      for (const a of [mean, m2, wsum, cnt]) { await read(off, a.byteLength, new Uint8Array(a.buffer)); off += a.byteLength; }
      token++; clear(); base = null; pic = null; frame = null;
      area = head.area || null; dso = head.dso || null;
      ref = { stars: head.ref.stars, W: head.ref.W, H: head.ref.H, raw: head.ref.raw };
      if (head.ref.sky) { ref.sky = head.ref.sky.v.slice(); ref.sky.field = head.ref.sky.field; ref.sky.ped = head.ref.sky.ped; }
      S = { out: head.out, mean, m2, wsum, cnt, sky0: ref.sky };
      last = head.last || { T: I, stars: ref.stars };
      used = head.frames; skipped = head.skipped || 0; count = head.count || 0; fwhms = head.fwhms || [];
      const u = head.ui || {}, set = (id, v, c) => { if (v !== undefined) el(id)[c ? 'checked' : 'value'] = v; };
      const idx = EXPS.findIndex((x) => Math.abs(x - u.exp) < 1e-9);
      if (idx >= 0) { el('lvexp').value = idx; prevExp = String(idx); el('lvexpv').textContent = fmtExp(EXPS[idx]); }
      set('lvsens', u.sens); set('lvclip', u.clip, 1); set('lvcrop', u.crop, 1); set('lvflat', u.flat, 1); set('lvsmooth', u.smooth, 1); set('lvbright', u.bright); set('lvstretch', u.stretch);
      held = false; heldWhy = ''; paused = true; pauseWhy = 'session loaded'; seq = 0; lastFrameAt = 0;
      setPhase('stack'); el('lvbasebox').hidden = true;
      el('lvpause').textContent = 'Resume stacking'; el('lvundo').disabled = true;
      el('lvalert').hidden = false;
      el('lvalert').textContent = 'Session loaded (' + used + ' frames) and paused. Point at the same target, wait for the green star marks, put the DSO on the cyan circle, then press Resume stacking.';
      drawStack(); log('ok', 'Session', 'loaded ' + used + ' frames'); say('Session loaded.');
      el('lvinfo').textContent = 'Session loaded · ' + used + ' frames · waiting for the camera…';
    } catch (e) { say('Could not load the session: ' + e.message); el('lvinfo').textContent = 'Could not load the session: ' + e.message; saving = false; return; }
    saving = false; loop(token);
  }

  /** The "Sessions" list: load or delete saved sessions. */
  function showSessions() {
    const box = el('lvsessions'); if (!box) return;
    box.hidden = false; box.textContent = '';
    const list = sessionList(), t = document.createElement('b');
    t.textContent = 'Saved sessions'; box.append(t);
    if (!list.length) { const d = document.createElement('div'); d.className = 'mute'; d.textContent = 'None yet. Press “Save session” while stacking.'; box.append(d); }
    for (const s of list) {
      const row = document.createElement('div'), lbl = document.createElement('span'), go = document.createElement('button'), del = document.createElement('button');
      row.className = 'row'; row.style.cssText = 'margin-top:8px;justify-content:space-between';
      lbl.textContent = (s.name === 'autosave' ? 'Autosave' : s.name) + ' · ' + (s.frames || '?') + ' frames · ' + new Date(s.saved || s.time).toLocaleString() + ' · ' + Math.round(s.size / 1048576) + ' MB';
      go.textContent = 'Load'; del.textContent = 'Delete';
      go.onclick = async () => {
        if (phase === 'grab' || phase === 'setup') { say('Stop the current setup first.'); return; }
        if (!(await guard('load a saved session', 'Loading replaces the stack that is on screen.'))) return;
        box.hidden = true; loadSession(s.name);
      };
      del.onclick = async () => { if ((await ask('Delete this session?', 'The saved stack “' + s.name + '” will be erased from the phone.', ['Keep it', 'Delete'])) === 1) { sessionApi().sessionDelete(s.name); showSessions(); refreshResume(); } };
      row.append(lbl, go, del); box.append(row);
    }
    const close = document.createElement('button'); close.textContent = 'Close'; close.style.marginTop = '10px'; close.onclick = () => { box.hidden = true; }; box.append(close);
  }
  function refreshResume() {
    const n = el('lvresume'); if (!n) return;
    const a = sessionApi() && sessionList().find((s) => s.name === 'autosave');
    n.hidden = !a || hasStack();
    if (a) n.textContent = 'A stack was autosaved on ' + new Date(a.saved || a.time).toLocaleString() + ' (' + (a.frames || '?') + ' frames). Open Sessions to continue it.';
  }

  // ---------- leaving the panel or the app ----------
  /** Called when the person switches mode or leaves the app: pause by itself (keeping the stack) instead of stopping. */
  function leave(why) {
    if (held) return;
    held = true; heldWhy = why;
    if (phase === 'stack' && !paused) { autoPause(why === 'app' ? 'you left the app' : 'you changed mode'); }
    if (hasStack() && used !== autoUsed) saveSession('autosave', true);   // safety copy in case the phone closes the app meanwhile
  }
  function back(why) {
    if (!held || heldWhy !== why) return;
    held = false; heldWhy = ''; lastFrameAt = 0;
    if (phase === 'grab') return grab();
    if (phase === 'stack') el('lvinfo').textContent = 'Welcome back · stacking is paused · check the DSO, then press Resume stacking';
  }
  document.addEventListener('visibilitychange', () => { if (document.hidden) leave('app'); else back('app'); });
  addEventListener('pagehide', () => leave('app'));

  /** Back button: never lose a stack by accident. */
  async function exitFlow() {
    const b = window.AndroidBridge;
    if (modal) { modal.close(0); return; }
    if (!hasStack()) return b && b.exitApp && b.exitApp();
    const c = await ask('Leave AstroCam?', 'You have a live stack of ' + used + ' frames. Leaving closes the app and the stack is lost unless you save it.', ['Keep stacking', 'Save session and leave', 'Leave (FITS backup)']);
    if (c === 1) { if (await saveSession('session_' + stamp(), false)) b.exitApp(); else await ask('Session not saved', 'The session could not be saved, so the app stays open.', ['OK']); }
    else if (c === 2) { await backupFits(); b.exitApp(); }
  }
  window.liveApi = { leave, back, hasStack, exitFlow, held: () => held };

  el('lvstart').onclick = async () => {
    if (phase !== 'idle') {
      if (hasStack() && !(await guard('stop live stacking', 'Stopping cannot be undone: live stacking cannot be resumed afterwards (the picture stays so you can still save it). Use Pause for a break, or Save session to carry on another night.'))) return;
      return stop();
    }
    if (hasStack() && !(await guard('start a new live stack', 'Starting again erases the stack on screen.'))) return;
    audio = audio || new AudioContext();
    seq = 0; grab();
  };
  el('lvrebase').onclick = async () => {
    if (!(await guard('take a new base image', 'A new base image starts a new stack and erases the current one.'))) return;
    grab();
  };
  el('lvgo').onclick = () => { startStack(); loop(token); };
  el('lvpause').onclick = () => {
    if (phase !== 'stack') return;
    paused = !paused; track = []; lastFrameAt = 0; pauseWhy = '';
    el('lvpause').textContent = paused ? 'Resume stacking' : 'Pause stacking';
    if (!paused) el('lvalert').hidden = true;
  };
  el('lvreset').onclick = async () => {
    if (phase === 'stack') {
      if (!(await guard('reset the stack', 'Reset removes every frame stacked so far and starts again from the base image.'))) return;
      if (base) startStack(); else grab();       // a loaded session has no base image: take a new one
    } else if (phase === 'idle') {
      if (!(await guard('clear the stack', 'The stack on screen will be erased.'))) return;
      clear(); el('lvbasebox').hidden = true;
    }
  };
  el('lvundo').onclick = () => {
    const rec = history.pop();
    if (!rec || !S) return;
    Stack.remove(S, rec); used--; fwhms.pop(); drawStack();
    el('lvundo').disabled = !history.length;
    el('lvinfo').textContent = 'Removed the last frame · Stacked ' + used + ' · ' + history.length + ' more can be undone';
  };
  el('lvsize').onchange = () => {
    const big = el('lvsize').value === 'large';
    el('lvstackbox').style.flexBasis = big ? '100%' : '0';
    el('lvstack').style.maxHeight = big ? '85vh' : '38vh';
    drawStack();
  };
  el('lvfull').onclick = () => el('lvstack').requestFullscreen();
  el('lvflat').onchange = el('lvsmooth').onchange = drawStack;
  const redetect = () => { if (phase === 'setup') { base.auto = detectIn(base.f); drawPreview(); } };
  el('lvsens').oninput = redetect;
  el('lvall').onclick = () => { if (phase === 'stack') return; area = null; redetect(); };
  el('lvmarks').onclick = () => { base.added = []; base.erased = []; drawPreview(); };
  el('lvzoom').onchange = () => { const z = +el('lvzoom').value, c = el('lvprev'); c.style.width = 100 * z + '%'; c.style.maxWidth = 'none'; c.style.maxHeight = z > 1 ? 'none' : '70vh'; drawPreview(); };
  document.querySelectorAll('[data-tool]').forEach((b) => { b.onclick = () => pickTool(b.dataset.tool, b.dataset.shape); });
  el('lvexp').max = EXPS.length - 1; el('lvexp').value = EXPS.indexOf(0.5); prevExp = el('lvexp').value; el('lvexpv').textContent = fmtExp(exposure());
  el('lvexp').oninput = () => { el('lvexpv').textContent = fmtExp(exposure()); };
  el('lvexp').onchange = async () => {
    if (phase === 'idle') { prevExp = el('lvexp').value; return; }
    if (!(await guard('change the exposure', 'A new exposure needs a new base image, so the stack starts again from zero.'))) { el('lvexp').value = prevExp; el('lvexpv').textContent = fmtExp(exposure()); return; }
    prevExp = el('lvexp').value; grab();
  };
  el('lvcrop').onchange = async () => {
    if (phase !== 'stack') return;
    const back = () => { el('lvcrop').checked = !el('lvcrop').checked; };
    if (!base) { back(); say('A loaded session keeps its output area. Take a new base image to change it.'); return; }
    if (!(await guard('change the output area', 'The stack has to start again from the base image.'))) return back();
    startStack();
  };
  if (el('lvsess')) el('lvsess').onclick = () => { if (!hasStack()) { say('Stack some frames first, then save the session.'); return; } saveSession('session_' + stamp(), false).then(refreshResume); };
  if (el('lvsessbtn')) el('lvsessbtn').onclick = showSessions;
  refreshResume();
  el('lvstretch').oninput = drawStack;
  el('lvbright').oninput = drawPreview;

  const cv = el('lvprev');
  const at = (e) => { const b = cv.getBoundingClientRect(), k = (cv.width / b.width) * pic.step; return { x: (e.clientX - b.left) * k, y: (e.clientY - b.top) * k, reach: 12 * k }; };
  function edit(p) {
    if (tool === 'area' && area.shape === 'rect') {
      area.x = Math.max(0, Math.min(area.ox, p.x)); area.y = Math.max(0, Math.min(area.oy, p.y));
      area.w = Math.min(frame.W, Math.max(area.ox, p.x)) - area.x; area.h = Math.min(frame.H, Math.max(area.oy, p.y)) - area.y;
    } else if (tool === 'area') area.r = Math.hypot(p.x - area.x, p.y - area.y);
    else if (tool === 'erase') {
      const hit = baseStars().find((s) => near(s, p, p.reach));
      if (hit) { if (base.added.includes(hit)) base.added.splice(base.added.indexOf(hit), 1); else base.erased.push(hit); }
    }
    drawPreview();
  }
  cv.onpointerdown = (e) => {
    if (!pic || !frame) return;
    const p = at(e);
    if (phase !== 'setup' || tool === 'move') { drag = p; return; }
    cv.setPointerCapture(e.pointerId);
    if (tool === 'mark') {
      const q = snap(base.f, p.x, p.y, Math.max(4, Math.min(20, Math.round(p.reach)))) || { x: p.x, y: p.y };
      if (inside(q.x, q.y) && !baseStars().some((s) => near(s, q, 6))) base.added.push(q);
      return drawPreview();
    }
    if (tool === 'area') area = areaShape === 'rect' ? { shape: 'rect', x: p.x, y: p.y, w: 0, h: 0, ox: p.x, oy: p.y } : { shape: 'circle', x: p.x, y: p.y, r: 0 };
    drag = p; edit(p);
  };
  cv.onpointermove = (e) => { if (drag && phase === 'setup' && tool !== 'move') edit(at(e)); };
  cv.onpointerup = (e) => {
    if (!drag) return;
    const a = drag, p = at(e);
    drag = null;
    if (phase === 'setup' && tool === 'area') { if (area.shape === 'rect' ? Math.min(area.w, area.h) < 20 : area.r < 20) area = null; redetect(); }
    else if ((phase !== 'setup' || tool === 'move') && near(a, p, a.reach)) {      // click: mark the DSO
      dso = Stack.apply(last ? invert(last.T) : I, p); track = []; drawPreview();
    }
  };
  cv.onpointercancel = () => { drag = null; };
  el('lvbasebox').hidden = true;

  function save(blob, name) {
    const a = document.createElement('a');
    a.href = URL.createObjectURL(blob); a.download = name; a.click();
    setTimeout(() => URL.revokeObjectURL(a.href), 4000);
  }
  el('lvsave').onclick = () => {
    if (!S) return;
    const f = el('lvfmt').value, done = finished(), name = 'stack_' + Date.now() + '.';
    if (f === 'png' || f === 'jpg') {
      const full = document.createElement('canvas');
      paint(full, done.mean, S.out.w, S.out.h, level(), 1, look());
      full.toBlob((b) => save(b, name + f), f === 'png' ? 'image/png' : 'image/jpeg', 0.95);
    } else {
      const parts = f === 'fits' ? Stack.fits(done, used) : f === 'xisf' ? Stack.xisf(done) : Stack.tiff(done, f === 'tif32');
      save(new Blob(parts), name + (f.startsWith('tif') ? 'tif' : f));
    }
  };
})();
