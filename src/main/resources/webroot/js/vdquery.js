// VD／路段查詢（內部用，VD 健康檢測）：選 VD 或路段與時間，下載原始資料（每一期一列）。
import { api, h, handleAuthError, isAnalysis, showAlert, toast } from './common.js';
import { initUser, renderShell } from './layout.js';
import { setupDownload } from './vdquery-download.js';

const shell = renderShell('vdquery');
const $id = (id) => document.getElementById(id);
const nf = new Intl.NumberFormat('zh-TW');

let catalog = null;
let kind = 'vd';
let devices = [];
const byId = new Map();
const selVd = new Set();
let sections = [];
const selSec = new Set();
let screenlineIds = [];
/** 時間、格式、預估與下載（與地圖選取頁共用）。 */
let dl = null;

function fail(e) {
  if (!handleAuthError(e)) showAlert($id('page-alert'), 'danger', e.message);
}

// ---------------------------------------------------------------- VD 清單與篩選

function laneCount(d) {
  return Math.max(1, d.lanes.length);
}

function abnormal(d) {
  const l = d.latest;
  if (!l) return false;
  if (!l.present) return true;
  return l.valid < l.total || (l.comm !== null && l.comm !== undefined && l.comm !== '0');
}

function statusCell(d) {
  const l = d.latest;
  if (!l) return h('span', { class: 'text-secondary' }, '—');
  if (!l.present) return h('span', { class: 'badge text-bg-danger' }, '沒有出現');
  const parts = [];
  const okLanes = l.total > 0 && l.valid === l.total;
  parts.push(h('span', { class: `badge ${okLanes ? 'text-bg-success' : 'text-bg-warning'}` }, `有效 ${l.valid}/${l.total}`));
  if (l.comm !== null && l.comm !== undefined && l.comm !== '0') {
    parts.push(' ', h('span', { class: 'badge text-bg-warning' }, `通訊 ${l.comm}`));
  }
  return h('span', null, ...parts);
}

function checkedValues(boxId) {
  return [...$id(boxId).querySelectorAll('input:checked')].map((i) => i.value);
}

function vdFilter() {
  const roads = checkedValues('f-road');
  const types = checkedValues('f-type');
  const dir = $id('f-dir').value;
  const kmFrom = $id('f-km-from').value === '' ? null : Number($id('f-km-from').value);
  const kmTo = $id('f-km-to').value === '' ? null : Number($id('f-km-to').value);
  const status = $id('f-status').value;
  const text = $id('f-text').value.trim().toUpperCase();
  const onlySelected = $id('f-selected').checked;
  return (d) => {
    if (roads.length && !roads.includes(d.road)) return false;
    if (types.length && !types.includes(d.type)) return false;
    if (dir && d.dir !== dir) return false;
    const km = Number(d.km);
    if (kmFrom !== null && !(km >= kmFrom)) return false;
    if (kmTo !== null && !(km <= kmTo)) return false;
    if (text && !d.id.toUpperCase().includes(text)) return false;
    if (onlySelected && !selVd.has(d.id)) return false;
    const l = d.latest;
    if (status === 'invalid' && !(l && l.present && l.valid < l.total)) return false;
    if (status === 'absent' && !(l && !l.present)) return false;
    if (status === 'comm' && !(l && l.present && l.comm !== null && l.comm !== undefined && l.comm !== '0')) return false;
    if (status === 'ok' && !(l && l.present && l.total > 0 && l.valid === l.total)) return false;
    return true;
  };
}

let shownVd = [];

function renderVd() {
  shownVd = devices.filter(vdFilter());
  const rows = shownVd.map((d) => {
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
  });
  $id('vd-rows').replaceChildren(...rows);
  $id('vd-shown').textContent = `顯示 ${nf.format(shownVd.length)}／${nf.format(devices.length)} 台`;
  refreshVdSummary();
}

