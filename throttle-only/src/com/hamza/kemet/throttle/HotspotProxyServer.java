package com.hamza.kemet.throttle;

import android.content.Context;
import android.net.wifi.WifiConfiguration;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.NetworkInterface;
import java.net.ServerSocket;
import java.net.Socket;
import javax.net.ssl.SSLServerSocket;
import javax.net.ssl.SSLSocket;
import java.net.URL;
import java.security.MessageDigest;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.Map;
import java.util.Enumeration;
import java.util.Locale;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Built-in Throttled HTTP (plain + HTTPS CONNECT) & SOCKS5 Proxy Server on port 8899
 * for Hotspot Guard Path (B).
 *
 * Enforces the exact configured Hotspot speed cap (e.g., 200 KB/s) and GB quota
 * (block or throttle to 32 KB/s on quota exhaustion) with real byte accounting.
 * Also supports optional LocalOnlyHotspot creation for in-app hotspot sharing.
 */
public final class HotspotProxyServer {
    public static final int PROXY_PORT = 8899;
    public static final int PROXY_TLS_PORT = 8890;
    private static final int MAX_CLIENTS = 8;
    private static final int MAX_QUEUED_CLIENTS = 8;
    private static final int MAX_HTTP_HEADER_BYTES = 16 * 1024;

    public static volatile boolean isRunning = false;
    public static volatile int activeClients = 0;
    public static volatile String localHotspotSsid = "";
    public static volatile String localHotspotPass = "";

    private final Context ctx;
    private final RuleStore store;
    // Package-private loopback/ephemeral binding seam for the on-device TLS integration test.
    private final Inet4Address bindAddressOverride;
    private final int tlsPortOverride;
    private final TokenBucket sharedBucket;
    private final Set<Socket> openSockets = ConcurrentHashMap.newKeySet();
    // Per-hotspot-client live sessions and byte totals (IP address is the identifier exposed by Android).
    private final ConcurrentHashMap<String, Set<Socket>> clientSocketsByIp = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, AtomicLong> clientBytesByIp = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, TokenBucket> clientBucketsByIp = new ConcurrentHashMap<>();
    private final AtomicInteger clientCount = new AtomicInteger(0);
    private static final int MAX_AUTH_FAILURE_HOSTS = 256;
    private static final int MAX_AUTH_FAILURES = 5;
    private static final long AUTH_FAILURE_WINDOW_MS = 60_000L;
    private static final long AUTH_LOCKOUT_MS = 60_000L;
    private final Map<String, AuthFailureState> authFailures = new ConcurrentHashMap<>();

    private static final class AuthFailureState {
        int failures;
        long windowStartedAt;
        long blockedUntil;
    }
    // A bounded pool prevents unauthenticated LAN clients from creating unbounded threads.
    private final ExecutorService workers = createWorkerPool();

    private static ExecutorService createWorkerPool() {
        ThreadPoolExecutor pool = new ThreadPoolExecutor(
                2, MAX_CLIENTS, 30L, TimeUnit.SECONDS,
                new ArrayBlockingQueue<Runnable>(MAX_QUEUED_CLIENTS),
                new ThreadPoolExecutor.AbortPolicy());
        pool.allowCoreThreadTimeOut(true);
        return pool;
    }

    private ServerSocket serverSocket;
    private SSLServerSocket tlsServerSocket;
    private Thread acceptThread;
    private Thread tlsAcceptThread;
    private WifiManager.LocalOnlyHotspotReservation hotspotReservation;

    public interface LocalHotspotCallback {
        void onStarted(String ssid, String password);
        void onFailed(String reason);
    }

    public HotspotProxyServer(Context ctx, RuleStore store) {
        this(ctx, store, null, PROXY_TLS_PORT);
    }

    HotspotProxyServer(Context ctx, RuleStore store, Inet4Address bindAddress, int tlsPort) {
        this.ctx = ctx.getApplicationContext();
        this.store = store;
        this.bindAddressOverride = bindAddress;
        this.tlsPortOverride = tlsPort;
        this.sharedBucket = new TokenBucket(store.hotspotCapKBps);
    }

    public int getTlsPort() {
        return tlsServerSocket != null && !tlsServerSocket.isClosed()
                ? tlsServerSocket.getLocalPort() : -1;
    }

