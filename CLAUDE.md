# AiRMS

- 回覆、文件、畫面文字、log 訊息都用繁體中文。
- 測試：`.\gradlew.bat test`（約 1 分鐘）；打包：`.\gradlew.bat shadowJar`。
- Commit 一天一個，訊息是 commit 當天的 MMDD（例如 `1130`）；只在使用者要求時 commit／push。
- 每日報告 `daily-report/tools/collect.py` 會把 src/、docs/、README.md 揭露給業主：內部功能（VD／路段查詢、地圖選取、抓取狀態）只能寫在它的 INTERNAL 清單內的檔案（docs/VDQUERY.md、VdQueryService 等），共用檔與 P5.md、STORAGE.md、README.md 不可提及。
- 同時涉及業主與內部功能的設計、計畫放 `Claude outputs/`（不進 git、不被收集），不放 docs/。
- CSP 禁止 inline style 與事件屬性：寬度等用 `el.style.x =`（CSSOM），事件用 addEventListener，文字一律經 `h()`／textContent。
- 專案沒有 JS 測試工具；前端邏輯在 scratchpad 用 node 寫臨時測試。
- 下載都在背景產生（query/ExportJobs、http/ExportJobsApi、js/export-job.js）；RMS 與 VD 各用自己的單一執行緒 worker。
- 分析模式測試資料在 `D:\airms-data`（config `"mode": "analysis"`），會寫入真的 core.db。
- 月檔用可寫入連線開啟（Db.open），正常關閉會把 -wal 寫回主檔：調查月檔先複製到 scratchpad 再開，不要直接開原檔。
- 沒有 sqlite3 CLI；用 `python -I` 的 sqlite3 模組（唯讀用 `file:...?mode=ro`）。
- 內建瀏覽器不接受自簽憑證，瀏覽器實測要使用者在瀏覽器窗格裡按繼續。