function refreshVdSummary() {
  let lanes = 0;
  for (const id of selVd) lanes += laneCount(byId.get(id));
  $id('vd-count').textContent = selVd.size
    ? `已選 ${nf.format(selVd.size)} 台（${nf.format(lanes)} 個車道）` : '尚未選擇';
  const all = $id('vd-all');
  const n = shownVd.filter((d) => selVd.has(d.id)).length;
  all.checked = shownVd.length > 0 && n === shownVd.length;
  all.indeterminate = n > 0 && n < shownVd.length;
  refreshEstimate();
}

function toggleVd(id, on) {
  if (on) selVd.add(id);
  else selVd.delete(id);
  const tr = $id('vd-rows').querySelector(`tr[data-id="${CSS.escape(id)}"]`);
  if (tr) {
    tr.classList.toggle('is-selected', on);
    tr.querySelector('input').checked = on;
  }
}

$id('vd-rows').addEventListener('click', (ev) => {
  const tr = ev.target.closest('tr[data-id]');
  if (!tr) return;
  const id = tr.dataset.id;
  const on = ev.target.matches('input') ? ev.target.checked : !selVd.has(id);
  toggleVd(id, on);
  if ($id('f-selected').checked && !on) renderVd();
  else refreshVdSummary();
});

$id('vd-all').addEventListener('change', (ev) => {
  for (const d of shownVd) toggleVd(d.id, ev.target.checked);
  if ($id('f-selected').checked) renderVd();
  else refreshVdSummary();
});

$id('vd-filters').addEventListener('input', () => renderVd());
$id('vd-filters').addEventListener('change', () => renderVd());
$id('vd-filters').addEventListener('reset', () => setTimeout(renderVd, 0));
$id('vd-filters').addEventListener('submit', (ev) => ev.preventDefault());

$id('vd-clear').addEventListener('click', () => {
  selVd.clear();
  renderVd();
});

function resetVdFilters() {
  $id('vd-filters').reset();
}

function setChecks(boxId, values) {
  $id(boxId).querySelectorAll('input').forEach((i) => { i.checked = values.includes(i.value); });
}

/** 快速選取：取代目前的選取，並把篩選設成看得到選到的 VD。 */
function quick(which) {
  resetVdFilters();
  selVd.clear();
  let picked = [];
  if (which === 'all') {
    picked = devices;
  } else if (which === 'mainline') {
    setChecks('f-road', ['N1', 'N3']);
    setChecks('f-type', ['M']);
    $id('f-km-from').value = '99';
    $id('f-km-to').value = '270';
    picked = devices.filter(vdFilter());
  } else if (which === 'screenline') {
    picked = screenlineIds.map((id) => byId.get(id)).filter(Boolean);
    const missing = screenlineIds.filter((id) => !byId.has(id));
    if (missing.length) toast(`屏柵線 VD 不在清單中：${missing.join('、')}`, 'warning');
    $id('f-selected').checked = true;
  } else if (which === 'abnormal') {
    picked = devices.filter(abnormal);
    $id('f-selected').checked = true;
  }
  for (const d of picked) selVd.add(d.id);
  renderVd();
  toast(`已選 ${nf.format(selVd.size)} 台 VD`);
}

document.querySelectorAll('[data-quick]').forEach((b) => b.addEventListener('click', () => quick(b.dataset.quick)));

