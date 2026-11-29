// 資料下載頁 query.html（依簡報第 4～7 頁）：步驟 1 在路網圖上選匝道格，步驟 2 選時間起迄（整點），
// 步驟 3 下載 CSV。下載完成跳出提示，關閉提示後所有設定恢復預設值。
import { api, ApiError, confirmDialog, fmtTime, h, handleAuthError, isAnalysis, requireLogin } from './common.js';
import { renderNetwork } from './network-svg.js';
import { createShiftButtons } from './date-bar.js';
import { createJobProgress, fileUrl, runExportJob } from './export-job.js';

const HOUR = 3_600_000;
const $id = (id) => document.getElementById(id);
const nf = new Intl.NumberFormat('zh-TW');

let view = null;
let allIds = [];
let maxRows = 1_048_575;
const selected = new Set();
let fromPicker = null;
let toPicker = null;
let busy = false;
/** 可下載的資料期間（/api/query/availability）；earliestMs 為 null 表示目前沒有 RMS 資料。 */
let avail = null;

function setStatus(text, isError = false) {
  const el = $id('view-status');
  el.textContent = text;
  el.title = text;
  el.classList.toggle('is-error', isError);
}

// ---------------------------------------------------------------- 步驟 1：選匝道

function setMode(mode) {
  document.querySelectorAll('input[name="sel-mode"]').forEach((r) => { r.checked = r.value === mode; });
}

/** 依目前選取的數量決定步驟 1 顯示哪個選項（全選／自選／都不選）。 */
function syncMode() {
  if (selected.size === 0) setMode(null);
  else if (selected.size === allIds.length) setMode('all');
  else setMode('custom');
}

function select(id, on) {
  if (on) selected.add(id);
  else selected.delete(id);
  view.setSelected(id, on);
}

function selectAll(on) {
  for (const id of allIds) select(id, on);
  syncMode();
  refreshEstimate();
}

function toggleCell(id) {
  if (busy) return;
  select(id, !selected.has(id));
  syncMode();
  refreshEstimate();
}

document.querySelectorAll('input[name="sel-mode"]').forEach((radio) => {
  radio.addEventListener('click', () => {
    if (busy) {
      syncMode();
      return;
    }
    if (radio.value === 'all') {
      // 同簡報：全選再點一次，所有「〇」恢復空白
      selectAll(selected.size !== allIds.length);
    } else if (radio.value === 'clear') {
      selectAll(false);
    } else {
      // 自選：在路網圖上點選；目前若是全選或都沒選，維持原狀，只提示怎麼選
      if (selected.size === 0 || selected.size === allIds.length) $id('sel-hint').classList.add('is-attention');
      syncMode();
      if (selected.size === 0) setMode('custom');
    }
  });
});

// ---------------------------------------------------------------- 步驟 2：時間

function floorHour(ms) {
  return Math.floor(ms / HOUR) * HOUR;
}

/**
 * 最晚可選的時間：現在所在這一小時的下一個整點（伺服器只輸出到現在，所以目前這一小時的資料也下載得到）。
 * 分析模式不再收集新資料，改以最後一筆資料所在這一小時的下一個整點為準。
 */
function latestHour() {
  const now = isAnalysis() && avail && avail.latestMs ? Math.min(avail.latestMs, Date.now()) : Date.now();
  const f = floorHour(now);
  return new Date(f === now ? f : f + HOUR);
}

/** 最早可選的時間：有資料的最早整點；不知道時不限制。 */
function earliestHour() {
  return avail && avail.earliestMs ? new Date(floorHour(avail.earliestMs)) : null;
}

/**
 * 預設：開始＝現在的整點往前一個月，結束＝現在的整點（同簡報 today−1 個月～today）；
 * 開始早於最早的資料時，改從最早有資料的整點開始（例如系統剛開始收集）。
 */
function defaultRange() {
  const end = latestHour();
  let start = new Date(end);
  start.setMonth(start.getMonth() - 1);
  const first = earliestHour();
  if (first && first > start) start = first > end ? end : first;
  return [start, end];
}

const ym = (u) => `${u.slice(0, 4)}/${u.slice(4)}`;
const short = (ms) => fmtTime(ms).slice(0, 16);