    public synchronized boolean start() {
        if (isRunning) {
            refreshCap();
            return true;
        }
        Inet4Address hotspotAddress = bindAddressOverride != null
                ? bindAddressOverride : findHotspotAddress();
        if (hotspotAddress == null) {
            DiagLog.log(ctx, "HOTSPOT_PROXY_ERR",
                    "Hotspot interface address not identified; refusing to listen on all interfaces");
            return false;
        }
        try {
            // TLS first and fail closed. Cleartext credentials are opened only
            // when the user explicitly enabled legacy compatibility in settings.
            Exception tlsFailure = null;
            try {
                tlsServerSocket = ProxyTlsIdentity.createServerSocket(ctx, hotspotAddress, tlsPortOverride);
            } catch (Exception tlsError) {
                tlsFailure = tlsError;
                try { if (tlsServerSocket != null) tlsServerSocket.close(); } catch (Exception ignored) {}
                tlsServerSocket = null;
                DiagLog.log(ctx, "HOTSPOT_PROXY_TLS_ERR",
                        "TLS listener unavailable; refusing silent cleartext downgrade: "
                                + tlsError.getClass().getSimpleName());
            }

            if (store.hotspotLegacyCleartextEnabled) {
                try {
                    serverSocket = new ServerSocket();
                    serverSocket.setReuseAddress(true);
                    serverSocket.bind(new InetSocketAddress(hotspotAddress, PROXY_PORT));
                    DiagLog.log(ctx, "HOTSPOT_PROXY_LEGACY",
                            "Explicit legacy cleartext proxy enabled on port " + PROXY_PORT);
                } catch (Exception legacyError) {
                    try { if (serverSocket != null) serverSocket.close(); } catch (Exception ignored) {}
                    serverSocket = null;
                    DiagLog.log(ctx, "HOTSPOT_PROXY_LEGACY_ERR",
                            legacyError.getClass().getSimpleName() + ": " + legacyError.getMessage());
                    if (tlsServerSocket == null) throw legacyError;
                }
            }

            if (tlsServerSocket == null && serverSocket == null) {
                isRunning = false;
                if (tlsFailure != null) throw tlsFailure;
                return false;
            }
            isRunning = true;
            refreshCap();
            if (tlsServerSocket != null) {
                tlsAcceptThread = new Thread(this::acceptTlsLoop, "3arabyHotspotProxyTLS");
                tlsAcceptThread.start();
                DiagLog.log(ctx, "HOTSPOT_PROXY_TLS", "Pinned TLS proxy available on "
                        + hotspotAddress.getHostAddress() + ":" + tlsServerSocket.getLocalPort()
                        + " SHA256=" + ProxyTlsIdentity.fingerprint(ctx));
            }
            if (serverSocket != null) {
                acceptThread = new Thread(this::acceptLoop, "3arabyHotspotProxy");
                acceptThread.start();
            }
            DiagLog.log(ctx, "HOTSPOT_PROXY", "Started authenticated HTTP/SOCKS5 proxy on "
                    + hotspotAddress.getHostAddress()
                    + " tlsPort=" + (tlsServerSocket != null ? PROXY_TLS_PORT : -1)
                    + " legacyPort=" + (serverSocket != null ? PROXY_PORT : -1)
                    + " cap=" + store.hotspotCapKBps + " KB/s");
            return true;
        } catch (Exception t) {
            isRunning = false;
            try { if (serverSocket != null) serverSocket.close(); } catch (Exception ignored) {}
            try { if (tlsServerSocket != null) tlsServerSocket.close(); } catch (Exception ignored) {}
            serverSocket = null;
            tlsServerSocket = null;
            DiagLog.log(ctx, "HOTSPOT_PROXY_ERR", "Bind failed on hotspot interface: " + t.getMessage());
            return false;
        }
    }

    public synchronized void stop() {
        isRunning = false;
        try { if (serverSocket != null) serverSocket.close(); } catch (Exception ignored) {}
        try { if (tlsServerSocket != null) tlsServerSocket.close(); } catch (Exception ignored) {}
        serverSocket = null;
        tlsServerSocket = null;
        for (Socket s : openSockets) {
            try { s.close(); } catch (Exception ignored) {}
        }
        openSockets.clear();
        clientSocketsByIp.clear();
        clientBytesByIp.clear();
        clientBucketsByIp.clear();
        clientCount.set(0);
        activeClients = 0;
        stopLocalHotspot();
        DiagLog.log(ctx, "HOTSPOT_PROXY", "Stopped proxy server");
    }

    public void refreshCap() {
        int cap = effectiveHotspotCapKBps();
        if (cap < 0) {
            // Quota exceeded with BLOCK action -> close active client sockets immediately
            for (Socket s : openSockets) {
                try { s.close(); } catch (Exception ignored) {}
            }
            openSockets.clear();
        } else {
            sharedBucket.setLimitKBps(cap, true);
            int perDeviceCap = normalizePerDeviceCapKBps(store.hotspotPerDeviceCapKBps);
            for (TokenBucket bucket : clientBucketsByIp.values()) {
                bucket.setLimitKBps(perDeviceCap, perDeviceCap > 0 && perDeviceCap < TokenBucket.MIN_THROTTLE_KBPS);
            }
        }
    }

    public boolean isTlsRunning() { return isRunning && tlsServerSocket != null && !tlsServerSocket.isClosed(); }

    public String getTlsFingerprint() {
        try { return ProxyTlsIdentity.fingerprint(ctx); }
        catch (Exception e) { return ""; }
    }

    public long getLiveKBps() {
        return isRunning ? (sharedBucket.getCurrentBytesPerSec() / 1024L) : 0L;
    }

    private void registerClientSocket(String clientIp, Socket socket) {
        clientSocketsByIp.computeIfAbsent(clientIp, key -> ConcurrentHashMap.newKeySet()).add(socket);
        clientBytesByIp.computeIfAbsent(clientIp, key -> new AtomicLong(0L));
        int perDeviceCap = normalizePerDeviceCapKBps(store.hotspotPerDeviceCapKBps);
        if (perDeviceCap > 0) {
            TokenBucket bucket = clientBucketsByIp.computeIfAbsent(
                    clientIp, key -> new TokenBucket(perDeviceCap));
            bucket.setLimitKBps(perDeviceCap, perDeviceCap < TokenBucket.MIN_THROTTLE_KBPS);
        }
        trimInactiveClientState();
    }

