# -*- coding: utf-8 -*-
"""跨層卡頓探針：PC 端逐次讀取間隔 × 手機端 TCP 重傳／逾時計數器。

為什麼要兩邊一起量
------------------
單看 PC 端只會得到「這一段等了 7 秒」，但 7 秒可能來自三個完全不同的地方：

  1. 蜂巢側掉包 → kernel 重傳退避（RTO 0.2→0.4→…→6.4s），手機的
     TcpExt/TCPTimeouts、Tcp/RetransSegs 會同步跳動。
  2. 伺服器沒送（CDN 端排隊、換節點）→ 手機計數器完全不動，
     socket 的 tx_queue/rx_queue 也都是 0。
  3. 代理／轉發層自己卡住（worker 被別條連線佔住、佇列滿）→ 手機
     計數器不動，但 PC 這側連線仍 ESTABLISHED 且沒有位元組。

三者的處置完全不同，所以必須同時取樣。

取樣方式刻意「不碰 App」
----------------------
手機端只讀 /proc/net/snmp 與 /proc/net/netstat（shell 可讀），不改任何
程式、不需要 root。PC 端用純 socket 做 SOCKS5 + TLS，逐次記錄 read() 的
時間與位元組數 —— 這是播放器真正感受到的東西。

用法
----
    python tools/stall_probe.py --seconds 120
    python tools/stall_probe.py --seconds 300 --rate 120      # 模擬 1080P
    python tools/stall_probe.py --seconds 120 --url https://...

輸出
----
    .test-artifacts/stall/<時間戳>/pc_reads.csv
    .test-artifacts/stall/<時間戳>/phone_counters.txt
    .test-artifacts/stall/<時間戳>/summary.txt
"""

from __future__ import annotations

import argparse
import os
import socket
import ssl
import struct
import subprocess
import sys
import threading
import time
from pathlib import Path

ADB = os.environ.get("ADB", r"D:\Tools\platform-tools\adb.exe")
DEV = os.environ.get("DEVICE", "192.168.1.178:5555")

# TcpExt 欄位（/proc/net/netstat）——只取跟「掉包／重傳／逾時」有關的。
TCPEXT_KEYS = [
    "TCPTimeouts",
    "TCPLostRetransmit",
    "TCPFastRetrans",
    "TCPSlowStartRetrans",
    "TCPSpuriousRTOs",
    "TCPDSACKRecv",
    "TCPSynRetrans",
    "TCPToZeroWindowAdv",
    "TCPBacklogDrop",
    "TCPRcvQDrop",
]


def sh(cmd: str, timeout: int = 30) -> str:
    r = subprocess.run(
        [ADB, "-s", DEV, "shell", cmd],
        capture_output=True, text=True, timeout=timeout, encoding="utf-8", errors="replace",
    )
    return r.stdout


def phone_sampler(out_path: str, stop: threading.Event) -> None:
    """在手機上跑一個 1 秒取樣迴圈，寫進 /data/local/tmp。

    刻意在手機端迴圈（不是每次 adb shell 一次）：adb round-trip 約 80~150ms，
    逐次呼叫會讓取樣間隔抖動，對齊不了 PC 端的時間軸。
    """
    script = (
        "rm -f {p}; "
        "echo '#hdr_tcp'; cat /proc/net/snmp | grep '^Tcp:' | head -1; "
        "echo '#hdr_tcpext'; cat /proc/net/netstat | grep '^TcpExt:' | head -1; "
        "while [ ! -f /data/local/tmp/probe.stop ]; do "
        "  echo \"T $(date +%s.%N)\"; "
        "  cat /proc/net/snmp | grep '^Tcp:' | tail -1; "
        "  cat /proc/net/netstat | grep '^TcpExt:' | tail -1; "
        "  sleep 1; "
        "done > {p}"
    ).format(p=out_path)
    # 一定要把整個腳本當「單一 argv」交給 adb：adb 會把多個 argv 用空白接起來
    # 再丟給遠端 sh 重新解析，`sh -c "<腳本>"` 這種寫法引號會被吃掉。
    subprocess.run(
        [ADB, "-s", DEV, "shell", script],
        capture_output=True, text=True, timeout=900,
    )


