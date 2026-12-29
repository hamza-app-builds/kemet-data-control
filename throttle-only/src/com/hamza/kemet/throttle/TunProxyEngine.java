package com.hamza.kemet.throttle;

import android.net.VpnService;
import android.os.ParcelFileDescriptor;
import java.io.ByteArrayOutputStream;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.InetSocketAddress;
import java.net.URL;
import java.nio.ByteBuffer;
import java.nio.channels.DatagramChannel;
import java.nio.channels.SelectionKey;
import java.nio.channels.Selector;
import java.nio.channels.SocketChannel;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Iterator;
import java.util.Map;
import java.util.PriorityQueue;
import java.security.SecureRandom;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * محبس الداتا v2.0 — Pure-Java NIO Layer-3/4 Userspace NAT, Throttler, Multi-DNS/DoH & Firewall Engine.
 *  - Permanent Cut-Net (MODE_BLOCK) & Frozen (MODE_FROZEN) stay 100% blocked across global speed changes & reconnects
 *  - Strict Background Lock blocks all background apps except WhatsApp at 180 KB/s (for notifications)
 *  - Instant Screen-Unlock foreground reconnect (zero stuck-offline apps)
 *  - Dual-layer DNS AdBlocker + OEM Phone AdBlocker + Custom Domains + DoH + Live Firewall Log
 */
public final class TunProxyEngine {

    public interface HostCallbacks {
        String resolvePackageForConnection(int protocol, int srcIp, int srcPort, int dstIp, int dstPort);
        default String resolvePackageForIpv6Connection(int protocol, byte[] srcIp, int srcPort,
                                                        byte[] dstIp, int dstPort) { return ""; }
        boolean isScreenOn();
        boolean isOnWifi();
        boolean isWithinUnlockGrace();
        String getForegroundPackage();
        String forceRefreshForegroundPackage();
        boolean isRecentlyForeground(String pkg);
        String getCurrentWifiSsid();
        void onQuotaAlert(String pkg, int pct);
        void onBackgroundThiefAlert(String pkg, double bgMb);
        void onAutoFreezeBurst(String pkg, int burstMb);
    }

    // Session ceilings cap aggregate queued payload memory to approximately 62 MiB:
    // 120 TCP x 256 KiB + 64 UDP x (256 KiB upload + 256 KiB download).
    private static final int MAX_TCP_SESSIONS = 120;
    private static final int MAX_UDP_SESSIONS = 64;
    private static final int TCP_MSS = 1360;
    private static final long TCP_IDLE_MS = 65_000L;
    private static final long UDP_IDLE_MS = 35_000L;
    private static final int MAX_UDP_QUEUE_PACKETS = 64;
    private static final int MAX_UDP_QUEUE_BYTES = 256 * 1024;
    private static final int UDP_QUEUE_LOW_WATER_PACKETS = 32;
    private static final int UDP_QUEUE_LOW_WATER_BYTES = 128 * 1024;
    // Bound per-flow TCP upload memory; a full queue leaves the TCP ACK point unchanged.
    private static final int MAX_TCP_UPLOAD_QUEUE_PACKETS = 128;
    private static final int MAX_TCP_UPLOAD_QUEUE_BYTES = 256 * 1024;

    private final VpnService vpn;
    private final ParcelFileDescriptor tunFd;
    private final RuleStore store;
    private final HostCallbacks host;
    private final Ipv6PacketTranslator ipv6Translator = new Ipv6PacketTranslator(new Ipv6AddressMap());
    private final SecureRandom rnd = new SecureRandom();
    // Test-only one-shot loss injection, armed exclusively by the protected emulator probe activity.
    private static final AtomicBoolean LIVE_TEST_DROP_NEXT_TCP_PAYLOAD = new AtomicBoolean(false);
    private static final AtomicInteger LIVE_TEST_PAYLOADS_BEFORE_DROP = new AtomicInteger(0);
    private static final AtomicInteger LIVE_TEST_PAYLOADS_PASSED = new AtomicInteger(0);
    private static final AtomicInteger LIVE_TEST_DROPPED_TCP_PACKETS = new AtomicInteger(0);
    private static final AtomicLong LIVE_TEST_DROPPED_TCP_SEQUENCE = new AtomicLong(-1L);
    private static final AtomicInteger LIVE_TEST_FAST_RETRANSMITS = new AtomicInteger(0);
    private static final AtomicInteger LIVE_TEST_RTO_RETRANSMITS = new AtomicInteger(0);
    private static final AtomicInteger LIVE_TEST_DUP_ACK_CANDIDATES = new AtomicInteger(0);
    private static final AtomicInteger LIVE_TEST_SACK_DUP_ACKS = new AtomicInteger(0);
    private static final AtomicInteger LIVE_TEST_WINDOW_CHANGED_DUP_ACKS = new AtomicInteger(0);
    private static final AtomicInteger LIVE_TEST_CLASSIFIER_EVENTS = new AtomicInteger(0);
    private static final AtomicInteger LIVE_TEST_DEBUG_EVENTS = new AtomicInteger(0);
    private static final AtomicInteger LIVE_TEST_TUN_WRITE_PACKETS = new AtomicInteger(0);
    private static final AtomicInteger LIVE_TEST_TCP_CLASSIFIER_PACKETS = new AtomicInteger(0);
    private static final AtomicInteger LIVE_TEST_HOST_TCP_PAYLOAD_CANDIDATES = new AtomicInteger(0);
    private static final AtomicInteger LIVE_TEST_REMOTE_READ_EVENTS = new AtomicInteger(0);
    private static final AtomicInteger LIVE_TEST_SOAK_DEBUG_EVENTS = new AtomicInteger(0);
    private static final AtomicBoolean LIVE_TEST_IPV6_CAPTURE_ARMED = new AtomicBoolean(false);
    private static final AtomicInteger LIVE_TEST_IPV6_CAPTURED_PACKETS = new AtomicInteger(0);
    private static final AtomicInteger LIVE_TEST_IPV6_FAIL_CLOSED_PACKETS = new AtomicInteger(0);
    private static final AtomicInteger LIVE_TEST_IPV6_UDP_CAPTURED_PACKETS = new AtomicInteger(0);
    private static final AtomicInteger LIVE_TEST_IPV6_UDP_FAIL_CLOSED_PACKETS = new AtomicInteger(0);

    public static void armLiveTestLossInjection() {
        LIVE_TEST_PAYLOADS_BEFORE_DROP.set(8);
        LIVE_TEST_PAYLOADS_PASSED.set(0);
        LIVE_TEST_DROPPED_TCP_PACKETS.set(0);
        LIVE_TEST_DROPPED_TCP_SEQUENCE.set(-1L);
        LIVE_TEST_FAST_RETRANSMITS.set(0);
        LIVE_TEST_RTO_RETRANSMITS.set(0);
        LIVE_TEST_DUP_ACK_CANDIDATES.set(0);
        LIVE_TEST_SACK_DUP_ACKS.set(0);
        LIVE_TEST_WINDOW_CHANGED_DUP_ACKS.set(0);
        LIVE_TEST_CLASSIFIER_EVENTS.set(0);
        LIVE_TEST_DEBUG_EVENTS.set(0);
        LIVE_TEST_TUN_WRITE_PACKETS.set(0);
        LIVE_TEST_TCP_CLASSIFIER_PACKETS.set(0);
        LIVE_TEST_HOST_TCP_PAYLOAD_CANDIDATES.set(0);
        LIVE_TEST_REMOTE_READ_EVENTS.set(0);
        LIVE_TEST_DROP_NEXT_TCP_PAYLOAD.set(true);
        android.util.Log.i("TUN_LIVE_TEST", "LOSS_INJECTION_ARMED=true dropAfterPayloads=8");
    }

    public static int getLiveTestPayloadsPassedBeforeDrop() { return LIVE_TEST_PAYLOADS_PASSED.get(); }
    public static int getLiveTestDroppedPacketCount() { return LIVE_TEST_DROPPED_TCP_PACKETS.get(); }
    public static int getLiveTestFastRetransmitCount() { return LIVE_TEST_FAST_RETRANSMITS.get(); }
    public static int getLiveTestRtoRetransmitCount() { return LIVE_TEST_RTO_RETRANSMITS.get(); }
    public static int getLiveTestDuplicateAckCandidateCount() { return LIVE_TEST_DUP_ACK_CANDIDATES.get(); }
    public static int getLiveTestSackDuplicateAckCount() { return LIVE_TEST_SACK_DUP_ACKS.get(); }
    public static int getLiveTestWindowChangedDuplicateAckCount() { return LIVE_TEST_WINDOW_CHANGED_DUP_ACKS.get(); }
    public static int getLiveTestTunWritePacketCount() { return LIVE_TEST_TUN_WRITE_PACKETS.get(); }
    public static int getLiveTestTcpClassifierPacketCount() { return LIVE_TEST_TCP_CLASSIFIER_PACKETS.get(); }
    public static int getLiveTestHostTcpPayloadCandidateCount() { return LIVE_TEST_HOST_TCP_PAYLOAD_CANDIDATES.get(); }
    public static int getLiveTestRemoteReadEventCount() { return LIVE_TEST_REMOTE_READ_EVENTS.get(); }

    private static void logLiveTcp(String message) {
        if ((LIVE_TEST_DROP_NEXT_TCP_PAYLOAD.get() || LIVE_TEST_DROPPED_TCP_PACKETS.get() > 0)
                && LIVE_TEST_DEBUG_EVENTS.getAndIncrement() < 100) {
            android.util.Log.i("TUN_LIVE_TEST", "LIVE_TCP " + message);
        }
    }

    private static void logLiveSoak(String message) {
        if (LIVE_TEST_SOAK_DEBUG_EVENTS.getAndIncrement() < 200) {
            android.util.Log.i("TUN_LIVE_TEST", "LIVE_SOAK " + message);
        }
    }
    public static void armLiveTestIpv6CaptureProbe() {
        LIVE_TEST_IPV6_CAPTURED_PACKETS.set(0);
        LIVE_TEST_IPV6_FAIL_CLOSED_PACKETS.set(0);
        LIVE_TEST_IPV6_UDP_CAPTURED_PACKETS.set(0);
        LIVE_TEST_IPV6_UDP_FAIL_CLOSED_PACKETS.set(0);
        LIVE_TEST_IPV6_CAPTURE_ARMED.set(true);
    }
    public static int getLiveTestIpv6CapturedPacketCount() { return LIVE_TEST_IPV6_CAPTURED_PACKETS.get(); }
    public static int getLiveTestIpv6FailClosedPacketCount() {
        return LIVE_TEST_IPV6_FAIL_CLOSED_PACKETS.get();
    }
    public static int getLiveTestIpv6UdpCapturedPacketCount() {
        return LIVE_TEST_IPV6_UDP_CAPTURED_PACKETS.get();
    }
    public static int getLiveTestIpv6UdpFailClosedPacketCount() {
        return LIVE_TEST_IPV6_UDP_FAIL_CLOSED_PACKETS.get();
    }
    private static boolean isLiveTestIpv6BlockedDestination(byte[] address) {
        if (address == null || address.length != 16) return false;
        int[] expected = {0xFD, 0x42, 0x6D, 0x61, 0x68, 0x62, 0x61, 0x73,
                0, 0, 0, 0, 0, 0, 0, 2};
        for (int i = 0; i < expected.length; i++) {
            if ((address[i] & 0xFF) != expected[i]) return false;
        }
        return true;
    }
    private static boolean isLiveTestIpv6ProbeDestination(byte[] address) {
        if (address == null || address.length != 16) return false;
        int[] expected = {0x26, 0x06, 0x47, 0x00, 0x47, 0x00, 0, 0,
                0, 0, 0, 0, 0, 0, 0x11, 0x11};
        for (int i = 0; i < expected.length; i++) {
            if ((address[i] & 0xFF) != expected[i]) return false;
        }
        return true;
    }
    public static void disarmLiveTestIpv6CaptureProbe() { LIVE_TEST_IPV6_CAPTURE_ARMED.set(false); }

    private static boolean isTcpPayloadPacket(byte[] packet) {
        if (packet == null || packet.length < 40 || (packet[0] >>> 4 & 0x0F) != 4
                || (packet[9] & 0xFF) != 6) return false;
        int ipHeaderLength = (packet[0] & 0x0F) * 4;
        if (ipHeaderLength < 20 || packet.length < ipHeaderLength + 20) return false;
        int tcpHeaderLength = ((packet[ipHeaderLength + 12] >>> 4) & 0x0F) * 4;
        if (tcpHeaderLength < 20 || packet.length <= ipHeaderLength + tcpHeaderLength) return false;
        // Restrict deterministic loss injection to the dedicated 256 KiB host response.
        // Unrelated emulator background traffic must never consume the test's one-shot drop.
        int sourcePort = PacketUtil.readU16(packet, ipHeaderLength);
        int destinationPort = PacketUtil.readU16(packet, ipHeaderLength + 2);
        return sourcePort == 18888 || destinationPort == 18888;
    }

    private static volatile TunProxyEngine activeInstance;
    private final Object tunWriteLock = new Object();

    public boolean hasActiveTcpSessions() {
        for (TcpSession s : tcpSessions.values()) if (!s.closed) return true;
        return false;
    }

