#!/usr/bin/env python3
"""Local TCP bulk-response and UDP echo endpoints for the Android emulator TUN test."""
import socket
import threading
import time

TCP_PORT = 18888
UDP_PORT = 18889
TCP_REQUEST = b"BULK"
FIN_REQUEST = b"FIN"
FIN_RESPONSE = b"FIN_OK"
PAYLOAD = bytes((i % 251 for i in range(256 * 1024)))


def read_exact(conn, size):
    data = bytearray()
    while len(data) < size:
        chunk = conn.recv(size - len(data))
        if not chunk:
            return None
        data.extend(chunk)
    return bytes(data)


def tcp_worker(conn):
    try:
        # One known-good host port carries two distinct acceptance protocols.
        # BULK starts the large response immediately; FIN waits for client EOF.
        conn.settimeout(90)
        conn.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
        first = conn.recv(1)
        if first == b"B":
            request = first + (read_exact(conn, len(TCP_REQUEST) - 1) or b"")
            if request != TCP_REQUEST:
                return
            for offset in range(0, len(PAYLOAD), 1024):
                conn.sendall(PAYLOAD[offset:offset + 1024])
                time.sleep(0.001)
            conn.shutdown(socket.SHUT_WR)
        elif first == b"F":
            request = first + (read_exact(conn, len(FIN_REQUEST) - 1) or b"")
            if request != FIN_REQUEST:
                return
            while conn.recv(4096):
                pass
            conn.sendall(FIN_RESPONSE)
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
    exchanges = 0
    try:
        # Keep the fixture alive longer than the VPN engine's 65-second TCP idle expiry;
        # the Android client enforces its own 15-second response deadline.
        conn.settimeout(90)
        print(f"SOAK_SERVER_ACCEPT peer={conn.getpeername()}", flush=True)
        while True:
            data = bytearray()
            while len(data) < 4:
                chunk = conn.recv(4 - len(data))
                if not chunk:
                    print(f"SOAK_SERVER_EOF exchanges={exchanges}", flush=True)
                    return
                data.extend(chunk)
            if bytes(data) != b"PING":
                print(f"SOAK_SERVER_BAD_REQUEST data={bytes(data)!r}", flush=True)
                break
            exchanges += 1
            print(f"SOAK_SERVER_PING count={exchanges}", flush=True)
            conn.sendall(b"PONG")
            print(f"SOAK_SERVER_PONG count={exchanges}", flush=True)
    except OSError as error:
        print(f"SOAK_SERVER_ERROR type={type(error).__name__} message={error} exchanges={exchanges}", flush=True)
    finally:
        print(f"SOAK_SERVER_CLOSE exchanges={exchanges}", flush=True)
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