def parse_counters(text: str) -> list[dict]:
    """把手機端 dump 解析成 [{t, tcp:{...}, tcpext:{...}}, ...]。"""
    hdr_tcp: list[str] = []
    hdr_ext: list[str] = []
    samples: list[dict] = []
    cur: dict | None = None
    for raw in text.splitlines():
        line = raw.strip()
        if not line:
            continue
        if line == "#hdr_tcp":
            continue
        if line.startswith("T "):
            cur = {"t": float(line[2:]), "tcp": {}, "tcpext": {}}
            samples.append(cur)
            continue
        if line.startswith("Tcp: "):
            vals = line[5:].split()
            if not vals:
                continue
            if not vals[0].lstrip("-").isdigit():
                hdr_tcp = vals          # 表頭那一行
                continue
            if cur is not None:
                cur["tcp"] = dict(zip(hdr_tcp, vals))
            continue
        if line.startswith("TcpExt: "):
            vals = line[8:].split()
            if not vals:
                continue
            if not vals[0].lstrip("-").isdigit():
                hdr_ext = vals
                continue
            if cur is not None:
                cur["tcpext"] = dict(zip(hdr_ext, vals))
    return samples


def socks5_connect(proxy_host: str, proxy_port: int, host: str, port: int, timeout: float = 10):
    s = socket.create_connection((proxy_host, proxy_port), timeout=timeout)
    s.settimeout(timeout)
    s.sendall(b"\x05\x01\x00")
    if s.recv(2) != b"\x05\x00":
        raise RuntimeError("SOCKS5 握手被拒")
    try:
        ip = socket.inet_aton(host)
        req = b"\x05\x01\x00\x01" + ip
    except OSError:
        b = host.encode()
        req = b"\x05\x01\x00\x03" + bytes([len(b)]) + b
    s.sendall(req + struct.pack("!H", port))
    rep = s.recv(10)
    if len(rep) < 2 or rep[1] != 0:
        raise RuntimeError(f"SOCKS5 CONNECT 失敗 rep={rep[1] if len(rep) > 1 else '?'}")
    return s


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--seconds", type=int, default=120)
    ap.add_argument("--url", default="https://speed.cloudflare.com/__down?bytes=50000000")
    ap.add_argument("--socks", default="192.168.1.178:1080")
    ap.add_argument("--rate", type=int, default=0, help="每秒位元組上限，0=不限（模擬影片給 100000~150000）")
    ap.add_argument("--chunk", type=int, default=64 * 1024)
    ap.add_argument("--out", default=".test-artifacts/stall")
    args = ap.parse_args()

    host_port = args.socks.rsplit(":", 1)
    proxy_host, proxy_port = host_port[0], int(host_port[1])

    # URL → host/path
    rest = args.url.split("://", 1)[1]
    host, path = rest.split("/", 1)
    path = "/" + path
    port = 443
    if ":" in host:
        host, p = host.rsplit(":", 1)
        port = int(p)

    stamp = time.strftime("%Y%m%d-%H%M%S")
    outdir = Path(args.out) / stamp
    outdir.mkdir(parents=True, exist_ok=True)

    phone_path = "/data/local/tmp/stall_probe.txt"
    sh(f"rm -f /data/local/tmp/probe.stop")
    th = threading.Thread(target=phone_sampler, args=(phone_path, threading.Event()), daemon=True)
    th.start()
    time.sleep(1.2)  # 讓取樣器先起來，確保第一筆早於測試

    # 讀取紀錄 (相對秒, 位元組)。刻意用「多次 Range 連線接續」而不是單一
    # 超長連線：HGTV 的播放路徑就是這樣跑的（CDN 常在 chunk 尾端斷線，
    # 播放器立刻用 Range 續傳），連線建立成本也一併被量進去。
    reads: list[tuple[float, int]] = []
    conns: list[dict] = []
    errs: list[str] = []
    t0 = time.time()
    deadline = t0 + args.seconds
    offset = 0
    ctx = ssl.create_default_context()

    while time.time() < deadline:
        s = None
        try:
            c0 = time.time()
            raw = socks5_connect(proxy_host, proxy_port, host, port)
            c1 = time.time()
            s = ctx.wrap_socket(raw, server_hostname=host)
            c2 = time.time()
            s.settimeout(60)
            req = (
                f"GET {path} HTTP/1.1\r\nHost: {host}\r\n"
                "User-Agent: okhttp/3.12.0\r\nAccept: */*\r\n"
                f"Range: bytes={offset}-\r\nConnection: close\r\n\r\n"
            )
            s.sendall(req.encode())
            buf = bytearray()
            while b"\r\n\r\n" not in buf:
                d = s.recv(4096)
                if not d:
                    raise RuntimeError("標頭前就 EOF")
                buf += d
            head, _, rest = bytes(buf).partition(b"\r\n\r\n")
            status = int(head.split(b" ")[1])
            if status == 416:          # 已經超過物件尾端 → 從頭再來
                offset = 0
                s.close()
                continue
            if status not in (200, 206):
                raise RuntimeError(f"HTTP {status}")
            reads.append((time.time() - t0, len(rest)))
            offset += len(rest)

            sent = len(rest)
            while time.time() < deadline:
                d = s.recv(args.chunk)
                if not d:
                    break
                reads.append((time.time() - t0, len(d)))
                sent += len(d)
                offset += len(d)
                if args.rate > 0:
                    want = sent / args.rate
                    real = time.time() - t0
                    if want > real:
                        time.sleep(min(want - real, 0.5))
            conns.append({
                "t": c0 - t0,
                "tcp_ms": (c1 - c0) * 1000,
                "tls_ms": (c2 - c1) * 1000,
                "bytes": sent,
                "status": status,
            })
        except Exception as e:  # noqa: BLE001 - 探針要把任何失敗都記錄下來
            errs.append(f"{time.time()-t0:.1f}s {type(e).__name__}: {e}")
            time.sleep(0.3)
        finally:
            if s is not None:
                try:
                    s.close()
                except OSError:
                    pass

    sh("touch /data/local/tmp/probe.stop")
    time.sleep(0.5)
    dump = sh(f"cat {phone_path}", timeout=60)
    sh(f"rm -f {phone_path} /data/local/tmp/probe.stop")

    (outdir / "phone_counters.txt").write_text(dump, encoding="utf-8")
    with (outdir / "pc_reads.csv").open("w", encoding="utf-8") as f:
        f.write("t_s,bytes\n")
        for t, n in reads:
            f.write(f"{t:.4f},{n}\n")

    samples = parse_counters(dump)
    total = sum(n for _, n in reads)
    dur = max(reads[-1][0], 1e-9) if reads else 1

    # 讀取間隔 → 卡頓清單
    gaps = []
    for i in range(1, len(reads)):
        gap = reads[i][0] - reads[i - 1][0]
        if gap >= 1.0:
            gaps.append((reads[i - 1][0], gap))

    # 手機端每秒增量
    deltas = []
    for a, b in zip(samples, samples[1:]):
        dt = b["t"] - a["t"]
        if dt <= 0:
            continue
        row = {"t": a["t"], "dt": dt, "retrans": 0, "timeouts": 0, "lost_retrans": 0}
        for k, out in (("RetransSegs", "retrans"), ("OutSegs", "outsegs")):
            try:
                row[out] = int(b["tcp"].get(k, 0)) - int(a["tcp"].get(k, 0))
            except ValueError:
                pass
        for k in TCPEXT_KEYS:
            try:
                row[k] = int(b["tcpext"].get(k, 0)) - int(a["tcpext"].get(k, 0))
            except ValueError:
                row[k] = 0
        row["timeouts"] = row.get("TCPTimeouts", 0)
        row["lost_retrans"] = row.get("TCPLostRetransmit", 0)
        deltas.append(row)

    lines = []
    lines.append(f"url={args.url}")
    lines.append(f"rate={args.rate or 'unlimited'} chunk={args.chunk}")
    lines.append(f"duration={dur:.1f}s bytes={total} avg={total/1024/dur:.1f} KB/s")
    lines.append(f"conns={len(conns)} reads={len(reads)} gaps>=1s={len(gaps)} errors={len(errs)}")
    for c in conns[:10]:
        lines.append(
            f"  conn @{c['t']:6.2f}s tcp={c['tcp_ms']:.0f}ms tls={c['tls_ms']:.0f}ms "
            f"status={c['status']} bytes={c['bytes']}"
        )
    if len(conns) > 10:
        tcp = sorted(c["tcp_ms"] for c in conns)
        tls = sorted(c["tls_ms"] for c in conns)
        lines.append(
            f"  conn 中位數 tcp={tcp[len(tcp)//2]:.0f}ms tls={tls[len(tls)//2]:.0f}ms "
            f"最大 tcp={tcp[-1]:.0f}ms tls={tls[-1]:.0f}ms"
        )
    for e in errs[:10]:
        lines.append(f"  err {e}")
    for t, g in gaps:
        lines.append(f"  gap {g:5.2f}s  @ {t:7.2f}s")
    if deltas:
        tr = sum(d["retrans"] for d in deltas)
        to = sum(d["timeouts"] for d in deltas)
        lr = sum(d["lost_retrans"] for d in deltas)
        lines.append(f"phone: retrans={tr} timeouts={to} lost_retrans={lr} over {len(deltas)}s")
        hot = [d for d in deltas if d["retrans"] or d["timeouts"] or d["lost_retrans"]]
        for d in hot[-20:]:
            lines.append(
                f"  {d['t']:.0f} retrans={d['retrans']} timeouts={d['timeouts']} "
                f"lost={d['lost_retrans']} fast={d.get('TCPFastRetrans',0)} "
                f"spurious={d.get('TCPSpuriousRTOs',0)}"
            )
    else:
        lines.append("phone: 取樣為空（adb 取不到 /proc/net/snmp）")

    summary = "\n".join(lines)
    (outdir / "summary.txt").write_text(summary, encoding="utf-8")
    print(summary)
    print(f"\n輸出：{outdir}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
