#!/usr/bin/env python3
"""Loopback-only HTTP/SOCKS5 fixture; JSONL evidence contains no payloads or headers."""

import argparse
import ipaddress
import json
from pathlib import Path
import re
import select
import signal
import socket
import socketserver
import threading
import time
from urllib.parse import urlsplit


ROOT = Path(__file__).resolve().parents[1]
TIMEOUT = 30
MAX_HEADERS = 65536


def host_port(host, port):
    if not host or not 1 <= port <= 65535:
        raise ValueError("invalid destination")
    try:
        ipaddress.ip_address(host)
    except ValueError:
        if len(host) > 253 or not re.fullmatch(r"[A-Za-z0-9.-]+", host):
            raise ValueError("invalid hostname") from None
    return host, port


def receive(sock, length):
    data = bytearray()
    while len(data) < length:
        part = sock.recv(length - len(data))
        if not part:
            raise ConnectionError("peer closed")
        data.extend(part)
    return bytes(data)


class Proxy(socketserver.ThreadingTCPServer):
    allow_reuse_address = True
    daemon_threads = True
    block_on_close = False

    def __init__(self, port, mode, deny, output):
        self.mode, self.deny = mode, deny
        self.stopping = threading.Event()
        self.lock = threading.Lock()
        self.sockets = set()
        self.output = output.open("a", encoding="utf-8")
        super().__init__(("127.0.0.1", port), Handler)
        self.timeout = 0.5

    def register(self, sock):
        with self.lock:
            if self.stopping.is_set():
                sock.close()
                raise ConnectionError("proxy stopping")
            self.sockets.add(sock)

    def record(self, method, host, port, status, started):
        row = {"method": method, "host": host, "port": port, "status": status,
               "durationMs": round((time.monotonic() - started) * 1000)}
        with self.lock:
            self.output.write(json.dumps(row) + "\n")
            self.output.flush()

    def finish(self):
        self.stopping.set()
        with self.lock:
            for sock in tuple(self.sockets):
                try:
                    sock.shutdown(socket.SHUT_RDWR)
                except OSError:
                    pass
                sock.close()
        self.server_close()
        # Handlers wake on the closed sockets and finish their evidence rows.
        deadline = time.monotonic() + 2
        while time.monotonic() < deadline:
            with self.lock:
                if not self.sockets:
                    return
            time.sleep(0.02)
        # Process exit closes the flushed evidence file after any finishing daemon handlers.


