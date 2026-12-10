// 即時監視、AiRMS 控制頁共用：監控中登入失效（閒置過久、超過登入最長有效時間、被強制登出、程式重新啟動）時，
// 記住監控狀態並轉到登入頁、註明資料已停止更新；重新登入回到同一頁後自動恢復監控。
// 狀態存在 sessionStorage：只在同一個分頁有效，關掉瀏覽器就清除。
import { ApiError } from './common.js';

const PREFIX = 'airms.resumeWatch:';

/**
 * 監控中呼叫 API 失敗時呼叫：是 401（登入失效）就記住 state（例如各間隔秒數），轉到登入頁並註明失效，回傳 true。
 * 其他錯誤回傳 false，由呼叫端照原本方式處理。
 */
export function expiredDuringWatch(err, state) {
  if (!(err instanceof ApiError) || err.status !== 401) return false;
  try {
    sessionStorage.setItem(PREFIX + location.pathname, JSON.stringify(state));
  } catch (e) {
    // 瀏覽器不允許時就不自動恢復，仍轉到登入頁
  }
  location.href = `/login.html?next=${encodeURIComponent(location.pathname)}&expired=1`;
  return true;
}

/** 開頁時呼叫：取出之前因登入失效而中斷的監控狀態（取出後清除）；沒有回傳 null。 */
export function takeResume() {
  try {
    const key = PREFIX + location.pathname;
    const v = sessionStorage.getItem(key);
    sessionStorage.removeItem(key);
    return v ? JSON.parse(v) : null;
  } catch (e) {
    return null;
  }
}

/**
 * 登入成功、要前往 path 時呼叫：只保留 path 那一頁的監控狀態，其他頁的清掉。
 * 避免沒有回原頁時（例如看板帳號固定進即時監視）留下的狀態，之後在同一分頁開那一頁時意外自動開始監控。
 */
export function keepResumeOnly(path) {
  try {
    const keep = PREFIX + new URL(path, location.origin).pathname;
    for (let i = sessionStorage.length - 1; i >= 0; i--) {
      const k = sessionStorage.key(i);
      if (k && k.startsWith(PREFIX) && k !== keep) sessionStorage.removeItem(k);
    }
  } catch (e) {
    // 瀏覽器不允許時沒有狀態可清
  }
}
