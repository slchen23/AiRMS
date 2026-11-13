// VD／路段地圖選取（內部用，VD 健康檢測）：在路網圖上點選或框選 VD／路段，不在圖上的 VD 用下方清單選。
// 時間、格式、預估與下載和清單選取頁（vdquery.html）共用 vdquery-download.js，兩頁只差在選取方式。
import { api, h, handleAuthError, isAnalysis, showAlert, toast } from './common.js';
import { initUser, renderShell } from './layout.js';
import { renderBaseMap, subPolyline } from './network-svg.js';
import { setupDownload } from './vdquery-download.js';

const shell = renderShell('vdmap');
const $id = (id) => document.getElementById(id);
const NS = 'http://www.w3.org/2000/svg';
const nf = new Intl.NumberFormat('zh-TW');
/** 匝道 VD 畫在路線外側的距離（路網圖座標）：I 入口、O 出口、其他。 */
const RAMP_OFFSET = { I: 16, O: 26 };
const RAMP_OFFSET_OTHER = 36;

let catalog = null;
let net = null;
let kind = 'vd';
let mode = 'pan';
let dl = null;
let devices = [];
const byId = new Map();
const selVd = new Set();
/** 圖上的 VD：代碼 → {el, x, y}。 */
const vdEls = new Map();
let offMap = [];
let sections = [];
const selSec = new Set();
/** 圖上的路段：代碼 → {el, pts}。 */
const secEls = new Map();
const svg = $id('map');
let full = null;
let vb = null;
let vdLayer = null;
let secLayer = null;
let overlay = null;

function svgEl(tag, attrs, ...children) {
  const e = document.createElementNS(NS, tag);
  for (const [k, v] of Object.entries(attrs || {})) if (v !== null && v !== undefined) e.setAttribute(k, String(v));
  for (const c of children) e.append(c instanceof Node ? c : document.createTextNode(String(c)));
  return e;
}

function fail(e) {
  if (!handleAuthError(e)) showAlert($id('page-alert'), 'danger', e.message);
}

// ---------------------------------------------------------------- 狀態

function laneCount(d) {
  return Math.max(1, d.lanes.length);
}

function statusClass(d) {
  const l = d.latest;
  if (!l) return 'st-none';
  if (!l.present) return 'st-bad';
  if (l.valid < l.total || (l.comm !== null && l.comm !== undefined && l.comm !== '0')) return 'st-warn';
  return 'st-ok';
}

function statusText(d) {
  const l = d.latest;
  if (!l) return '最近一期：無資料';
  if (!l.present) return '最近一期：沒有出現';
  const comm = l.comm !== null && l.comm !== undefined && l.comm !== '0' ? `，通訊狀態 ${l.comm}` : '';
  return `最近一期：有效 ${l.valid}/${l.total}${comm}`;
}

function statusCell(d) {
  const cls = statusClass(d);
  const kindCls = { 'st-ok': 'text-bg-success', 'st-warn': 'text-bg-warning', 'st-bad': 'text-bg-danger' }[cls];
  if (!kindCls) return h('span', { class: 'text-secondary' }, '—');
  return h('span', { class: `badge ${kindCls}` }, statusText(d).replace('最近一期：', ''));
}

// ---------------------------------------------------------------- 畫圖

/** 路線上某里程的位置與切線方向；不在路線範圍內回傳 null。 */
function at(pts, m) {
  for (let i = 1; i < pts.length; i++) {
    const [x0, y0, m0] = pts[i - 1];
    const [x1, y1, m1] = pts[i];
    if (m1 === m0) continue;
    if (m >= Math.min(m0, m1) && m <= Math.max(m0, m1)) {
      const t = (m - m0) / (m1 - m0);
      return { x: x0 + t * (x1 - x0), y: y0 + t * (y1 - y0), tx: (x1 - x0) * Math.sign(m1 - m0), ty: (y1 - y0) * Math.sign(m1 - m0) };
    }
  }
  return null;
}

const OTHER_DIR = { S: 'N', N: 'S', E: 'W', W: 'E' };

