#!/usr/bin/env python3
"""Local TCP bulk-response and UDP echo endpoints for the Android emulator TUN test."""
import socket
import threading
import time

TCP_PORT = 18888
UDP_PORT = 18889
PAYLOAD = bytes((i % 251 for i in range(256 * 1024)))


def tcp_worker(conn):
    try:
        # Allow the complete 256 KiB live probe to drain even on a loaded emulator.
        # The Android client has a separate 45-second read deadline and exact-byte assertion.
        conn.settimeout(90)
        conn.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
        while conn.recv(4096):
            pass
        # Deliberately pace small writes so packets continue arriving after the
        # injected middle-stream loss and the receiver can emit 3+ duplicate ACKs.
        for offset in range(0, len(PAYLOAD), 1024):
            conn.sendall(PAYLOAD[offset:offset + 1024])
            time.sleep(0.001)
        conn.shutdown(socket.SHUT_WR)
    except OSError:
        pass
    finally:
        conn.close()


def tcp_server():
    server = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
    server.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    server.bind(("0.0.0.0", TCP_PORT))
    server.listen(16)
    while True:
        conn, _ = server.accept()
        threading.Thread(target=tcp_worker, args=(conn,), daemon=True).start()


def tcp_soak_worker(conn):
    """Keep one real TCP flow open for the Android VPN endurance probe."""
    try:
        # Keep the fixture alive longer than the VPN engine's 65-second TCP idle expiry;
        # the Android client enforces its own 15-second response deadline.
        conn.settimeout(90)
        while True:
            data = bytearray()
            while len(data) < 4:
                chunk = conn.recv(4 - len(data))
                if not chunk:
                    return
                data.extend(chunk)
            if bytes(data) != b"PING":
                break
            conn.sendall(b"PONG")
    except OSError:
        pass
    finally:
        conn.close()


def tcp_soak_server():
    server = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
    server.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    server.bind(("0.0.0.0", 18890))
    server.listen(8)
    while True:
        conn, _ = server.accept()
        threading.Thread(target=tcp_soak_worker, args=(conn,), daemon=True).start()


def udp_server():
    server = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    server.bind(("0.0.0.0", UDP_PORT))
    while True:
        data, address = server.recvfrom(2048)
        server.sendto(data, address)


threading.Thread(target=tcp_server, daemon=True).start()
threading.Thread(target=tcp_soak_server, daemon=True).start()
udp_server()