/** 步驟 2 上方說明：哪段時間有資料、外接硬碟、系統停機期間。 */
function showAvailability() {
  const box = $id('avail');
  const lines = [];
  if (!avail) {
    box.replaceChildren('無法取得可下載的資料期間');
    return;
  }
  if (!avail.earliestMs) {
    lines.push(h('div', { class: 'is-warn' }, '目前還沒有 RMS 資料可以下載。'));
  } else {
    lines.push(h('div', null, h('span', { class: 'airms-k' }, '可下載的資料'),
      h('strong', null, `${short(avail.earliestMs)} ～ ${short(avail.latestMs)}`)));
    if (avail.firstRunMs && avail.firstRunMs >= avail.earliestMs - 3_600_000) {
      lines.push(h('div', { class: 'airms-hint' }, `系統從 ${short(avail.firstRunMs)} 開始收集資料，更早的時間沒有資料。`));
    } else if (isAnalysis()) {
      lines.push(h('div', { class: 'airms-hint' }, '分析模式：只能下載資料目錄裡有的月份；更早的月份請從外接硬碟複製過來。'));
    } else if (!avail.backupEnabled) {
      lines.push(h('div', { class: 'airms-hint' }, '更早的資料已依保留期限刪除（這台機器沒有啟用外接硬碟備份）。'));
    }
  }
  if (avail.backupMonths.length) {
    lines.push(h('div', { class: 'airms-hint' },
      `${avail.backupMonths.map(ym).join('、')} 的資料已移到外接硬碟（目前已接上，可以下載）。`));
  }
  if (avail.offlineMonths.length && isAnalysis()) {
    lines.push(h('div', { class: 'is-warn' },
      `${avail.offlineMonths.map(ym).join('、')} 的資料有備份紀錄，但資料目錄裡沒有，這些月份無法下載；`
      + '請從外接硬碟複製 db/rms/ 的月檔到資料目錄的 db/rms/ 後重新整理此頁。'));
  } else if (avail.offlineMonths.length) {
    lines.push(h('div', { class: 'is-warn' },
      `${avail.offlineMonths.map(ym).join('、')} 的資料已移到外接硬碟，但外接硬碟目前沒有接上，這些月份無法下載；`
      + '接上後重新整理此頁即可。'));
  }
  const outs = (avail.outages || []).filter((o) => !avail.earliestMs || o.toMs > avail.earliestMs);
  if (outs.length) {
    const recent = outs.slice(-5).reverse().map((o) => `${short(o.fromMs)} ～ ${short(o.toMs)}`);
    lines.push(h('div', { class: 'airms-hint' }, `系統停機（沒有收集資料）：${recent.join('；')}`
      + `${outs.length > 5 ? `，另有 ${outs.length - 5} 段` : ''}。這些時段下載檔的 RMS 欄位是空白。`));
  }
  const gaps = avail.sourceGaps || [];
  if (gaps.length) {
    const recent = gaps.map((g) => `${short(g.fromMs)} ～ ${short(g.toMs)}（${g.label}）`);
    lines.push(h('div', { class: 'airms-hint' }, `來源中斷（系統有執行但沒拿到新資料，最近 5 段 10 分鐘以上）：${recent.join('；')}。`
      + 'RMS 欄位在這些時段也是空白。'));
  }
  box.replaceChildren(...lines);
}

async function loadAvailability() {
  try {
    avail = await api('GET', '/api/query/availability');
  } catch (e) {
    if (handleAuthError(e)) return;
    avail = null;
  }
  showAvailability();
}

/** 台北時間的「2026-10-07T10:00」（伺服器用台北時間解讀）。 */
function isoLocal(d) {
  const p = new Intl.DateTimeFormat('en-CA', { timeZone: 'Asia/Taipei', year: 'numeric', month: '2-digit', day: '2-digit',
    hour: '2-digit', hourCycle: 'h23' }).formatToParts(d);
  const o = Object.fromEntries(p.map((x) => [x.type, x.value]));
  return `${o.year}-${o.month}-${o.day}T${o.hour}:00`;
}

function locale() {
  const base = window.flatpickr.l10ns.zh_tw;
  return {
    ...base,
    // 簡報：星期標題為 日、一、二…；月份顯示「7月」
    weekdays: { shorthand: ['日', '一', '二', '三', '四', '五', '六'], longhand: base.weekdays.longhand },
    months: { shorthand: Array.from({ length: 12 }, (_, i) => `${i + 1}月`),
      longhand: Array.from({ length: 12 }, (_, i) => `${i + 1}月`) },
  };
}

function setupPickers() {
  const common = {
    locale: locale(),
    enableTime: true,
    time_24hr: true,
    minuteIncrement: 60,
    dateFormat: 'Y/m/d(D) H:00',
    maxDate: latestHour(),
    disableMobile: true,
    monthSelectorType: 'static',
    // 只到「時」：分鐘固定 00，不能改
    onReady: (sel, str, fp) => {
      if (fp.minuteElement) {
        fp.minuteElement.readOnly = true;
        fp.minuteElement.tabIndex = -1;
      }
    },
  };
  fromPicker = window.flatpickr($id('time-from'), {
    ...common,
    onChange: ([d]) => {
      if (!d) return;
      d.setMinutes(0, 0, 0);
      // 防呆：結束時間不可早於開始時間（日曆上開始以前的日期變灰色）
      toPicker.set('minDate', d);
      const end = toPicker.selectedDates[0];
      if (end && end < d) toPicker.setDate(d, false);
      refreshEstimate();
    },
  });
  toPicker = window.flatpickr($id('time-to'), {
    ...common,
    onChange: ([d]) => {
      if (d) d.setMinutes(0, 0, 0);
      refreshEstimate();
    },
  });
}