function drawVds(routes) {
  const items = [];
  offMap = [];
  for (const d of devices) {
    const pts = routes.get(`${d.road}|${d.dir}`);
    const m = Number(d.km) * 1000;
    const p = pts && Number.isFinite(m) ? at(pts, m) : null;
    if (!p) {
      offMap.push(d);
      continue;
    }
    const len = Math.hypot(p.tx, p.ty) || 1;
    const ux = p.tx / len;
    const uy = p.ty / len;
    if (d.type === 'M') {
      items.push({ d, x: p.x, y: p.y, main: true });
      continue;
    }
    // 匝道 VD：畫在離另一方向路線較遠的那一側
    let nx = -uy;
    let ny = ux;
    const other = routes.get(`${d.road}|${OTHER_DIR[d.dir]}`);
    const o = other ? at(other, m) : null;
    if (o && (o.x - p.x) * nx + (o.y - p.y) * ny > 0) {
      nx = -nx;
      ny = -ny;
    }
    const k = RAMP_OFFSET[d.type] ?? RAMP_OFFSET_OTHER;
    items.push({ d, x: p.x + nx * k, y: p.y + ny * k, ux, uy, key: `${d.road}|${d.dir}|${k}|${Math.round(m / 400)}` });
  }
  // 同一交流道、同一種匝道的 VD 沿路線方向錯開，不疊在一起
  const groups = new Map();
  for (const it of items) if (it.key) groups.set(it.key, [...(groups.get(it.key) || []), it]);
  for (const g of groups.values()) {
    g.forEach((it, i) => {
      const shift = (i - (g.length - 1) / 2) * 9;
      it.x += it.ux * shift;
      it.y += it.uy * shift;
    });
  }
  vdLayer.replaceChildren();
  vdEls.clear();
  for (const it of items) {
    const d = it.d;
    const c = svgEl('circle', { cx: it.x.toFixed(1), cy: it.y.toFixed(1), r: it.main ? 6 : 4.5,
      class: `vdmap-vd ${statusClass(d)}${it.main ? ' is-main' : ''}`, 'data-id': d.id },
    svgEl('title', null, `${d.id}\n${d.roadLabel} ${d.dirLabel} ${d.km}K　類型 ${d.type}　車道 ${d.lanes.length}\n${statusText(d)}`));
    vdLayer.append(c);
    vdEls.set(d.id, { el: c, x: it.x, y: it.y });
  }
}

function drawSections(routes) {
  secLayer.replaceChildren();
  secEls.clear();
  for (const s of sections) {
    const pts = routes.get(`${s.freewayId}|${s.directionId}`);
    if (!pts) continue;
    const lo = Math.min(s.from, s.to);
    const hi = Math.max(s.from, s.to);
    const trim = hi - lo > 400 ? 120 : 0;             // 段與段之間留小缺口，看得出怎麼分段
    const line = subPolyline(pts, lo + trim, hi - trim);
    if (line.length < 2) continue;
    const name = s.fromName || s.toName ? `${s.fromName}→${s.toName}` : '';
    const el = svgEl('polyline', { points: line.map((p) => `${p[0].toFixed(1)},${p[1].toFixed(1)}`).join(' '),
      class: 'vdmap-sec', 'data-id': s.id },
    svgEl('title', null, `國${s.freewayId} ${s.dirLabel} ${name}\n${(s.from / 1000).toFixed(1)}K～${(s.to / 1000).toFixed(1)}K`));
    secLayer.append(el);
    secEls.set(s.id, { el, pts: line });
  }
}

// ---------------------------------------------------------------- 選取

function toggle(id, on) {
  if (kind === 'vd') {
    if (on) selVd.add(id);
    else selVd.delete(id);
    const v = vdEls.get(id);
    if (v) v.el.classList.toggle('is-picked', on);
    const tr = $id('off-rows').querySelector(`tr[data-id="${CSS.escape(id)}"]`);
    if (tr) {
      tr.classList.toggle('is-selected', on);
      tr.querySelector('input').checked = on;
    }
  } else if (kind === 'section') {
    if (on) selSec.add(id);
    else selSec.delete(id);
    const s = secEls.get(id);
    if (s) s.el.classList.toggle('is-picked', on);
  }
}

function selectedSet() {
  return kind === 'section' ? selSec : selVd;
}

