# 樹莓派部署（正式機）

2026-11-28 整理。正式機為 Raspberry Pi 5（16 GB RAM）＋ **64 GB SD 卡，不切分割區**：作業系統、程式、資料都在同一個分割區，
外接硬碟只當備份。資料量與保留期限見 `docs/STORAGE.md`。

## 空間保護的做法

系統與資料在同一個分割區，所以靠下面幾層避免 SD 卡寫滿、當機或無法開機：

| 層次 | 做法 | 說明 |
|---|---|---|
| 保留期限 | VD／路段／RMS／抓取紀錄各 3 個月＋本月、原始 XML 7 天 | 資料約 11.5 GB，加系統約 20 GB，64 GB 卡剩一半以上 |
| 一般帳號執行 | AiRMS 用 `airms` 帳號執行，**不要用 root** | ext4 預設保留約 5%（64 GB 卡約 3 GB）只給 root 用；AiRMS 寫滿時系統仍有空間開機、登入處理 |
| 系統 log 上限 | journald 最多 200 MB | 避免系統 log 慢慢吃掉空間 |
| SQLite 暫存 | 程式已設定 `temp_store=MEMORY` | 大量下載的排序暫存放記憶體，不寫到 `/tmp`、`/var/tmp` |
| 外接硬碟 `nofail` | fstab 一定要加 `nofail` | 備份硬碟沒接上時照常開機（沒加會卡在緊急模式，等於開不了機） |
| 空間保護（程式） | 剩餘低於 20% 刪已備份的舊資料；低於 10% 連未備份的也刪，仍不足就暫停儲存 | 系統設定頁「空間保護」可改；啟動時也會先檢查，磁碟滿了重開也起得來（見 `docs/STORAGE.md`） |
| 首頁警告 | 剩餘空間低於提前清除門檻（20%，約 11.6 GB）時顯示；暫停儲存時紅色 | 資料目錄與系統碟同一個時首頁只顯示一列，並註明「與系統碟同一個」 |

注意：**啟用備份時，尚未備份到外接硬碟的資料不會依保留期限刪除**。外接硬碟沒接上的期間，SD 卡每天仍增加約 166 MB，
首頁出現備份警告就要處理；拖到剩餘空間低於 10% 時，空間保護會刪除最舊的未備份資料。

## 目錄規劃

| 路徑 | 內容 | 擁有者 |
|---|---|---|
| `/opt/airms/` | 程式工作目錄：`airms.jar`、`config.json`、`logs/` | airms |
| `/etc/airms/` | `server.pfx`、`secrets.json`、`server.cer`（憑證腳本產生，權限 700／600） | airms |
| `/srv/airms-data/` | 資料目錄（含標記檔 `.airms-volume`） | airms |
| `/mnt/airms-backup/` | 外接備份硬碟掛載點（硬碟內有標記檔 `.airms-backup`） | 掛載點 root；硬碟內 airms |

## 1. 安裝系統

1. 在 Windows 用 Raspberry Pi Imager 燒錄 **Raspberry Pi OS Lite（64-bit）**；進階設定先填好主機名稱（例如 `airms-pi`）、
   管理帳號與密碼、啟用 SSH、時區 Asia/Taipei。
2. 建議使用高耐用（High Endurance）等級的 SD 卡，每天持續寫入，一般卡較容易壞。
3. 開機後更新並安裝 Java 21（正式機在機房內網不能連外，**這一步要在接上外網時先做好**）：
   ```bash
   sudo apt update && sudo apt full-upgrade -y
   sudo apt install -y openjdk-21-jre-headless
   java -version        # 必須是 21 以上
   ```
   系統套件沒有 21 版時，改用 Adoptium Temurin 21（Linux aarch64）的 tar.gz，解壓到 `/opt/java-21`，
   下面 systemd 的 `ExecStart` 改用該路徑的 `bin/java`。

## 2. 建立帳號與資料夾

```bash
sudo useradd --system --create-home --home-dir /opt/airms --shell /usr/sbin/nologin airms
sudo mkdir -p /opt/airms/logs /srv/airms-data
sudo touch /srv/airms-data/.airms-volume
sudo chown -R airms:airms /opt/airms /srv/airms-data
```

## 3. 複製程式

在 Windows 打包並用內建的 OpenSSH 複製（PowerShell，在專案資料夾執行）：

```powershell
.\gradlew.bat shadowJar
scp build\libs\airms-2.0.0-fat.jar tools\tls\new-cert.sh config.example.json <管理帳號>@airms-pi:/tmp/
```

在樹莓派上：

```bash
sudo install -o airms -g airms -m 644 /tmp/airms-2.0.0-fat.jar /opt/airms/airms.jar
sudo install -o airms -g airms -m 640 /tmp/config.example.json /opt/airms/config.json
```

## 4. HTTPS 憑證

```bash
chmod +x /tmp/new-cert.sh
sudo /tmp/new-cert.sh -o /etc/airms -u airms airms-pi.local <樹莓派 IP>
```

會 iPhone／iPad／Mac 開的話加 `-d 825`（見 README「HTTPS 憑證」）。

## 5. config.json

`sudo -u airms nano /opt/airms/config.json`，至少改這些：