function resetTimes() {
  const [start, end] = defaultRange();
  const first = earliestHour();
  fromPicker.set('maxDate', latestHour());
  toPicker.set('maxDate', latestHour());
  // 沒有資料的日期（系統開始收集以前、已刪除且沒有備份的月份）在月曆上反灰
  fromPicker.set('minDate', first);
  fromPicker.setDate(start, false);
  toPicker.set('minDate', start);
  toPicker.setDate(end, false);
  document.querySelector('input[name="interval"][value="5"]').checked = true;
}

function intervalMin() {
  return Number(document.querySelector('input[name="interval"]:checked').value);
}

document.querySelectorAll('input[name="interval"]').forEach((r) => r.addEventListener('change', refreshEstimate));

// ---------------------------------------------------------------- 步驟 3：下載

/** 預計列數＝選取的格數 × 時間點數（結束晚於現在時只算到現在）；與伺服器的算法相同。 */
function estimate() {
  const from = fromPicker && fromPicker.selectedDates[0];
  const to = toPicker && toPicker.selectedDates[0];
  if (!from || !to) return null;
  const step = intervalMin() * 60_000;
  const fromMs = floorHour(from.getTime());
  let toMs = floorHour(to.getTime());
  const now = Date.now();
  if (toMs > now) toMs = fromMs + Math.floor((now - fromMs) / step) * step;
  if (toMs < fromMs) return { slots: 0, rows: 0 };
  const slots = Math.floor((toMs - fromMs) / step) + 1;
  return { slots, rows: slots * selected.size };
}

/** 「◀ 前 N」「後 N ▶」：開始與結束一起平移一整段（不超出有資料的期間）。 */
let shift = null;

function setupShift() {
  shift = createShiftButtons($id('time-shift'), {
    get: () => [fromPicker.selectedDates[0], toPicker.selectedDates[0]],
    set: (a, b) => {
      fromPicker.setDate(a, false);
      toPicker.set('minDate', a);
      toPicker.setDate(b, false);
      refreshEstimate();
    },
    min: () => earliestHour(),
    max: () => latestHour(),
  });
}

function refreshEstimate() {
  if (shift) shift.refresh();
  const est = estimate();
  const el = $id('row-estimate');
  const btn = $id('download-btn');
  $id('sel-count').textContent = selected.size
    ? `已選 ${selected.size} 格（共 ${allIds.length} 格）` : '尚未選擇匝道';
  el.classList.remove('is-over');
  if (!selected.size) {
    el.textContent = '請先在步驟 1 選擇匝道';
  } else if (!est) {
    el.textContent = '請在步驟 2 選擇時間';
  } else if (est.slots === 0) {
    el.textContent = '結束時間不可早於開始時間';
    el.classList.add('is-over');
  } else if (est.rows > maxRows) {
    el.textContent = `預計 ${nf.format(est.rows)} 列，超過 Excel 上限 ${nf.format(maxRows)} 列，請減少匝道或縮短時間`;
    el.classList.add('is-over');
  } else {
    el.textContent = `預計 ${nf.format(est.rows)} 列（${selected.size} 格 × ${nf.format(est.slots)} 個時間點）`;
  }
  btn.disabled = busy || !selected.size || !est || est.slots === 0 || est.rows > maxRows
    || Boolean(avail && !avail.earliestMs);
}

function setBusy(on) {
  busy = on;
  const btn = $id('download-btn');
  btn.replaceChildren(on ? Object.assign(document.createElement('span'),
    { className: 'spinner-border spinner-border-sm me-1' }) : '', on ? '產生中…' : '下載');
  document.querySelectorAll('#step1 input, #step2 input').forEach((i) => { i.disabled = on; });
  refreshEstimate();
}

/**
 * 下載完成畫面：所選期間內讀不到月檔的月份。系統開始收集以前的月份本來就沒有資料，不列；
 * 有備份紀錄的月份是外接硬碟沒接上，其餘是 SD 卡與外接硬碟都沒有（例如空間不足時已刪除）。
 */
