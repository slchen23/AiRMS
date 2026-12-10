import { api, safeNext, setCsrfToken, showAlert, withBusy, $ } from './common.js';
import { keepResumeOnly } from './watch-resume.js';

const params = new URLSearchParams(location.search);
const alertBox = $('#login-alert');
if (params.get('setup') === '1') showAlert(alertBox, 'success', '管理者帳號已建立，請登入。');
// 即時監視、AiRMS 控制頁監控中登入失效時帶 expired=1 過來（登入後會回到原頁並自動恢復監控）
if (params.get('expired') === '1') showAlert(alertBox, 'danger', '登入已失效，即時資料已停止更新，請重新登入。');

api('GET', '/api/setup/status').then((j) => {
  if (j.needed) $('#setup-link').classList.remove('d-none');
}).catch(() => {});

$('#login-form').addEventListener('submit', async (ev) => {
  ev.preventDefault();
  const username = $('#username').value.trim();
  const password = $('#password').value;
  if (!username || !password) {
    showAlert(alertBox, 'warning', '請輸入帳號與密碼');
    return;
  }
  await withBusy($('#login-submit'), async () => {
    try {
      const j = await api('POST', '/api/auth/login', { username, password });
      setCsrfToken(j.csrfToken);
      const isKiosk = j.user.role === 'KIOSK';
      const next = isKiosk ? '/view.html' : safeNext(params.get('next'));   // 看板帳號只能看即時監視
      keepResumeOnly(next);
      if (!isKiosk && j.user.mustChangePassword) {
        location.href = '/account.html?mustChange=1';
      } else {
        location.href = next;
      }
    } catch (e) {
      $('#password').value = '';
      showAlert(alertBox, 'danger', e.message);
    }
  });
});