function refreshCounts() {
  if (kind === 'vd') {
    let lanes = 0;
    let offSel = 0;
    for (const id of selVd) {
      lanes += laneCount(byId.get(id));
      if (!vdEls.has(id)) offSel++;
    }
    $id('map-count').textContent = selVd.size
      ? `已選 ${nf.format(selVd.size)} 台（${nf.format(lanes)} 個車道）` : '尚未選擇';
    $id('map-note').textContent = `圖上 ${nf.format(vdEls.size)} 台；另有 ${nf.format(offMap.length)} 台不在圖上，`
      + `用下方清單選${offSel ? `（已選 ${offSel} 台）` : ''}`;
    const all = $id('off-all');
    const shown = shownOff();
    const n = shown.filter((d) => selVd.has(d.id)).length;
    all.checked = shown.length > 0 && n === shown.length;
    all.indeterminate = n > 0 && n < shown.length;
  } else if (kind === 'section') {
    $id('map-count').textContent = selSec.size ? `已選 ${nf.format(selSec.size)} 段` : '尚未選擇';
    $id('map-note').textContent = `圖上 ${nf.format(secEls.size)} 段`;
  }
  if (dl) dl.refresh();
}

/** 給共用下載模組：目前分頁的選取（依清單順序），VD 另回傳車道數。 */
function selection() {
  if (kind === 'vd') {
    let lanes = 0;
    for (const id of selVd) lanes += laneCount(byId.get(id));
    return { ids: devices.filter((d) => selVd.has(d.id)).map((d) => d.id), lanes };
  }
  if (kind === 'section') return { ids: sections.filter((s) => selSec.has(s.id)).map((s) => s.id), lanes: 0 };
  return { ids: [], lanes: 0 };
}

/** 框內的項目全部選取（on）或取消。 */
function applyRect(x1, y1, x2, y2, on) {
  const [ax, bx] = [Math.min(x1, x2), Math.max(x1, x2)];
  const [ay, by] = [Math.min(y1, y2), Math.max(y1, y2)];
  const inside = (x, y) => x >= ax && x <= bx && y >= ay && y <= by;
  let n = 0;
  if (kind === 'vd') {
    for (const [id, v] of vdEls) {
      if (inside(v.x, v.y) && selVd.has(id) !== on) {
        toggle(id, on);
        n++;
      }
    }
  } else if (kind === 'section') {
    for (const [id, s] of secEls) {
      const hit = s.pts.some((p, i) => inside(p[0], p[1])
        || (i > 0 && inside((p[0] + s.pts[i - 1][0]) / 2, (p[1] + s.pts[i - 1][1]) / 2)));
      if (hit && selSec.has(id) !== on) {
        toggle(id, on);
        n++;
      }
    }
  }
  refreshCounts();
  if (n) toast(`${on ? '選取' : '取消'} ${n} ${kind === 'vd' ? '台' : '段'}`);
}

// ---------------------------------------------------------------- 縮放、移動、框選

function setVb(v) {
  vb = v;
  svg.setAttribute('viewBox', v.map((x) => x.toFixed(1)).join(' '));
}

function svgPoint(cx, cy) {
  const pt = svg.createSVGPoint();
  pt.x = cx;
  pt.y = cy;
  return pt.matrixTransform(svg.getScreenCTM().inverse());
}

function zoomAt(factor, px, py) {
  const w = Math.min(full[2] * 1.5, Math.max(full[2] / 14, vb[2] * factor));
  const f = w / vb[2];
  setVb([px - (px - vb[0]) * f, py - (py - vb[1]) * f, vb[2] * f, vb[3] * f]);
}

svg.addEventListener('wheel', (e) => {
  e.preventDefault();
  const p = svgPoint(e.clientX, e.clientY);
  zoomAt(e.deltaY > 0 ? 1.25 : 0.8, p.x, p.y);
}, { passive: false });

$id('zoom-in').addEventListener('click', () => zoomAt(0.7, vb[0] + vb[2] / 2, vb[1] + vb[3] / 2));
$id('zoom-out').addEventListener('click', () => zoomAt(1 / 0.7, vb[0] + vb[2] / 2, vb[1] + vb[3] / 2));
$id('zoom-fit').addEventListener('click', () => setVb([...full]));

