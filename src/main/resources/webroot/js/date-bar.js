// 日期操作（全系統共用）：
// - createDayBar：像 EMS 的「[-1日] [2026/11/10(二)] [+1日] 今天：2026/11/10(二)」，可切換天數（1／7／30 天），
//   切到 7 天時兩側變成「-7日／+7日」整段平移；+ 到今天停用、- 到最早有資料的那天停用；日期記在網址上。
//   用在抓取狀態、登入管理。
// - createShiftButtons：起訖（到時）區間的「◀ 前 1 天」「後 1 天 ▶」整段平移（整月的區間就移整月）。
//   用在資料下載、VD／路段查詢、地圖選取。
// 日期一律以台北時間的「YYYY-MM-DD」字串處理；flatpickr 月曆中文、日期後面帶星期。
import { h } from './common.js';

const WEEK = ['日', '一', '二', '三', '四', '五', '六'];
const HOUR = 3_600_000;
const DAY = 24 * HOUR;

/** 台北時間今天「YYYY-MM-DD」。 */
export function todayIso() {
  const p = new Intl.DateTimeFormat('en-CA', { timeZone: 'Asia/Taipei', year: 'numeric', month: '2-digit',
    day: '2-digit' }).formatToParts(new Date());
  const o = Object.fromEntries(p.map((x) => [x.type, x.value]));
  return `${o.year}-${o.month}-${o.day}`;
}

/** 毫秒 → 台北時間「YYYY-MM-DD」。 */
export function isoOf(ms) {
  const p = new Intl.DateTimeFormat('en-CA', { timeZone: 'Asia/Taipei', year: 'numeric', month: '2-digit',
    day: '2-digit' }).formatToParts(new Date(ms));
  const o = Object.fromEntries(p.map((x) => [x.type, x.value]));
  return `${o.year}-${o.month}-${o.day}`;
}

/** 「YYYY-MM-DD」（台北時間 00:00）→ 毫秒。 */
export function isoToMs(iso) {
  return Date.parse(`${iso}T00:00:00+08:00`);
}

export function addDays(iso, n) {
  const [y, m, d] = iso.split('-').map(Number);
  return new Date(Date.UTC(y, m - 1, d + n)).toISOString().slice(0, 10);
}

/** 加月份；目標月份沒有這一天時取月底（例如 8/31 加 6 個月 → 2/28）。 */
export function addMonths(iso, n) {
  const [y, m, d] = iso.split('-').map(Number);
  const last = new Date(Date.UTC(y, m - 1 + n + 1, 0)).getUTCDate();
  return new Date(Date.UTC(y, m - 1 + n, Math.min(d, last))).toISOString().slice(0, 10);
}

export function weekday(iso) {
  const [y, m, d] = iso.split('-').map(Number);
  return WEEK[new Date(Date.UTC(y, m - 1, d)).getUTCDay()];
}

/** 「2026/11/10(二)」。 */
export function dayText(iso) {
  return `${iso.replace(/-/g, '/')}(${weekday(iso)})`;
}

/** flatpickr 的繁體中文設定：星期標題 日～六、月份「11月」；日期格式可用 D 顯示星期。 */
export function zhLocale() {
  const base = window.flatpickr.l10ns.zh_tw;
  return {
    ...base,
    weekdays: { shorthand: [...WEEK], longhand: base.weekdays.longhand },
    months: { shorthand: Array.from({ length: 12 }, (_, i) => `${i + 1}月`),
      longhand: Array.from({ length: 12 }, (_, i) => `${i + 1}月`) },
  };
}

/** flatpickr 的 Date（瀏覽器本地午夜）↔ 「YYYY-MM-DD」。 */
function dateOfIso(iso) {
  const [y, m, d] = iso.split('-').map(Number);
  return new Date(y, m - 1, d);
}

function isoOfLocal(d) {
  return `${d.getFullYear()}-${String(d.getMonth() + 1).padStart(2, '0')}-${String(d.getDate()).padStart(2, '0')}`;
}

// ---------------------------------------------------------------- 日期列（單日／最近 N 天）

