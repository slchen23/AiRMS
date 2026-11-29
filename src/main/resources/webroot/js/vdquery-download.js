// VD／路段查詢兩頁共用（清單選取頁 vdquery.html、地圖選取頁 vdmap.html）：可下載的資料期間、時間、格式、
// 補上缺漏期、預估列數與下載。兩頁只差在「怎麼選 VD／路段」，下載的原則與 API 完全相同。
// 兩頁使用相同的元素 id：avail、time-from、time-to、[data-range]、input[name=format]、fill、download-btn、
// estimate、download-result、#kind-tabs。
import { ApiError, fmtTime, h, handleAuthError, isAnalysis } from './common.js';
import { createShiftButtons } from './date-bar.js';
import { createJobProgress, fileUrl, runExportJob } from './export-job.js';

const $id = (id) => document.getElementById(id);
const HOUR = 3_600_000;
const DAY = 24 * HOUR;
const nf = new Intl.NumberFormat('zh-TW');
const ym = (u) => `${u.slice(0, 4)}/${u.slice(4)}`;
const short = (ms) => fmtTime(ms).slice(0, 16);

/**
 * @param {object} catalog /api/vdquery/catalog 的結果
 * @param {() => string} getKind 目前分頁：'vd'、'summary'、'section'
 * @param {() => {ids: string[], lanes: number}} getSelection 目前的選取（依顯示順序）；VD 另回傳車道數
 * @returns {{refresh: () => void, kindChanged: () => void}}
 */