    /** Diagnostic snapshot of live-test TCP sessions for probe failure reports. */
    public static String dumpLiveTestSessions() {
        TunProxyEngine engine = activeInstance;
        if (engine == null) return "noActiveEngine";
        StringBuilder out = new StringBuilder();
        for (TcpSession s : engine.tcpSessions.values()) {
            if (out.length() > 600) break;
            int ops = -1;
            try { if (s.selKey != null && s.selKey.isValid()) ops = s.selKey.interestOps(); }
            catch (Exception ignored) {}
            out.append("[port=").append(s.remotePort)
                    .append(" connected=").append(s.connected)
                    .append(" handshake=").append(s.handshakeComplete)
                    .append(" closed=").append(s.closed)
                    .append(" finClient=").append(s.finFromClient)
                    .append(" finServer=").append(s.finFromServer)
                    .append(" clientWindow=").append(s.clientWindow)
                    .append(" windowScale=").append(s.clientWindowScale)
                    .append(" acked=").append(s.clientAckedServerSeq)
                    .append(" serverSeq=").append(s.serverSeq)
                    .append(" clientNextSeq=").append(s.clientNextSeq)
                    .append(" inFlight=").append(s.downloadSender.inFlightBytes())
                    .append(" cwnd=").append(s.downloadSender.congestionWindowBytes())
                    .append(" pendingUploadBytes=").append(s.pendingUploadBytes)
                    .append(" readPaused=").append(s.readPaused)
                    .append(" interestOps=").append(ops)
                    .append("]");
        }
        return out.length() == 0 ? "noSessions" : out.toString();
    }
    private FileInputStream tunIn;
    private FileOutputStream tunOut;
    private Selector selector;

    private volatile boolean running = false;
    private Thread readerThread;
    private Thread selectorThread;
    // K6: bounded DoH queue so a DNS burst cannot grow memory without limit;
    // saturation is measured (dohRejected/dohPeakQueue) before any thread-count change.
    private static final int DOH_THREADS = 3;
    private static final int DOH_QUEUE_CAPACITY = 64;
    private final ThreadPoolExecutor dohExec = new ThreadPoolExecutor(
            DOH_THREADS, DOH_THREADS, 0L, TimeUnit.MILLISECONDS,
            new ArrayBlockingQueue<>(DOH_QUEUE_CAPACITY),
            new ThreadPoolExecutor.AbortPolicy());

    private final ConcurrentHashMap<String, TcpSession> tcpSessions = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, UdpSession> udpSessions = new ConcurrentHashMap<>();
    private long udpDownloadQueueOverflows = 0L;
    // K5/K6 capacity measurements: peaks and evictions prove whether the
    // 120 TCP / 64 UDP ceilings actually bite before any limit is changed.
    private final AtomicInteger peakTcpSessions = new AtomicInteger(0);
    private final AtomicInteger peakUdpSessions = new AtomicInteger(0);
    private final AtomicLong tcpSessionEvictions = new AtomicLong(0L);
    private final AtomicLong udpSessionEvictions = new AtomicLong(0L);
    private final AtomicLong dohSubmitted = new AtomicLong(0L);
    private final AtomicLong dohRejected = new AtomicLong(0L);
    private final AtomicInteger dohPeakQueue = new AtomicInteger(0);
    private final AtomicLong dohLatencyTotalMs = new AtomicLong(0L);
    private final AtomicLong dohLatencySamples = new AtomicLong(0L);

    public String capacityMetricsSnapshot() {
        long samples = dohLatencySamples.get();
        long avgDohMs = samples > 0 ? dohLatencyTotalMs.get() / samples : 0L;
        return "tcp=" + tcpSessions.size() + "/" + MAX_TCP_SESSIONS
                + " peakTcp=" + peakTcpSessions.get()
                + " tcpEvictions=" + tcpSessionEvictions.get()
                + " udp=" + udpSessions.size() + "/" + MAX_UDP_SESSIONS
                + " peakUdp=" + peakUdpSessions.get()
                + " udpEvictions=" + udpSessionEvictions.get()
                + " dohThreads=" + DOH_THREADS
                + " dohQueue=" + dohExec.getQueue().size() + "/" + DOH_QUEUE_CAPACITY
                + " dohPeakQueue=" + dohPeakQueue.get()
                + " dohSubmitted=" + dohSubmitted.get()
                + " dohRejected=" + dohRejected.get()
                + " dohAvgMs=" + avgDohMs;
    }

    private static void recordPeak(AtomicInteger peak, int value) {
        int prev;
        do {
            prev = peak.get();
            if (value <= prev) return;
        } while (!peak.compareAndSet(prev, value));
    }
    private final ConcurrentHashMap<String, TokenBucket> bucketsByPkg = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, CachedDns> dnsCache = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Integer, String> ipToDomainCache = new ConcurrentHashMap<>();
    private final TokenBucket globalFallbackBucket;
    private final TokenBucket globalDeviceBucket;
    private final TokenBucket globalMeter = new TokenBucket(0);

    private static final class CachedDns {
        final byte[] response;
        final long expiresAtMs;
        CachedDns(byte[] r, long exp) { this.response = r; this.expiresAtMs = exp; }
    }

    private final ConcurrentLinkedQueue<Runnable> selectorTasks = new ConcurrentLinkedQueue<>();
    private final PriorityQueue<ResumeEntry> pausedReads = new PriorityQueue<>(
        Comparator.comparingLong(e -> e.resumeAtMs)
    );

    private static final class ResumeEntry {
        final TcpSession session;
        final long resumeAtMs;
        ResumeEntry(TcpSession s, long at) { this.session = s; this.resumeAtMs = at; }
    }

    private static final class TcpSession {
        final String key;
        final int clientIp;
        final int clientPort;
        final int remoteIp;
        final int remotePort;
        final String pkg;

        SocketChannel channel;
        SelectionKey selKey;
        long clientNextSeq;
        final long initialServerSeq;
        long serverSeq;
        int clientWindow = 65535;
        int clientWindowScale = -1;
        boolean clientSackPermitted = false;
        long clientAckedServerSeq;
        boolean connected = false;
        boolean handshakeComplete = false;
        boolean closed = false;
        boolean finFromClient = false;
        boolean finFromServer = false;
        boolean finFromServerAcked = false;
        boolean readPaused = false;
        long lastActivityMs = System.currentTimeMillis();
        final ConcurrentLinkedQueue<ByteBuffer> pendingUpload = new ConcurrentLinkedQueue<>();
        int pendingUploadBytes = 0;
        final TcpReliability.Sender downloadSender = new TcpReliability.Sender(TCP_MSS);
        final TcpReliability.Reassembly uploadReassembly = new TcpReliability.Reassembly();

        TcpSession(String key, int cIp, int cPort, int rIp, int rPort, String pkg, long initServerSeq) {
            this.key = key;
            this.clientIp = cIp;
            this.clientPort = cPort;
            this.remoteIp = rIp;
            this.remotePort = rPort;
            this.pkg = pkg;
            this.initialServerSeq = initServerSeq;
            this.serverSeq = initServerSeq;
        }
    }

    private static final class UdpSession {
        final String key;
        final int clientIp;
        final int clientPort;
        final int remoteIp;
        final int remotePort;
        final String pkg;
        final boolean isDns;
        volatile String dnsDomain;
        volatile String dnsCacheKey;
        DatagramChannel channel;
        SelectionKey selKey;
        final BoundedPacketQueue pendingUpload = new BoundedPacketQueue(MAX_UDP_QUEUE_PACKETS, MAX_UDP_QUEUE_BYTES);
        final BoundedPacketQueue pendingDownload = new BoundedPacketQueue(MAX_UDP_QUEUE_PACKETS, MAX_UDP_QUEUE_BYTES);
        long lastActivityMs = System.currentTimeMillis();

        UdpSession(String key, int cIp, int cPort, int rIp, int rPort, String pkg, boolean isDns, String dnsDomain) {
            this.key = key;
            this.clientIp = cIp;
            this.clientPort = cPort;
            this.remoteIp = rIp;
            this.remotePort = rPort;
            this.pkg = pkg;
            this.isDns = isDns;
            this.dnsDomain = dnsDomain;
        }
    }

    public TunProxyEngine(VpnService vpn, ParcelFileDescriptor tunFd, RuleStore store, HostCallbacks host) {
        this.vpn = vpn;
        this.tunFd = tunFd;
        this.store = store;
        this.host = host;
        this.globalFallbackBucket = new TokenBucket(store.globalCustomSpeedKBps);
        this.globalDeviceBucket = new TokenBucket(store.globalCustomSpeedKBps);
    }

    public void start() throws IOException {
        running = true;
        activeInstance = this;
        tunIn = new FileInputStream(tunFd.getFileDescriptor());
        tunOut = new FileOutputStream(tunFd.getFileDescriptor());
        selector = Selector.open();

        selectorThread = new Thread(this::runSelectorLoop, "MahbasVpnSelector");
        selectorThread.setPriority(Thread.MAX_PRIORITY - 1);
        selectorThread.start();

        readerThread = new Thread(this::runTunReaderLoop, "MahbasVpnTunReader");
        readerThread.setPriority(Thread.MAX_PRIORITY - 1);
        readerThread.start();
    }

    public void stop() {
        running = false;
        if (activeInstance == this) activeInstance = null;
        dohExec.shutdownNow();
        if (selector != null) selector.wakeup();
        if (readerThread != null) readerThread.interrupt();
        if (selectorThread != null) selectorThread.interrupt();
        closeAllSessions();
        try { if (selector != null) selector.close(); } catch (Exception ignored) {}
        try { if (tunIn != null) tunIn.close(); } catch (Exception ignored) {}
        try { if (tunOut != null) tunOut.close(); } catch (Exception ignored) {}
    }

    public void onScreenUnlocked() {
        postToSelector(() -> {
            while (!pausedReads.isEmpty()) {
                ResumeEntry re = pausedReads.poll();
                TcpSession s = re != null ? re.session : null;
                if (s != null && !s.closed && s.selKey != null && s.selKey.isValid()) {
                    s.readPaused = false;
                    refreshTcpInterest(s);
                }
            }
        });
    }

    public void killSessionsForPackage(String targetPkg) {
        if (targetPkg == null || targetPkg.isEmpty()) return;
        postToSelector(() -> {
            for (TcpSession s : new ArrayList<>(tcpSessions.values())) {
                if (targetPkg.equals(s.pkg)) closeTcpSession(s, true);
            }
            for (UdpSession u : new ArrayList<>(udpSessions.values())) {
                if (targetPkg.equals(u.pkg)) closeUdpSession(u);
            }
        });
    }

    public void killAllBackgroundSessions() {
        postToSelector(() -> {
            String fg = host.getForegroundPackage();
            for (TcpSession s : new ArrayList<>(tcpSessions.values())) {
                if (s.pkg != null && !s.pkg.isEmpty() && !s.pkg.equals(fg) && !host.isRecentlyForeground(s.pkg)) {
                    if (store.waBgLiteMode && RuleStore.isWhatsAppPkg(s.pkg)) continue;
                    RuleStore.AppRule r = store.getRule(s.pkg);
                    if (r == null || !r.exemptBgLock) {
                        closeTcpSession(s, true);
                    }
                }
            }
            // UDP background sessions must die too, not only TCP.
            for (UdpSession u : new ArrayList<>(udpSessions.values())) {
                if (u.pkg != null && !u.pkg.isEmpty() && !u.pkg.equals(fg) && !host.isRecentlyForeground(u.pkg)) {
                    if (store.waBgLiteMode && RuleStore.isWhatsAppPkg(u.pkg)) continue;
                    RuleStore.AppRule r = store.getRule(u.pkg);
                    if (r == null || !r.exemptBgLock) closeUdpSession(u);
                }
            }
        });
    }

    /**
     * Strict background freeze decision. Foreground app keeps its full cap;
     * background apps are cut. An unattributed connection cannot prove it is
     * the foreground app, so under the freeze it is cut instead of silently
     * sharing the foreground app's cap.
     */
    public static boolean strictBackgroundBlocks(boolean lockOn, boolean pkgKnown,
                                                 boolean inBackground, boolean exempt) {
        if (!lockOn || exempt) return false;
        if (!pkgKnown) return true;
        return inBackground;
    }

    public void refreshLiveSpeeds() {
        long sum = 0;
        for (Map.Entry<String, TokenBucket> e : bucketsByPkg.entrySet()) {
            long kbps = e.getValue().getCurrentBytesPerSec() / 1024L;
            store.updateLiveSpeed(e.getKey(), kbps);
            sum += kbps;
        }
        long gm = globalMeter.getCurrentBytesPerSec() / 1024L;
        store.setTotalLiveKBps(Math.max(sum, gm));
    }