function showMissingMonths(units) {
  const box = $id('done-missing');
  const startedMs = avail?.firstRunMs;
  const list = units.filter((u) => !startedMs
    || new Date(Number(u.slice(0, 4)), Number(u.slice(4)), 1).getTime() > startedMs);
  const offlineSet = new Set(avail?.offlineMonths || []);
  const offline = list.filter((u) => offlineSet.has(u));
  const gone = list.filter((u) => !offlineSet.has(u));
  const lines = [];
  if (offline.length && isAnalysis()) {
    lines.push(h('div', null, `${offline.map(ym).join('、')} 的資料有備份紀錄，但資料目錄裡沒有，這些月份的 RMS 欄位是空白；`
      + '請從外接硬碟複製 db/rms/ 的月檔到資料目錄的 db/rms/ 後重新下載。'));
  } else if (offline.length) {
    lines.push(h('div', null, `${offline.map(ym).join('、')} 的資料在外接硬碟上，但外接硬碟目前沒有接上，`
      + '這些月份的 RMS 欄位是空白；接上後重新下載即可。'));
  }
  if (gone.length) {
    lines.push(h('div', null, `${gone.map(ym).join('、')} 讀不到月檔（SD 卡與外接硬碟都沒有），這些月份的 RMS 欄位是空白。`));
  }
  box.replaceChildren(...lines);
  box.hidden = lines.length === 0;
}

// 步驟 3：送出後在背景產生，進度區顯示排隊與進度、可以取消；完成後瀏覽器直接下載
const JOBS = '/api/query/jobs';
let job = null;
const progress = createJobProgress($id('download-progress'), () => job && job.cancel());

$id('download-btn').addEventListener('click', async () => {
  const est = estimate();
  if (!est || busy) return;
  $id('download-error').textContent = '';
  progress.clear();
  setBusy(true);
  try {
    const body = {
      cells: allIds.filter((id) => selected.has(id)),
      from: isoLocal(fromPicker.selectedDates[0]),
      to: isoLocal(toPicker.selectedDates[0]),
      interval: intervalMin(),
    };
    job = runExportJob('/api/query/rms', JOBS, body, progress.update);
    const s = await job.result;
    if (s.state === 'DONE') {
      $id('done-name').textContent = s.fileName;
      $id('done-rows').textContent = `共 ${nf.format(s.rows)} 列，其中 ${nf.format(s.rowsWithData)} 列有 RMS 資料`
        + `${s.rowsWithData < s.rows ? '（沒有資料的時間點，RMS 欄位是空白）' : ''}。`;
      $id('done-again').href = fileUrl(JOBS, s.id);
      showMissingMonths(s.missingMonths || []);
      window.bootstrap.Modal.getOrCreateInstance($id('done-modal')).show();
    } else if (s.state === 'CANCELLED') {
      progress.update(s);
    } else {
      progress.clear();
      $id('download-error').textContent = `下載失敗：${s.message || '系統錯誤'}`;
    }
  } catch (e) {
    progress.clear();
    if (handleAuthError(e)) return;
    $id('download-error').textContent = `下載失敗：${e instanceof ApiError ? e.message : '系統錯誤'}`;
  } finally {
    job = null;
    setBusy(false);
  }
});

// 同簡報：提示畫面關閉後，所有設定值恢復成預設值
$id('done-modal').addEventListener('hidden.bs.modal', async () => {
  progress.clear();
  selectAll(false);
  await loadAvailability();
  resetTimes();
  $id('sel-hint').classList.remove('is-attention');
  refreshEstimate();
});

$id('logout-btn').addEventListener('click', async () => {
  if (!await confirmDialog('登出', '確定登出？', '登出', 'secondary')) return;
  try {
    await api('POST', '/api/auth/logout');
  } finally {
    location.href = '/login.html';
  }
});

// ---------------------------------------------------------------- 開頁

(async () => {
  const user = await requireLogin();      // 同時取得下載需要的 CSRF token
  if (!user) return;
  $id('view-user').textContent = user.displayName;
  $id('mode-badge').classList.toggle('d-none', !isAnalysis());
  try {
    const j = await api('GET', '/api/query/network');
    maxRows = j.maxRows;
    view = renderNetwork($id('network'), j.network, { onCellClick: toggleCell, panels: false });
    // 依伺服器的標準順序（國道、方向、里程）；只保留圖上畫得出來的格
    const drawn = new Set(view.selectableIds());
    allIds = j.cells.map((c) => c.id).filter((id) => drawn.has(id));
    await loadAvailability();
    setupPickers();
    resetTimes();
    setupShift();
    refreshEstimate();
    setStatus('');
  } catch (e) {
    if (handleAuthError(e)) return;
    setStatus(`無法載入路網：${e.message}`, true);
  }
})();
