#!/usr/bin/env python3
"""
Zero-dependency Python 3 CLI benchmark for Oronix W7 Cast Probe WebSocket stream.
Measures FPS, per-second soak stability, SPS/PPS & keyframe arrival, encode latency,
inter-frame jitter, ping/pong RTT, bitrate, and idle 0-FPS invariance over adb forward.
"""
import argparse
import base64
import hashlib
import json
import os
import select
import socket
import struct
import sys
import threading
import time
import urllib.parse

WS_MAGIC = b"258EAFA5-E914-47DA-95CA-C5AB0DC85B11"
TYPE_CONFIG = 0x01
TYPE_KEY = 0x02
TYPE_DELTA = 0x03
HDR_FMT = ">BQQQ"
HDR_LEN = 25


def percentile(vals, p):
    if not vals:
        return 0.0
    s = sorted(vals)
    idx = min(len(s) - 1, max(0, int(round((p / 100.0) * (len(s) - 1)))))
    return float(s[idx])


def has_annexb_param_set(data, codec):
    i = 0
    n = len(data)
    while i + 4 < n:
        if data[i] == 0 and data[i + 1] == 0:
            if data[i + 2] == 1:
                off = i + 3
            elif data[i + 2] == 0 and data[i + 3] == 1:
                off = i + 4
            else:
                i += 1
                continue
            if off < n:
                b = data[off]
                if codec == "hevc":
                    nt = (b >> 1) & 0x3F
                    if nt in (32, 33, 34):
                        return True
                else:
                    if (b & 0x1F) in (7, 8):
                        return True
            i = off
        else:
            i += 1
    return False


class MiniWsClient:
    def __init__(self, host, port, path):
        self.sock = socket.create_connection((host, port), timeout=5.0)
        self.sock.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
        self.buf = bytearray()
        key = base64.b64encode(os.urandom(16)).decode("ascii")
        expected = base64.b64encode(hashlib.sha1(key.encode("ascii") + WS_MAGIC).digest()).decode("ascii")
        req = (
            f"GET {path} HTTP/1.1\r\n"
            f"Host: {host}:{port}\r\n"
            f"Upgrade: websocket\r\n"
            f"Connection: Upgrade\r\n"
            f"Sec-WebSocket-Key: {key}\r\n"
            f"Sec-WebSocket-Version: 13\r\n\r\n"
        )
        self.sock.sendall(req.encode("ascii"))
        while b"\r\n\r\n" not in self.buf:
            chunk = self.sock.recv(4096)
            if not chunk:
                raise RuntimeError("Connection closed during WebSocket handshake")
            self.buf.extend(chunk)
        hdr_end = self.buf.index(b"\r\n\r\n")
        hdr_text = bytes(self.buf[:hdr_end]).decode("iso-8859-1")
        del self.buf[: hdr_end + 4]
        lines = hdr_text.split("\r\n")
        if not lines or "101" not in lines[0]:
            raise RuntimeError(f"WebSocket upgrade failed: {lines[0] if lines else 'empty'}")
        hdrs = {}
        for ln in lines[1:]:
            if ":" in ln:
                k, v = ln.split(":", 1)
                hdrs[k.strip().lower()] = v.strip()
        if hdrs.get("sec-websocket-accept") != expected:
            raise RuntimeError("Invalid Sec-WebSocket-Accept")

    def close(self):
        try:
            self.send_frame(0x8, b"")
        except OSError:
            pass
        try:
            self.sock.close()
        except OSError:
            pass

    def send_frame(self, opcode, payload):
        mask = os.urandom(4)
        n = len(payload)
        hdr = bytearray([0x80 | (opcode & 0x0F)])
        if n < 126:
            hdr.append(0x80 | n)
        elif n <= 65535:
            hdr.append(0x80 | 126)
            hdr.extend(struct.pack("!H", n))
        else:
            hdr.append(0x80 | 127)
            hdr.extend(struct.pack("!Q", n))
        hdr.extend(mask)
        masked = bytes(payload[i] ^ mask[i & 3] for i in range(n))
        self.sock.sendall(bytes(hdr) + masked)

    def send_json(self, obj):
        self.send_frame(0x1, json.dumps(obj, separators=(",", ":")).encode("utf-8"))

    def _fill(self, need, timeout):
        deadline = time.monotonic() + timeout
        while len(self.buf) < need:
            rem = deadline - time.monotonic()
            if rem <= 0:
                return False
            r, _, _ = select.select([self.sock], [], [], rem)
            if not r:
                return False
            chunk = self.sock.recv(65536)
            if not chunk:
                raise EOFError("WebSocket closed by peer")
            self.buf.extend(chunk)
        return True

    def recv_frame(self, timeout):
        if not self._fill(2, timeout):
            return None
        b0, b1 = self.buf[0], self.buf[1]
        opcode = b0 & 0x0F
        masked = (b1 & 0x80) != 0
        plen = b1 & 0x7F
        pos = 2
        if plen == 126:
            if not self._fill(pos + 2, timeout):
                return None
            plen = struct.unpack("!H", self.buf[pos : pos + 2])[0]
            pos += 2
        elif plen == 127:
            if not self._fill(pos + 8, timeout):
                return None
            plen = struct.unpack("!Q", self.buf[pos : pos + 8])[0]
            pos += 8
        mask = None
        if masked:
            if not self._fill(pos + 4, timeout):
                return None
            mask = bytes(self.buf[pos : pos + 4])
            pos += 4
        if not self._fill(pos + plen, max(timeout, 2.0)):
            return None
        payload = bytes(self.buf[pos : pos + plen])
        del self.buf[: pos + plen]
        if mask:
            payload = bytes(payload[i] ^ mask[i & 3] for i in range(len(payload)))
        if opcode == 0x9:
            self.send_frame(0xA, payload)
            return self.recv_frame(timeout)
        return opcode, payload