    private void trimInactiveClientState() {
        if (clientBytesByIp.size() <= 256) return;
        for (String ip : clientBytesByIp.keySet()) {
            Set<Socket> sockets = clientSocketsByIp.get(ip);
            if (sockets == null || sockets.isEmpty()) {
                clientBytesByIp.remove(ip);
                clientBucketsByIp.remove(ip);
                if (clientBytesByIp.size() <= 256) return;
            }
        }
    }

    public static int normalizePerDeviceCapKBps(int capKBps) {
        return capKBps <= 0 ? 0 : Math.max(16, Math.min(20000, capKBps));
    }

    public static boolean isPerDeviceQuotaExceeded(long clientBytes, int quotaMB) {
        return quotaMB > 0 && clientBytes >= (long) quotaMB * 1024L * 1024L;
    }

    private boolean isClientQuotaExceeded(String clientIp) {
        AtomicLong bytes = clientBytesByIp.get(clientIp);
        return bytes != null && isPerDeviceQuotaExceeded(
                bytes.get(), store.hotspotPerDeviceQuotaMB);
    }

    private void unregisterClientSocket(String clientIp, Socket socket) {
        clientSocketsByIp.computeIfPresent(clientIp, (key, sockets) -> {
            sockets.remove(socket);
            if (sockets.isEmpty()) {
                // Retain bytes/bucket while the proxy runs so a guest cannot
                // reset a per-device quota merely by reconnecting.
                return null;
            }
            return sockets;
        });
    }

    private void recordClientBytes(String clientIp, int bytes) {
        if (clientIp == null || bytes <= 0) return;
        AtomicLong counter = clientBytesByIp.get(clientIp);
        if (counter != null) counter.updateAndGet(current ->
                bytes > Long.MAX_VALUE - current ? Long.MAX_VALUE : current + bytes);
    }

    /** Snapshot of currently connected hotspot client IPs and their session byte totals. */
    public Map<String, Long> getConnectedDevicesSnapshot() {
        Map<String, Long> snapshot = new TreeMap<>();
        for (Map.Entry<String, Set<Socket>> entry : clientSocketsByIp.entrySet()) {
            Set<Socket> sockets = entry.getValue();
            if (sockets == null || sockets.isEmpty()) continue;
            AtomicLong bytes = clientBytesByIp.get(entry.getKey());
            snapshot.put(entry.getKey(), bytes != null ? bytes.get() : 0L);
        }
        return snapshot;
    }

    /** Disconnects all active proxy sessions originating from one hotspot client IP. */
    public boolean disconnectDevice(String clientIp) {
        if (clientIp == null || clientIp.trim().isEmpty()) return false;
        Set<Socket> sockets = clientSocketsByIp.get(clientIp);
        if (sockets == null || sockets.isEmpty()) return false;
        for (Socket socket : sockets) {
            try { socket.close(); } catch (IOException ignored) {}
        }
        return true;
    }

    public static String formatConnectedDeviceLabel(String clientIp, long bytes) {
        String safeIp = clientIp == null || clientIp.trim().isEmpty() ? "unknown" : clientIp.trim();
        return safeIp + " — " + formatClientBytes(Math.max(0L, bytes));
    }

    private static String formatClientBytes(long bytes) {
        if (bytes >= 1024L * 1024L * 1024L) return String.format(Locale.US, "%.2f GB", bytes / (1024.0 * 1024.0 * 1024.0));
        if (bytes >= 1024L * 1024L) return String.format(Locale.US, "%.2f MB", bytes / (1024.0 * 1024.0));
        if (bytes >= 1024L) return String.format(Locale.US, "%.2f KB", bytes / 1024.0);
        return bytes + " B";
    }

    private int effectiveHotspotCapKBps() {
        if (store.isHotspotQuotaExceeded()) {
            if (RuleStore.HOTSPOT_ACTION_BLOCK.equals(store.hotspotQuotaAction)) {
                return -1;
            }
            return TokenBucket.HOTSPOT_THROTTLE_KBPS; // 32 KB/s
        }
        return Math.max(32, store.hotspotCapKBps);
    }

    private void acceptLoop() {
        acceptClients(serverSocket, "HOTSPOT_ACCEPT_ERR");
    }

    private void acceptTlsLoop() {
        acceptClients(tlsServerSocket, "HOTSPOT_TLS_ACCEPT_ERR");
    }

    private void acceptClients(ServerSocket listener, String errorTag) {
        while (isRunning && listener != null && !listener.isClosed()) {
            try {
                Socket client = listener.accept();
                if (!isRunning) {
                    try { client.close(); } catch (Exception ignored) {}
                    break;
                }
                int clients = clientCount.incrementAndGet();
                if (clients > MAX_CLIENTS) {
                    clientCount.decrementAndGet();
                    try { client.close(); } catch (Exception ignored) {}
                    continue;
                }
                activeClients = clients;
                client.setSoTimeout(30_000);
                client.setTcpNoDelay(true);
                openSockets.add(client);
                String clientIp = client.getInetAddress() != null
                        ? client.getInetAddress().getHostAddress() : "unknown";
                registerClientSocket(clientIp, client);
                try {
                    workers.execute(() -> handleClient(client, clientIp));
                } catch (java.util.concurrent.RejectedExecutionException rejected) {
                    openSockets.remove(client);
                    unregisterClientSocket(clientIp, client);
                    activeClients = clientCount.updateAndGet(v -> Math.max(0, v - 1));
                    try { client.close(); } catch (Exception ignored) {}
                }
            } catch (IOException e) {
                if (!isRunning || listener.isClosed()) break;
                DiagLog.log(ctx, errorTag, e.getClass().getSimpleName() + ": " + e.getMessage());
            } catch (Exception t) {
                DiagLog.log(ctx, errorTag, t.getClass().getSimpleName() + ": " + t.getMessage());
            }
        }
    }