    private void writeTun(byte[] packet) {
        if (!running || packet == null) return;
        boolean droppedForLiveTest = false;
        synchronized (tunWriteLock) {
            boolean lossArmed = LIVE_TEST_DROP_NEXT_TCP_PAYLOAD.get();
            if (lossArmed) {
                LIVE_TEST_TUN_WRITE_PACKETS.incrementAndGet();
                if (packet != null && packet.length >= 40
                        && (packet[0] >>> 4 & 0x0F) == 4 && (packet[9] & 0xFF) == 6) {
                    LIVE_TEST_TCP_CLASSIFIER_PACKETS.incrementAndGet();
                    int classifierEvent = LIVE_TEST_CLASSIFIER_EVENTS.getAndIncrement();
                    int ihl = (packet[0] & 0x0F) * 4;
                    if (classifierEvent < 40) {
                        int sourcePort = (ihl >= 20 && packet.length >= ihl + 4)
                                ? PacketUtil.readU16(packet, ihl) : -1;
                        int destinationPort = (ihl >= 20 && packet.length >= ihl + 4)
                                ? PacketUtil.readU16(packet, ihl + 2) : -1;
                        int tcpHeaderLength = (ihl >= 20 && packet.length >= ihl + 13)
                                ? ((packet[ihl + 12] >>> 4) & 0x0F) * 4 : -1;
                        android.util.Log.i("TUN_LIVE_TEST", "LIVE_TCP_CLASSIFY_RAW len=" + packet.length
                                + " ip0=" + (packet[0] & 0xFF) + " ihl=" + ihl
                                + " proto=" + (packet[9] & 0xFF)
                                + " srcPort=" + sourcePort + " dstPort=" + destinationPort
                                + " tcpHeaderLength=" + tcpHeaderLength
                                + " match=" + isTcpPayloadPacket(packet));
                    }
                }
            }
            boolean liveTestTcpPayload = lossArmed && isTcpPayloadPacket(packet);
            if (liveTestTcpPayload) {
                LIVE_TEST_HOST_TCP_PAYLOAD_CANDIDATES.incrementAndGet();
                int remaining = LIVE_TEST_PAYLOADS_BEFORE_DROP.get();
                if (remaining > 0) {
                    if (LIVE_TEST_PAYLOADS_BEFORE_DROP.compareAndSet(remaining, remaining - 1)) {
                        LIVE_TEST_PAYLOADS_PASSED.incrementAndGet();
                    }
                } else if (LIVE_TEST_DROP_NEXT_TCP_PAYLOAD.compareAndSet(true, false)) {
                    LIVE_TEST_DROPPED_TCP_PACKETS.incrementAndGet();
                    int ipHeaderLength = (packet[0] & 0x0F) * 4;
                    if (packet.length >= ipHeaderLength + 8) {
                        LIVE_TEST_DROPPED_TCP_SEQUENCE.set(
                                PacketUtil.readU32(packet, ipHeaderLength + 4));
                    }
                    droppedForLiveTest = true;
                }
            }
            if (!droppedForLiveTest) {
                try {
                    byte[] outputPacket = packet;
                    if (packet.length >= 20 && ((packet[0] >>> 4) & 0x0F) == 4) {
                        byte[] translatedIpv6 = ipv6Translator.toIpv6(packet, packet.length);
                        if (translatedIpv6 != null) outputPacket = translatedIpv6;
                    }
                    tunOut.write(outputPacket);
                } catch (IOException e) {
                    DiagLog.log(vpn, "TUN_WRITE_ERR", e.getClass().getSimpleName() + ": " + e.getMessage());
                } catch (RuntimeException e) {
                    DiagLog.log(vpn, "IPV6_TRANSLATE_ERR", e.getClass().getSimpleName() + ": " + e.getMessage());
                }
            }
        }
        if (droppedForLiveTest) {
            DiagLog.log(vpn, "LIVE_TUN_TEST_DROP",
                    "Injected one TCP payload loss after eight live TCP payload packets.");
        }
    }

    private void postToSelector(Runnable r) {
        selectorTasks.add(r);
        if (selector != null) selector.wakeup();
    }

    private boolean isAppInBackground(String pkg, boolean allowFreshPoll) {
        if (!host.isScreenOn()) return true;
        if (pkg == null || pkg.isEmpty()) return false;
        if (host.isRecentlyForeground(pkg)) return false;
        String fg = host.getForegroundPackage();
        if (fg == null || fg.isEmpty()) return false;
        if (fg.equals(pkg)) return false;
        if (allowFreshPoll || host.isWithinUnlockGrace()) {
            String fresh = host.forceRefreshForegroundPackage();
            if (fresh == null || fresh.isEmpty() || fresh.equals(pkg) || host.isRecentlyForeground(pkg)) {
                return false;
            }
        }
        return true;
    }

    /**
     * Returns true when WhatsApp should be completely exempt from throttling/tightening
     * (unless the user explicitly applied a manual Cut-Net/Frozen/Throttle rule on WhatsApp).
     */
    private boolean isWhatsAppExempt(String pkg) {
        // WhatsApp is exempt only while it is genuinely in the background;
        // when opened by the user it obeys the device-wide and per-app speed caps.
        if (!store.waExemptFromThrottle || !RuleStore.isWhatsAppPkg(pkg)
                || !isAppInBackground(pkg, false)) return false;
        RuleStore.AppRule r = store.getRule(pkg);
        if (r != null && (RuleStore.MODE_BLOCK.equals(r.mode)
                || RuleStore.MODE_FROZEN.equals(r.mode)
                || RuleStore.MODE_THROTTLE.equals(r.mode)
                || RuleStore.MODE_VIDEO_180P.equals(r.mode))) {
            return false;
        }
        return true;
    }

    /**
     * Effective policy for package:
     *   -1   = BLOCK (Permanent Cut-Net / Frozen / Strict BG Lock / Auto-Updates / Quota Block)
     *    0   = UNLIMITED
     *   >0   = THROTTLE LIMIT in KB/s
     */
    private volatile int cachedSmartCapKBps = 0;
    private volatile long cachedSmartCapAtMs = 0L;

    /** Smart-quota ceiling, refreshed at most every 30s (forecast reads history). */
    private int smartQuotaCapKBps() {
        long now = System.currentTimeMillis();
        if (now - cachedSmartCapAtMs >= 30_000L) {
            cachedSmartCapKBps = store.getSmartQuotaGradualCapKBps();
            cachedSmartCapAtMs = now;
        }
        return cachedSmartCapKBps;
    }

    /**
     * Base policy first, then the smart-quota gradual ceiling as a cap only:
     * it can tighten (including turning unlimited into a ceiling) but never
     * raises a stricter limit, never unblocks, and respects the WhatsApp
     * background exemption, user pause, per-network throttle switches and an
     * explicit per-SSID unlimited rule.
     */
    private int resolveEffectiveLimitKBps(String pkg, boolean isNewConnection) {
        int base = resolveBaseLimitKBps(pkg, isNewConnection);
        if (base < 0 || store.pausedByUser || isWhatsAppExempt(pkg)) return base;
        if (host.isOnWifi() && !store.throttleOnWifi) return base;
        if (!host.isOnWifi() && !store.throttleOnMobile) return base;
        if (host.isOnWifi() && "unlimited".equals(store.getSsidRule(host.getCurrentWifiSsid()))) return base;
        int smartCap = smartQuotaCapKBps();
        if (smartCap <= 0) return base;
        return base == 0 ? smartCap : Math.min(base, smartCap);
    }

    private int resolveBaseLimitKBps(String pkg, boolean isNewConnection) {
        RuleStore.AppRule rule = (pkg != null && !pkg.isEmpty()) ? store.getRule(pkg) : null;

        // 1) Permanent Cut-Internet (MODE_BLOCK) & Frozen (MODE_FROZEN) ALWAYS block!
        //    Unaffected by global speed changes, Wi-Fi/Data toggles, or reconnects.
        if (rule != null && (RuleStore.MODE_FROZEN.equals(rule.mode) || RuleStore.MODE_BLOCK.equals(rule.mode))) {
            return -1;
        }

        boolean inBg = isAppInBackground(pkg, isNewConnection);

        // 2b) WhatsApp full exemption from global tightening & background lock!
        //     Runs on its own dedicated independent speed (default 180 KB/s, or 0 = unlimited),
        //     isolated from globalDeviceBucket and unaffected by strictBackgroundLock or UDP/QUIC drops.
        if (isWhatsAppExempt(pkg) && !(inBg && rule != null && rule.backgroundManaged)) {
            if (!store.waBgLiteMode) return 0;
            return Math.max(0, store.waBgSpeedKBps);
        }

        // 3) Auto-Update & Google Play Services background guard on Mobile Data
        if (!host.isOnWifi() && store.blockAutoUpdatesMobile && RuleStore.isAutoUpdatePkg(pkg)) {
            if (inBg || !"com.google.android.gms".equals(pkg)) {
                store.incBlockedBg();
                return -1;
            }
        }

        // 4) Per-Wi-Fi SSID Auto Rules (when enabled & on Wi-Fi)
        String ssidOverride = host.isOnWifi() ? store.getSsidRule(host.getCurrentWifiSsid()) : "";
        if ("unlimited".equals(ssidOverride)) {
            return 0;
        }

        // 5) Independent Wi-Fi & Mobile Data switches (both ON by default, each can be opened/closed independently)
        if (host.isOnWifi() && !store.throttleOnWifi && ssidOverride.isEmpty()) {
            return 0;
        }
        if (!host.isOnWifi() && !store.throttleOnMobile) {
            return 0;
        }

        // 6) Strict Background Lock — blocks ALL background apps EXCEPT WhatsApp at 180 KB/s (for notifications)
        boolean schedActive = store.isInsideScheduleWindow();
        boolean ssidStrictBg = "strict_bg".equals(ssidOverride);
        // Freeze on + unattributed connection: cannot prove foreground, cut it
        // so it never shares the on-screen app's cap.
        if (strictBackgroundBlocks(store.strictBackgroundLock || ssidStrictBg,
                pkg != null && !pkg.isEmpty(), inBg, false) && !inBg) {
            store.incBlockedBg();
            return -1;
        }
        if (inBg) {
            // The strict background policy always keeps WhatsApp reachable unless
            // the user explicitly added it to the independent background list.
            if (store.strictBackgroundLock && RuleStore.isWhatsAppPkg(pkg)
                    && (rule == null || !rule.backgroundManaged)) {
                if (rule != null && RuleStore.MODE_THROTTLE.equals(rule.mode)) return Math.max(16, rule.limitKBps);
                if (rule != null && RuleStore.MODE_VIDEO_180P.equals(rule.mode)) return RuleStore.VIDEO_180P_KBPS;
                return Math.max(0, store.waBgSpeedKBps);
            }
            boolean explicitBgBlock = rule != null && rule.backgroundManaged
                    && RuleStore.BG_POLICY_BLOCK.equals(rule.backgroundPolicy);
            if (explicitBgBlock) {
                store.incBlockedBg();
                return -1;
            }
            boolean exempt = (rule != null && rule.exemptBgLock)
                    || (rule != null && rule.backgroundManaged
                        && RuleStore.BG_POLICY_EXEMPT.equals(rule.backgroundPolicy));
            if (!exempt && (store.strictBackgroundLock || ssidStrictBg || schedActive || (!host.isScreenOn() && store.screenOffBlock))) {
                store.incBlockedBg();
                return -1;
            }
            if (rule != null && RuleStore.MODE_FOREGROUND_ONLY.equals(rule.mode)) {
                store.incBlockedBg();
                return -1;
            }
        }

        // User pause stops speed caps, but does not undo explicit blocks or the
        // strict background firewall / WhatsApp exception.
        if (store.pausedByUser) return 0;

        // 7) Per-App Daily MB Quota check
        if (pkg != null && store.isOverDailyCap(pkg)) {
            if (rule != null && RuleStore.CAP_ACTION_BLOCK.equals(rule.onCapAction)) return -1;
            return TokenBucket.MIN_THROTTLE_KBPS;
        }

        // 8) Monthly Data Budget Guard
        if (store.isOverDailyGlobalBudget()) {
            if (RuleStore.isSocialOrBrowserPkg(pkg)) return RuleStore.VIDEO_180P_KBPS;
            return TokenBucket.MIN_THROTTLE_KBPS;
        }

        // 9) Per-SSID speed overrides
        if ("video_180p".equals(ssidOverride) && RuleStore.isSocialOrBrowserPkg(pkg)) {
            return RuleStore.VIDEO_180P_KBPS;
        }
        if ("throttle_100".equals(ssidOverride)) {
            return TokenBucket.MIN_THROTTLE_KBPS;
        }

        // Independent background-list speed takes precedence over the app's foreground speed.
        if (inBg && rule != null && rule.backgroundManaged && rule.backgroundLimitKBps > 0) {
            return Math.max(16, rule.backgroundLimitKBps);
        }

        // 10) Explicit per-app speed rule (takes priority over global speed so each app can have its own cap)
        if (rule != null) {
            if (RuleStore.MODE_VIDEO_180P.equals(rule.mode)) return RuleStore.VIDEO_180P_KBPS;
            if (RuleStore.MODE_THROTTLE.equals(rule.mode)) return Math.max(16, rule.limitKBps);
        }

        // 11) Global Device Speed Override (applies immediately to whole device on Wi-Fi & Mobile as enabled!)
        if (store.globalCustomSpeedKBps > 0) {
            int gSpd = Math.max(16, store.globalCustomSpeedKBps);
            // Explicit global cap chosen by user wins; 180p lock must not
            // silently cut a 300 KB/s cap down to 45 KB/s for social apps.
            return gSpd;
        }

        // 12) Global 180p Video Lock for Social & Browsers
        if ((store.force180pSocial || schedActive) && (RuleStore.isSocialOrBrowserPkg(pkg) || pkg == null || pkg.isEmpty())) {
            return RuleStore.VIDEO_180P_KBPS;
        }

        if (rule != null && (RuleStore.MODE_FOREGROUND_ONLY.equals(rule.mode) || RuleStore.MODE_UNLIMITED.equals(rule.mode))) {
            return 0;
        }

        return Math.max(0, store.defaultThrottleKBps);
    }

