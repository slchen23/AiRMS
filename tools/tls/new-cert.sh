#!/usr/bin/env bash
# 在這台 Linux／樹莓派產生 AiRMS 的 HTTPS 憑證（自簽）與密碼檔。
# 憑證與密碼刻意不放進 git，每台新機器都要做一次。會產生：
#   <輸出資料夾>/server.pfx    憑證與私鑰（PKCS#12）
#   <輸出資料夾>/secrets.json  憑證密碼（隨機產生，不顯示在畫面上）
#   <輸出資料夾>/server.cer    公開憑證（可匯入使用者電腦的受信任根憑證，瀏覽器就不再警告）
# 檔案權限 600、資料夾 700；以 sudo 執行並給 -u 時，擁有者改成執行 AiRMS 的帳號。
#
# 有效天數預設 10 年（3650）。只給 Windows／Android 的 Chrome、Edge、Firefox 使用沒有上限；
# 若會用 iPhone、iPad、Mac 開，Apple 規定不可超過 825 天（約 2 年 3 個月）。
# 用法：tools/tls/new-cert.sh [-o 輸出資料夾] [-u 執行帳號] [-d 有效天數] [-f] [其他名稱或 IP ...]
#   例：sudo tools/tls/new-cert.sh -o /etc/airms -u airms airms-pi.local 10.1.2.3
set -euo pipefail

out_dir="${HOME}/airms-secrets"
owner=""
days=3650
force=0
while getopts "o:u:d:fh" opt; do
  case "$opt" in
    o) out_dir="$OPTARG" ;;
    u) owner="$OPTARG" ;;
    d) days="$OPTARG" ;;
    f) force=1 ;;
    *) sed -n '2,12p' "$0"; exit 2 ;;
  esac
done
shift $((OPTIND - 1))

keytool_bin="$(command -v keytool || true)"
if [[ -z "$keytool_bin" && -n "${JAVA_HOME:-}" && -x "$JAVA_HOME/bin/keytool" ]]; then keytool_bin="$JAVA_HOME/bin/keytool"; fi
if [[ -z "$keytool_bin" ]]; then
  java_bin="$(command -v java || true)"
  if [[ -n "$java_bin" ]]; then
    cand="$(dirname "$(readlink -f "$java_bin")")/keytool"
    [[ -x "$cand" ]] && keytool_bin="$cand"
  fi
fi
[[ -n "$keytool_bin" ]] || { echo "找不到 keytool（JDK 內附），請先安裝 JDK 21。" >&2; exit 1; }

pfx="$out_dir/server.pfx"
cer="$out_dir/server.cer"
secrets="$out_dir/secrets.json"
if [[ -e "$pfx" && $force -eq 0 ]]; then
  echo "$pfx 已經存在。要重新產生請加 -f（舊憑證會被取代，已匯入舊憑證的電腦要重新匯入）。" >&2
  exit 1
fi

umask 077
mkdir -p "$out_dir"
chmod 700 "$out_dir"

# 憑證上的名稱：localhost、本機名稱、127.0.0.1、本機所有 IPv4，再加上參數
host_name="$(hostname)"
san=("dns:localhost" "dns:$host_name" "ip:127.0.0.1")
for ip in $(hostname -I 2>/dev/null || true); do
  [[ "$ip" =~ ^[0-9]+\.[0-9]+\.[0-9]+\.[0-9]+$ && "$ip" != 127.* && "$ip" != 169.254.* ]] && san+=("ip:$ip")
done
for n in "$@"; do
  if [[ "$n" =~ ^[0-9]+\.[0-9]+\.[0-9]+\.[0-9]+$ ]]; then san+=("ip:$n"); else san+=("dns:$n"); fi
done
san_text="$(printf '%s\n' "${san[@]}" | awk '!seen[$0]++' | paste -sd, -)"

# 隨機密碼：不顯示、也不放在命令列（keytool 從環境變數讀）
AIRMS_NEWCERT_PW="$(head -c 32 /dev/urandom | base64 | tr -d '+/=\n' | cut -c1-32)"
export AIRMS_NEWCERT_PW
trap 'unset AIRMS_NEWCERT_PW' EXIT
rm -f "$pfx" "$cer"
"$keytool_bin" -genkeypair -alias airms -keyalg EC -groupname secp256r1 -sigalg SHA256withECDSA \
  -validity "$days" -storetype PKCS12 -keystore "$pfx" -storepass:env AIRMS_NEWCERT_PW \
  -dname "CN=$host_name, O=AiRMS" -ext "SAN=$san_text"
"$keytool_bin" -exportcert -rfc -alias airms -keystore "$pfx" -storepass:env AIRMS_NEWCERT_PW -file "$cer"
printf '{\n  "tlsKeystorePassword": "%s"\n}\n' "$AIRMS_NEWCERT_PW" > "$secrets"
unset AIRMS_NEWCERT_PW
chmod 600 "$pfx" "$secrets"
chmod 644 "$cer"
if [[ -n "$owner" ]]; then chown -R "$owner" "$out_dir"; fi

expire="$(date -d "+$days days" +%Y/%m/%d 2>/dev/null || echo "$days 天後")"
cat <<EOF

已產生（有效到 $expire）：
  $pfx
  $secrets
  $cer
憑證名稱：$san_text

config.json 請改成：
  "http": { ..., "tls": { "enabled": true, "keystorePath": "$pfx" } },
  "secretsFile": "$secrets",

這是自簽憑證，瀏覽器第一次連線會警告；要消除警告，把 server.cer 匯入使用者電腦的「受信任的根憑證授權單位」。
EOF
if (( days > 825 )); then
  echo "注意：有效期 $days 天超過 825 天，iPhone／iPad／Mac 會拒絕連線；需要 Apple 裝置使用時請加 -d 825 重新產生。"
fi
