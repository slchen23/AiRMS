// 抓取狀態（內部用）：各來源什麼時段沒有抓到資料、為什麼。
import { api, fmtTime, h, handleAuthError, isAnalysis, showAlert } from './common.js';
import { initUser, renderShell } from './layout.js';
import { createDayBar, isoOf, isoToMs } from './date-bar.js';

const shell = renderShell('feedstatus');
const $id = (id) => document.getElementById(id);
const nf = new Intl.NumberFormat('zh-TW');
const SOURCES = [['vd', 'VD'], ['section', '路段'], ['rms', 'RMS']];
const SOURCE_LABEL = { system: '系統', vd: 'VD', section: '路段', rms: 'RMS' };
const TYPE = {
  DOWN: ['系統停機', 'text-bg-dark'],
  DISABLED: ['來源停用', 'text-bg-secondary'],
  NO_RECORD: ['沒有抓取紀錄', 'fs-badge-none'],
  FAIL: ['抓取失敗', 'text-bg-danger'],
  REJECTED: ['內容被拒收', 'text-bg-danger'],
  LOCAL: ['本機寫入失敗', 'text-bg-danger'],
  STALE: ['來源沒更新', 'fs-badge-stale'],
};
const CELL = {
  ok: '正常', warn: '有失敗但有成功', fail: '整格沒抓到', stale: '來源沒更新', none: '沒有抓取紀錄',
  disabled: '來源停用', down: '系統停機', unknown: '不明（沒有抓取紀錄月檔或系統還沒開始收集）', future: '',
  up: '執行中', partial: '部分時間停機',
};
const OUTCOME = { OK: '成功', PARTIAL: '部分', UNCHANGED: '沒變', FETCH_FAILED: '失敗', REJECTED: '拒收',
  ARCHIVE_FAILED: '存檔失敗', DB_FAILED: '寫入失敗' };
const STATE = { OK: ['success', '正常'], DEGRADED: ['danger', '異常'], WARMING_UP: ['secondary', '啟動中'],
  DISABLED: ['light', '已停用'] };

let report = null;
let windowFilter = null;

function fail(e) {
  if (!handleAuthError(e)) showAlert($id('page-alert'), 'danger', e.message);
}

const short = (ms) => fmtTime(ms).slice(0, 16);

function duration(ms) {
  const m = Math.round(ms / 60_000);
  if (m < 1) return '不到 1 分';
  const d = Math.floor(m / 1440);
  const hh = Math.floor((m % 1440) / 60);
  const mm = m % 60;
  return `${d ? `${d}天` : ''}${hh ? `${hh}時` : ''}${mm || (!d && !hh) ? `${mm}分` : ''}`;
}

/** 台北時間的「2026-11-09T00:00」。 */
function isoLocal(ms) {
  const p = new Intl.DateTimeFormat('en-CA', { timeZone: 'Asia/Taipei', year: 'numeric', month: '2-digit', day: '2-digit',
    hour: '2-digit', minute: '2-digit', hourCycle: 'h23' }).formatToParts(new Date(ms));
  const o = Object.fromEntries(p.map((x) => [x.type, x.value]));
  return `${o.year}-${o.month}-${o.day}T${o.hour}:${o.minute}`;
}

// ---------------------------------------------------------------- 讀取

let bar = null;
let minSet = false;
let loadSeq = 0;

async function load() {
  showAlert($id('page-alert'), null, null);
  const r = bar.get();
  const fromMs = isoToMs(r.from);
  const toMs = isoToMs(r.to);
  const seq = ++loadSeq;      // 連續按「-1日」時只採用最後一次的結果，避免較慢的舊回應蓋掉新的
  let result;
  try {
    result = await api('GET', `/api/feedstatus/report?from=${encodeURIComponent(isoLocal(fromMs))}`
      + `&to=${encodeURIComponent(isoLocal(toMs))}`);
  } catch (e) {
    if (seq === loadSeq) fail(e);
    return;
  }
  if (seq !== loadSeq) return;
  report = result;
  // 系統第一次啟動以前沒有資料：往前按到那一天就停用
  if (!minSet && report.firstRunMs) {
    minSet = true;
    bar.setMin(isoOf(report.firstRunMs));
    if (seq !== loadSeq) return;     // 日期被拉回最早那天，已經重新查詢
  }
  windowFilter = null;
  renderCurrent();
  renderTimeline();
  renderIncidents();
  renderDays();
}

$id('reload').addEventListener('click', () => load());

// ---------------------------------------------------------------- 目前狀態