    private void handleClient(Socket client, String clientIp) {
        try {
            if (client instanceof SSLSocket) ((SSLSocket) client).startHandshake();
            int cap = effectiveHotspotCapKBps();
            if (cap < 0 || isClientQuotaExceeded(clientIp)) {
                sendHttpError(client.getOutputStream(), "403 Forbidden", "Hotspot quota exceeded");
                return;
            }
            sharedBucket.setLimitKBps(cap, true);

            BufferedInputStream in = new BufferedInputStream(client.getInputStream(), 8192);
            OutputStream out = client.getOutputStream();
            in.mark(4);
            int first = in.read();
            if (first < 0) return;
            in.reset();

            if (isAuthRateLimited(client)) {
                if (first == 0x05) {
                    out.write(new byte[] { 0x05, (byte) 0xff });
                    out.flush();
                } else {
                    sendHttpError(out, "429 Too Many Requests", "Proxy authentication temporarily locked");
                }
                return;
            }
            if (first == 0x05) {
                handleSocks5(client, in, out);
            } else {
                handleHttpProxy(client, in, out);
            }
        } catch (Exception t) {
            DiagLog.log(ctx, "HOTSPOT_CLIENT_ERR", t.getClass().getSimpleName() + ": " + t.getMessage());
        } finally {
            openSockets.remove(client);
            unregisterClientSocket(clientIp, client);
            activeClients = clientCount.updateAndGet(v -> Math.max(0, v - 1));
            try { client.close(); } catch (Exception ignored) {}
        }
    }

    /* ==================== SOCKS5 PROTOCOL ==================== */
    private void handleSocks5(Socket client, InputStream in, OutputStream out) throws IOException {
        int ver = in.read();
        int nMethods = in.read();
        if (ver != 5 || nMethods <= 0 || nMethods > 32) return;
        boolean supportsUserPass = false;
        for (int i = 0; i < nMethods; i++) {
            int method = in.read();
            if (method < 0) return;
            if (method == 0x02) supportsUserPass = true;
        }
        // Require RFC 1929 username/password authentication. No anonymous fallback.
        if (!supportsUserPass) {
            out.write(new byte[] { 0x05, (byte) 0xff });
            out.flush();
            return;
        }
        out.write(new byte[] { 0x05, 0x02 });
        out.flush();

        int authVer = in.read();
        int userLen = in.read();
        if (authVer != 1 || userLen <= 0) return;
        byte[] userBytes = readExact(in, userLen);
        int passLen = in.read();
        if (passLen <= 0) return;
        byte[] passBytes = readExact(in, passLen);
        boolean authenticated = verifyProxyCredentials(
                new String(userBytes, StandardCharsets.UTF_8),
                new String(passBytes, StandardCharsets.UTF_8));
        if (authenticated) clearAuthFailures(client);
        else recordAuthFailure(client);
        out.write(new byte[] { 0x01, (byte) (authenticated ? 0x00 : 0x01) });
        out.flush();
        if (!authenticated) return;

        int rVer = in.read();
        int cmd = in.read();
        int rsv = in.read();
        int atyp = in.read();
        if (rVer != 5 || cmd != 1 || rsv < 0) {
            out.write(new byte[] { 0x05, 0x07, 0x00, 0x01, 0, 0, 0, 0, 0, 0 });
            out.flush();
            return;
        }

        String host;
        if (atyp == 1) { // IPv4
            byte[] ip = readExact(in, 4);
            host = (ip[0] & 0xFF) + "." + (ip[1] & 0xFF) + "." + (ip[2] & 0xFF) + "." + (ip[3] & 0xFF);
        } else if (atyp == 3) { // Domain name
            int len = in.read();
            if (len <= 0) return;
            byte[] dom = readExact(in, len);
            host = new String(dom, StandardCharsets.US_ASCII);
        } else if (atyp == 4) { // IPv6
            byte[] ip6 = readExact(in, 16);
            host = InetAddress.getByAddress(ip6).getHostAddress();
        } else {
            return;
        }

        byte[] portBytes = readExact(in, 2);
        int port = ((portBytes[0] & 0xFF) << 8) | (portBytes[1] & 0xFF);

        try (Socket remote = new Socket()) {
            openSockets.add(remote);
            try {
                connectToPublicHost(remote, host, port);
                // Remote relay timeout is disabled after connect; keep idle tunnels alive.
                remote.setTcpNoDelay(true);
                out.write(new byte[] { 0x05, 0x00, 0x00, 0x01, 0, 0, 0, 0, 0, 0 });
                out.flush();
                prepareEstablishedRelay(client, remote);
                relayBidirectional(in, out, remote, client.getInetAddress() != null ? client.getInetAddress().getHostAddress() : "unknown");
            } finally {
                openSockets.remove(remote);
            }
        } catch (IOException e) {
            try {
                out.write(new byte[] { 0x05, 0x04, 0x00, 0x01, 0, 0, 0, 0, 0, 0 });
                out.flush();
            } catch (Exception ignored) {}
        }
    }

