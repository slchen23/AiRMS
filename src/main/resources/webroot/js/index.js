import { api, fmtTime, h, handleAuthError, isAnalysis, toast } from './common.js';
import { initUser, renderShell } from './layout.js';

let isAdmin = false;
let backup = null;              // 最近一次取得的備份狀態
let backupSending = false;      // 「立即備份」送出中
let backupWatch = 0;            // 備份進行中的快速更新計時器

const shell = renderShell('home');
initUser(shell).then((user) => {
  if (!user) return;
  isAdmin = user.role === 'ADMIN' && !isAnalysis();
  updateBackupButton();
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

let healthLoading = false;

async function loadHealth() {
  if (healthLoading) return;              // 上一次還沒回來（伺服器忙或網路慢）就不重疊送出
  healthLoading = true;
  const body = document.getElementById('feed-rows');
  try {
    const j = await api('GET', '/api/health');
    if (!j.feeds) {
      // 「首頁與即時監視需要登入」開啟時登入逾時，伺服器只回整體狀態：重新登入
      location.href = '/login.html?next=%2Findex.html';
      return;
    }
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
    showStorage(j.storage);
    showBackup(j.backup, j.mode === 'analysis');
  } catch (e) {
    body.replaceChildren(h('tr', null, h('td', { colspan: '6', class: 'text-danger' }, e.message)));
  } finally {
    healthLoading = false;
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

/** 備份碟連接狀態：[顏色, 標籤, 說明]。 */
const DISK = {
  CONNECTED: ['success', '已接上', '可以備份'],
  NOT_CONNECTED: ['danger', '未接上', '找不到備份碟，請確認硬碟已接上並完成掛載'],
  NO_MARKER: ['warning', '已接上，無法備份', '備份位置不存在，或缺少標記檔'],
  READ_ONLY: ['warning', '已接上，無法備份', '備份碟不能寫入，請檢查硬碟或掛載權限'],
  SAME_DISK: ['warning', '不是外接硬碟', '備份位置和資料目錄在同一個磁碟，磁碟故障時備份也會遺失'],
  NO_RESPONSE: ['danger', '沒有回應', '讀取備份碟逾時，請檢查硬碟、線材與供電'],
};

function gb(bytes) {
  return `${(bytes / 1024 ** 3).toFixed(1)} GB`;
}

const ms = (iso) => (iso ? fmtTime(Date.parse(iso)) : '—');

function spaceText(d) {
  return d.error ? d.error : `剩餘 ${gb(d.freeBytes)}／共 ${gb(d.totalBytes)}（${d.freePercent}%）`;
}

/** 在指定的提醒區顯示警告；warnings 的每一項是 [文字, 是否用紅色]。 */
function showWarnings(id, warnings) {
  document.getElementById(id).replaceChildren(...warnings.map(([w, danger]) => h('div',
    { class: `alert ${danger ? 'alert-danger' : 'alert-warning'} d-flex align-items-center gap-2`, role: 'alert' },
    h('i', { class: 'bi bi-hdd fs-5', 'aria-hidden': 'true' }), h('div', null, w))));
}

/** 「立即備份」只給管理者；備份碟不能用或備份進行中時停用。 */
function updateBackupButton() {
  const button = document.getElementById('backup-now');
  button.classList.toggle('d-none', !isAdmin || !backup || !backup.enabled);
  if (!backup) return;
  const running = backup.state === 'RUNNING';
  const usable = ['CONNECTED', 'SAME_DISK'].includes((backup.disk || {}).state);
  button.disabled = backupSending || running || !usable;
  button.title = usable || running ? '' : '備份碟目前不能使用';
  document.getElementById('backup-now-text').textContent = running ? '備份中…' : '立即備份';
}

document.getElementById('backup-now').addEventListener('click', async () => {
  backupSending = true;
  updateBackupButton();
  try {
    await api('POST', '/api/admin/backup');
    toast('已開始備份');
    watchBackup(backup.lastAttemptAt);
  } catch (e) {
    if (!handleAuthError(e)) toast(e.message, 'danger');
    loadHealth();
  } finally {
    backupSending = false;
    updateBackupButton();
  }
});

/** 按下「立即備份」後每 2 秒更新一次，直到這次備份結束並顯示結果。 */
function watchBackup(previousAttempt) {
  clearInterval(backupWatch);
  const tick = async () => {
    await loadHealth();
    if (!backup || backup.state === 'RUNNING' || backup.lastAttemptAt === previousAttempt) return;
    clearInterval(backupWatch);
    if (backup.state === 'OK') toast('備份完成');
    else toast(`備份失敗：${backup.lastError || ''}`, 'danger');
  };
  backupWatch = setInterval(tick, 2000);
  tick();
}

/** 備份碟監控：目前有沒有接上、空間，以及備份結果；沒接上、不能備份或備份逾期時在上方顯示提醒。 */
function showBackup(bk, analysis) {
  backup = bk || null;
  updateBackupButton();
  const body = document.getElementById('backup-rows');
  if (!bk) {
    body.replaceChildren();
    showWarnings('backup-alert', []);
    return;
  }
  const row = (name, ...cells) => h('tr', null, h('th', { class: 'w-25' }, name), h('td', null, ...cells));
  if (!bk.enabled) {
    body.replaceChildren(row('備份碟', h('span', { class: 'badge text-bg-light' }, '未啟用'),
      analysis ? '（分析模式不備份）' : '（config.json 的 backup.enabled）'));
    showWarnings('backup-alert', []);
    return;
  }
  const disk = bk.disk || {};
  const [diskKind, diskLabel, diskText] = DISK[disk.state] || ['secondary', '不明', '無法取得備份碟狀態'];
  const [kind, label] = BACKUP[bk.state] || ['secondary', bk.state];
  const usable = disk.state === 'CONNECTED' || disk.state === 'SAME_DISK';
  const rows = [
    row('備份碟', h('span', { class: `badge text-bg-${diskKind}` }, diskLabel), ` ${diskText}`,
      disk.checkedAt ? h('span', { class: 'text-secondary' }, `（${ms(disk.checkedAt)} 檢查）`) : null),
    row('備份位置', bk.targetDir),
  ];
  if (disk.totalBytes) {
    rows.push(row('備份碟空間', h('span', { class: disk.low ? 'text-danger fw-bold' : '' }, spaceText(disk)),
      disk.fsType ? h('span', { class: 'text-secondary' }, `，格式 ${disk.fsType}`) : null));
  }
  rows.push(row('上次備份', h('span', { class: `badge text-bg-${kind}` }, label),
    bk.lastAttemptAt ? ` ${ms(bk.lastAttemptAt)}` : null,
    bk.state === 'FAILED' && bk.lastError ? h('div', { class: 'small text-danger' }, bk.lastError) : null));
  rows.push(row('最後成功', ms(bk.lastSuccessAt)));
  if (bk.nextAt) {
    rows.push(row('下次備份', usable ? `約 ${ms(bk.nextAt)}` : '備份碟恢復後才能備份',
      h('span', { class: 'text-secondary' }, `（每天 ${bk.dailyAt}，失敗後隔 1 小時重試）`)));
  }
  body.replaceChildren(...rows);

  const warnings = [];
  if (disk.state && disk.state !== 'CONNECTED') {
    warnings.push([`備份碟${diskLabel}：${diskText}（${bk.targetDir}）。`, diskKind === 'danger']);
  }
  if (usable && bk.overdue) {
    const next = bk.nextAt ? `預計 ${ms(bk.nextAt)} 後自動備份。` : '';
    warnings.push([bk.state === 'FAILED'
      ? `備份碟目前可以使用，但上次備份（${ms(bk.lastAttemptAt)}）失敗。${next}` : `今天的備份尚未完成。${next}`, false]);
  }
  if (disk.low) warnings.push([`備份碟剩餘空間只有 ${disk.freePercent}%，請準備更換或清理。`, false]);
  showWarnings('backup-alert', warnings);
}

/** 資料目錄剩餘空間與空間保護；空間不足或暫停儲存時在上方顯示提醒。 */
function showStorage(st) {
  const body = document.getElementById('storage-rows');
  if (!st) {
    body.replaceChildren();
    showWarnings('storage-alert', []);
    return;
  }
  const sys = st.system;
  const sysSeparate = sys && !sys.same;
  const guard = st.guard || {};
  const rows = [
    h('tr', null, h('th', { class: 'w-25' }, '資料目錄'), h('td', null, st.dataDir)),
    h('tr', null, h('th', null, sysSeparate ? '資料碟空間' : '磁碟空間'),
      h('td', { class: st.low ? 'text-danger fw-bold' : '' }, spaceText(st),
        sys && sys.same ? h('span', { class: 'text-secondary' }, '（與系統碟同一個）') : null)),
  ];
  if (sysSeparate) {
    rows.push(h('tr', null, h('th', null, '系統碟空間'),
      h('td', { class: sys.low ? 'text-danger fw-bold' : '' }, `${sys.path} `, spaceText(sys))));
  }
  rows.push(h('tr', null, h('th', null, '空間保護'), h('td', null,
    guard.enabled === false ? '分析模式不執行'
      : [guard.paused ? h('span', { class: 'badge text-bg-danger me-1' }, '暫停儲存') : null,
        `剩餘低於 ${st.cleanupPercent}% 刪除已備份的舊資料；低於 ${st.emergencyPercent}% 連未備份的也刪，仍不足就暫停儲存`,
        guard.lastAction ? h('div', { class: 'small text-secondary' }, `${ms(guard.lastActionAt)} ${guard.lastAction}`) : null])));
  body.replaceChildren(...rows);

  const warnings = [];
  if (guard.paused) {
    warnings.push([`資料目錄空間不足（剩 ${st.freePercent}%，低於緊急門檻 ${st.emergencyPercent}%），已沒有可刪除的舊資料，`
      + '暫停儲存歷史資料與原始 XML。路段、RMS 即時畫面與 AiRMS 控制照常，屏柵線暫停更新。請盡快清理空間。', true]);
  } else if (st.low) {
    warnings.push([`資料目錄剩餘空間只有 ${st.freePercent}%（低於提前清除門檻 ${st.cleanupPercent}%），`
      + '系統會自動刪除較舊的資料；請檢查保留期限與外接硬碟備份。', false]);
  }
  if (sysSeparate && sys.low) {
    warnings.push([`系統碟（${sys.path}）剩餘空間只有 ${sys.freePercent}%（低於 ${st.cleanupPercent}%），`
      + '系統碟滿了可能無法正常開機，請清理空間。', true]);
  }
  showWarnings('storage-alert', warnings);
}

// 每 30 秒更新；分頁在背景時不更新，回到前景立即更新一次
loadHealth();
setInterval(() => {
  if (!document.hidden) loadHealth();
}, 30000);
document.addEventListener('visibilitychange', () => {
  if (!document.hidden) loadHealth();
});
