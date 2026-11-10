import { api, fmtTime, h, isAnalysis } from './common.js';
import { initUser, renderShell } from './layout.js';

const shell = renderShell('home');
initUser(shell).then((user) => {
  if (!user) return;
  const can = (user.permissions || []).includes('AIRMS_CONTROL') && !isAnalysis();
  document.getElementById('control-link').classList.toggle('d-none', !can);
  const noPerm = document.getElementById('control-no-perm');
  if (isAnalysis()) noPerm.textContent = '分析模式不提供 AiRMS 控制。';
  noPerm.classList.toggle('d-none', can);
  const canQuery = (user.permissions || []).includes('DATA_DOWNLOAD');
  document.getElementById('query-link').classList.toggle('d-none', !canQuery);
  document.getElementById('query-no-perm').classList.toggle('d-none', canQuery);
  if ((user.permissions || []).includes('FEED_STATUS')) loadFeedAlert();
});

/** 有「抓取狀態」權限時：最近 24 小時有中斷就在上方提醒，連到抓取狀態頁。 */
async function loadFeedAlert() {
  const box = document.getElementById('feed-alert');
  try {
    const { sources } = await api('GET', '/api/feedstatus/summary');
    const parts = Object.values(sources).map((s) => `${s.label} ${s.count} 次（共 ${s.minutes} 分）`);
    if (!parts.length) {
      box.replaceChildren();
      return;
    }
    box.replaceChildren(h('div', { class: 'alert alert-warning d-flex align-items-center gap-2 flex-wrap', role: 'status' },
      h('i', { class: 'bi bi-heart-pulse fs-5', 'aria-hidden': 'true' }),
      h('span', null, `最近 24 小時有資料沒抓到：${parts.join('；')}。`),
      h('a', { href: '/feedstatus.html', class: 'alert-link' }, '看抓取狀態')));
  } catch (e) {
    box.replaceChildren();
  }
}

const STATE = {
  OK: ['success', '正常'],
  DEGRADED: ['danger', '異常'],
  WARMING_UP: ['secondary', '啟動中'],
  DISABLED: ['light', '已停用'],
};

async function loadHealth() {
  const body = document.getElementById('feed-rows');
  try {
    const j = await api('GET', '/api/health');
    const rows = Object.values(j.feeds).map((f) => {
      const [kind, label] = STATE[f.state] || ['secondary', f.state];
      const ms = (iso) => (iso ? fmtTime(Date.parse(iso)) : '');
      return h('tr', null,
        h('td', null, f.label),
        h('td', null, h('span', { class: `badge text-bg-${kind}` }, label)),
        h('td', null, ms(f.lastAttemptAt)),
        h('td', null, ms(f.lastSuccessAt)),
        h('td', null, f.lastFeedTime || ''),
        h('td', { class: 'text-end' }, f.consecutiveFailures ?? ''));
    });
    body.replaceChildren(...rows);
    showMode(j.mode);
    showCert(j.tls);
    showStorage(j.storage, j.backup, j.mode === 'analysis');
  } catch (e) {
    body.replaceChildren(h('tr', null, h('td', { colspan: '6', class: 'text-danger' }, e.message)));
  }
}

/** 分析模式：上方說明這台不抓資料、不清除、不備份、不提供 AiRMS 控制。 */
function showMode(mode) {
  const box = document.getElementById('mode-alert');
  if (mode !== 'analysis') {
    box.replaceChildren();
    return;
  }
  box.replaceChildren(h('div', { class: 'alert alert-info d-flex align-items-start gap-2', role: 'status' },
    h('i', { class: 'bi bi-clipboard-data fs-4', 'aria-hidden': 'true' }),
    h('div', null, h('strong', null, '分析模式'),
      '：這台電腦只用來查看與下載資料目錄裡的資料（例如從外接硬碟複製過來的備份），'
      + '不抓取新資料、不清除任何檔案、不備份，也不提供 AiRMS 控制。')));
}

