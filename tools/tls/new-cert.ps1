<#
.SYNOPSIS
  在這台 Windows 電腦產生 AiRMS 的 HTTPS 憑證（自簽）與密碼檔。

.DESCRIPTION
  憑證與密碼刻意不放進 git，每台新電腦都要做一次。會產生：
    <OutDir>\server.pfx    憑證與私鑰（PKCS#12）
    <OutDir>\secrets.json  憑證密碼（隨機產生，不會顯示在畫面上）
    <OutDir>\server.cer    公開憑證（可匯入其他電腦的「受信任的根憑證」，瀏覽器就不再警告）
  並把 OutDir 設成只有目前使用者、Administrators、SYSTEM 可以讀。
  完成後依畫面提示修改 config.json。

.EXAMPLE
  powershell -ExecutionPolicy Bypass -File tools\tls\new-cert.ps1
.EXAMPLE
  powershell -ExecutionPolicy Bypass -File tools\tls\new-cert.ps1 -OutDir E:\airms-secrets -Names airms.local,10.1.2.3
#>
param(
  [string]$OutDir = 'D:\airms-secrets',
  # 另外要放進憑證的名稱或 IP（例如對外的主機名稱）；本機名稱、localhost、本機 IPv4 會自動加入
  [string[]]$Names = @(),
  # 有效天數：預設 10 年。只給 Windows／Android 的 Chrome、Edge、Firefox 使用沒有上限；
  # 若會用 iPhone、iPad、Mac 開，Apple 規定不可超過 825 天（約 2 年 3 個月）
  [int]$Days = 3650,
  [switch]$Force
)
$ErrorActionPreference = 'Stop'

# keytool 是 JDK 內附的工具：依序找 PATH、與 java 同一個資料夾、JAVA_HOME
$keytool = $null
$cmd = Get-Command keytool -ErrorAction SilentlyContinue
if ($cmd) { $keytool = $cmd.Source }
if (-not $keytool) {
  $java = Get-Command java -ErrorAction SilentlyContinue
  if ($java) {
    $c = Join-Path (Split-Path $java.Source) 'keytool.exe'
    if (Test-Path $c) { $keytool = $c }
  }
}
if (-not $keytool -and $env:JAVA_HOME) {
  $c = Join-Path $env:JAVA_HOME 'bin\keytool.exe'
  if (Test-Path $c) { $keytool = $c }
}
if (-not $keytool) { throw '找不到 keytool（JDK 內附）。請確認已安裝 JDK 21，並把它的 bin 加到 PATH 或設定 JAVA_HOME。' }

$pfx = Join-Path $OutDir 'server.pfx'
$cer = Join-Path $OutDir 'server.cer'
$secrets = Join-Path $OutDir 'secrets.json'
if ((Test-Path $pfx) -and -not $Force) {
  throw "$pfx 已經存在。要重新產生請加 -Force（舊憑證會被取代，已匯入舊憑證的電腦要重新匯入）。"
}
New-Item -ItemType Directory -Force -Path $OutDir | Out-Null

# 憑證上的名稱：localhost、本機名稱、127.0.0.1、本機所有 IPv4，再加上 -Names
$hostName = [System.Net.Dns]::GetHostName()
$san = New-Object System.Collections.Generic.List[string]
$san.Add('dns:localhost'); $san.Add("dns:$hostName"); $san.Add('ip:127.0.0.1')
foreach ($nic in [System.Net.NetworkInformation.NetworkInterface]::GetAllNetworkInterfaces()) {
  if ($nic.OperationalStatus -ne 'Up') { continue }
  foreach ($a in $nic.GetIPProperties().UnicastAddresses) {
    $ip = $a.Address
    if ($ip.AddressFamily -eq 'InterNetwork' -and -not [System.Net.IPAddress]::IsLoopback($ip) -and
        -not $ip.ToString().StartsWith('169.254.')) { $san.Add("ip:$ip") }
  }
}
foreach ($n in $Names) {
  $n = $n.Trim()
  if (-not $n) { continue }
  if ($n -match '^\d{1,3}(\.\d{1,3}){3}$') { $san.Add("ip:$n") } else { $san.Add("dns:$n") }
}
$sanText = ($san | Select-Object -Unique) -join ','

# 隨機密碼：不顯示、也不放在命令列（keytool 從環境變數讀）
$bytes = New-Object byte[] 24
$rng = [System.Security.Cryptography.RandomNumberGenerator]::Create()
$rng.GetBytes($bytes)
$rng.Dispose()
$password = ([Convert]::ToBase64String($bytes)) -replace '[+/=]', 'x'

$env:AIRMS_NEWCERT_PW = $password
try {
  foreach ($f in @($pfx, $cer)) { if (Test-Path $f) { Remove-Item -Force $f } }
  & $keytool -genkeypair -alias airms -keyalg EC -groupname secp256r1 -sigalg SHA256withECDSA `
    -validity $Days -storetype PKCS12 -keystore $pfx -storepass:env AIRMS_NEWCERT_PW `
    -dname "CN=$hostName, O=AiRMS" -ext "SAN=$sanText"
  if ($LASTEXITCODE -ne 0) { throw 'keytool 產生憑證失敗' }
  & $keytool -exportcert -rfc -alias airms -keystore $pfx -storepass:env AIRMS_NEWCERT_PW -file $cer
  if ($LASTEXITCODE -ne 0) { throw 'keytool 匯出公開憑證失敗' }
} finally {
  Remove-Item Env:AIRMS_NEWCERT_PW -ErrorAction SilentlyContinue
}

# secrets.json：UTF-8（無 BOM）
$json = "{`n  `"tlsKeystorePassword`": `"$password`"`n}`n"
[System.IO.File]::WriteAllText($secrets, $json, (New-Object System.Text.UTF8Encoding $false))
$password = $null

# 只有目前使用者、Administrators、SYSTEM 可以存取（之後若改成 Windows 服務用別的帳號執行，要把那個帳號加進來）
& icacls $OutDir /inheritance:r /grant:r "${env:USERNAME}:(OI)(CI)F" '*S-1-5-32-544:(OI)(CI)F' '*S-1-5-18:(OI)(CI)F' | Out-Null

$expire = (Get-Date).AddDays($Days).ToString('yyyy/MM/dd')
$fwd = $OutDir -replace '\\', '/'
Write-Host ''
Write-Host "已產生（有效到 $expire）："
Write-Host "  $pfx"
Write-Host "  $secrets"
Write-Host "  $cer"
Write-Host "憑證名稱：$sanText"
Write-Host ''
Write-Host 'config.json 請改成：'
Write-Host "  `"http`": { ..., `"tls`": { `"enabled`": true, `"keystorePath`": `"$fwd/server.pfx`" } },"
Write-Host "  `"secretsFile`": `"$fwd/secrets.json`","
Write-Host ''
Write-Host '這是自簽憑證，瀏覽器第一次連線會警告；要消除警告，把 server.cer 匯入使用者電腦的「受信任的根憑證授權單位」。'
if ($Days -gt 825) {
  Write-Host "注意：有效期 $Days 天超過 825 天，iPhone／iPad／Mac 會拒絕連線；需要 Apple 裝置使用時請加 -Days 825 重新產生。"
}
