// 背景下載工作：送出後馬上拿到工作編號，每秒查詢排隊與進度，完成後由瀏覽器原生下載（不經過記憶體中的 blob）。
// 每個請求都很短，等多久都不會因為連線閒置被中間的網路設備切斷。
// 離開頁面（重新整理、關頁、換頁）時通知伺服器取消；頁面停止回應 5 分鐘，伺服器也會自動取消。
import { api, ApiError, csrfHeaders, h } from './common.js';

const POLL_MS = 1000;
/** 一次查詢最久等這麼久（網路默默斷掉時不會整個卡住），逾時就下一秒再查。 */
const POLL_TIMEOUT_MS = 15_000;
/** 送出後查詢得到 401：登入已失效（伺服器重新啟動後所有登入都會失效），伺服器上的下載也已經沒了。 */
const RELOGIN = '伺服器重新啟動過或登入已失效，下載已取消，請重新登入後再下載';
const HINT = '請保持這個頁面開著；鎖螢幕、切換 App 或電腦睡眠超過 5 分鐘，下載會被取消。';
const nf = new Intl.NumberFormat('zh-TW');
const sleep = (ms) => new Promise((resolve) => { setTimeout(resolve, ms); });

/** 完成的檔案網址（瀏覽器原生下載；「重新下載」連結也用這個）。 */
export function fileUrl(jobsBase, id) {
  return `${jobsBase}/${encodeURIComponent(id)}/file`;
}

/**
 * 送出 → 每秒查詢（onStatus(狀態)）→ 完成時觸發瀏覽器下載。
 * result：完成、失敗、取消時 resolve 最後的狀態（state 為 DONE／FAILED／CANCELLED，失敗與取消另有 message）；
 *   查詢得到 404（已過期）時 resolve { state: 'FAILED', message: 伺服器的說明 }；查詢得到 401（伺服器重新啟動過，
 *   或登入被強制登出）時 resolve { state: 'FAILED', message: 請重新登入的說明 }，不直接轉到登入頁；
 *   送出被拒（條件不符 400、排隊太多 503、需要登入 401／403）時 reject ApiError；
 *   查詢時暫時連不上伺服器、或 15 秒沒有回應，都不算錯，下一秒再查。
 * cancel()：通知伺服器取消，result 立刻 resolve { state: 'CANCELLED', message: '已取消' }。
 * 從上一頁快取回到頁面時，原本的輪詢會接著跑，下一次查詢就拿到伺服器已取消的狀態。
 * @returns {{ result: Promise<object>, cancel: () => void }}
 */
export function runExportJob(startUrl, jobsBase, body, onStatus) {
  let id = null;
  let finished = false;
  let cancelRequested = false;
  let settle;
  let fail;
  const result = new Promise((resolve, reject) => {
    settle = resolve;
    fail = reject;
  });
  const jobUrl = () => `${jobsBase}/${encodeURIComponent(id)}`;

  // 離開頁面：用 keepalive 讓請求在頁面關閉後仍送得出去；送不出去時伺服器 5 分鐘後自動取消
  const onPageHide = () => {
    if (finished || !id) return;
    fetch(jobUrl(), { method: 'DELETE', keepalive: true, headers: csrfHeaders() }).catch(() => {});
  };

  function end(fn, value) {
    if (finished) return;
    finished = true;
    window.removeEventListener('pagehide', onPageHide);
    fn(value);
  }

  function sendCancel() {
    api('DELETE', jobUrl()).catch(() => {});
  }

  async function poll() {
    while (!finished) {
      await sleep(POLL_MS);
      if (finished) return;
      let s;
      try {
        s = await api('GET', jobUrl(), undefined, { timeoutMs: POLL_TIMEOUT_MS });
      } catch (e) {
        if (e instanceof ApiError && e.status === 0) continue;
        if (e instanceof ApiError && e.status === 404) end(settle, { state: 'FAILED', message: e.message });
        else if (e instanceof ApiError && e.status === 401) end(settle, { state: 'FAILED', message: RELOGIN });
        else end(fail, e);
        return;
      }
      if (finished) return;
      onStatus(s);
      if (s.state === 'DONE') {
        const a = h('a', { href: fileUrl(jobsBase, id), download: '' });
        document.body.append(a);
        a.click();
        a.remove();
        end(settle, s);
        return;
      }
      if (s.state === 'FAILED' || s.state === 'CANCELLED') {
        end(settle, s);
        return;
      }
    }
  }

  (async () => {
    try {
      id = (await api('POST', startUrl, body)).jobId;
    } catch (e) {
      end(fail, e);
      return;
    }
    if (cancelRequested) {
      sendCancel();
      return;
    }
    window.addEventListener('pagehide', onPageHide);
    onStatus({ state: 'QUEUED', position: 0, done: 0, total: -1, elapsedMs: 0 });
    poll();
  })();

  return {
    result,
    cancel() {
      if (finished) return;
      if (id) sendCancel();
      else cancelRequested = true;          // 還沒拿到工作編號：拿到後馬上取消
      end(settle, { state: 'CANCELLED', message: '已取消' });
    },
  };
}