class Handler(socketserver.BaseRequestHandler):
    def handle(self):
        self.started = time.monotonic()
        self.method, self.host, self.port, self.status = "UNKNOWN", "", 0, "rejected"
        self.upstream = None
        try:
            self.server.register(self.request)
            self.request.settimeout(TIMEOUT)
            if self.server.mode == "http":
                self.http()
            else:
                self.socks()
        except (OSError, ValueError, UnicodeError):
            if self.status not in ("denied", "rejected"):
                self.status = "connection-failed"
        finally:
            if self.upstream is not None:
                self.upstream.close()
            self.server.record(self.method, self.host, self.port, self.status, self.started)
            with self.server.lock:
                self.server.sockets.discard(self.request)
                self.server.sockets.discard(self.upstream)

    def connect(self):
        self.status = "connecting"
        self.upstream = socket.create_connection((self.host, self.port), timeout=10)
        self.upstream.settimeout(TIMEOUT)
        self.server.register(self.upstream)

    def http(self):
        data = bytearray()
        while b"\r\n\r\n" not in data:
            if len(data) >= MAX_HEADERS:
                raise ValueError("headers too large")
            part = self.request.recv(min(4096, MAX_HEADERS - len(data)))
            if not part:
                return
            data.extend(part)
        header, payload = bytes(data).split(b"\r\n\r\n", 1)
        lines = header.split(b"\r\n")
        method, target, version = lines[0].decode("ascii").split(" ")
        if not re.fullmatch(r"[A-Z]{1,32}", method) or version not in ("HTTP/1.0", "HTTP/1.1"):
            raise ValueError("invalid HTTP request")
        self.method = method
        destination = urlsplit("//" + target) if method == "CONNECT" else urlsplit(target)
        if destination.username or destination.password or destination.fragment:
            raise ValueError("invalid destination")
        if method != "CONNECT" and destination.scheme != "http":
            raise ValueError("plain proxy requires HTTP URL")
        self.host, self.port = host_port(destination.hostname, destination.port or (443 if method == "CONNECT" else 80))
        if self.server.deny:
            self.status = "denied"
            self.request.sendall(b"HTTP/1.1 503 Service Unavailable\r\nContent-Length: 0\r\nConnection: close\r\n\r\n")
            return
        try:
            self.connect()
        except OSError:
            self.status = "connection-failed"
            self.request.sendall(b"HTTP/1.1 502 Bad Gateway\r\nContent-Length: 0\r\nConnection: close\r\n\r\n")
            return
        if method == "CONNECT":
            self.request.sendall(b"HTTP/1.1 200 Connection Established\r\n\r\n")
            self.status = 200
        else:
            path = destination.path or "/"
            if destination.query:
                path += "?" + destination.query
            forwarded = [f"{method} {path} {version}".encode("ascii")]
            # Proxy credentials are never forwarded to the destination.
            for line in lines[1:]:
                if line.split(b":", 1)[0].lower() not in (b"proxy-authorization", b"proxy-connection", b"connection"):
                    forwarded.append(line)
            forwarded.append(b"Connection: close")
            self.upstream.sendall(b"\r\n".join(forwarded) + b"\r\n\r\n")
        if payload:
            self.upstream.sendall(payload)
        if method != "CONNECT":
            self.status = "forwarded"
        self.relay()

    def socks(self):
        self.method = "SOCKS_CONNECT"
        version, count = receive(self.request, 2)
        if version != 5 or count == 0:
            raise ValueError("invalid SOCKS greeting")
        if 0 not in receive(self.request, count):
            self.request.sendall(b"\x05\xff")
            return
        self.request.sendall(b"\x05\x00")
        version, command, reserved, address_type = receive(self.request, 4)
        if version != 5 or command != 1 or reserved != 0:
            self.request.sendall(b"\x05\x07\x00\x01" + b"\x00" * 6)
            return
        if address_type == 1:
            host = socket.inet_ntop(socket.AF_INET, receive(self.request, 4))
        elif address_type == 4:
            host = socket.inet_ntop(socket.AF_INET6, receive(self.request, 16))
        elif address_type == 3:
            host = receive(self.request, receive(self.request, 1)[0]).decode("ascii")
        else:
            self.request.sendall(b"\x05\x08\x00\x01" + b"\x00" * 6)
            return
        self.host, self.port = host_port(host, int.from_bytes(receive(self.request, 2), "big"))
        if self.server.deny:
            self.status = "denied"
            self.request.sendall(b"\x05\x05\x00\x01" + b"\x00" * 6)
            return
        try:
            self.connect()
        except OSError:
            self.status = "connection-failed"
            self.request.sendall(b"\x05\x05\x00\x01" + b"\x00" * 6)
            return
        self.request.sendall(b"\x05\x00\x00\x01" + b"\x00" * 6)
        self.status = 0
        self.relay()

    def relay(self):
        peers = {self.request: self.upstream, self.upstream: self.request}
        last_activity = time.monotonic()
        response_prefix = bytearray()
        while peers and not self.server.stopping.is_set():
            if time.monotonic() - last_activity >= TIMEOUT:
                self.status = "idle-timeout"
                return
            readable, _, _ = select.select(list(peers), [], [], 0.5)
            for source in readable:
                data = source.recv(65536)
                target = peers[source]
                if not data:
                    target.shutdown(socket.SHUT_WR)
                    del peers[source]
                    continue
                if self.server.mode == "http" and self.method != "CONNECT" and source is self.upstream and self.status == "forwarded":
                    response_prefix.extend(data[:128 - len(response_prefix)])
                    if b"\r\n" in response_prefix:
                        match = re.match(rb"HTTP/1\.[01] ([0-9]{3}) ", response_prefix)
                        self.status = int(match[1]) if match else "invalid-response"
                        response_prefix.clear()
                target.sendall(data)
                last_activity = time.monotonic()


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--port", type=int, required=True)
    parser.add_argument("--mode", choices=("http", "socks"), required=True)
    parser.add_argument("--deny", action="store_true", help="reject every connection without contacting the destination")
    parser.add_argument("--output", type=Path, required=True, help="append JSONL evidence to a file under repository build/")
    parser.add_argument("--seconds", type=int, default=600, help="bounded lifetime, 1..3600 seconds (default 600)")
    args = parser.parse_args()
    output = args.output.resolve()
    if not output.is_relative_to((ROOT / "build").resolve()) or output == (ROOT / "build").resolve():
        parser.error("--output must be a file under repository build/")
    if not 1 <= args.port <= 65535 or not 1 <= args.seconds <= 3600:
        parser.error("port must be 1..65535 and seconds must be 1..3600")
    output.parent.mkdir(parents=True, exist_ok=True)
    proxy = Proxy(args.port, args.mode, args.deny, output)
    def stop(_signal, _frame):
        proxy.stopping.set()
    signal.signal(signal.SIGINT, stop)
    signal.signal(signal.SIGTERM, stop)
    deadline = time.monotonic() + args.seconds
    print(f"READY {args.mode} 127.0.0.1:{args.port}", flush=True)
    try:
        while not proxy.stopping.is_set() and time.monotonic() < deadline:
            proxy.handle_request()
    finally:
        proxy.finish()


if __name__ == "__main__":
    main()