// 貼上清單
const pasteModal = () => window.bootstrap.Modal.getOrCreateInstance($id('paste-modal'));
$id('paste-open').addEventListener('click', () => {
  $id('paste-result').replaceChildren();
  pasteModal().show();
});
$id('paste-modal').addEventListener('shown.bs.modal', () => $id('paste-text').focus());
$id('paste-apply').addEventListener('click', () => {
  const tokens = [...new Set($id('paste-text').value.split(/[\s,;，、；]+/).map((s) => s.trim()).filter(Boolean))];
  const known = tokens.filter((t) => byId.has(t));
  const unknown = tokens.filter((t) => !byId.has(t));
  if ($id('paste-replace').checked) selVd.clear();
  for (const id of known) selVd.add(id);
  resetVdFilters();
  $id('f-selected').checked = true;
  renderVd();
  if (unknown.length) {
    $id('paste-result').replaceChildren(h('div', { class: 'alert alert-warning py-2 mb-0' },
      `已選 ${known.length} 台；${unknown.length} 個代碼不在清單中（可讀到的月檔都沒有出現過）：`,
      h('div', { class: 'font-monospace small mt-1 text-break' }, unknown.join('\n'))));
  } else {
    pasteModal().hide();
    toast(`已選 ${nf.format(known.length)} 台 VD`);
  }
});