    private TokenBucket getMasterGlobalBucket(String pkg) {
        // Per-app mode (default): each app gets the full cap in its own
        // bucket; no shared aggregate bucket distributing 300 across apps.
        if (store.globalSpeedPerApp) return null;
        if (isWhatsAppExempt(pkg)) return null;
        int g = store.globalCustomSpeedKBps;
        if (g <= 0 || store.pausedByUser) return null;
        if (host.isOnWifi() && !store.throttleOnWifi) return null;
        if (!host.isOnWifi() && !store.throttleOnMobile) return null;
        int effG = Math.max(16, g);
        if (globalDeviceBucket.getLimitKBps() != effG) {
            globalDeviceBucket.setLimitKBps(effG, true);
        }
        return globalDeviceBucket;
    }

    private static int wireBytesTcp(int payloadBytes) {
        return payloadBytes + 52; // 20B IPv4 + 20B TCP + ~12B TCP options/ACK overhead
    }

    // Window must cover bandwidth-delay product or TCP stalls far below cap:
    // old 8192B at 300 KB/s capped throughput to ~80 KB/s at 100ms RTT.
    static int advertisedWindowFor(int effKBps) {
        if (effKBps <= 0) return 65535;
        long bdp = (long) effKBps * 1024L * 350L / 1000L; // 350ms of cap
        return (int) Math.max(16384L, Math.min(262144L, bdp));
    }

    /** Fastest single app's current rate, for the per-app floating meter. */
    public long topAppBytesPerSec() {
        long top = 0;
        for (TokenBucket b : bucketsByPkg.values()) top = Math.max(top, b.getCurrentBytesPerSec());
        return top;
    }

    private TokenBucket getBucketFor(String pkg, int effectiveKBps) {
        boolean allowLow = (effectiveKBps > 0 && effectiveKBps < TokenBucket.MIN_THROTTLE_KBPS);
        if (pkg == null || pkg.isEmpty()) {
            globalFallbackBucket.setLimitKBps(effectiveKBps, allowLow);
            return globalFallbackBucket;
        }
        TokenBucket tb = bucketsByPkg.computeIfAbsent(pkg, k -> {
            TokenBucket b = new TokenBucket(effectiveKBps);
            b.setLimitKBps(effectiveKBps, allowLow);
            return b;
        });
        if (tb.getLimitKBps() != Math.max(0, effectiveKBps)) {
            tb.setLimitKBps(effectiveKBps, allowLow);
        }
        return tb;
    }

    private void recordTraffic(String pkg, int bytes) {
        if (bytes <= 0) return;
        globalMeter.consume(bytes);
        int alertPct = store.recordBytes(pkg, bytes);
        if (alertPct == 80 || alertPct == 100) {
            host.onQuotaAlert(pkg, alertPct);
        }
        if (pkg != null && !pkg.isEmpty() && isAppInBackground(pkg, false)) {
            double stolenMb = store.recordBackgroundBytes(pkg, bytes);
            if (stolenMb > 0.0) {
                host.onBackgroundThiefAlert(pkg, stolenMb);
            }
            if (store.checkBackgroundBurstExceeded(pkg, bytes)) {
                store.setRule(pkg, RuleStore.MODE_FROZEN, 100, 0, RuleStore.CAP_ACTION_BLOCK);
                killSessionsForPackage(pkg);
                host.onAutoFreezeBurst(pkg, store.burstLimitMB);
            }
        }
    }

    private String formatTargetHost(int dstIp) {
        String dom = ipToDomainCache.get(dstIp);
        if (dom != null && !dom.isEmpty()) return dom;
        return PacketUtil.ipToString(dstIp);
    }

    private void indexDnsAnswerIps(String domain, byte[] dns, int len) {
        if (domain == null || domain.isEmpty() || dns == null || len < 28) return;
        try {
            int qd = PacketUtil.readU16(dns, 4);
            int an = PacketUtil.readU16(dns, 6);
            if (an <= 0 || qd <= 0) return;
            int off = 12;
            for (int q = 0; q < qd && off < len; q++) {
                while (off < len) {
                    int lb = dns[off] & 0xFF;
                    if (lb == 0) { off++; break; }
                    if ((lb & 0xC0) == 0xC0) { off += 2; break; }
                    off += 1 + lb;
                }
                off += 4;
            }
            for (int a = 0; a < an && off + 12 <= len; a++) {
                int lb = dns[off] & 0xFF;
                if ((lb & 0xC0) == 0xC0) off += 2;
                else {
                    while (off < len && (dns[off] & 0xFF) != 0) off += 1 + (dns[off] & 0xFF);
                    off++;
                }
                if (off + 10 > len) break;
                int type = PacketUtil.readU16(dns, off);
                int rdLen = PacketUtil.readU16(dns, off + 8);
                off += 10;
                if (type == 1 && rdLen == 4 && off + 4 <= len) {
                    int ip = PacketUtil.readIpInt(dns, off);
                    if (ipToDomainCache.size() > 600) ipToDomainCache.clear();
                    ipToDomainCache.put(ip, domain);
                }
                off += rdLen;
            }
        } catch (Exception ignored) {}
    }

    /* ==================== TUN READER LOOP ==================== */
    private void runTunReaderLoop() {
        // A complete IPv4 packet can occupy up to 65,535 bytes on the TUN descriptor.
        byte[] buf = new byte[65535];
        while (running) {
            try {
                int len = tunIn.read(buf);
                if (len <= 0) { Thread.sleep(5); continue; }
                byte[] packet = buf;
                int packetLength = len;
                int version = (buf[0] >>> 4) & 0x0F;
                if (version == 6) {
                    Ipv6PacketUtil.ParsedPacket parsedIpv6 = null;
                    try { parsedIpv6 = Ipv6PacketUtil.parse(buf, len); }
                    catch (RuntimeException malformedIpv6) { /* malformed packets fail closed */ }
                    packet = ipv6Translator.toIpv4(buf, len);
                    if (LIVE_TEST_IPV6_CAPTURE_ARMED.get() && parsedIpv6 != null
                            && Ipv6PacketUtil.isTunAddress(parsedIpv6.source)) {
                        if (parsedIpv6.nextHeader == Ipv6PacketUtil.NEXT_TCP) {
                            if (packet == null
                                    && isLiveTestIpv6BlockedDestination(parsedIpv6.destination)) {
                                LIVE_TEST_IPV6_FAIL_CLOSED_PACKETS.incrementAndGet();
                            } else if (packet != null
                                    && isLiveTestIpv6ProbeDestination(parsedIpv6.destination)) {
                                LIVE_TEST_IPV6_CAPTURED_PACKETS.incrementAndGet();
                            }
                        } else if (parsedIpv6.nextHeader == Ipv6PacketUtil.NEXT_UDP) {
                            if (packet == null
                                    && isLiveTestIpv6BlockedDestination(parsedIpv6.destination)) {
                                LIVE_TEST_IPV6_UDP_FAIL_CLOSED_PACKETS.incrementAndGet();
                            } else if (packet != null
                                    && isLiveTestIpv6ProbeDestination(parsedIpv6.destination)) {
                                LIVE_TEST_IPV6_UDP_CAPTURED_PACKETS.incrementAndGet();
                            }
                        }
                    }
                    if (packet == null) continue;
                    packetLength = packet.length;
                } else if (version != 4) {
                    continue;
                }
                if (packetLength < 20) continue;
                int ihl = (packet[0] & 0x0F) * 4;
                if (ihl < 20 || packetLength < ihl) continue;
                int totalLen = PacketUtil.readU16(packet, 2);
                if (totalLen < ihl || totalLen > packetLength) continue;
                if (!PacketUtil.isValidIpv4HeaderChecksum(packet, ihl)) continue;

                // IPv4 fragments are not reassembled by this engine. Drop every
                // fragmented datagram (including its first fragment) before
                // interpreting transport headers, rather than misreading fragment
                // payload bytes as TCP/UDP ports and sequence fields.
                int fragmentField = PacketUtil.readU16(packet, 6);
                if ((fragmentField & 0xBFFF) != 0) continue;

                int pktLen = totalLen;
                int proto = packet[9] & 0xFF;
                int srcIp = PacketUtil.readIpInt(packet, 12);
                int dstIp = PacketUtil.readIpInt(packet, 16);

                int transportLength = pktLen - ihl;
                // For IPv6 input, packet is the validated synthetic IPv4 translation.
                // Checksum validation must use that translated packet, not the original
                // IPv6 TUN buffer, whose offsets and pseudo-header are different.
                if (proto == PacketUtil.PROTO_TCP && transportLength >= 20
                        && PacketUtil.isValidTransportChecksum(
                                packet, ihl, transportLength, srcIp, dstIp, PacketUtil.PROTO_TCP)) {
                    handleClientTcp(packet, ihl, pktLen, srcIp, dstIp);
                } else if (proto == PacketUtil.PROTO_UDP && transportLength >= 8
                        && PacketUtil.isValidTransportChecksum(
                                packet, ihl, transportLength, srcIp, dstIp, PacketUtil.PROTO_UDP)) {
                    handleClientUdp(packet, ihl, pktLen, srcIp, dstIp);
                }
            } catch (InterruptedException ie) {
                break;
            } catch (IOException ioe) {
                if (!running) break;
                try { Thread.sleep(15); } catch (InterruptedException ignored) { break; }
            } catch (Exception t) {
                DiagLog.log(vpn, "TUN_READER_ERR", t.getClass().getSimpleName() + ": " + t.getMessage());
            }
        }
    }

    private String resolvePackageForFlow(int protocol, int srcIp, int srcPort, int dstIp, int dstPort) {
        byte[] source6 = ipv6Translator.getIpv6Address(srcIp);
        byte[] destination6 = ipv6Translator.getIpv6Address(dstIp);
        if (source6 != null && destination6 != null) {
            return host.resolvePackageForIpv6Connection(protocol, source6, srcPort, destination6, dstPort);
        }
        return host.resolvePackageForConnection(protocol, srcIp, srcPort, dstIp, dstPort);
    }

