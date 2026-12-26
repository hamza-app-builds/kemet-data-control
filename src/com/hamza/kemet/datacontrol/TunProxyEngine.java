package com.hamza.kemet.datacontrol;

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
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.Random;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 3araby Data Saver v5.0 PRO — Pure-Java NIO Layer-3/4 Userspace NAT, DoH & Smart Firewall Engine.
 *  - Instant Foreground Reconnect after Screen-Off/Unlock (zero stale background blocks!)
 *  - Dual-Layer DNS AdBlocker + Phone OEM System AdBlocker (Oppo/Samsung/Xiaomi/Realme)
 *  - Encrypted DNS-over-HTTPS (DoH RFC 8484) with 0ms LRU Cache & UDP fallback
 *  - Live Firewall Connection Log with reverse DNS hostname tracking
 *  - Gaming Ping Booster, Emergency Last-50MB, Clear Call Mode, Auto-Freeze Burst, Per-SSID & Kids Safe Mode
 */
public final class TunProxyEngine {

    public interface HostCallbacks {
        String resolvePackageForConnection(int protocol, int srcIp, int srcPort, int dstIp, int dstPort);
        boolean isScreenOn();
        boolean isOnWifi();
        boolean isInActiveCall();
        boolean isWithinUnlockGrace();
        String getForegroundPackage();
        String forceRefreshForegroundPackage();
        boolean isRecentlyForeground(String pkg);
        String getCurrentWifiSsid();
        void onQuotaAlert(String pkg, int pct);
        void onBackgroundThiefAlert(String pkg, double bgMb);
        void onAutoFreezeBurst(String pkg, int burstMb);
    }

    private static final int MAX_TCP_SESSIONS = 420;
    private static final int MAX_UDP_SESSIONS = 256;
    private static final int TCP_MSS = 1360;
    private static final long TCP_IDLE_MS = 65_000L;
    private static final long UDP_IDLE_MS = 35_000L;

    private final VpnService vpn;
    private final ParcelFileDescriptor tunFd;
    private final RuleStore store;
    private final HostCallbacks host;
    private final Random rnd = new Random();

    private final Object tunWriteLock = new Object();
    private FileInputStream tunIn;
    private FileOutputStream tunOut;
    private Selector selector;

    private volatile boolean running = false;
    private Thread readerThread;
    private Thread selectorThread;
    private final ExecutorService dohExec = Executors.newFixedThreadPool(3);

    private final ConcurrentHashMap<String, TcpSession> tcpSessions = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, UdpSession> udpSessions = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, TokenBucket> bucketsByPkg = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, CachedDns> dnsCache = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Integer, String> ipToDomainCache = new ConcurrentHashMap<>();
    private final TokenBucket globalFallbackBucket;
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
        long serverSeq;
        int clientWindow = 65535;
        boolean connected = false;
        boolean closed = false;
        boolean finFromClient = false;
        boolean finFromServer = false;
        boolean readPaused = false;
        long lastActivityMs = System.currentTimeMillis();
        final ConcurrentLinkedQueue<ByteBuffer> pendingUpload = new ConcurrentLinkedQueue<>();

        TcpSession(String key, int cIp, int cPort, int rIp, int rPort, String pkg, long initServerSeq) {
            this.key = key;
            this.clientIp = cIp;
            this.clientPort = cPort;
            this.remoteIp = rIp;
            this.remotePort = rPort;
            this.pkg = pkg;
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
        DatagramChannel channel;
        SelectionKey selKey;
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
        this.globalFallbackBucket = new TokenBucket(store.defaultThrottleKBps);
    }

    public void start() throws IOException {
        running = true;
        tunIn = new FileInputStream(tunFd.getFileDescriptor());
        tunOut = new FileOutputStream(tunFd.getFileDescriptor());
        selector = Selector.open();

        selectorThread = new Thread(this::runSelectorLoop, "KemetVpnSelector");
        selectorThread.setPriority(Thread.MAX_PRIORITY - 1);
        selectorThread.start();

        readerThread = new Thread(this::runTunReaderLoop, "KemetVpnTunReader");
        readerThread.setPriority(Thread.MAX_PRIORITY - 1);
        readerThread.start();
    }