/**
 * @param {HTMLElement} container 放日期列的元素（內容會被取代）
 * @param {object} opts spans：可選的天數（預設 [1, 7, 30]）；span：預設天數；param：網址參數前綴（例如 'l' → ?ldate=&ldays=）；
 *   onChange({from, to, span})：from 起日、to 迄日的隔天（都是「YYYY-MM-DD」，區間 [from, to)）
 * @returns {{get: () => {from: string, to: string, span: number, end: string}, setMin: (iso: string|null) => void}}
 */
export function createDayBar(container, opts = {}) {
  const spans = opts.spans || [1, 7, 30];
  const pDate = `${opts.param || ''}date`;
  const pDays = `${opts.param || ''}days`;
  let today = todayIso();
  const url = new URLSearchParams(location.search);
  let span = spans.includes(Number(url.get(pDays))) ? Number(url.get(pDays)) : (opts.span || spans[0]);
  let end = /^\d{4}-\d{2}-\d{2}$/.test(url.get(pDate) || '') && url.get(pDate) <= today ? url.get(pDate) : today;
  let min = null;

  const prev = h('button', { type: 'button', class: 'btn btn-outline-primary btn-sm' });
  const next = h('button', { type: 'button', class: 'btn btn-outline-primary btn-sm' });
  const input = h('input', { type: 'text', class: 'form-control form-control-sm date-bar-input', readonly: true,
    'aria-label': opts.label || '日期' });
  const rangeText = h('span', { class: 'date-bar-range small' });
  const spanGroup = h('div', { class: 'btn-group btn-group-sm', role: 'group', 'aria-label': '天數' },
    ...spans.map((n) => h('button', { type: 'button', class: 'btn btn-outline-secondary', dataset: { span: String(n) } },
      n === 1 ? '1 天' : `${n} 天`)));
  const todayLabel = h('span', { class: 'date-bar-today small' }, `今天：${dayText(today)}`);
  container.replaceChildren(h('div', { class: 'date-bar' }, prev, input, next, rangeText, todayLabel, spanGroup));

  const fp = window.flatpickr(input, {
    locale: zhLocale(),
    dateFormat: 'Y/m/d(D)',
    maxDate: dateOfIso(today),
    disableMobile: true,
    monthSelectorType: 'static',
    onChange: ([d]) => {
      if (!d) return;
      end = isoOfLocal(d);
      update(true);
    },
  });

  function range() {
    return { from: addDays(end, -(span - 1)), to: addDays(end, 1), span, end };
  }

  function update(notify) {
    // 頁面開著跨過午夜：「今天」跟著換日，「+」才不會停在昨天
    const t = todayIso();
    if (t !== today) {
      today = t;
      todayLabel.textContent = `今天：${dayText(today)}`;
      fp.set('maxDate', dateOfIso(today));
    }
    const r = range();
    fp.setDate(dateOfIso(end), false);
    prev.textContent = `−${span}日`;
    next.textContent = `+${span}日`;
    prev.title = `往前 ${span} 天`;
    next.title = `往後 ${span} 天`;
    next.disabled = end >= today;
    prev.disabled = Boolean(min) && r.from <= min;
    rangeText.textContent = span === 1 ? '' : `${dayText(r.from)} ～ ${dayText(end)}（${span} 天）`;
    spanGroup.querySelectorAll('button').forEach((b) => b.classList.toggle('active', Number(b.dataset.span) === span));
    const q = new URLSearchParams(location.search);
    q.set(pDate, end);
    q.set(pDays, String(span));
    history.replaceState(null, '', `${location.pathname}?${q}${location.hash}`);
    if (notify && opts.onChange) opts.onChange(r);
  }

  prev.addEventListener('click', () => {
    end = addDays(end, -span);
    update(true);
  });
  next.addEventListener('click', () => {
    const n = addDays(end, span);
    end = n > today ? today : n;
    update(true);
  });
  spanGroup.addEventListener('click', (ev) => {
    const b = ev.target.closest('button[data-span]');
    if (!b) return;
    span = Number(b.dataset.span);
    update(true);
  });
  update(false);
  return {
    get: range,
    /** 最早有資料的日期：往前按到這一天就停用。 */
    setMin(iso) {
      min = iso;
      // 目前的日期比最早的還早（例如網址帶了很早的日期）：先拉回最早那天，否則月曆會把超出範圍的日期清空
      const moved = Boolean(iso) && end < iso;
      if (moved) end = iso;
      fp.set('minDate', iso ? dateOfIso(iso) : null);
      update(moved);
    },
  };
}