    private void handleClientTcp(byte[] pkt, int ipHdrLen, int pktLen, int srcIp, int dstIp) {
        int srcPort = PacketUtil.readU16(pkt, ipHdrLen);
        int dstPort = PacketUtil.readU16(pkt, ipHdrLen + 2);
        long seq = PacketUtil.readU32(pkt, ipHdrLen + 4);
        int tcpHdrLen = ((pkt[ipHdrLen + 12] & 0xF0) >>> 4) * 4;
        if (tcpHdrLen < 20 || ipHdrLen + tcpHdrLen > pktLen) return;
        int flags = pkt[ipHdrLen + 13] & 0x3F;
        int window = PacketUtil.readU16(pkt, ipHdrLen + 14);
        int dataOff = ipHdrLen + tcpHdrLen;
        int dataLen = pktLen - dataOff;

        String key = srcPort + ">" + dstIp + ":" + dstPort;
        TcpSession s = tcpSessions.get(key);

        boolean isSyn = (flags & PacketUtil.TCP_SYN) != 0;
        boolean isRst = (flags & PacketUtil.TCP_RST) != 0;
        boolean isFin = (flags & PacketUtil.TCP_FIN) != 0;

        if (isRst) {
            if (s != null) postToSelector(() -> closeTcpSession(s, false));
            return;
        }

        if (isSyn && (flags & PacketUtil.TCP_ACK) == 0) {
            // Do not attribute an unidentified socket to the foreground app.
            // Unknown ownership receives global policy only; per-app policy is skipped.
            String rawPkg = host.resolvePackageForConnection(PacketUtil.PROTO_TCP, srcIp, srcPort, dstIp, dstPort);
            String pkg = (rawPkg != null) ? rawPkg : "";
            int limit = resolveEffectiveLimitKBps(pkg, true);
            if (store.liveFirewallLogEnabled) {
                String act = limit < 0 ? "BLOCKED" : (limit > 0 ? "THROTTLED" : "ALLOWED");
                store.recordConnectionEvent(pkg, formatTargetHost(dstIp), dstPort, "TCP", act, limit);
            }
            if (limit < 0) {
                byte[] rst = PacketUtil.buildTcpPacket(dstIp, dstPort, srcIp, srcPort, 0, (seq + 1) & 0xFFFFFFFFL,
                        PacketUtil.TCP_RST | PacketUtil.TCP_ACK, 0, null, 0, 0);
                writeTun(rst);
                return;
            }
            if (s != null && !s.closed) {
                // A retransmitted SYN belongs to the existing handshake. Re-send the
                // same SYN-ACK sequence instead of tearing down a live remote socket.
                if (s.connected && !s.handshakeComplete) {
                    long synAckSeq = s.initialServerSeq;
                    byte[] synAck = PacketUtil.buildTcpPacketWithOptions(
                            s.remoteIp, s.remotePort, s.clientIp, s.clientPort,
                            synAckSeq, s.clientNextSeq, PacketUtil.TCP_SYN | PacketUtil.TCP_ACK,
                            65535, synAckOptions(s), null, 0, 0);
                    writeTun(synAck);
                }
                return;
            }
            long initSeq = (rnd.nextInt(0x3FFFFFFF) + 10000L) & 0xFFFFFFFFL;
            TcpSession ns = new TcpSession(key, srcIp, srcPort, dstIp, dstPort, pkg, initSeq);
            ns.clientNextSeq = (seq + 1) & 0xFFFFFFFFL;
            ns.clientWindow = window;
            byte[] synOptions = tcpHdrLen > 20
                    ? java.util.Arrays.copyOfRange(pkt, ipHdrLen + 20, ipHdrLen + tcpHdrLen) : new byte[0];
            ns.clientWindowScale = TcpReliability.parseWindowScale(synOptions);
            ns.clientSackPermitted = TcpReliability.hasSackPermitted(synOptions);
            tcpSessions.put(key, ns);
            recordPeak(peakTcpSessions, tcpSessions.size());
            postToSelector(() -> openTcpRemote(ns));
            return;
        }

        if (s == null || s.closed) {
            if (!isFin) {
                long ack = (seq + Math.max(1, dataLen)) & 0xFFFFFFFFL;
                byte[] rst = PacketUtil.buildTcpPacket(dstIp, dstPort, srcIp, srcPort, 0, ack,
                        PacketUtil.TCP_RST | PacketUtil.TCP_ACK, 0, null, 0, 0);
                writeTun(rst);
            }
            return;
        }

        s.lastActivityMs = System.currentTimeMillis();
        // Complete the synthetic TCP three-way handshake before forwarding
        // application payload or FIN to the remote socket.
        if (!s.handshakeComplete) {
            long ackNumber = PacketUtil.readU32(pkt, ipHdrLen + 8);
            if ((flags & PacketUtil.TCP_ACK) == 0 || ackNumber != s.serverSeq
                    || seq != s.clientNextSeq) {
                if (s.connected) {
                    byte[] synAck = PacketUtil.buildTcpPacketWithOptions(
                            s.remoteIp, s.remotePort, s.clientIp, s.clientPort,
                            s.initialServerSeq, s.clientNextSeq,
                            PacketUtil.TCP_SYN | PacketUtil.TCP_ACK, 65535, synAckOptions(s), null, 0, 0);
                    writeTun(synAck);
                }
                return;
            }
            s.handshakeComplete = true;
            s.clientAckedServerSeq = ackNumber;
            s.clientWindow = s.clientWindowScale >= 0
                    ? (int) Math.min(Integer.MAX_VALUE, (long) window << s.clientWindowScale) : window;
            postToSelector(() -> refreshTcpInterest(s));
        } else if ((flags & PacketUtil.TCP_ACK) != 0
                && PacketUtil.isTcpAckInRange(PacketUtil.readU32(pkt, ipHdrLen + 8),
                        s.clientAckedServerSeq, s.serverSeq)) {
            long ackNumber = PacketUtil.readU32(pkt, ipHdrLen + 8);
            long nowAckMs = System.currentTimeMillis();
            int scaledClientWindow = s.clientWindowScale >= 0
                    ? (int) Math.min(Integer.MAX_VALUE, (long) window << s.clientWindowScale) : window;
            byte[] ackOptions = tcpHdrLen > 20
                    ? java.util.Arrays.copyOfRange(pkt, ipHdrLen + 20, ipHdrLen + tcpHdrLen)
                    : new byte[0];
            long[][] sackBlocks = s.clientSackPermitted
                    ? TcpReliability.parseSackBlocks(ackOptions) : new long[0][];
            s.downloadSender.markSacked(sackBlocks);
            int newlyAcked = s.downloadSender.acknowledge(ackNumber, nowAckMs);
            logLiveTcp("ACK ack=" + ackNumber + " newlyAcked=" + newlyAcked
                    + " inFlight=" + s.downloadSender.inFlightBytes()
                    + " cwnd=" + s.downloadSender.congestionWindowBytes()
                    + " outstanding=" + s.downloadSender.outstandingSegments()
                    + " sackBlocks=" + sackBlocks.length + " window=" + scaledClientWindow);
            if (newlyAcked == 0 && ackNumber == s.clientAckedServerSeq && dataLen == 0) {
                LIVE_TEST_DUP_ACK_CANDIDATES.incrementAndGet();
                if (sackBlocks.length > 0) LIVE_TEST_SACK_DUP_ACKS.incrementAndGet();
                if (s.downloadSender.hasSackedOutstanding()) LIVE_TEST_SACK_DUP_ACKS.incrementAndGet();
                if (scaledClientWindow != s.clientWindow) LIVE_TEST_WINDOW_CHANGED_DUP_ACKS.incrementAndGet();
            }
            if (newlyAcked == 0 && TcpReliability.isFastRetransmitDuplicateAck(ackNumber,
                    s.clientAckedServerSeq, dataLen, scaledClientWindow, s.clientWindow, sackBlocks,
                    s.downloadSender.hasSackedOutstanding())) {
                TcpReliability.Sender.Transmission fastRetry =
                        s.downloadSender.noteDuplicateAck(ackNumber, sackBlocks, nowAckMs);
                if (fastRetry != null) {
                    int retryLimit = accountTcpRetransmission(s, fastRetry.payload.length);
                    if (retryLimit < 0 || s.closed) return;
                    int retryWindow = isWhatsAppExempt(s.pkg) ? 65535 : advertisedWindowFor(retryLimit);
                    byte[] retryPacket = PacketUtil.buildTcpPacket(
                            s.remoteIp, s.remotePort, s.clientIp, s.clientPort,
                            fastRetry.sequence, s.clientNextSeq,
                            PacketUtil.TCP_PSH | PacketUtil.TCP_ACK, retryWindow,
                            fastRetry.payload, 0, fastRetry.payload.length);
                    logLiveTcp("FAST_RETX seq=" + fastRetry.sequence + " bytes=" + fastRetry.payload.length
                            + " inFlight=" + s.downloadSender.inFlightBytes()
                            + " cwnd=" + s.downloadSender.congestionWindowBytes());
                    writeTun(retryPacket);
                    if (LIVE_TEST_DROPPED_TCP_PACKETS.get() > 0
                            && fastRetry.sequence == LIVE_TEST_DROPPED_TCP_SEQUENCE.get()) {
                        LIVE_TEST_FAST_RETRANSMITS.incrementAndGet();
                    }
                    DiagLog.log(vpn, "TCP_FAST_RETRANSMIT", "flow=" + s.key
                            + " bytes=" + fastRetry.payload.length);
                }
            } else if (newlyAcked == 0) {
                s.downloadSender.resetDuplicateAcks();
            }
            if (ackNumber != s.clientAckedServerSeq || scaledClientWindow != s.clientWindow) {
                s.clientAckedServerSeq = ackNumber;
                s.clientWindow = scaledClientWindow;
            }
            // Always re-derive selector interest on any client ACK, even an
            // unchanged duplicate/retransmitted FIN ACK. A read interest that
            // was dropped while the window/cwnd was momentarily closed must
            // not stay dropped forever while the client waits for data.
            postToSelector(() -> refreshTcpInterest(s));
        }

        // Retain the flow after the remote half-close until the client ACKs
        // the synthetic FIN. This prevents dropping the final ACK/close handshake.
        if ((flags & PacketUtil.TCP_ACK) != 0 && s.finFromServer) {
            long clientAck = PacketUtil.readU32(pkt, ipHdrLen + 8);
            if (clientAck == s.serverSeq) {
                s.finFromServerAcked = true;
                if (s.finFromClient) {
                    postToSelector(() -> closeTcpSession(s, false));
                    return;
                }
            }
        }

        if (dataLen > 0) {
            byte[] copy = new byte[dataLen];
            System.arraycopy(pkt, dataOff, copy, 0, dataLen);
            long seqDistance = TcpReliability.distance(s.clientNextSeq, seq);
            if (s.remotePort == 18890 && dataLen > 0) {
                logLiveSoak("CLIENT_DATA seq=" + seq + " len=" + dataLen
                        + " expectedSeq=" + s.clientNextSeq + " seqDistance=" + seqDistance);
            }
            if (seqDistance == 0L) {
                if (!enqueueClientUpload(s, copy)) {
                    sendClientUploadAck(s);
                    return;
                }
                while (s.uploadReassembly.bytes() > 0) {
                    byte[] ready = s.uploadReassembly.peekContiguous(s.clientNextSeq,
                            MAX_TCP_UPLOAD_QUEUE_BYTES);
                    if (ready.length == 0 || !enqueueClientUpload(s, ready)) break;
                    s.uploadReassembly.commit((s.clientNextSeq - ready.length) & 0xFFFFFFFFL,
                            ready.length);
                }
                accountClientUpload(s, copy.length);
                int bufferedBytes = s.clientNextSeq >= seq + dataLen
                        ? (int) Math.min(Integer.MAX_VALUE, TcpReliability.distance((seq + dataLen) & 0xFFFFFFFFL, s.clientNextSeq)) : 0;
                if (bufferedBytes > 0) accountClientUpload(s, bufferedBytes);
                sendClientUploadAck(s);
                postToSelector(() -> enableWriteInterest(s));
            } else if (seqDistance < 0x80000000L) {
                boolean accepted = s.uploadReassembly.offer(s.clientNextSeq, seq, copy);
                sendClientUploadAck(s);
                if (!accepted) DiagLog.log(vpn, "TCP_REASSEMBLY_LIMIT", "flow=" + s.key);
            } else {
                // Duplicate or already acknowledged data: repeat cumulative ACK.
                sendClientUploadAck(s);
            }
        }

        if (isFin && !s.finFromClient) {
            // FIN consumes one sequence number and is valid only immediately after
            // the in-order payload (if any). Never acknowledge an out-of-order FIN.
            long finSequence = (seq + dataLen) & 0xFFFFFFFFL;
            if (finSequence == s.clientNextSeq) {
                s.finFromClient = true;
                s.clientNextSeq = (s.clientNextSeq + 1) & 0xFFFFFFFFL;
                byte[] ackPkt = PacketUtil.buildTcpPacket(
                        s.remoteIp, s.remotePort, s.clientIp, s.clientPort,
                        s.serverSeq, s.clientNextSeq, PacketUtil.TCP_ACK, 65535, null, 0, 0);
                writeTun(ackPkt);
                postToSelector(() -> handleClientFin(s));
            } else {
                int eff = resolveEffectiveLimitKBps(s.pkg, false);
                int advWin = isWhatsAppExempt(s.pkg) ? 65535 : advertisedWindowFor(eff);
                byte[] ackPkt = PacketUtil.buildTcpPacket(
                        s.remoteIp, s.remotePort, s.clientIp, s.clientPort,
                        s.serverSeq, s.clientNextSeq, PacketUtil.TCP_ACK, advWin, null, 0, 0);
                writeTun(ackPkt);
            }
        }
    }

    private static byte[] synAckOptions(TcpSession s) {
        boolean sack = s.clientSackPermitted;
        boolean scale = s.clientWindowScale >= 0;
        if (!sack && !scale) return null;
        if (sack && scale) return new byte[] { 1, 4, 2, 1, 3, 3, 0, 1 };
        if (sack) return new byte[] { 4, 2, 1, 1 };
        return new byte[] { 3, 3, 0, 1 };
    }

    private boolean enqueueClientUpload(TcpSession s, byte[] data) {
        if (data == null || data.length == 0) return true;
        synchronized (s.pendingUpload) {
            if (s.pendingUpload.size() >= MAX_TCP_UPLOAD_QUEUE_PACKETS
                    || s.pendingUploadBytes + data.length > MAX_TCP_UPLOAD_QUEUE_BYTES) return false;
            s.pendingUpload.add(ByteBuffer.wrap(data.clone()));
            s.pendingUploadBytes += data.length;
            s.clientNextSeq = (s.clientNextSeq + data.length) & 0xFFFFFFFFL;
            return true;
        }
    }

    private void accountClientUpload(TcpSession s, int payloadBytes) {
        if (payloadBytes <= 0) return;
        int wireLen = wireBytesTcp(payloadBytes);
        recordTraffic(s.pkg, wireLen);
        int eff = resolveEffectiveLimitKBps(s.pkg, false);
        if (eff < 0) {
            postToSelector(() -> closeTcpSession(s, true));
            return;
        }
        TokenBucket gBucket = getMasterGlobalBucket(s.pkg);
        if (gBucket != null) gBucket.consume(wireLen);
        if (eff > 0) getBucketFor(s.pkg, eff).consume(wireLen);
    }

    private void sendClientUploadAck(TcpSession s) {
        int eff = resolveEffectiveLimitKBps(s.pkg, false);
        int advWin = isWhatsAppExempt(s.pkg) ? 65535 : advertisedWindowFor(eff);
        byte[] options = s.clientSackPermitted
                ? TcpReliability.buildSackOption(s.uploadReassembly.sackBlocks(s.clientNextSeq, 3))
                : null;
        byte[] ackPkt = PacketUtil.buildTcpPacketWithOptions(
                s.remoteIp, s.remotePort, s.clientIp, s.clientPort,
                s.serverSeq, s.clientNextSeq, PacketUtil.TCP_ACK, advWin, options, null, 0, 0);
        writeTun(ackPkt);
    }