    public void stop() {
        running = false;
        dohExec.shutdownNow();
        if (selector != null) selector.wakeup();
        if (readerThread != null) readerThread.interrupt();
        if (selectorThread != null) selectorThread.interrupt();
        closeAllSessions();
        try { if (selector != null) selector.close(); } catch (Exception ignored) {}
        try { if (tunIn != null) tunIn.close(); } catch (Exception ignored) {}
        try { if (tunOut != null) tunOut.close(); } catch (Exception ignored) {}
    }

    /** Called immediately on ACTION_SCREEN_ON / ACTION_USER_PRESENT so active apps reconnect in <1ms! */
    public void onScreenUnlocked() {
        postToSelector(() -> {
            while (!pausedReads.isEmpty()) {
                ResumeEntry re = pausedReads.poll();
                TcpSession s = re != null ? re.session : null;
                if (s != null && !s.closed && s.selKey != null && s.selKey.isValid()) {
                    s.readPaused = false;
                    s.selKey.interestOps(s.selKey.interestOps() | SelectionKey.OP_READ);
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
                    RuleStore.AppRule r = store.getRule(s.pkg);
                    if (r == null || !r.exemptBgLock) {
                        closeTcpSession(s, true);
                    }
                }
            }
        });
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
        synchronized (tunWriteLock) {
            try { tunOut.write(packet); } catch (IOException ignored) {}
        }
    }

    private void postToSelector(Runnable r) {
        selectorTasks.add(r);
        if (selector != null) selector.wakeup();
    }