// ---------------------------------------------------------------- 起訖（到時）整段平移

function monthsBetween(a, b) {
  return (b.getFullYear() - a.getFullYear()) * 12 + b.getMonth() - a.getMonth();
}

/** 區間是整月（開始、結束同一天同一時刻，例如 10/10 15:00～11/10 15:00、10/1～11/1）時回傳月數，否則 0。 */
function wholeMonths(from, to) {
  const same = from.getDate() === to.getDate() && from.getHours() === to.getHours()
    && from.getMinutes() === to.getMinutes();
  return same ? Math.max(0, monthsBetween(from, to)) : 0;
}

/** 區間長度的文字：「1 個月」「7 天」「1 天 6 小時」「6 小時」。 */
export function spanText(from, to) {
  const months = wholeMonths(from, to);
  if (months > 0) return `${months} 個月`;
  const hours = Math.round((to - from) / HOUR);
  const d = Math.floor(hours / 24);
  const hh = hours % 24;
  return [d ? `${d} 天` : '', hh ? `${hh} 小時` : ''].filter(Boolean).join(' ') || '0 小時';
}

/** 往前（dir = -1）或往後（dir = 1）移一整段；整月的區間移整月。 */
export function shiftRange(from, to, dir) {
  const months = wholeMonths(from, to);
  if (months > 0) {
    const a = new Date(from);
    const b = new Date(to);
    a.setMonth(a.getMonth() + dir * months);
    b.setMonth(b.getMonth() + dir * months);
    return [a, b];
  }
  const len = to - from;
  return [new Date(from.getTime() + dir * len), new Date(to.getTime() + dir * len)];
}

/**
 * 「◀ 前 N」「後 N ▶」兩個按鈕。
 * @param {HTMLElement} container 放按鈕的元素（內容會被取代）
 * @param {object} o get()：目前的 [開始, 結束]（Date，任一為空表示還沒選）；set(from, to)：套用新的區間；
 *   min()／max()：可選的最早、最晚時間（Date 或 null）；超出的部分截掉，已經到邊界就停用
 * @returns {{refresh: () => void}}
 */
export function createShiftButtons(container, o) {
  const prev = h('button', { type: 'button', class: 'btn btn-outline-secondary btn-sm' });
  const next = h('button', { type: 'button', class: 'btn btn-outline-secondary btn-sm' });
  container.replaceChildren(h('div', { class: 'btn-group btn-group-sm date-shift', role: 'group', 'aria-label': '整段平移' },
    prev, next));

  function target(dir) {
    const [from, to] = o.get();
    if (!from || !to || to <= from) return null;
    let [a, b] = shiftRange(from, to, dir);
    const min = o.min ? o.min() : null;
    const max = o.max ? o.max() : null;
    if (dir < 0 && min && from <= min) return null;
    if (dir > 0 && max && to >= max) return null;
    if (min && a < min) a = new Date(min);
    if (max && b > max) b = new Date(max);
    if (b <= a) return null;
    return [a, b];
  }

  function refresh() {
    const [from, to] = o.get();
    const text = from && to && to > from ? spanText(from, to) : '';
    prev.replaceChildren(h('i', { class: 'bi bi-chevron-left', 'aria-hidden': 'true' }), text ? ` 前 ${text}` : ' 往前');
    next.replaceChildren(text ? `後 ${text} ` : '往後 ', h('i', { class: 'bi bi-chevron-right', 'aria-hidden': 'true' }));
    prev.title = '開始與結束一起往前移一整段';
    next.title = '開始與結束一起往後移一整段';
    prev.disabled = !target(-1);
    next.disabled = !target(1);
  }

  for (const [btn, dir] of [[prev, -1], [next, 1]]) {
    btn.addEventListener('click', () => {
      const t = target(dir);
      if (!t) return;
      o.set(t[0], t[1]);
      refresh();
    });
  }
  refresh();
  return { refresh };
}

export { DAY };
