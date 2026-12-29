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
    peer = None
    request = b""
    try:
        peer = conn.getpeername()
        print(f"HOST_TCP_ACCEPT peer={peer}", flush=True)
        # One known-good host port carries two distinct acceptance protocols.
        # BULK starts the large response immediately; FIN waits for client EOF.
        conn.settimeout(90)
        conn.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
        first = conn.recv(1)
        if first == b"B":
            request = first + (read_exact(conn, len(TCP_REQUEST) - 1) or b"")
            if request != TCP_REQUEST:
                print(f"HOST_TCP_BAD_BULK_REQUEST peer={peer} request={request!r}", flush=True)
                return
            print(f"HOST_TCP_BULK_REQUEST peer={peer} bytes={len(PAYLOAD)}", flush=True)
            sent = 0
            for offset in range(0, len(PAYLOAD), 1024):
                chunk = PAYLOAD[offset:offset + 1024]
                conn.sendall(chunk)
                sent += len(chunk)
                time.sleep(0.001)
            print(f"HOST_TCP_BULK_SENT peer={peer} bytes={sent}", flush=True)
            conn.shutdown(socket.SHUT_WR)
            print(f"HOST_TCP_BULK_FIN peer={peer}", flush=True)
        elif first == b"F":
            request = first + (read_exact(conn, len(FIN_REQUEST) - 1) or b"")
            if request != FIN_REQUEST:
                return
            while conn.recv(4096):
                pass
            conn.sendall(FIN_RESPONSE)
            conn.shutdown(socket.SHUT_WR)
    except OSError as error:
        print(f"HOST_TCP_ERROR peer={peer} request={request!r} type={type(error).__name__} message={error}", flush=True)
    finally:
        print(f"HOST_TCP_CLOSE peer={peer}", flush=True)
        conn.close()


def tcp_server():
    server = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
    server.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    server.bind(("0.0.0.0", TCP_PORT))
    server.listen(16)
    while True:
        conn, peer = server.accept()
        print(f"HOST_TCP_ACCEPTED peer={peer}", flush=True)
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
        print(f"HOST_UDP_RECEIVED peer={address} bytes={len(data)} payload={data!r}", flush=True)
        server.sendto(data, address)
        print(f"HOST_UDP_REPLIED peer={address} bytes={len(data)}", flush=True)


threading.Thread(target=tcp_server, daemon=True).start()
threading.Thread(target=tcp_soak_server, daemon=True).start()
udp_server()