document.querySelectorAll('input[name="map-mode"]').forEach((r) => r.addEventListener('change', () => {
  mode = r.value;
  svg.classList.toggle('is-pan', mode === 'pan');
  svg.classList.toggle('is-select', mode === 'select');
  svg.classList.toggle('is-deselect', mode === 'deselect');
}));

let drag = null;

svg.addEventListener('pointerdown', (e) => {
  if (e.button !== 0 || !full) return;
  svg.setPointerCapture(e.pointerId);
  const target = e.target.closest ? e.target.closest('[data-id]') : null;
  drag = { cx: e.clientX, cy: e.clientY, p: svgPoint(e.clientX, e.clientY), vb: [...vb], scale: svg.getScreenCTM().a,
    moved: false, target, rect: null };
  if (mode !== 'pan') {
    drag.rect = svgEl('rect', { class: `vdmap-rect${mode === 'deselect' ? ' is-deselect' : ''}`, x: drag.p.x, y: drag.p.y,
      width: 0, height: 0 });
    overlay.append(drag.rect);
  }
});

svg.addEventListener('pointermove', (e) => {
  if (!drag) return;
  const dx = e.clientX - drag.cx;
  const dy = e.clientY - drag.cy;
  if (Math.hypot(dx, dy) > 4) drag.moved = true;
  if (!drag.moved) return;
  if (mode === 'pan') {
    setVb([drag.vb[0] - dx / drag.scale, drag.vb[1] - dy / drag.scale, drag.vb[2], drag.vb[3]]);
  } else {
    const p = svgPoint(e.clientX, e.clientY);
    drag.rect.setAttribute('x', Math.min(p.x, drag.p.x));
    drag.rect.setAttribute('y', Math.min(p.y, drag.p.y));
    drag.rect.setAttribute('width', Math.abs(p.x - drag.p.x));
    drag.rect.setAttribute('height', Math.abs(p.y - drag.p.y));
  }
});

function endDrag(e, cancelled) {
  if (!drag) return;
  const d = drag;
  drag = null;
  if (d.rect) d.rect.remove();
  if (cancelled) return;
  if (!d.moved) {
    // 點一下：選取或取消（任何模式都可以）
    if (d.target) {
      const id = d.target.dataset.id;
      toggle(id, !selectedSet().has(id));
      refreshCounts();
    }
    return;
  }
  if (mode !== 'pan') {
    const p = svgPoint(e.clientX, e.clientY);
    applyRect(d.p.x, d.p.y, p.x, p.y, mode === 'select');
  }
}

svg.addEventListener('pointerup', (e) => endDrag(e, false));
svg.addEventListener('pointercancel', (e) => endDrag(e, true));

// ---------------------------------------------------------------- 不在圖上的 VD

function shownOff() {
  const road = $id('off-road').value;
  return offMap.filter((d) => !road || d.road === road);
}

function renderOff() {
  const list = shownOff();
  $id('off-rows').replaceChildren(...list.map((d) => {
    const box = h('input', { class: 'form-check-input', type: 'checkbox', value: d.id, 'aria-label': `選取 ${d.id}` });
    box.checked = selVd.has(d.id);
    return h('tr', { class: selVd.has(d.id) ? 'is-selected' : null, dataset: { id: d.id } },
      h('td', { class: 'vdq-check' }, box),
      h('td', { class: 'text-nowrap font-monospace small' }, d.id),
      h('td', { class: 'text-nowrap' }, d.roadLabel),
      h('td', { class: 'text-nowrap' }, d.dirLabel),
      h('td', { class: 'text-end' }, d.km),
      h('td', null, d.type),
      h('td', { class: 'text-end' }, d.lanes.length),
      h('td', { class: 'text-nowrap' }, statusCell(d)));
  }));
  const counts = new Map();
  for (const d of offMap) counts.set(d.roadLabel || '其他', (counts.get(d.roadLabel || '其他') || 0) + 1);
  $id('off-note').textContent = `共 ${nf.format(offMap.length)} 台（${[...counts].map(([k, v]) => `${k} ${v}`).join('、')}）`;
  refreshCounts();
}