def parse_target(args):
    if args.url:
        u = urllib.parse.urlparse(args.url)
        host = u.hostname or "127.0.0.1"
        port = u.port or (443 if u.scheme in ("wss", "https") else 80)
        q = urllib.parse.parse_qs(u.query)
        tok = args.token or (q.get("token", [""])[0])
        path = "/ws" + (f"?token={urllib.parse.quote(tok)}" if tok else "")
        return host, port, path
    if not args.token:
        raise SystemExit("ERROR: --token or --url with token is required")
    return args.host, args.port, f"/ws?token={urllib.parse.quote(args.token)}"


def run_benchmark(host, port, path, duration, idle_check, ping_interval):
    ws = MiniWsClient(host, port, path)
    hello = None
    sps_seen = False
    key_count = 0
    delta_count = 0
    config_count = 0
    total_bytes = 0
    dropped_seq = 0
    last_seq = None
    first_key_ms = None
    enc_lats_ms = []
    inter_frame_ms = []
    rtts_ms = []
    server_stats = []
    sec_buckets = {}

    t0 = time.monotonic()
    last_frame_t = None
    last_ping_t = 0.0
    pending_pings = {}
    ping_id = 0

    try:
        while True:
            now = time.monotonic()
            elapsed = now - t0
            if elapsed >= duration:
                break
            if ping_interval > 0 and now - last_ping_t >= ping_interval:
                ping_id += 1
                pending_pings[ping_id] = now
                ws.send_json({"type": "ping", "t": ping_id})
                last_ping_t = now
            rem = min(0.05, max(0.001, duration - elapsed))
            try:
                frm = ws.recv_frame(rem)
            except EOFError:
                break
            if frm is None:
                continue
            opcode, payload = frm
            rx_t = time.monotonic()
            if opcode == 0x8:
                break
            if opcode == 0x1:
                msg = json.loads(payload.decode("utf-8"))
                mtype = msg.get("type")
                if mtype == "hello":
                    hello = msg
                elif mtype == "stats":
                    server_stats.append(msg)
                elif mtype == "pong":
                    tid = msg.get("t")
                    if tid in pending_pings:
                        rtts_ms.append((rx_t - pending_pings.pop(tid)) * 1000.0)
            elif opcode == 0x2 and len(payload) >= HDR_LEN:
                ftype, seq, pts_us, enc_done_us = struct.unpack(HDR_FMT, payload[:HDR_LEN])
                nal = payload[HDR_LEN:]
                codec = (hello or {}).get("codec", "avc")
                if ftype == TYPE_CONFIG:
                    config_count += 1
                    if len(nal) > 0:
                        sps_seen = True
                elif ftype in (TYPE_KEY, TYPE_DELTA):
                    total_bytes += len(nal)
                    if ftype == TYPE_KEY:
                        key_count += 1
                        if first_key_ms is None:
                            first_key_ms = (rx_t - t0) * 1000.0
                        if not sps_seen and has_annexb_param_set(nal, codec):
                            sps_seen = True
                    else:
                        delta_count += 1
                    if last_seq is not None and seq > last_seq + 1:
                        dropped_seq += seq - last_seq - 1
                    last_seq = seq
                    lat_ms = (enc_done_us - pts_us) / 1000.0
                    if 0.0 <= lat_ms < 5000.0:
                        enc_lats_ms.append(lat_ms)
                    if last_frame_t is not None:
                        inter_frame_ms.append((rx_t - last_frame_t) * 1000.0)
                    last_frame_t = rx_t
                    bsec = int(rx_t - t0)
                    sec_buckets[bsec] = sec_buckets.get(bsec, 0) + 1

        idle_frames = None
        if idle_check > 0:
            idle_frames = 0
            it0 = time.monotonic()
            while True:
                rem = idle_check - (time.monotonic() - it0)
                if rem <= 0:
                    break
                try:
                    frm = ws.recv_frame(min(0.1, rem))
                except EOFError:
                    break
                if frm and frm[0] == 0x2 and len(frm[1]) >= HDR_LEN:
                    ftype = frm[1][0]
                    if ftype in (TYPE_KEY, TYPE_DELTA):
                        idle_frames += 1
    finally:
        ws.close()

    actual_dur = max(1e-6, min(duration, time.monotonic() - t0))
    total_frames = key_count + delta_count
    avg_fps = total_frames / actual_dur
    full_secs = [sec_buckets.get(s, 0) for s in range(max(0, int(duration)))]
    jitter_vals = []
    if len(inter_frame_ms) >= 2:
        med_dt = percentile(inter_frame_ms, 50)
        jitter_vals = [abs(x - med_dt) for x in inter_frame_ms]

    return {
        "hello": hello,
        "duration_s": round(actual_dur, 3),
        "sps_pps_ok": sps_seen,
        "config_packets": config_count,
        "keyframes": key_count,
        "delta_frames": delta_count,
        "total_frames": total_frames,
        "dropped_seq": dropped_seq,
        "first_keyframe_ms": round(first_key_ms, 2) if first_key_ms is not None else None,
        "avg_fps": round(avg_fps, 2),
        "min_1s_fps": min(full_secs) if full_secs else 0,
        "max_1s_fps": max(full_secs) if full_secs else 0,
        "bitrate_kbps": round((total_bytes * 8.0 / 1000.0) / actual_dur, 1),
        "enc_latency_ms": {
            "min": round(min(enc_lats_ms), 2) if enc_lats_ms else 0.0,
            "p50": round(percentile(enc_lats_ms, 50), 2),
            "p95": round(percentile(enc_lats_ms, 95), 2),
            "max": round(max(enc_lats_ms), 2) if enc_lats_ms else 0.0,
        },
        "jitter_ms": {
            "p50": round(percentile(jitter_vals, 50), 2),
            "p95": round(percentile(jitter_vals, 95), 2),
            "max": round(max(jitter_vals), 2) if jitter_vals else 0.0,
        },
        "rtt_ms": {
            "min": round(min(rtts_ms), 2) if rtts_ms else 0.0,
            "avg": round(sum(rtts_ms) / len(rtts_ms), 2) if rtts_ms else 0.0,
            "p95": round(percentile(rtts_ms, 95), 2),
            "max": round(max(rtts_ms), 2) if rtts_ms else 0.0,
        },
        "idle_check_s": idle_check,
        "idle_frames": idle_frames,
        "idle_zero_fps_ok": (idle_frames == 0) if idle_frames is not None else None,
        "server_stats_count": len(server_stats),
    }