```json
"http": { "host": "0.0.0.0", "port": 8081, "tls": { "enabled": true, "keystorePath": "/etc/airms/server.pfx" } },
"secretsFile": "/etc/airms/secrets.json",
"storage": { "dataDir": "/srv/airms-data", "volumeMarker": ".airms-volume", "cleanupFreePercent": 20, "emergencyFreePercent": 10 },
"backup": { "enabled": true, "targetDir": "/mnt/airms-backup", "volumeMarker": ".airms-backup", "dailyAt": "02:00", "coreKeep": 30 }
```

`retention` 用範本的預設值（3／3／3／3 個月、原始 XML 7 天）。系統設定頁存過的值會優先於 config.json。

## 6. 外接備份硬碟

1. 格式化為 ext4，標籤 `airms-backup`（**會清除硬碟內容**，`/dev/sda1` 請先用 `lsblk` 確認）：
   ```bash
   lsblk
   sudo mkfs.ext4 -L airms-backup /dev/sda1
   ```
2. 建立掛載點（root 擁有、airms 不可寫：硬碟沒掛上時 AiRMS 不會把備份寫進 SD 卡）：
   ```bash
   sudo mkdir -p /mnt/airms-backup
   sudo chmod 755 /mnt/airms-backup
   ```
3. `/etc/fstab` 加一行，**`nofail` 一定要有**：
   ```
   LABEL=airms-backup  /mnt/airms-backup  ext4  defaults,noatime,nofail,x-systemd.device-timeout=10s  0  2
   ```
4. 掛上並建立標記檔：
   ```bash
   sudo systemctl daemon-reload
   sudo mount /mnt/airms-backup
   sudo touch /mnt/airms-backup/.airms-backup
   sudo chown -R airms:airms /mnt/airms-backup
   ```

硬碟沒接上時：掛載點是空資料夾、沒有 `.airms-backup`，備份暫停，首頁顯示警告，資料抓取照常。

## 7. 系統碟保護

1. 確認 ext4 保留區塊沒有被設成 0（應約為總區塊的 5%）：
   ```bash
   sudo tune2fs -l "$(findmnt -n -o SOURCE /)" | grep -iE "^block count|reserved block count"
   ```
   **不要**為了多一點空間把保留區塊改成 0，這是 SD 卡寫滿時還能開機的關鍵。
2. 系統 log（journald）上限：
   ```bash
   sudo mkdir -p /etc/systemd/journald.conf.d
   printf '[Journal]\nSystemMaxUse=200M\n' | sudo tee /etc/systemd/journald.conf.d/airms.conf
   sudo systemctl restart systemd-journald
   ```
3. 程式 log 在 `/opt/airms/logs/`，每天約幾十 KB，依「程式 log 保留天數」（預設 90 天）自動刪除。

## 8. systemd 服務

`/etc/systemd/system/airms.service`：

```ini
[Unit]
Description=AiRMS 監控系統
After=network-online.target local-fs.target
Wants=network-online.target

[Service]
Type=simple
User=airms
Group=airms
WorkingDirectory=/opt/airms
ExecStart=/usr/bin/java -Duser.timezone=Asia/Taipei -jar /opt/airms/airms.jar
Restart=on-failure
RestartSec=30
SuccessExitStatus=143
TimeoutStopSec=60

[Install]
WantedBy=multi-user.target
```

- 不要加 `RequiresMountsFor=/mnt/airms-backup`：備份硬碟沒接時 AiRMS 也要照常抓資料。
- 埠號 8081 大於 1024，一般帳號可以直接使用，不需要 root。

```bash
sudo systemctl daemon-reload
sudo systemctl enable --now airms
journalctl -u airms -f          # 第一次啟動會印出設定碼，到 https://<樹莓派>:8081/setup.html 建立管理者
```

## 9. 上線前檢查

- [ ] `systemctl status airms` 為 active；`ps -o user= -C java` 顯示 `airms`（不是 root）
- [ ] 首頁「資料保存」：磁碟空間後面註明「與系統碟同一個」，剩餘約 35 GB 以上
- [ ] 系統設定 → 資料保留：VD／路段／RMS／抓取紀錄 3、原始 XML 7
- [ ] 系統設定 → 空間保護：提前清除 20、緊急 10；首頁「空間保護」列沒有「暫停儲存」
- [ ] 拔掉外接硬碟後 `sudo reboot`：可以正常開機、AiRMS 自動啟動、首頁顯示備份警告；接回後 `sudo mount -a`，隔天備份恢復
- [ ] 首頁「備份碟監控」：接上時顯示「已接上」，拔掉後 1 分鐘內變成「未接上」
- [ ] `df -h /` 與首頁顯示的剩餘空間一致
- [ ] 月初（上個月結束後 1 小時以上）確認外接硬碟 `db/<系列>/` 出現上個月的月檔

## 更新程式

```powershell
scp build\libs\airms-<版本>-fat.jar <管理帳號>@airms-pi:/tmp/
```

```bash
sudo install -o airms -g airms -m 644 /tmp/airms-<版本>-fat.jar /opt/airms/airms.jar
sudo systemctl restart airms
```

停機期間（約數十秒）的資料抓不回來，會記在 `service_run`，下載頁可分辨。