    /* ==================== HTTP + HTTPS CONNECT PROTOCOL ==================== */
    private void handleHttpProxy(Socket client, InputStream in, OutputStream out) throws IOException {
        String reqLine = readLineAscii(in);
        if (reqLine == null || reqLine.isEmpty()) return;
        int headerBytes = reqLine.length() + 2;
        if (headerBytes > MAX_HTTP_HEADER_BYTES) {
            sendHttpError(out, "431 Request Header Fields Too Large", "Proxy request headers too large");
            return;
        }
        String[] parts = reqLine.split(" ");
        if (parts.length < 3) return;
        String method = parts[0].trim();
        String target = parts[1].trim();
        String version = parts[2].trim();

        ByteArrayOutputStream headerBuf = new ByteArrayOutputStream();
        String hostHeader = "";
        String proxyAuthorization = "";
        String line;
        boolean headersComplete = false;
        while ((line = readLineAscii(in)) != null) {
            headerBytes += line.length() + 2;
            if (headerBytes > MAX_HTTP_HEADER_BYTES) {
                sendHttpError(out, "431 Request Header Fields Too Large", "Proxy request headers too large");
                return;
            }
            if (line.isEmpty()) {
                headersComplete = true;
                break;
            }
            String low = line.toLowerCase(Locale.US);
            if (low.startsWith("host:")) {
                hostHeader = line.substring(5).trim();
            } else if (low.startsWith("proxy-authorization:")) {
                proxyAuthorization = line.substring("proxy-authorization:".length()).trim();
            } else if (!low.startsWith("proxy-connection:")) {
                headerBuf.write(line.getBytes(StandardCharsets.ISO_8859_1));
                headerBuf.write('\r');
                headerBuf.write('\n');
            }
        }
        if (!headersComplete) {
            sendHttpError(out, "400 Bad Request", "Incomplete proxy request headers");
            return;
        }

        if (!verifyHttpProxyAuthorization(proxyAuthorization)) {
            recordAuthFailure(client);
            sendHttpProxyAuthRequired(out);
            return;
        }
        clearAuthFailures(client);

        if ("CONNECT".equalsIgnoreCase(method)) {
            String host = target;
            int port = 443;
            int colon = target.lastIndexOf(':');
            if (colon > 0) {
                host = target.substring(0, colon);
                try { port = Integer.parseInt(target.substring(colon + 1)); } catch (Exception ignored) {}
            }
            try (Socket remote = new Socket()) {
                openSockets.add(remote);
                try {
                    connectToPublicHost(remote, host, port);
                    // Remote relay timeout is disabled after connect; keep idle tunnels alive.
                    remote.setTcpNoDelay(true);
                    out.write("HTTP/1.1 200 Connection Established\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
                    out.flush();
                    prepareEstablishedRelay(client, remote);
                relayBidirectional(in, out, remote, client.getInetAddress() != null ? client.getInetAddress().getHostAddress() : "unknown");
                } finally {
                    openSockets.remove(remote);
                }
            } catch (IOException e) {
                sendHttpError(out, "502 Bad Gateway", "Connect failed");
            }
            return;
        }

        // Plain HTTP proxy request
        String host;
        int port = 80;
        String path = target;
        if (target.startsWith("http://") || target.startsWith("https://")) {
            URL u = new URL(target);
            host = u.getHost();
            port = u.getPort() > 0 ? u.getPort() : ("https".equalsIgnoreCase(u.getProtocol()) ? 443 : 80);
            path = u.getFile();
            if (path == null || path.isEmpty()) path = "/";
        } else {
            host = hostHeader;
            int colon = host.lastIndexOf(':');
            if (colon > 0) {
                try { port = Integer.parseInt(host.substring(colon + 1)); } catch (Exception ignored) {}
                host = host.substring(0, colon);
            }
        }
        if (host == null || host.isEmpty()) return;

        try (Socket remote = new Socket()) {
            openSockets.add(remote);
            try {
                connectToPublicHost(remote, host, port);
                // Remote relay timeout is disabled after connect; keep idle tunnels alive.
                remote.setTcpNoDelay(true);
                OutputStream rOut = remote.getOutputStream();
                String firstOut = method + " " + path + " " + version + "\r\n";
                rOut.write(firstOut.getBytes(StandardCharsets.ISO_8859_1));
                rOut.write(headerBuf.toByteArray());
                rOut.write("\r\n".getBytes(StandardCharsets.ISO_8859_1));
                rOut.flush();
                prepareEstablishedRelay(client, remote);
                relayBidirectional(in, out, remote, client.getInetAddress() != null ? client.getInetAddress().getHostAddress() : "unknown");
            } finally {
                openSockets.remove(remote);
            }
        } catch (IOException e) {
            sendHttpError(out, "502 Bad Gateway", "Upstream error");
        }
    }

    private static void prepareEstablishedRelay(Socket client, Socket remote) throws IOException {
        // The 30-second timeout is only for proxy handshake/header parsing.
        // Established CONNECT/SOCKS tunnels may legitimately remain idle much longer.
        client.setSoTimeout(0);
        remote.setSoTimeout(0);
        client.setKeepAlive(true);
        remote.setKeepAlive(true);
        client.setTcpNoDelay(true);
        remote.setTcpNoDelay(true);
    }

    private void relayBidirectional(InputStream cIn, OutputStream cOut, Socket remote, String clientIp) throws IOException {
        InputStream rIn = remote.getInputStream();
        OutputStream rOut = remote.getOutputStream();

        Thread up = new Thread(() -> copyThrottled(cIn, rOut, clientIp), "HotspotUp");
        up.start();
        copyThrottled(rIn, cOut, clientIp);
        try { remote.shutdownOutput(); } catch (Exception ignored) {}
        try { up.join(1500); } catch (InterruptedException ignored) {}
    }

    private void copyThrottled(InputStream in, OutputStream out, String clientIp) {
        byte[] buf = new byte[4096];
        try {
            int n;
            while (isRunning && (n = in.read(buf)) > 0) {
                int cap = effectiveHotspotCapKBps();
                if (cap < 0) break; // Quota reached -> cut!
                if (sharedBucket.getLimitKBps() != cap) {
                    sharedBucket.setLimitKBps(cap, true);
                }
                sharedBucket.acquireBlocking(n);
                int perDeviceCap = normalizePerDeviceCapKBps(store.hotspotPerDeviceCapKBps);
                if (perDeviceCap > 0) {
                    TokenBucket deviceBucket = clientBucketsByIp.computeIfAbsent(
                            clientIp, key -> new TokenBucket(perDeviceCap));
                    deviceBucket.setLimitKBps(perDeviceCap,
                            perDeviceCap < TokenBucket.MIN_THROTTLE_KBPS);
                    deviceBucket.acquireBlocking(n);
                }
                store.addHotspotUsedBytes(n);
                recordClientBytes(clientIp, n);
                out.write(buf, 0, n);
                out.flush();
                if (isClientQuotaExceeded(clientIp)) {
                    DiagLog.log(ctx, "HOTSPOT_DEVICE_QUOTA",
                            "Per-device quota reached for " + clientIp);
                    disconnectDevice(clientIp);
                    break;
                }
            }
        } catch (Exception t) {
            DiagLog.log(ctx, "HOTSPOT_RELAY_ERR", t.getClass().getSimpleName() + ": " + t.getMessage());
        }
    }


    private String authClientKey(Socket client) {
        InetAddress address = client.getInetAddress();
        return address == null ? "" : address.getHostAddress();
    }

    private boolean isAuthRateLimited(Socket client) {
        String key = authClientKey(client);
        if (key.isEmpty()) return true;
        long now = System.currentTimeMillis();
        AuthFailureState state = authFailures.get(key);
        if (state == null) return false;
        synchronized (state) {
            if (state.blockedUntil > now) return true;
            if (state.blockedUntil != 0L || now - state.windowStartedAt > AUTH_FAILURE_WINDOW_MS) {
                authFailures.remove(key, state);
                return false;
            }
            return false;
        }
    }

    private void recordAuthFailure(Socket client) {
        String key = authClientKey(client);
        if (key.isEmpty()) return;
        long now = System.currentTimeMillis();
        AuthFailureState state = authFailures.get(key);
        if (state == null) {
            if (authFailures.size() >= MAX_AUTH_FAILURE_HOSTS) {
                for (Map.Entry<String, AuthFailureState> entry : authFailures.entrySet()) {
                    AuthFailureState old = entry.getValue();
                    synchronized (old) {
                        if (old.blockedUntil <= now
                                && now - old.windowStartedAt > AUTH_FAILURE_WINDOW_MS) {
                            authFailures.remove(entry.getKey(), old);
                        }
                    }
                }
            }
            if (authFailures.size() >= MAX_AUTH_FAILURE_HOSTS) return;
            AuthFailureState fresh = new AuthFailureState();
            fresh.windowStartedAt = now;
            AuthFailureState raced = authFailures.putIfAbsent(key, fresh);
            state = raced == null ? fresh : raced;
        }
        synchronized (state) {
            if (state.blockedUntil > now) return;
            if (now - state.windowStartedAt > AUTH_FAILURE_WINDOW_MS) {
                state.failures = 0;
                state.windowStartedAt = now;
            }
            state.failures++;
            if (state.failures >= MAX_AUTH_FAILURES) {
                state.blockedUntil = now + AUTH_LOCKOUT_MS;
            }
        }
    }

    private void clearAuthFailures(Socket client) {
        String key = authClientKey(client);
        if (!key.isEmpty()) authFailures.remove(key);
    }

    /** Resolve once, reject every non-public answer, then connect to the chosen IP.
     * This prevents LAN/loopback/metadata SSRF and avoids a second DNS lookup at connect time.
     */
    public static boolean isPublicProxyAddress(InetAddress address) {
        if (address == null || address.isAnyLocalAddress() || address.isLoopbackAddress()
                || address.isLinkLocalAddress() || address.isSiteLocalAddress()
                || address.isMulticastAddress()) return false;
        byte[] b = address.getAddress();
        if (address instanceof Inet4Address) {
            int a = b[0] & 0xff, second = b[1] & 0xff, third = b[2] & 0xff;
            if (a == 0 || a == 10 || a == 127 || a >= 224) return false;
            if (a == 100 && second >= 64 && second <= 127) return false; // CGNAT
            if (a == 169 && second == 254) return false; // link-local / metadata
            if (a == 172 && second >= 16 && second <= 31) return false;
            if (a == 192 && (second == 0 || second == 2 || second == 168)) return false;
            if (a == 192 && second == 88 && third == 99) return false;
            if (a == 198 && (second == 18 || second == 19
                    || (second == 51 && third == 100))) return false;
            if (a == 203 && second == 0 && third == 113) return false;
            return true;
        }
        // Permit only globally-routable IPv6 unicast (2000::/3), excluding
        // documentation, transition and 6to4 ranges that can embed private IPv4.
        if ((b[0] & 0xe0) != 0x20) return false;
        if ((b[0] & 0xff) == 0x20 && (b[1] & 0xff) == 0x01
                && ((b[2] & 0xff) == 0x0d && (b[3] & 0xff) == 0xb8)) return false; // 2001:db8::/32
        if ((b[0] & 0xff) == 0x20 && (b[1] & 0xff) == 0x02) return false; // 6to4
        if ((b[0] & 0xff) == 0x20 && (b[1] & 0xff) == 0x01
                && b[2] == 0 && b[3] == 0) return false; // Teredo
        return true;
    }

    private static void connectToPublicHost(Socket socket, String host, int port) throws IOException {
        if (port < 1 || port > 65535) throw new IOException("Invalid proxy destination port");
        if (host == null) throw new IOException("Missing proxy destination host");
        String normalized = host.trim();
        if (normalized.startsWith("[") && normalized.endsWith("]")) {
            normalized = normalized.substring(1, normalized.length() - 1);
        }
        if (normalized.isEmpty() || normalized.length() > 253) {
            throw new IOException("Invalid proxy destination host");
        }
        for (int i = 0; i < normalized.length(); i++) {
            char ch = normalized.charAt(i);
            if (Character.isWhitespace(ch) || ch == '/' || ch == 92
                    || ch == '@' || ch == '%') {
                throw new IOException("Invalid proxy destination host");
            }
        }
        InetAddress[] resolved = InetAddress.getAllByName(normalized);
        if (resolved.length == 0) throw new IOException("Proxy destination did not resolve");
        for (InetAddress address : resolved) {
            if (!isPublicProxyAddress(address)) {
                throw new IOException("Proxy destination resolves to a non-public address");
            }
        }
        socket.connect(new InetSocketAddress(resolved[0], port), 10_000);
    }

    private boolean verifyProxyCredentials(String username, String password) {
        if (username == null || password == null) return false;
        byte[] expected = ("mahbas:" + store.getHotspotProxyToken()).getBytes(StandardCharsets.UTF_8);
        byte[] supplied = (username + ":" + password).getBytes(StandardCharsets.UTF_8);
        return MessageDigest.isEqual(expected, supplied);
    }

    private boolean verifyHttpProxyAuthorization(String authorization) {
        if (authorization == null || !authorization.regionMatches(true, 0, "Basic ", 0, 6)) return false;
        try {
            byte[] decoded = android.util.Base64.decode(authorization.substring(6).trim(), android.util.Base64.DEFAULT);
            String credentials = new String(decoded, StandardCharsets.UTF_8);
            int colon = credentials.indexOf(':');
            if (colon <= 0) return false;
            return verifyProxyCredentials(credentials.substring(0, colon), credentials.substring(colon + 1));
        } catch (IllegalArgumentException ignored) {
            return false;
        }
    }

    private static void sendHttpProxyAuthRequired(OutputStream out) {
        try {
            String body = "Proxy authentication required";
            String response = "HTTP/1.1 407 Proxy Authentication Required\r\n"
                    + "Proxy-Authenticate: Basic realm=\"3araby Hotspot Proxy\"\r\n"
                    + "Content-Type: text/plain\r\nContent-Length: " + body.length()
                    + "\r\nConnection: close\r\n\r\n" + body;
            out.write(response.getBytes(StandardCharsets.US_ASCII));
            out.flush();
        } catch (Exception ignored) {}
    }

    private static byte[] readExact(InputStream in, int len) throws IOException {
        byte[] b = new byte[len];
        int off = 0;
        while (off < len) {
            int n = in.read(b, off, len - off);
            if (n < 0) throw new IOException("EOF");
            off += n;
        }
        return b;
    }

    private static String readLineAscii(InputStream in) throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        int prev = -1;
        int cur;
        while ((cur = in.read()) >= 0) {
            if (cur == '\n') break;
            if (prev == '\r') baos.write('\r');
            if (cur != '\r') baos.write(cur);
            prev = cur;
            if (baos.size() > 8192) {
                throw new IOException("HTTP proxy header line exceeds 8192 bytes");
            }
        }
        if (cur < 0 && baos.size() == 0) return null;
        return new String(baos.toByteArray(), StandardCharsets.ISO_8859_1);
    }