$id('off-road').addEventListener('change', renderOff);
$id('off-rows').addEventListener('click', (ev) => {
  const tr = ev.target.closest('tr[data-id]');
  if (!tr) return;
  const on = ev.target.matches('input') ? ev.target.checked : !selVd.has(tr.dataset.id);
  toggle(tr.dataset.id, on);
  refreshCounts();
});
$id('off-all').addEventListener('change', (ev) => {
  for (const d of shownOff()) toggle(d.id, ev.target.checked);
  refreshCounts();
});

// ---------------------------------------------------------------- 其他按鈕與分頁

$id('map-clear').addEventListener('click', () => {
  for (const id of [...selectedSet()]) toggle(id, false);
  refreshCounts();
});

$id('map-copy').addEventListener('click', async () => {
  const text = selection().ids.join('\n');
  if (!text) {
    toast('尚未選擇', 'warning');
    return;
  }
  try {
    await navigator.clipboard.writeText(text);
  } catch (e) {
    const ta = h('textarea', { class: 'visually-hidden' });
    ta.value = text;
    document.body.append(ta);
    ta.select();
    document.execCommand('copy');
    ta.remove();
  }
  toast(kind === 'vd' ? `已複製 ${nf.format(selVd.size)} 個 VD 代碼（可在清單選取頁用「貼上清單」選回來）`
    : `已複製 ${nf.format(selSec.size)} 個路段代碼`);
});

function setKind(k) {
  kind = k;
  document.querySelectorAll('#kind-tabs [data-kind]').forEach((b) => {
    const on = b.dataset.kind === k;
    b.classList.toggle('active', on);
    b.setAttribute('aria-selected', String(on));
  });
  $id('map-card').classList.toggle('d-none', k === 'summary');
  $id('off-card').classList.toggle('d-none', k !== 'vd');
  $id('summary-card').classList.toggle('d-none', k !== 'summary');
  $id('format-box').classList.toggle('d-none', k === 'summary');
  $id('legend-vd').classList.toggle('d-none', k !== 'vd');
  $id('legend-sec').classList.toggle('d-none', k !== 'section');
  if (vdLayer) vdLayer.classList.toggle('d-none', k !== 'vd');
  if (secLayer) secLayer.classList.toggle('d-none', k !== 'section');
  refreshCounts();
  if (dl) dl.kindChanged();
}

document.querySelectorAll('#kind-tabs [data-kind]').forEach((b) => b.addEventListener('click', () => setKind(b.dataset.kind)));

// ---------------------------------------------------------------- 開頁

(async () => {
  const user = await initUser(shell);
  if (!user) {
    location.href = `/login.html?next=${encodeURIComponent(location.pathname)}`;
    return;
  }
  $id('mode-badge').classList.toggle('d-none', !isAnalysis());
  // 「改用清單選取」只給有清單選取頁權限的帳號
  $id('to-list').classList.toggle('d-none', !(user.permissions || []).includes('VD_QUERY'));
  try {
    [catalog, net] = await Promise.all([api('GET', '/api/vdquery/catalog'), api('GET', '/api/vdquery/network')]);
  } catch (e) {
    fail(e);
    $id('avail').textContent = '無法取得清單';
    return;
  }
  devices = catalog.vd.devices;
  devices.forEach((d) => byId.set(d.id, d));
  sections = catalog.section.sections;
  const { routes } = renderBaseMap(svg, net);
  full = [...net.viewBox];
  vb = [...full];
  secLayer = svgEl('g', { class: 'vdmap-secs d-none' });
  vdLayer = svgEl('g', { class: 'vdmap-vds' });
  overlay = svgEl('g', { class: 'vdmap-overlay' });
  svg.append(secLayer, vdLayer, overlay);
  drawSections(routes);
  drawVds(routes);
  const roads = [...new Map(offMap.map((d) => [d.road, d.roadLabel || d.road])).entries()];
  $id('off-road').append(...roads.map(([v, label]) => h('option', { value: v }, label || '（無法辨識）')));
  renderOff();
  dl = setupDownload(catalog, () => kind, selection);
  refreshCounts();
})();