function statusText(s) {
  const secs = Math.round((s.elapsedMs || 0) / 1000);
  switch (s.state) {
    case 'QUEUED':
      return s.position > 0 ? `排隊中：前面還有 ${s.position} 個下載` : '排隊中…';
    case 'RUNNING':
      if (s.total > 0) {
        const pct = Math.min(100, Math.floor((s.done * 100) / s.total));
        return `產生中 ${pct}%（${nf.format(s.done)}／${nf.format(s.total)} ${s.unit}，已過 ${secs} 秒）`;
      }
      if (s.done > 0) return `產生中（已處理 ${nf.format(s.done)} ${s.unit}，已過 ${secs} 秒）`;
      return '準備中…（計算資料量）';
    case 'DONE':
      return '檔案已完成，開始下載…（瀏覽器的下載列會顯示傳送進度）';
    default:
      return s.message || '';
  }
}

/**
 * 下載進度區：狀態文字、進度條、取消按鈕、提醒。update(狀態) 更新（取消時顯示原因灰字），clear() 清空。
 * 元素只建立一次、之後只更新內容，按「取消」時不會因為每秒更新而按不到。
 */
export function createJobProgress(container, onCancel) {
  const label = h('span', { class: 'small' });
  const cancel = h('button', { type: 'button', class: 'btn btn-outline-secondary btn-sm py-0' }, '取消');
  cancel.addEventListener('click', () => onCancel());
  const bar = h('div', { class: 'progress-bar' });
  const track = h('div', { class: 'progress my-1', role: 'progressbar', 'aria-label': '下載進度',
    'aria-valuemin': '0', 'aria-valuemax': '100' }, bar);
  const hint = h('div', { class: 'small text-secondary' }, HINT);
  const box = h('div', null, h('div', { class: 'd-flex align-items-center gap-2 flex-wrap' }, label, cancel), track, hint);

  function update(s) {
    if (box.parentNode !== container) container.replaceChildren(box);
    const active = s.state === 'QUEUED' || s.state === 'RUNNING';
    const known = s.total > 0;
    label.textContent = statusText(s);
    label.classList.toggle('text-secondary', s.state === 'CANCELLED');
    cancel.hidden = !active;
    hint.hidden = !active;
    track.hidden = !(active || s.state === 'DONE');
    const pct = s.state === 'DONE' ? 100 : known ? Math.min(100, Math.floor((s.done * 100) / s.total)) : 100;
    bar.style.width = `${pct}%`;                     // CSSOM 設定不受 CSP style-src 限制
    track.setAttribute('aria-valuenow', String(known || s.state === 'DONE' ? pct : 0));
    bar.classList.toggle('progress-bar-striped', active && !known);
    bar.classList.toggle('progress-bar-animated', active && !known);
    bar.classList.toggle('bg-success', s.state === 'DONE');
  }

  return {
    update,
    clear() {
      container.replaceChildren();
    },
  };
}
