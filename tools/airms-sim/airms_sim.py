#!/usr/bin/env python3
"""AiRMS 設備模擬器（開發與測試用，只用 Python 標準函式庫）。

沿用舊系統的 TCP 指令：每次連線收一筆 6 個 ASCII 字元的指令、回一筆後關閉連線。
  查詢：01,000 → 91,SSX
  設定：02,SSX → 92,SSX；無法設定時回 99,000
SS 為兩位數儀控敏感性，X 為 AiRMS 開（1）／關（0）。

用法（預設只聽本機 127.0.0.1:9876）：
  python tools/airms-sim/airms_sim.py
  python tools/airms-sim/airms_sim.py --port 9877 --sensitivity 55 --off
  python tools/airms-sim/airms_sim.py --mode refuse-set   # 設定一律回 99,000
  python tools/airms-sim/airms_sim.py --mode silent       # 收到指令不回覆（測逾時）
  python tools/airms-sim/airms_sim.py --mode garbage      # 回覆格式錯誤
  python tools/airms-sim/airms_sim.py --delay 2           # 每次延遲 2 秒才回覆

執行中可在同一個視窗輸入指令切換模式：normal、refuse-set、silent、garbage、status、quit。
"""

import argparse
import re
import socketserver
import sys
import threading
import time

MODES = ("normal", "refuse-set", "silent", "garbage")


class Device:
    def __init__(self, sensitivity, on, mode, delay):
        self.lock = threading.Lock()
        self.sensitivity = sensitivity
        self.on = on
        self.mode = mode
        self.delay = delay

    def status_text(self):
        return "敏感性 %d，AiRMS %s，模式 %s，延遲 %.1f 秒" % (
            self.sensitivity, "ON" if self.on else "OFF", self.mode, self.delay)

    def answer(self, request):
        """回傳要送回的字串；None 表示不回覆。"""
        with self.lock:
            mode = self.mode
            if mode == "silent":
                return None
            if mode == "garbage":
                return "XX,???"
            if request == "01,000":
                return "91,%02d%d" % (self.sensitivity, 1 if self.on else 0)
            m = re.fullmatch(r"02,(\d{2})([01])", request)
            if m:
                if mode == "refuse-set":
                    return "99,000"
                self.sensitivity = int(m.group(1))
                self.on = m.group(2) == "1"
                return "92,%02d%d" % (self.sensitivity, 1 if self.on else 0)
            return "99,000"


def log(msg):
    print(time.strftime("%H:%M:%S"), msg, flush=True)


def make_handler(device):
    class Handler(socketserver.BaseRequestHandler):
        def handle(self):
            self.request.settimeout(10)
            data = b""
            try:
                while len(data) < 6:
                    chunk = self.request.recv(6 - len(data))
                    if not chunk:
                        return
                    data += chunk
            except OSError:
                return
            request = data.decode("ascii", "replace")
            if device.delay > 0:
                time.sleep(device.delay)
            reply = device.answer(request)
            if reply is None:
                log("%s 送 %s → 不回覆（silent）" % (self.client_address[0], request))
                time.sleep(30)
                return
            self.request.sendall(reply.encode("ascii"))
            log("%s 送 %s → 回 %s" % (self.client_address[0], request, reply))

    return Handler


class Server(socketserver.ThreadingTCPServer):
    allow_reuse_address = True
    daemon_threads = True


def console(device, server):
    for line in sys.stdin:
        cmd = line.strip()
        if cmd in MODES:
            with device.lock:
                device.mode = cmd
            log("模式改為 " + cmd)
        elif cmd == "status":
            log(device.status_text())
        elif cmd in ("quit", "exit"):
            server.shutdown()
            return
        elif cmd:
            log("可用指令：" + "、".join(MODES + ("status", "quit")))


def main():
    p = argparse.ArgumentParser(description="AiRMS 設備模擬器（開發測試用）")
    p.add_argument("--host", default="127.0.0.1", help="監聽位址（預設 127.0.0.1，只限本機）")
    p.add_argument("--port", type=int, default=9876)
    p.add_argument("--sensitivity", type=int, default=60, help="起始敏感性（40～80）")
    p.add_argument("--off", action="store_true", help="起始為 AiRMS 關")
    p.add_argument("--mode", choices=MODES, default="normal")
    p.add_argument("--delay", type=float, default=0.0, help="每次回覆前延遲幾秒")
    a = p.parse_args()
    if not 0 <= a.sensitivity <= 99:
        p.error("--sensitivity 必須是 0～99")
    device = Device(a.sensitivity, not a.off, a.mode, a.delay)
    server = Server((a.host, a.port), make_handler(device))
    log("AiRMS 模擬器 %s:%d 已啟動；%s" % (a.host, a.port, device.status_text()))
    if sys.stdin is not None and sys.stdin.isatty():
        threading.Thread(target=console, args=(device, server), daemon=True).start()
    try:
        server.serve_forever()
    except KeyboardInterrupt:
        pass
    finally:
        server.server_close()


if __name__ == "__main__":
    main()
