# AiRMS

專案說明見 `README.md`；各階段功能見 `docs/P1.md`～`docs/P5.md`、`docs/STORAGE.md`、`docs/DEPLOY-PI.md`。
Claude Code（`CLAUDE.md` 引用本檔）與 ChatGPT／Codex 都會維護這個 repo，共用規則只寫在這裡。

## 語言

- 回覆、文件、畫面文字、log 訊息都用繁體中文。

## 業主揭露規則（最重要）

每日報告工具（本機 `daily-report/tools/collect.py`，不在 git 裡）會把 `src/`、`docs/`、`README.md`、
`build.gradle.kts`、`settings.gradle.kts`、`config.example.json` 的修改揭露給業主。
內部功能不給業主：VD／路段查詢（vdquery）、VD／路段地圖選取（vdmap）、抓取狀態（feedstatus），
以及 `VD_QUERY`、`VD_MAP`、`FEED_STATUS` 三個權限。
以下清單抄自 collect.py 的 `INTERNAL`、`SHARED`（2026-11-30）；Java 路徑省略 `src/main/java/tw/org/ncree/teles/airms/`，
網頁路徑省略 `src/main/resources/webroot/`。

- **內部檔案**（不揭露，可以寫內部功能）：
  - `docs/VDQUERY.md`、`docs/FEEDSTATUS.md`
  - `query/VdQueryService.java`、`http/VdQueryApi.java`、`http/FeedHealthApi.java`、`status/` 整個目錄
  - `vdquery.html`、`vdmap.html`、`feedstatus.html`、`js/vdquery.js`、`js/vdquery-download.js`、`js/vdmap.js`、`js/feedstatus.js`
  - `vendor/flatpickr-*/flatpickr.min.css`
  - `VdQueryServiceTest.java`、`FeedHealthServiceTest.java`
- **共用檔**（會揭露，已含少量內部內容，揭露時人工避開）：
  - `auth/Permission.java`、`auth/Account.java`、`auth/AuthService.java`、`http/AdminApi.java`、`http/WebServer.java`、
    `http/QueryApi.java`、`MainVerticle.java`、`AppContext.java`、`settings/SettingsService.java`、`query/RmsExportService.java`
  - `js/layout.js`、`js/index.js`、`index.html`、`js/query.js`、`js/account.js`、`js/admin-sessions.js`、`js/admin-users.js`、
    `admin-users.html`、`js/network-svg.js`、`js/date-bar.js`、`css/app.css`
  - `README.md`、`docs/STORAGE.md`、`docs/P5.md`、`docs/vendor.md`、`src/test/.../auth/AuthServiceTest.java`
  - 在這些檔案只做必要的內部改動，說明、註解、文件文字不要多提內部功能。
- **其他會揭露的檔案（含新增的檔案）**：完全不可提及內部功能，包括註解、測試名稱、訊息文字。
  內部邏輯放進內部檔案；非放不可時先問使用者，並請使用者更新本機 collect.py 的清單（這裡也要同步改）。
- 同時涉及業主與內部功能的設計、計畫放 `Claude outputs/`（不進 git，雲端環境看不到），不放 `docs/`。

## 建置與測試

- 需要 JDK 21（Gradle toolchain）。
- 測試（約 1 分鐘）：Windows `.\gradlew.bat test`；Linux／macOS `sh gradlew test`（`gradlew` 在 git 裡沒有執行權限）。
- 打包：`shadowJar`。
- 專案沒有 JS 測試工具；前端邏輯要測時，在專案外寫臨時的 node 測試，不要加進專案。

## Git

- Commit 一天一個，訊息是 commit 當天的 MMDD（例如 `1130`）；當天已有 commit 時，第二個也用同樣的 MMDD，第二段寫說明。
- 只在使用者要求時 commit／push。開工前先 pull（兩個 AI 都會改這個 repo）。

## 程式慣例

- 前端：原生 ES modules＋Bootstrap 5.3（本機 vendor）。CSP 禁止 inline style 與事件屬性：寬度等用 `el.style.x =`（CSSOM），
  事件用 addEventListener，文字一律經 `js/common.js` 的 `h()`／textContent，不用 innerHTML。
- 下載都在背景產生（`query/ExportJobs`、`http/ExportJobsApi`、`js/export-job.js`）；RMS 與 VD 各用自己的單一執行緒 worker。

## 資料與 SQLite

- 月檔用可寫入連線開啟（`db/Db.open`），正常關閉會把 `-wal` 寫回主檔：調查月檔時先複製到專案外的暫存資料夾再開，不要直接開原檔。
- 同名的舊 `-wal`、`-shm` 會讓新複製的月檔看起來損毀（見 `docs/STORAGE.md`）。
- 沒有 sqlite3 CLI 時（例如使用者的 Windows），用 `python -I` 的 sqlite3 模組（唯讀用 `file:...?mode=ro`）。
- 使用者本機（Windows）的分析模式測試資料在 `D:\airms-data`（config `"mode": "analysis"`），會寫入真的 core.db；雲端環境沒有。

## 維護這份檔案

- 共用的新規則寫在這裡，不要寫進 `CLAUDE.md` 或各自的記憶（對方看不到）；`CLAUDE.md` 只放 Claude Code 專用的設定。