function renderCurrent() {
  const cur = report.current || {};
  $id('current-rows').replaceChildren(...SOURCES.map(([key]) => {
    const f = cur[key] || {};
    const [kind, label] = STATE[f.state] || ['secondary', f.state || '—'];
    const ms = (iso) => (iso ? fmtTime(Date.parse(iso)) : '');
    return h('tr', null,
      h('td', null, f.label || key),
      h('td', null, h('span', { class: `badge text-bg-${kind}` }, label),
        f.lastOutcome && f.lastOutcome !== 'OK' && f.lastOutcome !== 'UNCHANGED'
          ? h('span', { class: 'small text-secondary ms-1' }, `最後一次：${OUTCOME[f.lastOutcome] || f.lastOutcome}`) : null),
      h('td', null, ms(f.lastAttemptAt)),
      h('td', null, ms(f.lastSuccessAt)),
      h('td', null, f.lastFeedTime || ''),
      h('td', { class: 'text-end' }, f.consecutiveFailures ?? ''),
      h('td', { class: 'text-end' }, `${report.staleMinutes[key]} 分`));
  }));
}

// ---------------------------------------------------------------- 時間軸

function cellTitle(from, to, label, c) {
  const lines = [`${short(from)} ～ ${short(to).slice(11)}`, label];
  if (c && c.n) {
    const parts = Object.keys(OUTCOME).filter((k) => c[k]).map((k) => `${OUTCOME[k]} ${c[k]}`);
    lines.push(`抓取 ${c.n} 次：${parts.join('、')}`);
  }
  if (c && c.staleMin) lines.push(`來源沒更新 ${c.staleMin} 分`);
  return lines.join('\n');
}

function renderTimeline() {
  const r = report;
  const tl = r.timeline;
  const n = tl.system.length;
  const rows = [];
  const row = (label, cells) => h('div', { class: 'fs-row' }, h('div', { class: 'fs-label' }, label),
    h('div', { class: 'fs-cells' }, ...cells));
  const mk = (i, state, title) => h('button', { type: 'button', class: `fs-cell s-${state}`, title, 'aria-label': title,
    dataset: { i: String(i) } });
  rows.push(row('系統運作', tl.system.map((s, i) => {
    const from = r.fromMs + i * r.bucketMs;
    return mk(i, s, cellTitle(from, Math.min(from + r.bucketMs, r.toMs), CELL[s]));
  })));
  for (const [key, label] of SOURCES) {
    rows.push(row(label, tl[key].map((c, i) => {
      const from = r.fromMs + i * r.bucketMs;
      return mk(i, c.s, cellTitle(from, Math.min(from + r.bucketMs, r.toMs), CELL[c.s], c));
    })));
  }
  // 時間刻度：大約 6 個
  const step = Math.max(1, Math.round(n / 6));
  const ticks = [];
  for (let i = 0; i < n; i += step) {
    const t = r.fromMs + i * r.bucketMs;
    const text = r.bucketMs >= 3_600_000 ? short(t).slice(5, 10) : short(t).slice(11);
    ticks.push(h('span', { class: 'fs-tick', dataset: { pos: String(Math.round((i / n) * 1000) / 10) } }, text));
  }
  const axis = h('div', { class: 'fs-row' }, h('div', { class: 'fs-label' }), h('div', { class: 'fs-axis' }, ...ticks));
  $id('timeline').replaceChildren(...rows, axis);
  // 刻度位置（CSP 不允許 inline style，用 CSSOM 設定）
  $id('timeline').querySelectorAll('.fs-tick').forEach((t) => { t.style.left = `${t.dataset.pos}%`; });
  $id('timeline').querySelectorAll('.fs-cells').forEach((c) => { c.style.gridTemplateColumns = `repeat(${n}, 1fr)`; });
  $id('tl-note').textContent = `${short(r.fromMs)} ～ ${short(r.toMs)}，每格 ${duration(r.bucketMs)}；點格子看那段時間的中斷`;
  const notes = [];
  if (r.firstRunMs && r.firstRunMs > r.fromMs) notes.push(`系統從 ${short(r.firstRunMs)} 開始收集，更早的時間標為不明。`);
  const unknown = r.unknown.filter((u) => !r.firstRunMs || u.fromMs >= r.firstRunMs);
  if (unknown.length) {
    notes.push(`${unknown.map((u) => `${short(u.fromMs)} ～ ${short(u.toMs)}`).join('、')} 沒有抓取紀錄月檔`
      + '（已過「抓取紀錄保留月數」），原因不明。');
  }
  if (isAnalysis()) notes.push('分析模式：這台不抓資料，顯示的是複製過來的抓取紀錄與啟停紀錄。');
  $id('tl-notes').replaceChildren(...notes.map((x) => h('div', null, x)));
}

$id('timeline').addEventListener('click', (ev) => {
  const b = ev.target.closest('.fs-cell');
  if (!b || !report) return;
  const from = report.fromMs + Number(b.dataset.i) * report.bucketMs;
  windowFilter = [from, Math.min(from + report.bucketMs, report.toMs)];
  renderIncidents();
  $id('inc-rows').closest('.card').scrollIntoView({ behavior: 'smooth', block: 'start' });
});

$id('inc-window-clear').addEventListener('click', () => {
  windowFilter = null;
  renderIncidents();
});

