#!/usr/bin/env python3
"""Local TCP bulk-response and UDP echo endpoints for the Android emulator TUN test."""
import socket
import threading

TCP_PORT = 18888
UDP_PORT = 18889
PAYLOAD = bytes((i % 251 for i in range(256 * 1024)))


def tcp_worker(conn):
    try:
        conn.settimeout(10)
        while conn.recv(4096):
            pass
        conn.sendall(PAYLOAD)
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


def udp_server():
    server = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    server.bind(("0.0.0.0", UDP_PORT))
    while True:
        data, address = server.recvfrom(2048)
        server.sendto(data, address)


threading.Thread(target=tcp_server, daemon=True).start()
udp_server()