    /**
     * Bulletproof foreground/background classifier (v5.0):
     * Never falsely marks an open foreground app (Opera, Facebook, etc.) as background right after unlock!
     */
    private boolean isAppInBackground(String pkg, boolean allowFreshPoll) {
        if (!host.isScreenOn()) return true;
        if (pkg == null || pkg.isEmpty()) return false;
        if (host.isRecentlyForeground(pkg)) return false;
        String fg = host.getForegroundPackage();
        if (fg == null || fg.isEmpty()) return false; // UsageStats unavailable or indeterminate -> NEVER block!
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
     * Effective policy for package (v5.0 PRO):
     *   -1     = BLOCK (Cut-Net / Frozen / Emergency-excluded / Gaming-excluded / Strict BG Lock)
     *    0     = UNLIMITED
     *   16     = WHATSAPP BACKGROUND MESSAGES-ONLY LITE (~128 kbps)
     *   32     = CLEAR CALL BACKGROUND THROTTLE
     *   45     = VIDEO 180p LOCK (~360 kbps)
     *   >=16   = GLOBAL CUSTOM SPEED or PER-APP THROTTLE KB/s
     */
    private int resolveEffectiveLimitKBps(String pkg, boolean isNewConnection) {
        RuleStore.AppRule rule = (pkg != null && !pkg.isEmpty()) ? store.getRule(pkg) : null;

        // 1) Permanent Cut-Internet (MODE_BLOCK) & Frozen (MODE_FROZEN) block 100% on BOTH Mobile Data & Wi-Fi!
        if (rule != null && (RuleStore.MODE_FROZEN.equals(rule.mode) || RuleStore.MODE_BLOCK.equals(rule.mode))) {
            return -1;
        }

        // 2) Emergency "Last 50 MB" Mode (WhatsApp text 16K + Maps + Phone/Calls ONLY!)
        if (store.emergency50mbEnabled) {
            if (RuleStore.isWhatsAppPkg(pkg)) return RuleStore.WA_BG_LITE_KBPS;
            if (RuleStore.isEmergencyAllowedPkg(pkg)) return 64;
            store.incBlockedBg();
            return -1;
        }

        boolean inBg = isAppInBackground(pkg, isNewConnection);

        // 3) Gaming Ping Booster: if foreground app is a game -> give game UNLIMITED & cut all background apps!
        if (store.gamingModeEnabled && host.isScreenOn()) {
            String fg = host.getForegroundPackage();
            if (RuleStore.isGamePkg(fg)) {
                if (pkg != null && pkg.equals(fg)) return 0; // Maximum speed & zero throttle for the game!
                if (inBg && (rule == null || !rule.exemptBgLock)) {
                    store.incBlockedBg();
                    return -1;
                }
            }
        }

        // 4) Clear Voice/Video Call Priority Mode: during active VoIP/voice call, prioritize chat/call apps!
        if (store.clearCallModeEnabled && host.isInActiveCall()) {
            if (RuleStore.isChatPkg(pkg)) return 0;
            return 32; // Squeeze background/non-call apps to 32 KB/s so call stays crystal clear!
        }

        // 5) Auto-Update & Google Play Services background guard on Mobile Data
        if (!host.isOnWifi() && store.blockAutoUpdatesMobile && RuleStore.isAutoUpdatePkg(pkg)) {
            if (inBg || !pkg.equals("com.google.android.gms")) {
                store.incBlockedBg();
                return -1;
            }
        }

        // 6) Per-Wi-Fi SSID Auto Rules (when enabled & on Wi-Fi)
        String ssidOverride = host.isOnWifi() ? store.getSsidRule(host.getCurrentWifiSsid()) : "";
        if ("unlimited".equals(ssidOverride)) {
            return 0;
        }

        // 7) Independent Wi-Fi & Mobile Data switches
        if (host.isOnWifi() && !store.throttleOnWifi && ssidOverride.isEmpty()) {
            return 0;
        }
        if (!host.isOnWifi() && !store.throttleOnMobile) {
            return 0;
        }

        // 8) Strict Background Lock + WhatsApp Background Messages-Only Lite (16 KB/s)
        boolean schedActive = store.isInsideScheduleWindow();
        boolean ssidStrictBg = "strict_bg".equals(ssidOverride);
        if (inBg) {
            if (store.waBgLiteMode && RuleStore.isWhatsAppPkg(pkg)) {
                return RuleStore.WA_BG_LITE_KBPS;
            }
            boolean exempt = (rule != null && rule.exemptBgLock);
            if (!exempt && (store.strictBackgroundLock || ssidStrictBg || schedActive || (!host.isScreenOn() && store.screenOffBlock))) {
                store.incBlockedBg();
                return -1;
            }
            if (rule != null && RuleStore.MODE_FOREGROUND_ONLY.equals(rule.mode)) {
                store.incBlockedBg();
                return -1;
            }
        }

        // 9) Kids Safe Mode -> 180p video cap on all social/browsers
        if (store.kidsSafeModeEnabled && RuleStore.isSocialOrBrowserPkg(pkg)) {
            return RuleStore.VIDEO_180P_KBPS;
        }

        // 10) Per-App Daily MB Quota check
        if (pkg != null && store.isOverDailyCap(pkg)) {
            if (rule != null && RuleStore.CAP_ACTION_BLOCK.equals(rule.onCapAction)) return -1;
            return TokenBucket.MIN_THROTTLE_KBPS;
        }

        // 11) Monthly Data Budget Guard
        if (store.isOverDailyGlobalBudget()) {
            if (RuleStore.isSocialOrBrowserPkg(pkg)) return RuleStore.VIDEO_180P_KBPS;
            return TokenBucket.MIN_THROTTLE_KBPS;
        }

        // 12) Per-SSID speed overrides
        if ("video_180p".equals(ssidOverride) && RuleStore.isSocialOrBrowserPkg(pkg)) {
            return RuleStore.VIDEO_180P_KBPS;
        }
        if ("throttle_100".equals(ssidOverride)) {
            return TokenBucket.MIN_THROTTLE_KBPS;
        }

        // 13) Hotspot Cap Guard
        if (store.hotspotGuardEnabled && store.hotspotCapKBps > 0) {
            if (inBg) return Math.min(store.hotspotCapKBps, 64);
            return store.hotspotCapKBps;
        }

        // 14) Global Custom Device Speed Override
        if (store.globalCustomSpeedKBps > 0) {
            int gSpd = Math.max(RuleStore.WA_BG_LITE_KBPS, store.globalCustomSpeedKBps);
            if ((store.force180pSocial || schedActive) && RuleStore.isSocialOrBrowserPkg(pkg)) {
                return Math.min(gSpd, RuleStore.VIDEO_180P_KBPS);
            }
            return gSpd;
        }

        // 15) Global 180p Video Lock for Social & Browsers
        if ((store.force180pSocial || schedActive) && (RuleStore.isSocialOrBrowserPkg(pkg) || pkg == null || pkg.isEmpty())) {
            return RuleStore.VIDEO_180P_KBPS;
        }

        if (rule != null) {
            if (RuleStore.MODE_VIDEO_180P.equals(rule.mode)) return RuleStore.VIDEO_180P_KBPS;
            if (RuleStore.MODE_THROTTLE.equals(rule.mode)) return Math.max(RuleStore.WA_BG_LITE_KBPS, rule.limitKBps);
            if (RuleStore.MODE_FOREGROUND_ONLY.equals(rule.mode)) return 0;
            if (RuleStore.MODE_UNLIMITED.equals(rule.mode)) return 0;
        }

        if ("home".equals(store.activeProfile)) return 0;
        return Math.max(TokenBucket.MIN_THROTTLE_KBPS, store.defaultThrottleKBps);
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
        return ((dstIp >>> 24) & 0xFF) + "." + ((dstIp >>> 16) & 0xFF) + "."
                + ((dstIp >>> 8) & 0xFF) + "." + (dstIp & 0xFF);
    }

    /** Parses IPv4 A record answer IPs from a DNS response to populate Live Firewall Log hostnames. */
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
        } catch (Throwable ignored) {}
    }

    /* ==================== TUN READER LOOP ==================== */
    private void runTunReaderLoop() {
        byte[] buf = new byte[32768];
        while (running) {
            try {
                int len = tunIn.read(buf);
                if (len <= 0) { Thread.sleep(5); continue; }
                if (len < 20) continue;
                if (((buf[0] >>> 4) & 0x0F) != 4) continue;

                int ihl = (buf[0] & 0x0F) * 4;
                if (ihl < 20 || len < ihl) continue;
                int totalLen = PacketUtil.readU16(buf, 2);
                int pktLen = Math.min(len, totalLen);
                int proto = buf[9] & 0xFF;
                int srcIp = PacketUtil.readIpInt(buf, 12);
                int dstIp = PacketUtil.readIpInt(buf, 16);

                if (proto == PacketUtil.PROTO_TCP && pktLen >= ihl + 20) {
                    handleClientTcp(buf, ihl, pktLen, srcIp, dstIp);
                } else if (proto == PacketUtil.PROTO_UDP && pktLen >= ihl + 8) {
                    handleClientUdp(buf, ihl, pktLen, srcIp, dstIp);
                }
            } catch (InterruptedException ie) {
                break;
            } catch (IOException ioe) {
                if (!running) break;
                try { Thread.sleep(15); } catch (InterruptedException ignored) { break; }
            } catch (Throwable ignored) {}
        }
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
            String rawPkg = host.resolvePackageForConnection(PacketUtil.PROTO_TCP, srcIp, srcPort, dstIp, dstPort);
            String pkg = (rawPkg != null && !rawPkg.isEmpty()) ? rawPkg : (host.isScreenOn() ? host.getForegroundPackage() : "");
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
            if (s != null) {
                if (!s.connected) return;
                TcpSession old = s;
                postToSelector(() -> closeTcpSession(old, false));
            }
            long initSeq = (rnd.nextInt(0x3FFFFFFF) + 10000L) & 0xFFFFFFFFL;
            TcpSession ns = new TcpSession(key, srcIp, srcPort, dstIp, dstPort, pkg, initSeq);
            ns.clientNextSeq = (seq + 1) & 0xFFFFFFFFL;
            ns.clientWindow = Math.max(4096, window);
            tcpSessions.put(key, ns);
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
        if (window > 0) s.clientWindow = window;

        if (dataLen > 0) {
            long diff = (seq - s.clientNextSeq) & 0xFFFFFFFFL;
            if (diff == 0) {
                byte[] copy = new byte[dataLen];
                System.arraycopy(pkt, dataOff, copy, 0, dataLen);
                s.clientNextSeq = (s.clientNextSeq + dataLen) & 0xFFFFFFFFL;
                s.pendingUpload.add(ByteBuffer.wrap(copy));
                recordTraffic(s.pkg, dataLen);
                int eff = resolveEffectiveLimitKBps(s.pkg, false);
                if (eff < 0) {
                    postToSelector(() -> closeTcpSession(s, true));
                    return;
                }
                if (eff > 0) getBucketFor(s.pkg, eff).consume(dataLen);

                byte[] ackPkt = PacketUtil.buildTcpPacket(
                        s.remoteIp, s.remotePort, s.clientIp, s.clientPort,
                        s.serverSeq, s.clientNextSeq, PacketUtil.TCP_ACK, 65535, null, 0, 0);
                writeTun(ackPkt);
                postToSelector(() -> enableWriteInterest(s));
            } else {
                byte[] ackPkt = PacketUtil.buildTcpPacket(
                        s.remoteIp, s.remotePort, s.clientIp, s.clientPort,
                        s.serverSeq, s.clientNextSeq, PacketUtil.TCP_ACK, 65535, null, 0, 0);
                writeTun(ackPkt);
            }
        }

        if (isFin && !s.finFromClient) {
            s.finFromClient = true;
            s.clientNextSeq = (s.clientNextSeq + 1) & 0xFFFFFFFFL;
            byte[] ackPkt = PacketUtil.buildTcpPacket(
                    s.remoteIp, s.remotePort, s.clientIp, s.clientPort,
                    s.serverSeq, s.clientNextSeq, PacketUtil.TCP_ACK, 65535, null, 0, 0);
            writeTun(ackPkt);
            postToSelector(() -> handleClientFin(s));
        }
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
            if (PacketUtil.isDnsAaaaQuery(pkt, dataOff, dataLen)) {
                byte[] nodata = PacketUtil.buildDnsEmptyNoDataResponse(pkt, dataOff, dataLen);
                if (nodata != null) {
                    writeTun(PacketUtil.buildUdpPacket(dstIp, dstPort, srcIp, srcPort, nodata, 0, nodata.length));
                }
                return;
            }
            String domain = PacketUtil.parseDnsQueryDomain(pkt, dataOff, dataLen);
            boolean customBlk = domain != null && AdBlockList.isCustomBlocked(domain);
            boolean oemBlk = domain != null && (store.systemOemAdBlock || store.kidsSafeModeEnabled) && AdBlockList.isOemSystemAdBlocked(domain);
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
            // Instant 0ms Local DNS Cache hit
            if (domain != null) {
                CachedDns hit = dnsCache.get(domain);
                if (hit != null && hit.expiresAtMs > System.currentTimeMillis() && hit.response.length >= 12) {
                    byte[] reply = hit.response.clone();
                    reply[0] = pkt[dataOff];
                    reply[1] = pkt[dataOff + 1];
                    store.incDnsCacheHits();
                    writeTun(PacketUtil.buildUdpPacket(dstIp, dstPort, srcIp, srcPort, reply, 0, reply.length));
                    return;
                }
            }
            // Encrypted DNS-over-HTTPS (DoH RFC 8484) when enabled!
            if (store.dohEnabled && domain != null) {
                byte[] queryCopy = new byte[dataLen];
                System.arraycopy(pkt, dataOff, queryCopy, 0, dataLen);
                final String qDom = domain;
                final String effPkg = (pkg != null && !pkg.isEmpty()) ? pkg : "";
                dohExec.execute(() -> resolveOverDohWithFallback(srcIp, srcPort, dstIp, dstPort, effPkg, qDom, queryCopy));
                return;
            }
        }

        String effPkg = (pkg != null && !pkg.isEmpty()) ? pkg : (host.isScreenOn() ? host.getForegroundPackage() : "");
        int limit = resolveEffectiveLimitKBps(effPkg, true);
        if (limit < 0) return;

        // Drop QUIC (UDP/443) whenever throttling OR 180p lock is active -> forces TCP/443 strict pacing!
        if (dstPort == 443 && (store.blockQuic || store.force180pSocial || store.kidsSafeModeEnabled) && limit > 0) {
            store.incBlockedQuic();
            return;
        }

        byte[] payload = new byte[dataLen];
        System.arraycopy(pkt, dataOff, payload, 0, dataLen);
        final int realDstIp = isDns ? store.getPrimaryDnsInt() : dstIp;
        final String dnsDomain = isDns ? PacketUtil.parseDnsQueryDomain(pkt, dataOff, dataLen) : null;
        String key = srcPort + ">" + dstIp + ":" + dstPort;
        postToSelector(() -> sendUdpToRemote(key, srcIp, srcPort, dstIp, realDstIp, dstPort, effPkg, isDns, dnsDomain, payload));
    }

    /** Executes RFC 8484 DNS-over-HTTPS query (app sockets bypass VPN automatically); falls back to UDP on timeout. */
    private void resolveOverDohWithFallback(int srcIp, int srcPort, int dstIp, int dstPort,
                                            String pkg, String domain, byte[] dnsQuery) {
        HttpURLConnection conn = null;
        try {
            URL url = new URL(store.getDohEndpointUrl());
            conn = (HttpURLConnection) url.openConnection();
            conn.setRequestMethod("POST");
            conn.setConnectTimeout(2200);
            conn.setReadTimeout(2200);
            conn.setDoOutput(true);
            conn.setRequestProperty("Content-Type", "application/dns-message");
            conn.setRequestProperty("Accept", "application/dns-message");
            try (OutputStream os = conn.getOutputStream()) {
                os.write(dnsQuery);
            }
            if (conn.getResponseCode() == 200) {
                ByteArrayOutputStream baos = new ByteArrayOutputStream();
                byte[] tmp = new byte[1024];
                try (InputStream is = conn.getInputStream()) {
                    int r;
                    while ((r = is.read(tmp)) > 0 && baos.size() < 2048) baos.write(tmp, 0, r);
                }
                byte[] resp = baos.toByteArray();
                if (resp.length >= 12) {
                    resp[0] = dnsQuery[0];
                    resp[1] = dnsQuery[1];
                    store.incDohQueries();
                    int rcode = resp[3] & 0x0F;
                    if (rcode == 0) {
                        if (dnsCache.size() > 512) dnsCache.clear();
                        dnsCache.put(domain, new CachedDns(resp.clone(), System.currentTimeMillis() + 300_000L));
                        indexDnsAnswerIps(domain, resp, resp.length);
                    }
                    if (store.liveFirewallLogEnabled) {
                        store.recordConnectionEvent(pkg, domain, 443, "DoH", "ALLOWED", 0);
                    }
                    writeTun(PacketUtil.buildUdpPacket(dstIp, dstPort, srcIp, srcPort, resp, 0, resp.length));
                    return;
                }
            }
        } catch (Throwable ignored) {
        } finally {
            if (conn != null) try { conn.disconnect(); } catch (Exception ignored) {}
        }
        // Seamless fallback to standard UDP DNS so browsing NEVER stalls!
        final int realDstIp = store.getPrimaryDnsInt();
        String key = srcPort + ">" + dstIp + ":" + dstPort;
        postToSelector(() -> sendUdpToRemote(key, srcIp, srcPort, dstIp, realDstIp, dstPort, pkg, true, domain, dnsQuery));
    }

    /* ==================== SELECTOR THREAD ==================== */
    private void runSelectorLoop() {
        ByteBuffer readBuf = ByteBuffer.allocate(16384);
        long lastCleanupMs = System.currentTimeMillis();

        while (running) {
            try {
                Runnable task;
                while ((task = selectorTasks.poll()) != null) {
                    try { task.run(); } catch (Throwable ignored) {}
                }

                long now = System.currentTimeMillis();
                while (!pausedReads.isEmpty() && pausedReads.peek().resumeAtMs <= now) {
                    ResumeEntry re = pausedReads.poll();
                    TcpSession s = re.session;
                    if (s != null && !s.closed && s.selKey != null && s.selKey.isValid()) {
                        s.readPaused = false;
                        s.selKey.interestOps(s.selKey.interestOps() | SelectionKey.OP_READ);
                    }
                }

                long selectTimeout = store.batterySaverMode ? 5000L : 200L;
                if (!pausedReads.isEmpty()) {
                    long delta = pausedReads.peek().resumeAtMs - now;
                    selectTimeout = Math.max(5L, Math.min(80L, delta));
                }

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
                    cleanupIdleSessions(now);
                }
            } catch (Throwable ignored) {
                if (!running) break;
            }
        }
    }

    private void openTcpRemote(TcpSession s) {
        try {
            if (tcpSessions.size() > MAX_TCP_SESSIONS) evictOldestTcp();
            SocketChannel ch = SocketChannel.open();
            ch.configureBlocking(false);
            ch.socket().setTcpNoDelay(true);
            try { ch.socket().setReceiveBufferSize(8192); } catch (Exception ignored) {}
            if (!vpn.protect(ch.socket())) {
                ch.close();
                closeTcpSession(s, true);
                return;
            }
            s.channel = ch;
            InetSocketAddress dst = new InetSocketAddress(PacketUtil.intToInet4(s.remoteIp), s.remotePort);
            boolean immediate = ch.connect(dst);
            if (immediate) {
                s.selKey = ch.register(selector, SelectionKey.OP_READ, s);
                onTcpConnected(s);
            } else {
                s.selKey = ch.register(selector, SelectionKey.OP_CONNECT, s);
            }
        } catch (Throwable t) {
            closeTcpSession(s, true);
        }
    }

    private void onTcpConnected(TcpSession s) {
        s.connected = true;
        s.lastActivityMs = System.currentTimeMillis();
        int eff = resolveEffectiveLimitKBps(s.pkg, false);
        int advWin = (eff > 0 && eff <= 100) ? 8192 : 32768;
        byte[] synAck = PacketUtil.buildTcpPacket(
                s.remoteIp, s.remotePort, s.clientIp, s.clientPort,
                s.serverSeq, s.clientNextSeq,
                PacketUtil.TCP_SYN | PacketUtil.TCP_ACK, advWin, null, 0, 0);
        s.serverSeq = (s.serverSeq + 1) & 0xFFFFFFFFL;
        writeTun(synAck);
    }

    private void handleTcpSelection(SelectionKey key, TcpSession s, ByteBuffer readBuf) {
        if (s.closed) return;
        try {
            if (key.isConnectable()) {
                if (s.channel.finishConnect()) {
                    key.interestOps(SelectionKey.OP_READ | (s.pendingUpload.isEmpty() ? 0 : SelectionKey.OP_WRITE));
                    onTcpConnected(s);
                }
                return;
            }
            if (key.isWritable()) flushTcpUpload(s);
            if (key.isValid() && key.isReadable()) readTcpDownloadThrottled(s, readBuf);
        } catch (Throwable t) {
            closeTcpSession(s, true);
        }
    }

    private void enableWriteInterest(TcpSession s) {
        if (s.closed || s.selKey == null || !s.selKey.isValid() || !s.connected) return;
        s.selKey.interestOps(s.selKey.interestOps() | SelectionKey.OP_WRITE);
        flushTcpUpload(s);
    }

    private void flushTcpUpload(TcpSession s) {
        if (s.closed || !s.connected || s.channel == null) return;
        try {
            while (!s.pendingUpload.isEmpty()) {
                ByteBuffer bb = s.pendingUpload.peek();
                s.channel.write(bb);
                if (bb.hasRemaining()) return;
                s.pendingUpload.poll();
            }
            if (s.selKey != null && s.selKey.isValid()) {
                s.selKey.interestOps(s.selKey.interestOps() & ~SelectionKey.OP_WRITE);
            }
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
        if (s.finFromServer) closeTcpSession(s, false);
    }

    private void readTcpDownloadThrottled(TcpSession s, ByteBuffer readBuf) throws IOException {
        int effKBps = resolveEffectiveLimitKBps(s.pkg, false);
        if (effKBps < 0) {
            closeTcpSession(s, true);
            return;
        }

        int maxToRead = TCP_MSS;
        TokenBucket bucket = null;
        if (effKBps > 0) {
            bucket = getBucketFor(s.pkg, effKBps);
            int avail = bucket.availableForRead(TCP_MSS);
            if (avail < 256) {
                long waitMs = bucket.getWaitMs(Math.min(TCP_MSS, 1024));
                if (s.selKey != null && s.selKey.isValid() && !s.readPaused) {
                    s.readPaused = true;
                    s.selKey.interestOps(s.selKey.interestOps() & ~SelectionKey.OP_READ);
                    pausedReads.add(new ResumeEntry(s, System.currentTimeMillis() + waitMs));
                }
                return;
            }
            maxToRead = Math.min(TCP_MSS, avail);
        }

        readBuf.clear();
        readBuf.limit(maxToRead);
        int n = s.channel.read(readBuf);
        if (n < 0) {
            if (!s.finFromServer) {
                s.finFromServer = true;
                byte[] finPkt = PacketUtil.buildTcpPacket(
                        s.remoteIp, s.remotePort, s.clientIp, s.clientPort,
                        s.serverSeq, s.clientNextSeq,
                        PacketUtil.TCP_FIN | PacketUtil.TCP_ACK, 65535, null, 0, 0);
                s.serverSeq = (s.serverSeq + 1) & 0xFFFFFFFFL;
                writeTun(finPkt);
            }
            closeTcpSession(s, false);
            return;
        }
        if (n == 0) return;

        s.lastActivityMs = System.currentTimeMillis();
        if (bucket != null) bucket.consume(n);
        recordTraffic(s.pkg, n);

        byte[] dataPkt = PacketUtil.buildTcpPacket(
                s.remoteIp, s.remotePort, s.clientIp, s.clientPort,
                s.serverSeq, s.clientNextSeq,
                PacketUtil.TCP_PSH | PacketUtil.TCP_ACK, 65535,
                readBuf.array(), 0, n);
        s.serverSeq = (s.serverSeq + n) & 0xFFFFFFFFL;
        writeTun(dataPkt);
    }

    private void sendUdpToRemote(String key, int srcIp, int srcPort, int origDstIp, int realDstIp, int dstPort,
                                 String pkg, boolean isDns, String dnsDomain, byte[] payload) {
        try {
            UdpSession us = udpSessions.get(key);
            if (us == null) {
                if (udpSessions.size() > MAX_UDP_SESSIONS) evictOldestUdp();
                DatagramChannel ch = DatagramChannel.open();
                ch.configureBlocking(false);
                if (!vpn.protect(ch.socket())) { ch.close(); return; }
                ch.connect(new InetSocketAddress(PacketUtil.intToInet4(realDstIp), dstPort));
                us = new UdpSession(key, srcIp, srcPort, origDstIp, dstPort, pkg, isDns, dnsDomain);
                us.channel = ch;
                us.selKey = ch.register(selector, SelectionKey.OP_READ, us);
                udpSessions.put(key, us);
            } else if (dnsDomain != null) {
                us.dnsDomain = dnsDomain;
            }
            us.lastActivityMs = System.currentTimeMillis();
            us.channel.write(ByteBuffer.wrap(payload));
            recordTraffic(pkg, payload.length);
        } catch (Throwable ignored) {}
    }

    private void handleUdpSelection(SelectionKey key, UdpSession us, ByteBuffer readBuf) {
        try {
            readBuf.clear();
            readBuf.limit(4096);
            int n = us.channel.read(readBuf);
            if (n <= 0) return;
            us.lastActivityMs = System.currentTimeMillis();

            if (us.isDns && us.dnsDomain != null && n >= 12 && n <= 512) {
                int rcode = readBuf.array()[3] & 0x0F;
                if (rcode == 0) {
                    if (dnsCache.size() > 512) dnsCache.clear();
                    byte[] copy = new byte[n];
                    System.arraycopy(readBuf.array(), 0, copy, 0, n);
                    dnsCache.put(us.dnsDomain, new CachedDns(copy, System.currentTimeMillis() + 300_000L));
                    indexDnsAnswerIps(us.dnsDomain, copy, n);
                }
            } else if (!us.isDns) {
                int eff = resolveEffectiveLimitKBps(us.pkg, false);
                if (eff < 0) return;
                if (eff > 0) {
                    TokenBucket b = getBucketFor(us.pkg, eff);
                    if (b.availableForRead(n) <= 0) return;
                    b.consume(n);
                }
            }
            recordTraffic(us.pkg, n);
            byte[] resp = PacketUtil.buildUdpPacket(
                    us.remoteIp, us.remotePort, us.clientIp, us.clientPort,
                    readBuf.array(), 0, n);
            writeTun(resp);
        } catch (Throwable t) {
            closeUdpSession(us);
        }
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
        udpSessions.remove(us.key);
        try { if (us.selKey != null) us.selKey.cancel(); } catch (Exception ignored) {}
        try { if (us.channel != null) us.channel.close(); } catch (Exception ignored) {}
    }

    private void evictOldestTcp() {
        TcpSession oldest = null;
        for (TcpSession s : tcpSessions.values()) {
            if (oldest == null || s.lastActivityMs < oldest.lastActivityMs) oldest = s;
        }
        if (oldest != null) closeTcpSession(oldest, false);
    }

    private void evictOldestUdp() {
        UdpSession oldest = null;
        for (UdpSession u : udpSessions.values()) {
            if (oldest == null || u.lastActivityMs < oldest.lastActivityMs) oldest = u;
        }
        if (oldest != null) closeUdpSession(oldest);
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