// 複製清單
$id('vd-copy').addEventListener('click', async () => {
  const text = devices.filter((d) => selVd.has(d.id)).map((d) => d.id).join('\n');
  if (!text) {
    toast('尚未選擇 VD', 'warning');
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
  toast(`已複製 ${nf.format(selVd.size)} 個 VD 代碼，可存在筆記，下次用「貼上清單」選回來`);
});

// ---------------------------------------------------------------- 路段

function secFilter() {
  const fw = $id('s-freeway').value;
  const dir = $id('s-dir').value;
  const text = $id('s-text').value.trim();
  return (s) => {
    if (fw && s.freewayId !== fw) return false;
    if (dir && s.dirLabel !== dir) return false;
    if (text && ![s.fromName, s.toName, String(s.from), String(s.to)].some((x) => (x || '').includes(text))) return false;
    return true;
  };
}

let shownSec = [];

function renderSec() {
  shownSec = sections.filter(secFilter());
  $id('sec-rows').replaceChildren(...shownSec.map((s) => {
    const box = h('input', { class: 'form-check-input', type: 'checkbox', value: s.id, 'aria-label': `選取 ${s.id}` });
    box.checked = selSec.has(s.id);
    return h('tr', { class: selSec.has(s.id) ? 'is-selected' : null, dataset: { id: s.id } },
      h('td', { class: 'vdq-check' }, box),
      h('td', null, `國${s.freewayId}`),
      h('td', null, s.dirLabel),
      h('td', { class: 'text-end' }, (s.from / 1000).toFixed(1)),
      h('td', { class: 'text-end' }, (s.to / 1000).toFixed(1)),
      h('td', null, s.fromName || ''),
      h('td', null, s.toName || ''));
  }));
  refreshSecSummary();
}

function refreshSecSummary() {
  $id('sec-count').textContent = selSec.size ? `已選 ${nf.format(selSec.size)} 段` : '尚未選擇';
  const all = $id('sec-all');
  const n = shownSec.filter((s) => selSec.has(s.id)).length;
  all.checked = shownSec.length > 0 && n === shownSec.length;
  all.indeterminate = n > 0 && n < shownSec.length;
  refreshEstimate();
}

function toggleSec(id, on) {
  if (on) selSec.add(id);
  else selSec.delete(id);
  const tr = $id('sec-rows').querySelector(`tr[data-id="${CSS.escape(id)}"]`);
  if (tr) {
    tr.classList.toggle('is-selected', on);
    tr.querySelector('input').checked = on;
  }
}

$id('sec-rows').addEventListener('click', (ev) => {
  const tr = ev.target.closest('tr[data-id]');
  if (!tr) return;
  const on = ev.target.matches('input') ? ev.target.checked : !selSec.has(tr.dataset.id);
  toggleSec(tr.dataset.id, on);
  refreshSecSummary();
});
$id('sec-all').addEventListener('change', (ev) => {
  for (const s of shownSec) toggleSec(s.id, ev.target.checked);
  refreshSecSummary();
});
$id('sec-filters').addEventListener('input', () => renderSec());
$id('sec-filters').addEventListener('change', () => renderSec());
$id('sec-filters').addEventListener('reset', () => setTimeout(renderSec, 0));
$id('sec-filters').addEventListener('submit', (ev) => ev.preventDefault());
$id('sec-clear').addEventListener('click', () => {
  selSec.clear();
  renderSec();
});

// ---------------------------------------------------------------- 分頁

function setKind(k) {
  kind = k;
  document.querySelectorAll('#kind-tabs [data-kind]').forEach((b) => {
    const on = b.dataset.kind === k;
    b.classList.toggle('active', on);
    b.setAttribute('aria-selected', String(on));
  });
  $id('vd-card').classList.toggle('d-none', k !== 'vd');
  $id('summary-card').classList.toggle('d-none', k !== 'summary');
  $id('sec-card').classList.toggle('d-none', k !== 'section');
  $id('format-box').classList.toggle('d-none', k === 'summary');
  if (dl) dl.kindChanged();
}

function refreshEstimate() {
  if (dl) dl.refresh();
}

/** 目前分頁的選取（依清單順序）；VD 另回傳車道數。 */
function selection() {
  if (kind === 'vd') {
    let lanes = 0;
    for (const id of selVd) lanes += laneCount(byId.get(id));
    return { ids: devices.filter((d) => selVd.has(d.id)).map((d) => d.id), lanes };
  }
  if (kind === 'section') return { ids: sections.filter((s) => selSec.has(s.id)).map((s) => s.id), lanes: 0 };
  return { ids: [], lanes: 0 };
}

document.querySelectorAll('#kind-tabs [data-kind]').forEach((b) => b.addEventListener('click', () => setKind(b.dataset.kind)));

// ---------------------------------------------------------------- 開頁

function fillFilters() {
  const roads = [...new Map(devices.filter((d) => d.road).map((d) => [d.road, d.roadLabel])).entries()];
  $id('f-road').replaceChildren(...roads.map(([v, label]) => {
    const id = `road-${v}`;
    return h('div', { class: 'form-check form-check-inline me-0' },
      h('input', { class: 'form-check-input', type: 'checkbox', id, value: v }),
      h('label', { class: 'form-check-label small', for: id }, label));
  }));
  const types = [...new Set(devices.map((d) => d.type).filter(Boolean))];
  types.sort((a, b) => (a === 'M' ? -1 : b === 'M' ? 1 : a.localeCompare(b)));
  $id('f-type').replaceChildren(...types.map((v) => {
    const id = `type-${v}`;
    return h('div', { class: 'form-check form-check-inline me-0' },
      h('input', { class: 'form-check-input', type: 'checkbox', id, value: v }),
      h('label', { class: 'form-check-label small', for: id }, v));
  }));
  const dirs = [...new Map(devices.filter((d) => d.dir).map((d) => [d.dir, d.dirLabel])).entries()];
  $id('f-dir').append(...dirs.map(([v, label]) => h('option', { value: v }, label)));
  const fws = [...new Set(sections.map((s) => s.freewayId))];
  $id('s-freeway').append(...fws.map((v) => h('option', { value: v }, `國${v}`)));
  const sdirs = [...new Set(sections.map((s) => s.dirLabel))];
  $id('s-dir').append(...sdirs.map((v) => h('option', { value: v }, v)));
}

(async () => {
  const user = await initUser(shell);
  if (!user) {
    location.href = `/login.html?next=${encodeURIComponent(location.pathname)}`;
    return;
  }
  $id('mode-badge').classList.toggle('d-none', !isAnalysis());
  try {
    catalog = await api('GET', '/api/vdquery/catalog');
  } catch (e) {
    fail(e);
    $id('avail').textContent = '無法取得清單';
    return;
  }
  devices = catalog.vd.devices;
  devices.forEach((d) => byId.set(d.id, d));
  screenlineIds = [...new Set(catalog.vd.screenlines.map((s) => s.vdId))];
  sections = catalog.section.sections;
  fillFilters();
  renderVd();
  renderSec();
  dl = setupDownload(catalog, () => kind, selection);
})();