def format_markdown(res):
    h = res.get("hello") or {}
    lines = [
        "### Oronix W7 Cast Probe Benchmark",
        "",
        "| Metric | Value |",
        "| :--- | :--- |",
        f"| Stream | win#{h.get('winId', '?')} {h.get('codec', '?')} {h.get('width', '?')}x{h.get('height', '?')}@{h.get('fps', '?')} |",
        f"| Duration | {res['duration_s']} s |",
        f"| SPS/PPS + Keyframe | sps_pps={res['sps_pps_ok']}, keyframes={res['keyframes']}, first_key={res['first_keyframe_ms']} ms |",
        f"| Frames / FPS | {res['total_frames']} frames ({res['avg_fps']} avg, 1s min={res['min_1s_fps']}, max={res['max_1s_fps']}, dropped={res['dropped_seq']}) |",
        f"| Bitrate | {res['bitrate_kbps']} kbps |",
        f"| Encode Latency (ms) | min={res['enc_latency_ms']['min']} p50={res['enc_latency_ms']['p50']} p95={res['enc_latency_ms']['p95']} max={res['enc_latency_ms']['max']} |",
        f"| Arrival Jitter (ms) | p50={res['jitter_ms']['p50']} p95={res['jitter_ms']['p95']} max={res['jitter_ms']['max']} |",
        f"| WS RTT (ms) | min={res['rtt_ms']['min']} avg={res['rtt_ms']['avg']} p95={res['rtt_ms']['p95']} max={res['rtt_ms']['max']} |",
    ]
    if res["idle_frames"] is not None:
        lines.append(f"| Idle 0-FPS Check ({res['idle_check_s']}s) | frames={res['idle_frames']} (pass={res['idle_zero_fps_ok']}) |")
    return "\n".join(lines)


def _send_server_ws(conn, opcode, payload):
    n = len(payload)
    hdr = bytearray([0x80 | (opcode & 0x0F)])
    if n < 126:
        hdr.append(n)
    elif n <= 65535:
        hdr.append(126)
        hdr.extend(struct.pack("!H", n))
    else:
        hdr.append(127)
        hdr.extend(struct.pack("!Q", n))
    conn.sendall(bytes(hdr) + payload)