    private void handleClientUdp(byte[] pkt, int ipHdrLen, int pktLen, int srcIp, int dstIp) {
        int srcPort = PacketUtil.readU16(pkt, ipHdrLen);
        int dstPort = PacketUtil.readU16(pkt, ipHdrLen + 2);
        int udpLen = PacketUtil.readU16(pkt, ipHdrLen + 4);
        int dataOff = ipHdrLen + 8;
        int dataLen = Math.min(pktLen - dataOff, Math.max(0, udpLen - 8));
        if (dataLen <= 0) return;

        boolean isDns = (dstPort == 53);
        String pkg = host.resolvePackageForConnection(PacketUtil.PROTO_UDP, srcIp, srcPort, dstIp, dstPort);

        if (isDns) {
            // K1: a blocked app gets no DNS at all — no cache answer, no DoH
            // resolution, no forwarded query. Policy is checked before every
            // DNS path, exactly like the TCP SYN path.
            String dnsPkg = (pkg != null) ? pkg : "";
            if (resolveEffectiveLimitKBps(dnsPkg, true) < 0) {
                if (store.liveFirewallLogEnabled) {
                    store.recordConnectionEvent(dnsPkg,
                            PacketUtil.parseDnsQueryDomain(pkt, dataOff, dataLen),
                            53, "DNS", "BLOCKED", -1);
                }
                byte[] nx = PacketUtil.buildDnsNxDomainResponse(pkt, dataOff, dataLen);
                if (nx != null) {
                    writeTun(PacketUtil.buildUdpPacket(dstIp, dstPort, srcIp, srcPort, nx, 0, nx.length));
                }
                return;
            }
            // AAAA queries are forwarded to the configured IPv4 DNS resolver.
            // Returned IPv6 destinations use Android's native route because the
            // VPN intentionally does not claim an IPv6 default route.
            String domain = PacketUtil.parseDnsQueryDomain(pkt, dataOff, dataLen);
            boolean customBlk = domain != null && AdBlockList.isCustomBlocked(domain);
            boolean oemBlk = domain != null && store.systemOemAdBlock && AdBlockList.isOemSystemAdBlocked(domain);
            boolean webBlk = domain != null && store.blockAdsDns && AdBlockList.isBlocked(domain);
            if (customBlk || oemBlk || webBlk) {
                if (oemBlk) store.incBlockedOemAds(); else store.incBlockedAds();
                if (store.liveFirewallLogEnabled && domain != null) {
                    store.recordConnectionEvent(pkg, domain, 53, "DNS", "AD_BLOCKED", -1);
                }
                byte[] nx = PacketUtil.buildDnsNxDomainResponse(pkt, dataOff, dataLen);
                if (nx != null) {
                    writeTun(PacketUtil.buildUdpPacket(dstIp, dstPort, srcIp, srcPort, nx, 0, nx.length));
                }
                return;
            }
            String dnsCacheKey = PacketUtil.dnsQuestionCacheKey(pkt, dataOff, dataLen);
            if (dnsCacheKey != null) {
                CachedDns hit = dnsCache.get(dnsCacheKey);
                if (hit != null && hit.expiresAtMs > System.currentTimeMillis() && hit.response.length >= 12) {
                    byte[] reply = hit.response.clone();
                    reply[0] = pkt[dataOff];
                    reply[1] = pkt[dataOff + 1];
                    store.incDnsCacheHits();
                    writeTun(PacketUtil.buildUdpPacket(dstIp, dstPort, srcIp, srcPort, reply, 0, reply.length));
                    return;
                }
            }
            if (store.dohEnabled && domain != null) {
                byte[] queryCopy = new byte[dataLen];
                System.arraycopy(pkt, dataOff, queryCopy, 0, dataLen);
                final String qDom = domain;
                final String effPkg = (pkg != null && !pkg.isEmpty()) ? pkg : "";
                dohSubmitted.incrementAndGet();
                recordPeak(dohPeakQueue, dohExec.getQueue().size());
                try {
                    dohExec.execute(() -> {
                        long dohStartMs = System.currentTimeMillis();
                        try {
                            resolveOverDohWithFallback(srcIp, srcPort, dstIp, dstPort, effPkg, qDom, queryCopy);
                        } finally {
                            dohLatencyTotalMs.addAndGet(System.currentTimeMillis() - dohStartMs);
                            dohLatencySamples.incrementAndGet();
                        }
                    });
                } catch (RejectedExecutionException saturated) {
                    // Bounded queue full: fail closed with SERVFAIL, never
                    // downgrade to cleartext and never queue without limit.
                    dohRejected.incrementAndGet();
                    DiagLog.log(vpn, "DOH_SATURATED", capacityMetricsSnapshot());
                    byte[] servfail = buildDnsServFailResponse(queryCopy);
                    if (servfail != null) {
                        writeTun(PacketUtil.buildUdpPacket(dstIp, dstPort, srcIp, srcPort,
                                servfail, 0, servfail.length));
                    }
                }
                return;
            }
        }

        // Unknown UDP ownership must not inherit the foreground app's identity.
        String effPkg = (pkg != null) ? pkg : "";
        int limit = resolveEffectiveLimitKBps(effPkg, true);
        if (limit < 0) return;

        // Never drop WhatsApp UDP/QUIC/VoIP call packets!
        boolean waExempt = isWhatsAppExempt(effPkg);
        boolean throttled = !waExempt && ((limit > 0) || (getMasterGlobalBucket(effPkg) != null));
        // QUIC is UDP/443. Honor the user's explicit switch and avoid
        // false-positive blocking of UDP/80 or arbitrary large social-app datagrams.
        if (!isDns && !waExempt && store.blockQuic && throttled && dstPort == 443) {
            store.incBlockedQuic();
            return;
        }

        byte[] payload = new byte[dataLen];
        System.arraycopy(pkt, dataOff, payload, 0, dataLen);
        final int realDstIp = isDns && !ipv6Translator.isSyntheticIpv4(dstIp)
                ? store.getPrimaryDnsInt() : dstIp;
        final String dnsDomain = isDns ? PacketUtil.parseDnsQueryDomain(pkt, dataOff, dataLen) : null;
        String key = srcPort + ">" + dstIp + ":" + dstPort;
        postToSelector(() -> sendUdpToRemote(key, srcIp, srcPort, dstIp, realDstIp, dstPort, effPkg, isDns, dnsDomain, payload));
    }

    // Strict DoH mode: never downgrade to cleartext UDP/53.
    private void resolveOverDohWithFallback(int srcIp, int srcPort, int dstIp, int dstPort,
                                            String pkg, String domain, byte[] dnsQuery) {
        for (String endpoint : store.getDohFallbackEndpointUrls()) {
            try {
                byte[] resp = fetchValidatedDohResponse(endpoint, dnsQuery);
                if (resp == null) continue;
                resp[0] = dnsQuery[0];
                resp[1] = dnsQuery[1];
                store.incDohQueries();
                int rcode = resp[3] & 0x0F;
                if (rcode == 0) {
                    String cacheKey = PacketUtil.dnsQuestionCacheKey(dnsQuery, 0, dnsQuery.length);
                    long ttlMs = PacketUtil.dnsAnswerTtlMillis(resp, 0, resp.length);
                    if (cacheKey != null && ttlMs > 0L) {
                        if (dnsCache.size() > 512) dnsCache.clear();
                        dnsCache.put(cacheKey, new CachedDns(resp.clone(), System.currentTimeMillis() + ttlMs));
                    }
                    indexDnsAnswerIps(domain, resp, resp.length);
                }
                if (store.liveFirewallLogEnabled) {
                    store.recordConnectionEvent(pkg, domain, 443, "DoH", "ALLOWED", 0);
                }
                writeTun(PacketUtil.buildUdpPacket(dstIp, dstPort, srcIp, srcPort,
                        resp, 0, resp.length));
                return;
            } catch (Exception e) {
                // Record provider failure without logging the query name or user traffic.
                DiagLog.log(vpn, "DOH_FAILOVER", "endpoint=" + endpoint
                        + " error=" + e.getClass().getSimpleName());
            }
        }
        // Never downgrade to cleartext UDP/53. Return SERVFAIL only after every
        // configured HTTPS resolver has failed or returned an invalid response.
        byte[] servfail = buildDnsServFailResponse(dnsQuery);
        if (servfail != null) {
            writeTun(PacketUtil.buildUdpPacket(dstIp, dstPort, srcIp, srcPort,
                    servfail, 0, servfail.length));
        }
    }

