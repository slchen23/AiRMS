// 即時監視頁 view.html：開頁時畫路網並載入一次資料；按「開始監控」後依間隔定時更新（同舊系統的 view.html）。
// 監控中登入失效時轉到登入頁，重新登入回來自動恢復監控；看板帳號開頁就自動開始監控。
import { handleAuthError, loadMe } from './common.js';
import { createLiveMap } from './live-map.js';
import { expiredDuringWatch, takeResume } from './watch-resume.js';

const MIN_INTERVAL = 10;
const MAX_INTERVAL = 600;
/** 上次開始監控用的間隔（存在這台電腦的瀏覽器），看板電腦重開機後自動開始時沿用。 */
const INTERVAL_KEY = 'airms.view.interval';

const btn = document.getElementById('watch-btn');
const intervalInput = document.getElementById('watch-interval');
const statusEl = document.getElementById('view-status');
const svg = document.getElementById('network');

let map = null;
let timer = null;
let loading = false;

function setStatus(text, isError = false) {
  statusEl.textContent = text;
  statusEl.classList.toggle('is-error', isError);
}

async function refresh() {
  if (loading || !map) return;
  loading = true;
  try {
    await map.refresh();
    setStatus(timer ? `監控中，每 ${currentInterval()} 秒更新` : '已載入最新資料（未啟動定時更新）');
  } catch (e) {
    // 監控中登入失效：轉到登入頁並註明資料已停止更新，登入後回到這裡自動恢復監控
    if (timer && expiredDuringWatch(e, { interval: currentInterval() })) return;
    // 其他需要登入的情況（例如開頁時）轉到登入頁，登入後回到這裡
    if (handleAuthError(e)) return;
    setStatus(`更新失敗：${e.message}`, true);
  } finally {
    loading = false;
  }
}

function currentInterval() {
  const n = Number.parseInt(intervalInput.value, 10);
  if (!Number.isFinite(n)) return 25;
  return Math.min(MAX_INTERVAL, Math.max(MIN_INTERVAL, n));
}

function start() {
  const sec = currentInterval();
  intervalInput.value = String(sec);
  try {
    localStorage.setItem(INTERVAL_KEY, String(sec));
  } catch (e) {
    // 瀏覽器不允許時下次就用預設值
  }
  intervalInput.disabled = true;
  btn.classList.replace('btn-danger', 'btn-success');
  btn.textContent = '停止監控';
  timer = window.setInterval(refresh, sec * 1000);
  refresh();
}

function stop() {
  window.clearInterval(timer);
  timer = null;
  intervalInput.disabled = false;
  btn.classList.replace('btn-success', 'btn-danger');
  btn.textContent = '開始監控';
  setStatus('已停止定時更新');
}

btn.addEventListener('click', () => (timer ? stop() : start()));

const fullscreenBtn = document.getElementById('fullscreen-btn');
fullscreenBtn.addEventListener('click', () => {
  if (document.fullscreenElement) document.exitFullscreen();
  else document.documentElement.requestFullscreen().catch(() => {});
});
// 全螢幕時改顯示縮小圖示（按 Esc 離開也會觸發）
document.addEventListener('fullscreenchange', () => {
  const full = !!document.fullscreenElement;
  fullscreenBtn.title = full ? '離開全螢幕' : '全螢幕';
  const icon = fullscreenBtn.querySelector('i');
  icon.classList.toggle('bi-arrows-fullscreen', !full);
  icon.classList.toggle('bi-arrows-angle-contract', full);
});

/** 看板帳號：不顯示回首頁的連結（看板帳號只能看即時監視）。 */
function kioskMode() {
  document.querySelectorAll('a[href="/index.html"]').forEach((a) => {
    if (a.classList.contains('btn')) a.classList.add('d-none');
    else a.removeAttribute('href');
  });
}

function savedInterval() {
  try {
    return localStorage.getItem(INTERVAL_KEY);
  } catch (e) {
    return null;
  }
}

(async () => {
  const resume = takeResume();
  let kiosk = false;
  try {
    const user = await loadMe();
    kiosk = !!user && user.role === 'KIOSK';
  } catch (e) {
    // 取不到登入狀態不影響看圖（未開啟「需要登入」時可不登入）
  }
  if (kiosk) kioskMode();
  try {
    map = await createLiveMap(svg);
    if (resume || kiosk) {
      // 登入失效前正在監控，或看板帳號：直接開始監控
      const saved = resume && resume.interval ? String(resume.interval) : savedInterval();
      if (saved) intervalInput.value = saved;
      start();
    } else {
      await refresh();
    }
  } catch (e) {
    if (handleAuthError(e)) return;
    setStatus(`無法載入路網設定：${e.message}`, true);
  }
})();