// ---------------------------------------------------------------- 中斷清單

function filteredIncidents() {
  const src = $id('inc-source').value;
  const type = $id('inc-type').value;
  const hideShort = $id('inc-short').checked;
  return report.incidents.filter((i) => (!src || i.source === src) && (!type || i.type === type)
    && (!hideShort || i.toMs - i.fromMs >= 5 * 60_000)
    && (!windowFilter || (i.fromMs < windowFilter[1] && i.toMs > windowFilter[0])));
}

function renderIncidents() {
  const list = filteredIncidents();
  $id('inc-rows').replaceChildren(...(list.length ? list.map((i) => {
    const [label, cls] = TYPE[i.type] || [i.type, 'text-bg-secondary'];
    return h('tr', null,
      h('td', null, SOURCE_LABEL[i.source] || i.source),
      h('td', null, h('span', { class: `badge ${cls}` }, label)),
      h('td', { class: 'text-nowrap' }, short(i.fromMs)),
      h('td', { class: 'text-nowrap' }, i.ongoing ? h('span', { class: 'text-danger' }, '持續中') : short(i.toMs)),
      h('td', { class: 'text-end text-nowrap' }, duration(i.toMs - i.fromMs)),
      h('td', { class: 'text-end' }, i.count || ''),
      h('td', { class: 'small text-break' }, i.reason || ''));
  }) : [h('tr', null, h('td', { colspan: '7', class: 'text-secondary' }, '這段期間沒有中斷。'))]));
  $id('inc-count').textContent = `共 ${nf.format(list.length)} 筆`;
  $id('inc-window').classList.toggle('d-none', !windowFilter);
  $id('inc-window-clear').classList.toggle('d-none', !windowFilter);
  if (windowFilter) $id('inc-window').textContent = `只看 ${short(windowFilter[0])} ～ ${short(windowFilter[1]).slice(11)}`;
}

['inc-source', 'inc-type', 'inc-short'].forEach((id) => $id(id).addEventListener('change', renderIncidents));
$id('inc-type').append(...Object.entries(TYPE).map(([k, [label]]) => h('option', { value: k }, label)));

$id('inc-csv').addEventListener('click', () => {
  if (!report) return;
  const esc = (v) => {
    const s = String(v ?? '');
    return /[",\r\n]/.test(s) ? `"${s.replace(/"/g, '""')}"` : s;
  };
  const lines = [['來源', '種類', '開始', '結束', '持續(分)', '次數', '原因'].join(',')];
  for (const i of filteredIncidents()) {
    lines.push([SOURCE_LABEL[i.source] || i.source, (TYPE[i.type] || [i.type])[0], fmtTime(i.fromMs),
      i.ongoing ? '持續中' : fmtTime(i.toMs), Math.round((i.toMs - i.fromMs) / 60_000), i.count || '', i.reason || '']
      .map(esc).join(','));
  }
  const blob = new Blob(['﻿', lines.join('\r\n')], { type: 'text/csv;charset=utf-8' });
  const a = Object.assign(document.createElement('a'), { href: URL.createObjectURL(blob),
    download: `airms-feed-incidents_${isoOf(report.fromMs).replace(/-/g, '')}_${isoOf(report.toMs - 1).replace(/-/g, '')}.csv` });
  document.body.append(a);
  a.click();
  a.remove();
  setTimeout(() => URL.revokeObjectURL(a.href), 60_000);
});

// ---------------------------------------------------------------- 每日統計

function renderDays() {
  const rows = [...report.days].reverse();
  $id('day-rows').replaceChildren(...rows.map((d) => {
    const pct = d.freshPct;
    const cls = pct === null ? 'text-secondary' : pct < 80 ? 'text-danger fw-bold' : pct < 95 ? 'text-warning-emphasis fw-bold' : '';
    const v = (k) => h('td', { class: 'text-end' }, d[k] ? nf.format(d[k]) : '');
    return h('tr', null,
      h('td', { class: 'text-nowrap' }, d.date),
      h('td', null, SOURCE_LABEL[d.source]),
      v('attempts'), v('OK'), v('UNCHANGED'), v('PARTIAL'), v('FETCH_FAILED'), v('REJECTED'),
      h('td', { class: 'text-end' }, (d.ARCHIVE_FAILED || 0) + (d.DB_FAILED || 0) || ''),
      v('newPeriods'), v('incidents'),
      h('td', { class: `text-end ${cls}` }, pct === null ? '—' : `${pct}%`));
  }));
}

// ---------------------------------------------------------------- 開頁

(async () => {
  const user = await initUser(shell);
  if (!user) {
    location.href = `/login.html?next=${encodeURIComponent(location.pathname)}`;
    return;
  }
  $id('mode-badge').classList.toggle('d-none', !isAnalysis());
  bar = createDayBar($id('date-bar'), { spans: [1, 7, 30], span: 1, onChange: () => load() });
  load();
})();