    private byte[] fetchValidatedDohResponse(String endpoint, byte[] dnsQuery) throws IOException {
        HttpURLConnection conn = null;
        try {
            URL url = new URL(endpoint);
            if (!"https".equalsIgnoreCase(url.getProtocol())) {
                throw new IOException("DoH endpoint must use HTTPS");
            }
            conn = (HttpURLConnection) url.openConnection();
            conn.setInstanceFollowRedirects(false);
            conn.setRequestMethod("POST");
            conn.setConnectTimeout(2200);
            conn.setReadTimeout(2200);
            conn.setDoOutput(true);
            conn.setRequestProperty("Content-Type", "application/dns-message");
            conn.setRequestProperty("Accept", "application/dns-message");
            try (OutputStream os = conn.getOutputStream()) {
                os.write(dnsQuery);
            }
            if (conn.getResponseCode() != 200
                    || !PacketUtil.isDnsMessageContentType(conn.getContentType())) {
                throw new IOException("DoH HTTP status or media type rejected");
            }
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            byte[] tmp = new byte[1024];
            try (InputStream is = conn.getInputStream()) {
                int n;
                while ((n = is.read(tmp)) != -1) {
                    if (n == 0) continue;
                    if (baos.size() + n > 2048) {
                        throw new IOException("DoH response exceeds 2048-byte safety limit");
                    }
                    baos.write(tmp, 0, n);
                }
            }
            byte[] response = baos.toByteArray();
            if (response.length < 12 || !PacketUtil.dnsResponseMatchesQuery(
                    dnsQuery, 0, dnsQuery.length, response, 0, response.length)) {
                throw new IOException("DoH response does not match the original query");
            }
            return response;
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    private static byte[] buildDnsServFailResponse(byte[] query) {
        if (query == null || query.length < 12) return null;
        byte[] response = query.clone();
        // Preserve opcode, RD and CD; set QR, RA and SERVFAIL (RCODE=2).
        response[2] = (byte) ((query[2] & 0x79) | 0x80);
        response[3] = (byte) ((query[3] & 0x10) | 0x80 | 0x02);
        response[6] = 0; response[7] = 0; // ANCOUNT
        response[8] = 0; response[9] = 0; // NSCOUNT
        response[10] = 0; response[11] = 0; // ARCOUNT
        return response;
    }

    /* ==================== SELECTOR THREAD ==================== */
    private void runSelectorLoop() {
        // One IPv4 UDP payload may be as large as 65,507 bytes. Share a full-size
        // datagram buffer; TCP reads still apply their own MSS/window bounds.
        ByteBuffer readBuf = ByteBuffer.allocate(65507);
        long lastCleanupMs = System.currentTimeMillis();

        while (running) {
            try {
                Runnable task;
                while ((task = selectorTasks.poll()) != null) {
                    try { task.run(); } catch (Exception t) { DiagLog.log(vpn, "SELECTOR_TASK_ERR", t.getClass().getSimpleName() + ": " + t.getMessage()); }
                }

                long now = System.currentTimeMillis();
                while (!pausedReads.isEmpty() && pausedReads.peek().resumeAtMs <= now) {
                    ResumeEntry re = pausedReads.poll();
                    TcpSession s = re.session;
                    if (s != null && !s.closed && s.selKey != null && s.selKey.isValid()) {
                        s.readPaused = false;
                        refreshTcpInterest(s);
                    }
                }

                long selectTimeout = store.batterySaverMode ? 5000L : 200L;
                if (!pausedReads.isEmpty()) {
                    long delta = pausedReads.peek().resumeAtMs - now;
                    selectTimeout = Math.max(5L, Math.min(80L, delta));
                }
                if (hasPendingTcpRetransmissions()) selectTimeout = Math.min(selectTimeout, 100L);
                retransmitExpiredTcp(now);
                drainAllUdpQueues();
                if (hasPendingUdpQueues()) selectTimeout = Math.min(selectTimeout, 100L);

                int ready = selector.select(selectTimeout);
                if (ready > 0) {
                    Iterator<SelectionKey> it = selector.selectedKeys().iterator();
                    while (it.hasNext()) {
                        SelectionKey key = it.next();
                        it.remove();
                        if (!key.isValid()) continue;
                        Object att = key.attachment();
                        if (att instanceof TcpSession) {
                            handleTcpSelection(key, (TcpSession) att, readBuf);
                        } else if (att instanceof UdpSession) {
                            handleUdpSelection(key, (UdpSession) att, readBuf);
                        }
                    }
                }

                if (now - lastCleanupMs > 15_000L) {
                    lastCleanupMs = now;
                    recordPeak(peakTcpSessions, tcpSessions.size());
                    recordPeak(peakUdpSessions, udpSessions.size());
                    DiagLog.log(vpn, "CAPACITY_METRICS", capacityMetricsSnapshot());
                    cleanupIdleSessions(now);
                }
            } catch (Exception t) {
                if (!running) break;
                DiagLog.log(vpn, "SELECTOR_ERR", t.getClass().getSimpleName() + ": " + t.getMessage());
                try { Thread.sleep(25L); } catch (InterruptedException ie) { break; }
            }
        }
    }

    private boolean hasPendingTcpRetransmissions() {
        for (TcpSession s : tcpSessions.values()) {
            if (!s.closed && s.handshakeComplete && s.downloadSender.outstandingSegments() > 0) return true;
        }
        return false;
    }

    /**
     * Retransmitted TCP payload is real network usage too. Charge it to both
     * the aggregate and per-app buckets and to quota/background accounting;
     * otherwise packet loss silently bypasses every configured data limit.
     *
     * @return the effective app limit for the advertised receive window, or
     *         -1 when policy closed the flow.
     */
    private int accountTcpRetransmission(TcpSession s, int payloadBytes) {
        int effectiveKBps = resolveEffectiveLimitKBps(s.pkg, false);
        if (effectiveKBps < 0) {
            closeTcpSession(s, true);
            return -1;
        }
        int wireBytes = wireBytesTcp(payloadBytes);
        TokenBucket global = getMasterGlobalBucket(s.pkg);
        if (global != null) global.consume(wireBytes);
        if (effectiveKBps > 0) getBucketFor(s.pkg, effectiveKBps).consume(wireBytes);
        recordTraffic(s.pkg, wireBytes);
        return s.closed ? -1 : effectiveKBps;
    }

    /** Retransmit the oldest unacknowledged download segment when its RTO expires. */
    private void retransmitExpiredTcp(long nowMs) {
        for (TcpSession s : new ArrayList<>(tcpSessions.values())) {
            if (s.closed || !s.handshakeComplete) continue;
            TcpReliability.Sender.Transmission retry = s.downloadSender.pollExpired(nowMs);
            if (retry == null) continue;
            boolean isInjectedLossRetry = LIVE_TEST_DROPPED_TCP_PACKETS.get() > 0
                    && retry.sequence == LIVE_TEST_DROPPED_TCP_SEQUENCE.get();
            int eff = accountTcpRetransmission(s, retry.payload.length);
            if (eff < 0 || s.closed) continue;
            int advWin = isWhatsAppExempt(s.pkg) ? 65535 : advertisedWindowFor(eff);
            byte[] packet = PacketUtil.buildTcpPacket(
                    s.remoteIp, s.remotePort, s.clientIp, s.clientPort,
                    retry.sequence, s.clientNextSeq, PacketUtil.TCP_PSH | PacketUtil.TCP_ACK,
                    advWin, retry.payload, 0, retry.payload.length);
            writeTun(packet);
            if (isInjectedLossRetry) LIVE_TEST_RTO_RETRANSMITS.incrementAndGet();
            DiagLog.log(vpn, "TCP_RETRANSMIT", "flow=" + s.key
                    + " bytes=" + retry.payload.length + " attempt=" + retry.retransmissions);
        }
    }

    private void openTcpRemote(TcpSession s) {
        try {
            if (tcpSessions.size() >= MAX_TCP_SESSIONS) evictOldestTcp();
            SocketChannel ch = SocketChannel.open();
            ch.configureBlocking(false);
            ch.socket().setTcpNoDelay(true);
            boolean waExempt = isWhatsAppExempt(s.pkg);
            int eff = resolveEffectiveLimitKBps(s.pkg, false);
            int sockBuf = waExempt ? 32768 : ((eff > 0 || getMasterGlobalBucket(s.pkg) != null) ? 4096 : 16384);
            try {
                ch.socket().setReceiveBufferSize(sockBuf);
                ch.socket().setSendBufferSize(sockBuf);
            } catch (Exception ignored) {}
            if (!vpn.protect(ch.socket())) {
                ch.close();
                closeTcpSession(s, true);
                return;
            }
            s.channel = ch;
            byte[] remoteIpv6 = ipv6Translator.getIpv6Address(s.remoteIp);
            java.net.InetAddress remoteAddress = remoteIpv6 != null
                    ? java.net.InetAddress.getByAddress(remoteIpv6) : PacketUtil.intToInet4(s.remoteIp);
            InetSocketAddress dst = new InetSocketAddress(remoteAddress, s.remotePort);
            boolean immediate = ch.connect(dst);
            if (immediate) {
                s.selKey = ch.register(selector, 0, s);
                onTcpConnected(s);
            } else {
                s.selKey = ch.register(selector, SelectionKey.OP_CONNECT, s);
            }
        } catch (Exception t) {
            closeTcpSession(s, true);
        }
    }

    private void onTcpConnected(TcpSession s) {
        s.connected = true;
        s.lastActivityMs = System.currentTimeMillis();
        int advWin;
        if (isWhatsAppExempt(s.pkg)) {
            advWin = 65535;
        } else {
            int eff = resolveEffectiveLimitKBps(s.pkg, false);
            int g = store.globalCustomSpeedKBps;
            int tightEff = (g > 0 && (eff <= 0 || g < eff)) ? g : eff;
            advWin = advertisedWindowFor(tightEff);
        }
        byte[] synAck = PacketUtil.buildTcpPacketWithOptions(
                s.remoteIp, s.remotePort, s.clientIp, s.clientPort,
                s.serverSeq, s.clientNextSeq,
                PacketUtil.TCP_SYN | PacketUtil.TCP_ACK, advWin, synAckOptions(s), null, 0, 0);
        s.serverSeq = (s.serverSeq + 1) & 0xFFFFFFFFL;
        writeTun(synAck);
    }

    private void handleTcpSelection(SelectionKey key, TcpSession s, ByteBuffer readBuf) {
        if (s.closed) return;
        try {
            if (key.isConnectable()) {
                if (s.channel.finishConnect()) {
                    key.interestOps(0);
                    onTcpConnected(s);
                }
                return;
            }
            if (key.isWritable()) flushTcpUpload(s);
            if (key.isValid() && key.isReadable()) {
                // Drain several segments per event instead of depending on
                // the selector re-firing for every single MSS.
                for (int i = 0; i < 32 && !s.closed && key.isValid(); i++) {
                    if (!readTcpDownloadThrottled(s, readBuf)) break;
                }
            }
        } catch (Exception t) {
            closeTcpSession(s, true);
        }
    }

    /**
     * Single place that derives TCP selector interest from session state.
     * Selector thread only. Previously handshake/ACK/flush paths each
     * rewrote interestOps from stale snapshots and could drop OP_READ or
     * OP_WRITE permanently, stalling a flow with data waiting upstream.
     */
    private void refreshTcpInterest(TcpSession s) {
        if (s.closed || s.selKey == null || !s.selKey.isValid() || !s.connected) return;
        int ops = 0;
        if (s.handshakeComplete && !s.finFromServer && !s.readPaused) {
            if (PacketUtil.tcpWindowAvailable(s.clientAckedServerSeq, s.serverSeq, s.clientWindow) > 0) {
                ops |= SelectionKey.OP_READ;
            } else {
                // Peer window momentarily closed: timed recheck so OP_READ
                // is restored even if no further client packet arrives.
                s.readPaused = true;
                pausedReads.add(new ResumeEntry(s, System.currentTimeMillis() + 250L));
            }
        }
        if (!s.pendingUpload.isEmpty()) ops |= SelectionKey.OP_WRITE;
        s.selKey.interestOps(ops);
    }

    private void enableWriteInterest(TcpSession s) {
        if (s.closed || s.selKey == null || !s.selKey.isValid() || !s.connected) return;
        refreshTcpInterest(s);
        flushTcpUpload(s);
    }

    private void flushTcpUpload(TcpSession s) {
        if (s.closed || !s.connected || s.channel == null) return;
        try {
            synchronized (s.pendingUpload) {
                while (!s.pendingUpload.isEmpty()) {
                    ByteBuffer bb = s.pendingUpload.peek();
                    int before = bb.remaining();
                    int written = s.channel.write(bb);
                    if (s.remotePort == 18890 && written > 0) {
                        logLiveSoak("UPLOAD_WRITE bytes=" + written + " remainingBefore=" + before
                                + " remainingAfter=" + bb.remaining());
                    }
                    if (bb.hasRemaining()) return;
                    s.pendingUpload.poll();
                    s.pendingUploadBytes = Math.max(0, s.pendingUploadBytes - bb.capacity());
                }
            }
            refreshTcpInterest(s);
            if (s.finFromClient) {
                try { s.channel.shutdownOutput(); } catch (Exception ignored) {}
            }
        } catch (IOException e) {
            closeTcpSession(s, true);
        }
    }

    private void handleClientFin(TcpSession s) {
        if (s.closed) return;
        if (s.pendingUpload.isEmpty() && s.channel != null && s.connected) {
            try { s.channel.shutdownOutput(); } catch (Exception ignored) {}
        }
        if (s.finFromServer && s.finFromServerAcked) closeTcpSession(s, false);
    }

    private boolean readTcpDownloadThrottled(TcpSession s, ByteBuffer readBuf) throws IOException {
        int effKBps = resolveEffectiveLimitKBps(s.pkg, false);
        if (effKBps < 0) {
            closeTcpSession(s, true);
            return false;
        }

        int peerWindowAvailable = PacketUtil.tcpWindowAvailable(
                s.clientAckedServerSeq, s.serverSeq, s.clientWindow);
        long congestionAvailable = s.downloadSender.congestionWindowBytes()
                - s.downloadSender.inFlightBytes();
        int senderBufferAvailable = (int) Math.max(0L,
                TcpReliability.Sender.MAX_OUTSTANDING_BYTES - s.downloadSender.inFlightBytes());
        int windowAvailable = (int) Math.max(0L, Math.min((long) peerWindowAvailable,
                Math.min(congestionAvailable, senderBufferAvailable)));
        if (windowAvailable <= 0) {
            logLiveTcp("READ_PAUSED peerWindow=" + peerWindowAvailable + " congestion=" + congestionAvailable
                    + " senderBuffer=" + senderBufferAvailable + " inFlight=" + s.downloadSender.inFlightBytes());
            // Timed recheck, not a permanent OP_READ drop: cwnd/window can
            // reopen without any further client packet arriving.
            if (s.selKey != null && s.selKey.isValid() && !s.readPaused) {
                s.readPaused = true;
                s.selKey.interestOps(s.selKey.interestOps() & ~SelectionKey.OP_READ);
                pausedReads.add(new ResumeEntry(s, System.currentTimeMillis() + 250L));
            }
            return false;
        }

        int maxToRead = Math.min(TCP_MSS, windowAvailable);
        TokenBucket masterBucket = getMasterGlobalBucket(s.pkg);
        TokenBucket appBucket = (effKBps > 0) ? getBucketFor(s.pkg, effKBps) : null;

        long waitMs = 0L;
        if (masterBucket != null) {
            int gAvail = masterBucket.availableForRead(TCP_MSS + 52) - 52;
            if (gAvail < 256) {
                waitMs = Math.max(waitMs, masterBucket.getWaitMs(Math.min(TCP_MSS, 1024)));
            } else {
                maxToRead = Math.min(maxToRead, gAvail);
            }
        }
        if (appBucket != null) {
            int aAvail = appBucket.availableForRead(TCP_MSS + 52) - 52;
            if (aAvail < 256) {
                waitMs = Math.max(waitMs, appBucket.getWaitMs(Math.min(TCP_MSS, 1024)));
            } else {
                maxToRead = Math.min(maxToRead, aAvail);
            }
        }

        if (waitMs > 0L) {
            if (s.selKey != null && s.selKey.isValid() && !s.readPaused) {
                s.readPaused = true;
                s.selKey.interestOps(s.selKey.interestOps() & ~SelectionKey.OP_READ);
                pausedReads.add(new ResumeEntry(s, System.currentTimeMillis() + waitMs));
            }
            return false;
        }

        readBuf.clear();
        readBuf.limit(Math.max(1, Math.min(Math.min(TCP_MSS, maxToRead), windowAvailable)));
        int n = s.channel.read(readBuf);
        if (s.remotePort == 18890 && n > 0) {
            logLiveSoak("REMOTE_READ bytes=" + n + " serverSeq=" + s.serverSeq
                    + " clientWindow=" + s.clientWindow + " inFlight=" + s.downloadSender.inFlightBytes());
        }
        if (n < 0) {
            logLiveTcp("REMOTE_EOF seq=" + s.serverSeq + " inFlight=" + s.downloadSender.inFlightBytes());
            if (!s.finFromServer) {
                s.finFromServer = true;
                // EOF is level-triggered by the selector; disable reads to avoid
                // spinning while the TCP half-close waits for its peer ACK.
                if (s.selKey != null && s.selKey.isValid()) {
                    s.selKey.interestOps(s.selKey.interestOps() & ~SelectionKey.OP_READ);
                }
                byte[] finPkt = PacketUtil.buildTcpPacket(
                        s.remoteIp, s.remotePort, s.clientIp, s.clientPort,
                        s.serverSeq, s.clientNextSeq,
                        PacketUtil.TCP_FIN | PacketUtil.TCP_ACK, 65535, null, 0, 0);
                s.serverSeq = (s.serverSeq + 1) & 0xFFFFFFFFL;
                writeTun(finPkt);
            }
            // Keep the TCP session alive until the peer ACKs this FIN and
            // completes its own half-close; closing here loses the handshake.
            return false;
        }
        if (n == 0) return false;

        if (s.remotePort == 18888) LIVE_TEST_REMOTE_READ_EVENTS.incrementAndGet();
        if (LIVE_TEST_DROP_NEXT_TCP_PAYLOAD.get()
                && LIVE_TEST_REMOTE_READ_EVENTS.get() < 40) {
            android.util.Log.i("TUN_LIVE_TEST", "LIVE_TCP_REMOTE_READ remotePort=" + s.remotePort
                    + " clientPort=" + s.clientPort + " bytes=" + n
                    + " clientWindow=" + s.clientWindow + " handshake=" + s.handshakeComplete);
        }
        logLiveTcp("REMOTE_DATA seq=" + s.serverSeq + " bytes=" + n
                + " inFlight=" + s.downloadSender.inFlightBytes()
                + " cwnd=" + s.downloadSender.congestionWindowBytes());
        s.lastActivityMs = System.currentTimeMillis();
        int wireLen = wireBytesTcp(n);
        if (masterBucket != null) masterBucket.consume(wireLen);
        if (appBucket != null) appBucket.consume(wireLen);
        recordTraffic(s.pkg, wireLen);

        int advWin;
        if (isWhatsAppExempt(s.pkg)) {
            advWin = 65535;
        } else {
            int g = store.globalCustomSpeedKBps;
            int tightEff = (g > 0 && (effKBps <= 0 || g < effKBps)) ? g : effKBps;
            advWin = advertisedWindowFor(tightEff);
        }
        byte[] dataPkt = PacketUtil.buildTcpPacket(
                s.remoteIp, s.remotePort, s.clientIp, s.clientPort,
                s.serverSeq, s.clientNextSeq,
                PacketUtil.TCP_PSH | PacketUtil.TCP_ACK, advWin,
                readBuf.array(), 0, n);
        byte[] retained = new byte[n];
        System.arraycopy(readBuf.array(), 0, retained, 0, n);
        if (!s.downloadSender.track(s.serverSeq, retained, System.currentTimeMillis())) {
            closeTcpSession(s, true);
            return false;
        }
        s.serverSeq = (s.serverSeq + n) & 0xFFFFFFFFL;
        writeTun(dataPkt);
        return true;
    }

    private void sendUdpToRemote(String key, int srcIp, int srcPort, int origDstIp, int realDstIp, int dstPort,
                                 String pkg, boolean isDns, String dnsDomain, byte[] payload) {
        try {
            UdpSession us = udpSessions.get(key);
            if (us == null) {
                if (udpSessions.size() >= MAX_UDP_SESSIONS) evictOldestUdp();
                DatagramChannel ch = DatagramChannel.open();
                ch.configureBlocking(false);
                if (!vpn.protect(ch.socket())) { ch.close(); return; }
                byte[] remoteIpv6 = ipv6Translator.getIpv6Address(realDstIp);
                java.net.InetAddress remoteAddress = remoteIpv6 != null
                        ? java.net.InetAddress.getByAddress(remoteIpv6) : PacketUtil.intToInet4(realDstIp);
                ch.connect(new InetSocketAddress(remoteAddress, dstPort));
                us = new UdpSession(key, srcIp, srcPort, origDstIp, dstPort, pkg, isDns, dnsDomain);
                us.dnsCacheKey = isDns ? PacketUtil.dnsQuestionCacheKey(payload, 0, payload.length) : null;
                us.channel = ch;
                us.selKey = ch.register(selector, SelectionKey.OP_READ, us);
                udpSessions.put(key, us);
                recordPeak(peakUdpSessions, udpSessions.size());
            } else if (isDns) {
                us.dnsDomain = dnsDomain;
                us.dnsCacheKey = PacketUtil.dnsQuestionCacheKey(payload, 0, payload.length);
            }
            us.lastActivityMs = System.currentTimeMillis();
            if (!us.pendingUpload.offer(payload)) {
                // Bounded backpressure: discard only when the per-flow safety queue is full.
                return;
            }
            drainUdpUpload(us);
        } catch (Exception t) {
            DiagLog.log(vpn, "UDP_OPEN_ERR", t.getClass().getSimpleName() + ": " + t.getMessage());
        }
    }

    private void handleUdpSelection(SelectionKey key, UdpSession us, ByteBuffer readBuf) {
        try {
            if (key.isWritable()) drainUdpUpload(us);
            if (!key.isReadable()) return;
            readBuf.clear();
            int n = us.channel.read(readBuf);
            if (n <= 0) return;
            us.lastActivityMs = System.currentTimeMillis();

            if (us.isDns && us.dnsDomain != null && n >= 12 && n <= 512) {
                int rcode = readBuf.array()[3] & 0x0F;
                if (rcode == 0) {
                    long ttlMs = PacketUtil.dnsAnswerTtlMillis(readBuf.array(), 0, n);
                    if (us.dnsCacheKey != null && ttlMs > 0L) {
                        if (dnsCache.size() > 512) dnsCache.clear();
                        byte[] copy = new byte[n];
                        System.arraycopy(readBuf.array(), 0, copy, 0, n);
                        dnsCache.put(us.dnsCacheKey, new CachedDns(copy, System.currentTimeMillis() + ttlMs));
                    }
                    indexDnsAnswerIps(us.dnsDomain, readBuf.array(), n);
                }
            }
            byte[] payload = new byte[n];
            System.arraycopy(readBuf.array(), 0, payload, 0, n);
            if (!us.pendingDownload.offer(payload)) {
                // Disable reads on either packet-count or byte-budget overflow.
                if (us.selKey != null && us.selKey.isValid()) {
                    us.selKey.interestOps(us.selKey.interestOps() & ~SelectionKey.OP_READ);
                }
                udpDownloadQueueOverflows++;
                if ((udpDownloadQueueOverflows % 100L) == 1L) {
                    DiagLog.log(vpn, "UDP_QUEUE", "download queue overflow count=" + udpDownloadQueueOverflows);
                }
                return;
            }
            if (us.pendingDownload.size() >= MAX_UDP_QUEUE_PACKETS
                    || us.pendingDownload.bytes() >= MAX_UDP_QUEUE_BYTES) {
                if (us.selKey != null && us.selKey.isValid())
                    us.selKey.interestOps(us.selKey.interestOps() & ~SelectionKey.OP_READ);
            }
            drainUdpDownload(us);
        } catch (Exception t) {
            closeUdpSession(us);
        }
    }

    // Returns -1 when blocked, 0 while waiting for tokens, and 1 when the packet may pass.
    private int udpQuotaState(UdpSession us, int wireBytes) {
        if (us.isDns || isWhatsAppExempt(us.pkg)) return 1;
        int eff = resolveEffectiveLimitKBps(us.pkg, false);
        if (eff < 0) return -1;
        TokenBucket global = getMasterGlobalBucket(us.pkg);
        TokenBucket app = eff > 0 ? getBucketFor(us.pkg, eff) : null;
        if (global != null && global.availableForRead(wireBytes) < wireBytes) return 0;
        if (app != null && app.availableForRead(wireBytes) < wireBytes) return 0;
        return 1;
    }

    private void consumeUdpQuota(UdpSession us, int wireBytes) {
        if (us.isDns || isWhatsAppExempt(us.pkg)) return;
        int eff = resolveEffectiveLimitKBps(us.pkg, false);
        TokenBucket global = getMasterGlobalBucket(us.pkg);
        TokenBucket app = eff > 0 ? getBucketFor(us.pkg, eff) : null;
        if (global != null) global.consume(wireBytes);
        if (app != null) app.consume(wireBytes);
    }

    private void drainUdpUpload(UdpSession us) {
        if (us == null || us.channel == null || !us.channel.isOpen()) return;
        while (!us.pendingUpload.isEmpty()) {
            byte[] packet = us.pendingUpload.peekFirst();
            int wireBytes = packet.length + 28;
            int state = udpQuotaState(us, wireBytes);
            if (state < 0) { closeUdpSession(us); return; }
            if (state == 0) break;
            try {
                int sent = us.channel.write(ByteBuffer.wrap(packet));
                if (sent <= 0) {
                    if (us.selKey != null && us.selKey.isValid())
                        us.selKey.interestOps(us.selKey.interestOps() | SelectionKey.OP_WRITE);
                    return;
                }
                us.pendingUpload.pollFirst();
                consumeUdpQuota(us, wireBytes);
                recordTraffic(us.pkg, wireBytes);
                us.lastActivityMs = System.currentTimeMillis();
            } catch (IOException e) {
                closeUdpSession(us);
                return;
            }
        }
        if (us.selKey != null && us.selKey.isValid())
            us.selKey.interestOps(us.selKey.interestOps() & ~SelectionKey.OP_WRITE);
    }

    private void drainUdpDownload(UdpSession us) {
        if (us == null || us.pendingDownload.isEmpty()) return;
        while (!us.pendingDownload.isEmpty()) {
            byte[] packet = us.pendingDownload.peekFirst();
            int wireBytes = packet.length + 28;
            int state = udpQuotaState(us, wireBytes);
            if (state < 0) { closeUdpSession(us); return; }
            if (state == 0) break;
            us.pendingDownload.pollFirst();
            if (us.pendingDownload.size() <= UDP_QUEUE_LOW_WATER_PACKETS
                    && us.pendingDownload.bytes() <= UDP_QUEUE_LOW_WATER_BYTES
                    && us.selKey != null && us.selKey.isValid()) {
                us.selKey.interestOps(us.selKey.interestOps() | SelectionKey.OP_READ);
            }
            byte[] tunPacket = PacketUtil.buildUdpPacket(
                    us.remoteIp, us.remotePort, us.clientIp, us.clientPort,
                    packet, 0, packet.length);
            writeTun(tunPacket);
            consumeUdpQuota(us, wireBytes);
            recordTraffic(us.pkg, wireBytes);
            us.lastActivityMs = System.currentTimeMillis();
        }
    }

    private void drainAllUdpQueues() {
        for (UdpSession us : new ArrayList<>(udpSessions.values())) {
            drainUdpUpload(us);
            drainUdpDownload(us);
        }
    }

    private boolean hasPendingUdpQueues() {
        for (UdpSession us : udpSessions.values()) {
            if (!us.pendingUpload.isEmpty() || !us.pendingDownload.isEmpty()) return true;
        }
        return false;
    }

    private void closeTcpSession(TcpSession s, boolean sendRst) {
        if (s == null || s.closed) return;
        s.closed = true;
        tcpSessions.remove(s.key);
        if (sendRst) {
            byte[] rst = PacketUtil.buildTcpPacket(
                    s.remoteIp, s.remotePort, s.clientIp, s.clientPort,
                    s.serverSeq, s.clientNextSeq, PacketUtil.TCP_RST | PacketUtil.TCP_ACK, 0, null, 0, 0);
            writeTun(rst);
        }
        try { if (s.selKey != null) s.selKey.cancel(); } catch (Exception ignored) {}
        try { if (s.channel != null) s.channel.close(); } catch (Exception ignored) {}
    }

    private void closeUdpSession(UdpSession us) {
        if (us == null) return;
        us.pendingUpload.clear();
        us.pendingDownload.clear();
        // clear() resets packet count and byte accounting atomically.
        udpSessions.remove(us.key);
        try { if (us.selKey != null) us.selKey.cancel(); } catch (Exception ignored) {}
        try { if (us.channel != null) us.channel.close(); } catch (Exception ignored) {}
    }

    private void evictOldestTcp() {
        TcpSession oldest = null;
        for (TcpSession s : tcpSessions.values()) {
            if (oldest == null || s.lastActivityMs < oldest.lastActivityMs) oldest = s;
        }
        if (oldest != null) {
            tcpSessionEvictions.incrementAndGet();
            DiagLog.log(vpn, "TCP_SESSION_EVICTED", capacityMetricsSnapshot());
            closeTcpSession(oldest, false);
        }
    }

    private void evictOldestUdp() {
        UdpSession oldest = null;
        for (UdpSession u : udpSessions.values()) {
            if (oldest == null || u.lastActivityMs < oldest.lastActivityMs) oldest = u;
        }
        if (oldest != null) {
            udpSessionEvictions.incrementAndGet();
            DiagLog.log(vpn, "UDP_SESSION_EVICTED", capacityMetricsSnapshot());
            closeUdpSession(oldest);
        }
    }

    private void cleanupIdleSessions(long now) {
        for (TcpSession s : new ArrayList<>(tcpSessions.values())) {
            if (now - s.lastActivityMs > TCP_IDLE_MS) closeTcpSession(s, false);
        }
        for (UdpSession u : new ArrayList<>(udpSessions.values())) {
            if (now - u.lastActivityMs > UDP_IDLE_MS) closeUdpSession(u);
        }
    }

    private void closeAllSessions() {
        for (TcpSession s : new ArrayList<>(tcpSessions.values())) closeTcpSession(s, false);
        for (UdpSession u : new ArrayList<>(udpSessions.values())) closeUdpSession(u);
        tcpSessions.clear();
        udpSessions.clear();
        pausedReads.clear();
    }
}