export function setupDownload(catalog, getKind, getSelection) {
  let fromPicker = null;
  let toPicker = null;
  let busy = false;

  function series() {
    return getKind() === 'section' ? catalog.section : catalog.vd;
  }

  function showAvailability() {
    const s = series();
    const lines = [];
    if (!s.earliestMs) {
      lines.push(h('div', { class: 'text-warning' }, '目前沒有資料可以下載。'));
    } else {
      lines.push(h('div', null, h('span', { class: 'text-secondary' }, '可下載的資料：'),
        h('strong', null, `${short(s.earliestMs)} ～ ${short(s.latestMs)}`)));
    }
    if (getKind() !== 'section' && catalog.vd.latestFeedMs) {
      lines.push(h('div', { class: 'text-secondary' }, `最新一期：檔頭 ${fmtTime(catalog.vd.latestFeedMs)}，`
        + `抓到 ${fmtTime(catalog.vd.latestReceivedMs)}`));
    }
    if (s.backupMonths.length) {
      lines.push(h('div', { class: 'text-secondary' }, `${s.backupMonths.map(ym).join('、')} 從外接硬碟讀。`));
    }
    if (s.offlineMonths.length) {
      lines.push(h('div', { class: 'text-warning' }, `${s.offlineMonths.map(ym).join('、')} 已備份，但目前讀不到月檔`
        + `（外接硬碟沒接上${isAnalysis() ? '，或沒有複製到資料目錄' : ''}），這些月份下載不到。`));
    }
    $id('avail').replaceChildren(...lines);
  }

  function floorHour(ms) {
    return Math.floor(ms / HOUR) * HOUR;
  }

  function ceilHour(ms) {
    const f = floorHour(ms);
    return f === ms ? f : f + HOUR;
  }

  /** 參考時間：一般是現在；分析模式不再收集新資料，改用最後一筆資料的時間。 */
  function refMs() {
    const latest = series().latestMs;
    return isAnalysis() && latest ? Math.min(latest, Date.now()) : Date.now();
  }

  function startOfDay(ms) {
    const d = new Date(ms);
    d.setHours(0, 0, 0, 0);
    return d.getTime();
  }

  function setRange(fromMs, toMs) {
    fromPicker.setDate(new Date(fromMs), false);
    toPicker.setDate(new Date(toMs), false);
    refreshEstimate();
  }

  document.querySelectorAll('[data-range]').forEach((b) => b.addEventListener('click', () => {
    const ref = refMs();
    const today = startOfDay(ref);
    if (b.dataset.range === 'today') setRange(today, ceilHour(ref));
    else if (b.dataset.range === 'yesterday') setRange(startOfDay(today - 12 * HOUR), today);
    else if (b.dataset.range === 'week') setRange(startOfDay(today - 6.5 * DAY), today);
    else if (b.dataset.range === 'lastMonth') {
      const d = new Date(today);
      const first = new Date(d.getFullYear(), d.getMonth(), 1);
      const prev = new Date(d.getFullYear(), d.getMonth() - 1, 1);
      setRange(prev.getTime(), first.getTime());
    }
  }));

  function locale() {
    const base = window.flatpickr.l10ns.zh_tw;
    return {
      ...base,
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
      disableMobile: true,
      monthSelectorType: 'static',
      onReady: (sel, str, fp) => {
        if (fp.minuteElement) {
          fp.minuteElement.readOnly = true;
          fp.minuteElement.tabIndex = -1;
        }
      },
      onChange: ([d]) => {
        if (d) d.setMinutes(0, 0, 0);
        refreshEstimate();
      },
    };
    fromPicker = window.flatpickr($id('time-from'), common);
    toPicker = window.flatpickr($id('time-to'), common);
    const end = ceilHour(refMs());
    setRange(end - DAY, end);
  }

  /** 台北時間的「2026-10-07T10:00」（伺服器用台北時間解讀）。 */
  function isoLocal(d) {
    const p = new Intl.DateTimeFormat('en-CA', { timeZone: 'Asia/Taipei', year: 'numeric', month: '2-digit', day: '2-digit',
      hour: '2-digit', hourCycle: 'h23' }).formatToParts(d);
    const o = Object.fromEntries(p.map((x) => [x.type, x.value]));
    return `${o.year}-${o.month}-${o.day}T${o.hour}:00`;
  }

  function format() {
    return document.querySelector('input[name="format"]:checked').value;
  }

  /** 檢查條件；回傳錯誤訊息或 null。 */
  function problem() {
    const from = fromPicker && fromPicker.selectedDates[0];
    const to = toPicker && toPicker.selectedDates[0];
    if (!from || !to) return '請選擇開始與結束時間';
    if (to <= from) return '結束時間必須晚於開始時間';
    if (from.getTime() > Date.now()) return '開始時間不可晚於現在';
    if (to - from > 366 * DAY) return '時間區間最長 366 天';
    const kind = getKind();
    if (kind === 'vd' && !getSelection().ids.length) return '請選擇 VD';
    if (kind === 'section' && !getSelection().ids.length) return '請選擇路段';
    return null;
  }

  let shift = null;

  function refreshEstimate() {
    if (shift) shift.refresh();
    const el = $id('estimate');
    const btn = $id('download-btn');
    if (!fromPicker) return;
    const p = problem();
    el.className = 'small';
    if (p) {
      el.textContent = p;
      el.classList.add('text-secondary');
      btn.disabled = true;
      return;
    }
    btn.disabled = busy;
    const hours = (toPicker.selectedDates[0] - fromPicker.selectedDates[0]) / HOUR;
    const periods = Math.round(hours * 12);     // VD 每 5 分鐘一期
    const kind = getKind();
    if (kind === 'summary') {
      el.textContent = `約 ${nf.format(periods)} 期（每期一列）`;
      return;
    }
    if (kind === 'section') {
      el.textContent = `已選 ${nf.format(getSelection().ids.length)} 段；列數＝期數 × 段數，下載前伺服器會檢查上限`;
      return;
    }
    const lanes = getSelection().lanes;
    const rows = periods * lanes;
    const limit = format() === 'gz' ? catalog.limits.gz : catalog.limits.csv;
    el.textContent = `預估約 ${nf.format(rows)} 列（約 ${nf.format(periods)} 期 × ${nf.format(lanes)} 個車道）`;
    if (rows > limit) {
      el.textContent += `，超過${format() === 'gz' ? '單次' : ' Excel '}上限 ${nf.format(limit)} 列，請減少 VD 或縮短時間`
        + `${format() === 'csv' ? '，或改用分析用 .csv.gz' : ''}`;
      el.classList.add('text-danger');
      btn.disabled = true;
    }
  }

  document.querySelectorAll('input[name="format"]').forEach((r) => r.addEventListener('change', refreshEstimate));

  function setBusy(on) {
    busy = on;
    const btn = $id('download-btn');
    btn.replaceChildren(on
      ? h('span', { class: 'spinner-border spinner-border-sm me-1', 'aria-hidden': 'true' })
      : h('i', { class: 'bi bi-download me-1', 'aria-hidden': 'true' }), on ? '產生中…' : '下載');
    document.querySelectorAll('#kind-tabs button').forEach((b) => { b.disabled = on; });
    if (on) btn.disabled = true;
    else refreshEstimate();
  }

  // 送出後在背景產生，進度區顯示排隊與進度、可以取消；完成後瀏覽器直接下載
  const JOBS = '/api/vdquery/jobs';
  let job = null;
  const progress = createJobProgress($id('download-progress'), () => job && job.cancel());

  function failed(message) {
    return h('div', { class: 'alert alert-danger py-2 mb-0' }, `下載失敗：${message}`);
  }

  $id('download-btn').addEventListener('click', async () => {
    if (busy || problem()) return;
    const result = $id('download-result');
    result.replaceChildren();
    progress.clear();
    setBusy(true);
    const kind = getKind();
    try {
      const body = { from: isoLocal(fromPicker.selectedDates[0]), to: isoLocal(toPicker.selectedDates[0]) };
      let url = '/api/vdquery/summary';
      if (kind === 'vd' || kind === 'section') {
        url = kind === 'vd' ? '/api/vdquery/vd' : '/api/vdquery/section';
        Object.assign(body, { ids: getSelection().ids, format: format(), fill: $id('fill').checked });
      }
      job = runExportJob(url, JOBS, body, progress.update);
      const s = await job.result;
      progress.clear();
      if (s.state === 'CANCELLED') {
        result.replaceChildren(h('div', { class: 'alert alert-secondary py-2 mb-0' }, s.message || '已取消'));
        return;
      }
      if (s.state !== 'DONE') {
        result.replaceChildren(failed(s.message || '系統錯誤'));
        return;
      }
      const missing = s.missingMonths || [];
      const secs = (s.elapsedMs / 1000).toFixed(1);
      const msg = [h('div', null, h('strong', null, s.fileName), `：共 ${nf.format(s.rows)} 列`,
        kind === 'summary' ? '' : `，有資料 ${nf.format(s.rowsWithData)} 列、缺 ${nf.format(s.rows - s.rowsWithData)} 列`,
        `（${secs} 秒，已存到瀏覽器的下載資料夾）`)];
      if (missing.length) {
        msg.push(h('div', { class: 'text-warning-emphasis' }, `${missing.map(ym).join('、')} 讀不到月檔（SD 卡與外接硬碟都沒有），`
          + '這些月份沒有輸出。'));
      }
      msg.push(h('div', { class: 'small' }, '沒有看到檔案時，可按 ',
        h('a', { href: fileUrl(JOBS, s.id), download: '' }, '重新下載'), '（10 分鐘內有效）。'));
      result.replaceChildren(h('div', { class: `alert ${missing.length ? 'alert-warning' : 'alert-success'} py-2 mb-0` },
        ...msg));
    } catch (e) {
      progress.clear();
      if (handleAuthError(e)) return;
      result.replaceChildren(failed(e instanceof ApiError ? e.message : '系統錯誤'));
    } finally {
      job = null;
      setBusy(false);
    }
  });

  setupPickers();
  // 「◀ 前 N」「後 N ▶」：開始與結束一起平移一整段（最早到有資料的時間，最晚到現在）
  shift = createShiftButtons($id('time-shift'), {
    get: () => [fromPicker.selectedDates[0], toPicker.selectedDates[0]],
    set: (a, b) => {
      fromPicker.setDate(a, false);
      toPicker.setDate(b, false);
      refreshEstimate();
    },
    min: () => (series().earliestMs ? new Date(floorHour(series().earliestMs)) : null),
    max: () => new Date(ceilHour(refMs())),
  });
  showAvailability();
  refreshEstimate();
  return {
    refresh: refreshEstimate,
    kindChanged() {
      $id('download-result').replaceChildren();
      showAvailability();
      refreshEstimate();
    },
  };
}