    private static void sendHttpError(OutputStream out, String status, String body) {
        try {
            String resp = "HTTP/1.1 " + status + "\r\nContent-Type: text/plain\r\nContent-Length: "
                    + body.length() + "\r\nConnection: close\r\n\r\n" + body;
            out.write(resp.getBytes(StandardCharsets.US_ASCII));
            out.flush();
        } catch (Exception ignored) {}
    }

    /* ==================== OPTIONAL LOCAL-ONLY HOTSPOT + IP DETECTION ==================== */
    public void startLocalHotspot(LocalHotspotCallback cb) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            if (cb != null) cb.onFailed("ميزة شبكة البرنامج تتطلب أندرويد 8 أو أحدث (يمكنك تشغيل الهوت سبوت العادي وضبط البروكسي 8899).");
            return;
        }
        try {
            WifiManager wm = (WifiManager) ctx.getSystemService(Context.WIFI_SERVICE);
            if (wm == null) {
                if (cb != null) cb.onFailed("خدمة الواي فاي غير متوفرة");
                return;
            }
            stopLocalHotspot();
            wm.startLocalOnlyHotspot(new WifiManager.LocalOnlyHotspotCallback() {
                @Override
                public void onStarted(WifiManager.LocalOnlyHotspotReservation reservation) {
                    hotspotReservation = reservation;
                    String ssid = "MahbasHotspot";
                    String pass = "";
                    try {
                        WifiConfiguration cfg = reservation.getWifiConfiguration();
                        if (cfg != null) {
                            if (cfg.SSID != null) ssid = cfg.SSID;
                            if (cfg.preSharedKey != null) pass = cfg.preSharedKey;
                        }
                    } catch (Exception ignored) {}
                    localHotspotSsid = ssid;
                    localHotspotPass = pass;
                    // LocalOnlyHotspot creates its interface asynchronously. The initial
                    // start() call may have failed before that interface existed, so retry
                    // binding only after Android reports the hotspot as started.
                    final String readySsid = ssid;
                    final String readyPass = pass;
                    startProxyWhenHotspotReady(10,
                            () -> { if (cb != null) cb.onStarted(readySsid, readyPass); },
                            () -> { if (cb != null) cb.onFailed(
                                    "الشبكة المحلية اتعملت، لكن تعذر تحديد واجهة الهوت سبوت لبدء البروكسي. جرّب الهوت سبوت العادي أو جهازًا آخر."); });
                }

                @Override
                public void onFailed(int reason) {
                    if (cb != null) cb.onFailed("تعذّر إنشاء شبكة محلية (كود " + reason + "). شغّل الهوت سبوت العادي واضبط البروكسي على " + detectHotspotIp() + ":" + PROXY_PORT);
                }

                @Override
                public void onStopped() {
                    localHotspotSsid = "";
                    localHotspotPass = "";
                }
            }, new Handler(Looper.getMainLooper()));
        } catch (SecurityException se) {
            if (cb != null) cb.onFailed("يتطلب إذن الموقع/الأجهزة القريبة لإنشاء شبكة محلية، أو شغّل الهوت سبوت العادي من النظام.");
        } catch (Exception t) {
            if (cb != null) cb.onFailed("خطأ: " + t.getMessage());
        }
    }

    private void startProxyWhenHotspotReady(int retriesRemaining, Runnable onReady, Runnable onFailure) {
        if (isRunning || start()) {
            if (onReady != null) onReady.run();
            return;
        }
        if (retriesRemaining <= 0) {
            if (onFailure != null) onFailure.run();
            return;
        }
        new Handler(Looper.getMainLooper()).postDelayed(
                () -> startProxyWhenHotspotReady(retriesRemaining - 1, onReady, onFailure),
                500L);
    }

    public void stopLocalHotspot() {
        try {
            if (hotspotReservation != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                hotspotReservation.close();
            }
        } catch (Exception ignored) {}
        hotspotReservation = null;
        localHotspotSsid = "";
        localHotspotPass = "";
    }

    /**
     * Returns only a high-confidence tethering/SoftAP IPv4 address.
     * Never guesses a gateway: binding to an unrelated LAN or cellular interface
     * would expose the proxy beyond the hotspot clients.
     */
    private static Inet4Address findHotspotAddress() {
        try {
            Enumeration<NetworkInterface> ifaces = NetworkInterface.getNetworkInterfaces();
            if (ifaces == null) return null;
            for (NetworkInterface nif : Collections.list(ifaces)) {
                if (!nif.isUp() || nif.isLoopback()) continue;
                String name = nif.getName().toLowerCase(Locale.US);
                if (name.startsWith("tun") || name.startsWith("rmnet")
                        || name.startsWith("ccmni") || name.startsWith("p2p")) continue;
                boolean hotspotName = name.startsWith("ap") || name.contains("softap")
                        || name.contains("swlan") || name.equals("wlan1")
                        || name.contains("tether");
                for (InetAddress addr : Collections.list(nif.getInetAddresses())) {
                    if (!(addr instanceof Inet4Address) || addr.isLoopbackAddress()
                            || !addr.isSiteLocalAddress()) continue;
                    String ip = addr.getHostAddress();
                    if (ip == null) continue;
                    // Do not infer hotspot ownership from a private subnet alone.
                    // Normal Wi-Fi LANs can use the same RFC1918 ranges; binding there
                    // would expose the proxy on an unrelated network. Require an
                    // interface name that strongly indicates SoftAP/tethering.
                    if (hotspotName) return (Inet4Address) addr;
                }
            }
        } catch (Exception ignored) {}
        return null;
    }

    /** Empty means no confidently identified hotspot interface; callers must not guess. */
    public static String detectHotspotIp() {
        Inet4Address address = findHotspotAddress();
        return address == null ? "" : address.getHostAddress();
    }
}