/** HTTPS 憑證到期日；快到期（系統設定的提醒天數內）或已過期時在上方顯示提醒。 */
function showCert(tls) {
  const info = document.getElementById('cert-info');
  const alert = document.getElementById('cert-alert');
  if (!tls) {
    info.replaceChildren();
    alert.replaceChildren();
    return;
  }
  info.textContent = tls.state === 'EXPIRED'
    ? `HTTPS 憑證已於 ${tls.notAfter} 過期`
    : `HTTPS 憑證有效到 ${tls.notAfter}（還有 ${tls.daysLeft} 天）`;
  if (tls.state === 'OK') {
    alert.replaceChildren();
    return;
  }
  const expired = tls.state === 'EXPIRED';
  alert.replaceChildren(h('div', { class: `alert alert-${expired ? 'danger' : 'warning'} d-flex align-items-center gap-2`, role: 'alert' },
    h('i', { class: 'bi bi-shield-exclamation fs-5', 'aria-hidden': 'true' }),
    h('div', null,
      expired ? `HTTPS 憑證已於 ${tls.notAfter} 過期，瀏覽器會顯示警告。`
        : `HTTPS 憑證將於 ${tls.notAfter} 到期（還有 ${tls.daysLeft} 天）。`,
      '請管理者用 tools/tls/new-cert 重新產生憑證後重新啟動。')));
}

const BACKUP = {
  DISABLED: ['light', '未啟用'],
  NEVER: ['secondary', '尚未執行'],
  RUNNING: ['info', '備份中'],
  OK: ['success', '正常'],
  FAILED: ['danger', '失敗'],
};

function gb(bytes) {
  return `${(bytes / 1024 ** 3).toFixed(1)} GB`;
}

/** 資料目錄剩餘空間與備份狀態；空間不足、備份失敗或逾期時在上方顯示提醒。 */
function showStorage(st, bk, analysis = false) {
  const body = document.getElementById('storage-rows');
  const alert = document.getElementById('storage-alert');
  if (!st || !bk) {
    body.replaceChildren();
    alert.replaceChildren();
    return;
  }
  const ms = (iso) => (iso ? fmtTime(Date.parse(iso)) : '—');
  const space = st.error ? st.error
    : `剩餘 ${gb(st.freeBytes)}／共 ${gb(st.totalBytes)}（${st.freePercent}%）`;
  const [kind, label] = BACKUP[bk.state] || ['secondary', bk.state];
  const rows = [
    h('tr', null, h('th', { class: 'w-25' }, '資料目錄'), h('td', null, st.dataDir)),
    h('tr', null, h('th', null, '磁碟空間'), h('td', { class: st.low ? 'text-danger fw-bold' : '' }, space)),
    h('tr', null, h('th', null, '備份'), h('td', null, h('span', { class: `badge text-bg-${kind}` }, label),
      bk.enabled ? ` 每天 ${bk.dailyAt} 備份到 ${bk.targetDir}`
        : (analysis ? '（分析模式不備份）' : '（config.json 的 backup.enabled）'))),
  ];
  if (bk.enabled) {
    rows.push(h('tr', null, h('th', null, '最後成功'), h('td', null, ms(bk.lastSuccessAt))));
    if (bk.lastError) rows.push(h('tr', null, h('th', null, '最近錯誤'), h('td', { class: 'text-danger' }, bk.lastError)));
  }
  body.replaceChildren(...rows);

  const warnings = [];
  if (st.low) warnings.push(`資料目錄剩餘空間只有 ${st.freePercent}%（低於 ${st.minFreePercent}%），請檢查保留期限或清理空間。`);
  if (bk.enabled && bk.overdue) {
    warnings.push(bk.lastError ? `備份未完成：${bk.lastError}` : '今天的備份尚未完成，請確認外接硬碟已接上。');
  }
  alert.replaceChildren(...warnings.map((w) => h('div', { class: 'alert alert-warning d-flex align-items-center gap-2', role: 'alert' },
    h('i', { class: 'bi bi-hdd fs-5', 'aria-hidden': 'true' }), h('div', null, w))));
}

loadHealth();
setInterval(loadHealth, 30000);