def _run_self_test():
    token = "deadbeef0123456789abcdef01234567"
    srv = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
    srv.bind(("127.0.0.1", 0))
    srv.listen(2)
    port = srv.getsockname()[1]

    def server_worker():
        conn, _ = srv.accept()
        try:
            raw = b""
            while b"\r\n\r\n" not in raw:
                raw += conn.recv(4096)
            hdrs = {}
            for ln in raw.decode("iso-8859-1").split("\r\n")[1:]:
                if ":" in ln:
                    k, v = ln.split(":", 1)
                    hdrs[k.strip().lower()] = v.strip()
            acc = base64.b64encode(hashlib.sha1(hdrs["sec-websocket-key"].encode("ascii") + WS_MAGIC).digest()).decode("ascii")
            conn.sendall(
                f"HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Accept: {acc}\r\n\r\n".encode("ascii")
            )
            _send_server_ws(conn, 0x1, json.dumps({"type": "hello", "codec": "avc", "width": 1920, "height": 1080, "fps": 60, "winId": 1}).encode())
            sps = b"\x00\x00\x00\x01\x67\x64\x00\x2a"
            _send_server_ws(conn, 0x2, struct.pack(HDR_FMT, TYPE_CONFIG, 0, 0, 1000) + sps)
            for i in range(1, 16):
                pts = i * 16667
                done = pts + 5200
                ft = TYPE_KEY if i == 1 else TYPE_DELTA
                _send_server_ws(conn, 0x2, struct.pack(HDR_FMT, ft, i, pts, done) + (b"\x00\x00\x00\x01\x65" + b"\xaa" * 200))
                time.sleep(0.015)
                # Reply to any pending ping frame from client
                r, _, _ = select.select([conn], [], [], 0.0)
                if r:
                    data = conn.recv(4096)
                    if len(data) >= 6 and (data[0] & 0x0F) == 0x1:
                        plen = data[1] & 0x7F
                        msk = data[2:6]
                        txt = bytes(data[6 + j] ^ msk[j & 3] for j in range(plen)).decode("utf-8", "ignore")
                        if '"ping"' in txt:
                            msg = json.loads(txt)
                            _send_server_ws(conn, 0x1, json.dumps({"type": "pong", "t": msg["t"], "serverUs": done}).encode())
            # Stay completely silent during idle check!
            time.sleep(0.4)
        finally:
            conn.close()
            srv.close()

    th = threading.Thread(target=server_worker, daemon=True)
    th.start()
    res = run_benchmark("127.0.0.1", port, f"/ws?token={token}", duration=0.35, idle_check=0.2, ping_interval=0.1)
    th.join(timeout=2.0)
    assert res["hello"]["codec"] == "avc", res
    assert res["sps_pps_ok"] is True, res
    assert res["keyframes"] == 1, res
    assert res["total_frames"] == 15, res
    assert res["dropped_seq"] == 0, res
    assert 4.5 <= res["enc_latency_ms"]["p50"] <= 6.0, res
    assert res["idle_zero_fps_ok"] is True, res
    print(format_markdown(res))
    print("\nSELF-TEST PASSED")


def main():
    ap = argparse.ArgumentParser(description="Oronix W7 Cast Probe WebSocket benchmark")
    ap.add_argument("--host", default="127.0.0.1")
    ap.add_argument("--port", type=int, default=18765)
    ap.add_argument("--token", default="")
    ap.add_argument("--url", default="", help="Full http:// or ws:// URL with ?token=...")
    ap.add_argument("--duration", type=float, default=15.0)
    ap.add_argument("--idle-check", type=float, default=0.0, help="Seconds to verify 0-FPS idle silence after active phase")
    ap.add_argument("--ping-interval", type=float, default=1.0)
    ap.add_argument("--json", dest="json_out", default="", help="Write JSON summary to path (or '-' for stdout)")
    ap.add_argument("--self-test", action="store_true", help="Run loopback protocol & metrics self-test")
    args = ap.parse_args()

    if args.self_test:
        _run_self_test()
        return

    host, port, path = parse_target(args)
    res = run_benchmark(host, port, path, args.duration, args.idle_check, args.ping_interval)
    print(format_markdown(res))
    if args.json_out == "-":
        print("\n" + json.dumps(res, indent=2))
    elif args.json_out:
        with open(args.json_out, "w", encoding="utf-8") as f:
            json.dump(res, f, indent=2)
    else:
        print("\n```json\n" + json.dumps(res, indent=2) + "\n```")
    if not res["sps_pps_ok"] or res["keyframes"] < 1 or (res["idle_zero_fps_ok"] is False):
        sys.exit(1)


if __name__ == "__main__":
    main()
