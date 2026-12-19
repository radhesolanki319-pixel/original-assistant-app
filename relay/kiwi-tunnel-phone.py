#!/usr/bin/env python3
# Apna tunnel client (Termux): relay se bahar judta hai,
# Muse aaye toh andar sshd (8022) se jod deta hai.
import os, socket, ssl, threading, time
import base64, os, socket, struct

class WS:
    def __init__(self, sock, host, path, token):
        self.s = sock
        self.buf = b""
        self.inbuf = b""
        key = base64.b64encode(os.urandom(16)).decode()
        sock.sendall(("GET %s HTTP/1.1\r\nHost: %s\r\nUpgrade: websocket\r\n"
                      "Connection: Upgrade\r\nSec-WebSocket-Key: %s\r\n"
                      "Sec-WebSocket-Version: 13\r\n"
                      "Authorization: Bearer %s\r\n\r\n"
                      % (path, host, key, token)).encode())
        buf = b""
        while b"\r\n\r\n" not in buf:
            d = sock.recv(4096)
            if not d: raise OSError("relay band")
            buf += d
            if len(buf) > 16384:
                raise OSError("relay header bahut lamba")
        head, self.buf = buf.split(b"\r\n\r\n", 1)
        if b" 101 " not in head.split(b"\r\n")[0]:
            raise OSError("relay mana: " + head.split(b"\r\n")[0].decode(errors="ignore"))
    def sendall(self, data):
        mask = os.urandom(4)
        ln = len(data)
        if ln < 126: head = struct.pack("BB", 0x82, 0x80 | ln)
        elif ln < 65536: head = struct.pack("!BBH", 0x82, 0x80 | 126, ln)
        else: head = struct.pack("!BBQ", 0x82, 0x80 | 127, ln)
        masked = bytes(b ^ mask[i % 4] for i, b in enumerate(data))
        self.s.sendall(head + mask + masked)
    def recv(self, n):
        while not self.inbuf:
            while len(self.buf) < 2:
                d = self.s.recv(65536)
                if not d: return b""
                self.buf += d
            op = self.buf[0] & 0x0f
            ln = self.buf[1] & 0x7f
            off = 2
            # Extended header ke beech FIN aaye toh
            # khaali recv par loop 100% CPU spin karta
            # tha, reconnect kabhi nahi chalta tha.
            if ln == 126:
                while len(self.buf) < 4:
                    d = self.s.recv(65536)
                    if not d: return b""
                    self.buf += d
                ln = struct.unpack("!H", self.buf[2:4])[0]; off = 4
            elif ln == 127:
                while len(self.buf) < 10:
                    d = self.s.recv(65536)
                    if not d: return b""
                    self.buf += d
                ln = struct.unpack("!Q", self.buf[2:10])[0]; off = 10
            # Server ki frame cap 262144 hai; usse
            # bada frame nakli/toota hai — bina seema
            # payload jama nahi hoga.
            if ln > 262144: return b""
            while len(self.buf) < off + ln:
                d = self.s.recv(65536)
                if not d: return b""
                self.buf += d
            payload = self.buf[off:off + ln]
            self.buf = self.buf[off + ln:]
            if op == 8: return b""
            if op == 9:
                mask = os.urandom(4)
                self.s.sendall(bytes([0x8a, 0x80 | len(payload)]) + mask +
                    bytes(b ^ mask[i % 4] for i, b in enumerate(payload)))
                continue
            if op in (1, 2, 0): self.inbuf = payload
        out, self.inbuf = self.inbuf[:n], self.inbuf[n:]
        return out
    def shutdown(self, how):
        try: self.s.shutdown(how)
        except OSError: pass
    def close(self):
        try: self.s.close()
        except OSError: pass

HOST = os.environ.get("KIWI_RELAY_HOST", "jenna-relay.onrender.com")
PORT = int(os.environ.get("KIWI_RELAY_PORT", "443"))
TOKEN = open(os.path.expanduser("~/.kiwi-relay-token")).read().strip()

def pipe(a, b):
    try:
        while True:
            d = a.recv(65536)
            if not d: break
            b.sendall(d)
    except OSError:
        pass
    finally:
        for s in (a, b):
            try: s.shutdown(socket.SHUT_RDWR)
            except OSError: pass

def one():
    raw = socket.create_connection((HOST, PORT), timeout=30)
    if PORT == 443:
        raw = ssl.create_default_context().wrap_socket(raw, server_hostname=HOST)
    ws = WS(raw, HOST, "/termux/connect", TOKEN)
    raw.settimeout(None)
    first = ws.recv(65536)
    if not first: raise OSError("khaali")
    sshd = socket.create_connection(("127.0.0.1", 8022), timeout=10)
    sshd.sendall(first)
    threading.Thread(target=pipe, args=(ws, sshd), daemon=True).start()
    pipe(sshd, ws)

def worker():
    while True:
        try: one()
        except Exception:
            time.sleep(5)

for _ in range(4):
    threading.Thread(target=worker, daemon=True).start()
while True:
    time.sleep(3600)
