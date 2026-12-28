package com.hamza.kemet.throttle;

import android.app.Activity;
import android.content.Intent;
import android.net.VpnService;
import android.os.Build;
import android.os.Bundle;
import android.util.Log;
import java.io.ByteArrayOutputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/** CI-only live TUN probe. The manifest protects this activity with android.permission.DUMP. */
public final class TunLiveProbeActivity extends Activity {
    private static final String TAG = "TUN_LIVE_TEST";
    private static final int TCP_PORT = 18888;
    private static final int UDP_PORT = 18889;
    private static final int TCP_SOAK_PORT = 18890;
    private static final long SOAK_DURATION_MS = 600_000L;
    private static final int EXPECTED_TCP_BYTES = 256 * 1024;
    private static final String EXTRA_RECOVERY_ONLY = "recovery_only";
    private volatile boolean stopAfterRecovery = false;

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        boolean recoveryOnly = getIntent() != null
                && getIntent().getBooleanExtra(EXTRA_RECOVERY_ONLY, false);
        boolean soakOnly = getIntent() != null
                && getIntent().getBooleanExtra("soak_only", false);
        stopAfterRecovery = getIntent() != null
                && getIntent().getBooleanExtra("stop_after_recovery", false);
        Runnable task = soakOnly ? this::runStabilitySoak
                : (recoveryOnly ? this::runProcessRecoveryProbe : this::runLiveProbe);
        new Thread(task, soakOnly ? "LiveTunStabilitySoak"
                : (recoveryOnly ? "LiveTunRecoveryProbe" : "LiveTunProbe")).start();
    }

    private void runLiveProbe() {
        boolean leaveVpnRunningForProcessRestart = false;
        String result;
        int tcpBytes = -1;
        int udpBytes = -1;
        try {
            try {
                testProxyTlsPinning();
            } catch (Exception tlsError) {
                Log.i(TAG, "TLS_PIN_TEST=FAIL " + tlsError.getClass().getSimpleName()
                        + ": " + tlsError.getMessage());
                throw tlsError;
            }
            if (VpnService.prepare(this) != null) {
                throw new IllegalStateException("VPN consent not granted by emulator app-op setup");
            }
            long previousTunGeneration = DataThrottleVpnService.vpnStartGeneration;
            Intent start = new Intent(this, DataThrottleVpnService.class)
                    .setAction(DataThrottleVpnService.ACTION_START)
                    .putExtra(DataThrottleVpnService.EXTRA_TEST_INCLUDE_SELF, true);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(start);
            else startService(start);

            long startDeadline = System.currentTimeMillis() + 20_000L;
            while ((!DataThrottleVpnService.isRunning
                    || !DataThrottleVpnService.liveTunTestReady
                    || DataThrottleVpnService.vpnStartGeneration <= previousTunGeneration)
                    && System.currentTimeMillis() < startDeadline) {
                Thread.sleep(200L);
            }
            if (!DataThrottleVpnService.isRunning || !DataThrottleVpnService.liveTunTestReady
                    || DataThrottleVpnService.vpnStartGeneration <= previousTunGeneration) {
                throw new IllegalStateException("A fresh live-test VPN TUN generation did not become ready");
            }

            probeIpv6TunCapture();
            TunProxyEngine.armLiveTestLossInjection();
            tcpBytes = probeTcp();
            Log.i(TAG, "TCP_PROBE=PASS bytes=" + tcpBytes);
            udpBytes = probeUdp();
            Log.i(TAG, "UDP_PROBE=PASS bytes=" + udpBytes);
            long fastDeadline = System.currentTimeMillis() + 8_000L;
            while (TunProxyEngine.getLiveTestFastRetransmitCount() == 0
                    && TunProxyEngine.getLiveTestRtoRetransmitCount() == 0
                    && System.currentTimeMillis() < fastDeadline) Thread.sleep(100L);

            int dropped = TunProxyEngine.getLiveTestDroppedPacketCount();
            int fastRetransmits = TunProxyEngine.getLiveTestFastRetransmitCount();
            int rtoRetransmits = TunProxyEngine.getLiveTestRtoRetransmitCount();
            if (tcpBytes != EXPECTED_TCP_BYTES) throw new IllegalStateException("TCP payload mismatch: " + tcpBytes);
            if (udpBytes <= 0) throw new IllegalStateException("UDP echo was empty");
            if (dropped != 1) throw new IllegalStateException("Expected one live TUN TCP loss, observed " + dropped);
            if (fastRetransmits < 1 && rtoRetransmits < 1) throw new IllegalStateException(
                    "No live TCP retransmission (fast or RTO) after injected loss"
                            + " DUP_ACK_CANDIDATES=" + TunProxyEngine.getLiveTestDuplicateAckCandidateCount()
                            + " SACK_DUP_ACKS=" + TunProxyEngine.getLiveTestSackDuplicateAckCount()
                            + " WINDOW_CHANGED_DUP_ACKS=" + TunProxyEngine.getLiveTestWindowChangedDuplicateAckCount());
            probePerAppRateCap();
            result = "TUN_LIVE_TEST=PASS TCP_BYTES=" + tcpBytes + " UDP_BYTES=" + udpBytes
                    + " DROPPED_TCP=" + dropped + " FAST_RETRANSMITS=" + fastRetransmits
                    + " RTO_RETRANSMITS=" + rtoRetransmits;
            leaveVpnRunningForProcessRestart = true;
        } catch (Exception error) {
            Log.e(TAG, "Live TUN/TLS probe failed", error);
            result = "TUN_LIVE_TEST=FAIL " + error.getClass().getSimpleName() + ": " + error.getMessage()
                    + " TCP_BYTES=" + tcpBytes + " UDP_BYTES=" + udpBytes
                    + " DROPPED_AFTER_PAYLOADS=" + TunProxyEngine.getLiveTestPayloadsPassedBeforeDrop()
                    + " DROPPED_TCP=" + TunProxyEngine.getLiveTestDroppedPacketCount()
                    + " FAST_RETRANSMITS=" + TunProxyEngine.getLiveTestFastRetransmitCount()
                    + " RTO_RETRANSMITS=" + TunProxyEngine.getLiveTestRtoRetransmitCount()
                    + " DUP_ACK_CANDIDATES=" + TunProxyEngine.getLiveTestDuplicateAckCandidateCount()
                    + " SACK_DUP_ACKS=" + TunProxyEngine.getLiveTestSackDuplicateAckCount()
                    + " WINDOW_CHANGED_DUP_ACKS=" + TunProxyEngine.getLiveTestWindowChangedDuplicateAckCount();
        } finally {
            if (!leaveVpnRunningForProcessRestart) {
                try {
                    Intent stop = new Intent(this, DataThrottleVpnService.class)
                            .setAction(DataThrottleVpnService.ACTION_STOP);
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(stop);
                    else startService(stop);
                } catch (Exception ignored) {}
            }
        }

        writeResult(result);
        Log.i(TAG, result);
        if (leaveVpnRunningForProcessRestart) {
            // The CI host terminates this app process via ActivityManager's crash command.
            // Keep the sticky VPN service alive until that external kill for deterministic recovery.
            Log.i(TAG, "PROCESS_RECOVERY_ARMED");
            runOnUiThread(this::finish);
            return;
        }
        runOnUiThread(this::finish);
    }

    /** Keeps one real TCP session alive through TUN while checking service generation for ten minutes. */
    private void runStabilitySoak() {
        String result;
        int exchanges = 0;
        long started = System.currentTimeMillis();
        long generation = -1L;
        try {
            if (VpnService.prepare(this) != null) {
                throw new IllegalStateException("VPN consent not granted for stability soak");
            }
            long previousGeneration = DataThrottleVpnService.vpnStartGeneration;
            Intent start = new Intent(this, DataThrottleVpnService.class)
                    .setAction(DataThrottleVpnService.ACTION_START)
                    .putExtra(DataThrottleVpnService.EXTRA_TEST_INCLUDE_SELF, true);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(start);
            else startService(start);
            long readyDeadline = System.currentTimeMillis() + 20_000L;
            while ((!DataThrottleVpnService.isRunning || !DataThrottleVpnService.liveTunTestReady
                    || DataThrottleVpnService.vpnStartGeneration <= previousGeneration)
                    && System.currentTimeMillis() < readyDeadline) {
                Thread.sleep(200L);
            }
            if (!DataThrottleVpnService.isRunning || !DataThrottleVpnService.liveTunTestReady
                    || DataThrottleVpnService.vpnStartGeneration <= previousGeneration) {
                throw new IllegalStateException("VPN TUN did not become ready for stability soak");
            }
            generation = DataThrottleVpnService.vpnStartGeneration;
            try (Socket socket = new Socket()) {
                socket.connect(new InetSocketAddress("10.0.2.2", TCP_SOAK_PORT), 8_000);
                socket.setSoTimeout(15_000);
                InputStream in = socket.getInputStream();
                OutputStream out = socket.getOutputStream();
                long soakStart = System.currentTimeMillis();
                while (System.currentTimeMillis() - soakStart < SOAK_DURATION_MS) {
                    if (!DataThrottleVpnService.isRunning || !DataThrottleVpnService.liveTunTestReady
                            || DataThrottleVpnService.vpnStartGeneration != generation) {
                        throw new IllegalStateException("VPN service/TUN generation changed during persistent TCP soak");
                    }
                    out.write("PING".getBytes(StandardCharsets.US_ASCII));
                    out.flush();
                    byte[] reply = new byte[4];
                    int offset = 0;
                    while (offset < reply.length) {
                        int n = in.read(reply, offset, reply.length - offset);
                        if (n < 0) throw new java.io.EOFException("Persistent TCP soak peer closed early");
                        offset += n;
                    }
                    if (!Arrays.equals(reply, "PONG".getBytes(StandardCharsets.US_ASCII))) {
                        throw new IllegalStateException("Persistent TCP soak echo mismatch");
                    }
                    exchanges++;
                    Thread.sleep(10_000L);
                }
            }
            long elapsed = System.currentTimeMillis() - started;
            result = "TUN_STABILITY_SOAK=PASS durationMs=" + elapsed
                    + " exchanges=" + exchanges + " generation=" + generation;
        } catch (Exception error) {
            Log.e(TAG, "Persistent TUN stability soak failed", error);
            result = "TUN_STABILITY_SOAK=FAIL " + error.getClass().getSimpleName()
                    + ": " + error.getMessage() + " exchanges=" + exchanges
                    + " generation=" + generation;
        } finally {
            try {
                Intent stop = new Intent(this, DataThrottleVpnService.class)
                        .setAction(DataThrottleVpnService.ACTION_STOP);
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(stop);
                else startService(stop);
            } catch (Exception ignored) {}
        }
        writeResult(result);
        Log.i(TAG, result);
        runOnUiThread(this::finish);
    }

    /** Re-checks real TCP/UDP traffic after Android restarts the sticky VPN service process. */
    private void runProcessRecoveryProbe() {
        String result;
        try {
            long deadline = System.currentTimeMillis() + 25_000L;
            while ((!DataThrottleVpnService.isRunning || !DataThrottleVpnService.liveTunTestReady
                    || DataThrottleVpnService.vpnStartGeneration <= 0L)
                    && System.currentTimeMillis() < deadline) {
                Thread.sleep(200L);
            }
            if (!DataThrottleVpnService.isRunning || !DataThrottleVpnService.liveTunTestReady
                    || DataThrottleVpnService.vpnStartGeneration <= 0L) {
                throw new IllegalStateException("Sticky VPN service did not recover a fresh TUN after process death");
            }
            if (stopAfterRecovery) {
                long upstreamDeadline = System.currentTimeMillis() + 30_000L;
                while (!NetworkStateHelper.hasRealInternet(this)
                        && System.currentTimeMillis() < upstreamDeadline) {
                    Thread.sleep(250L);
                }
                if (!NetworkStateHelper.hasRealInternet(this)) {
                    throw new IllegalStateException("Restored physical network is not validated: "
                            + NetworkStateHelper.describeNetworks(this));
                }
                // TUN readiness can precede Wi-Fi validation during airplane-mode exit.
                Thread.sleep(750L);
            }
            int tcp = probeTcp();
            int udp = probeUdp();
            if (tcp != EXPECTED_TCP_BYTES || udp <= 0) {
                throw new IllegalStateException("Recovered TUN traffic mismatch TCP=" + tcp + " UDP=" + udp);
            }
            result = (stopAfterRecovery ? "TUN_NETWORK_RECOVERY=PASS" : "TUN_PROCESS_RECOVERY=PASS")
                    + " TCP_BYTES=" + tcp + " UDP_BYTES=" + udp
                    + " GENERATION=" + DataThrottleVpnService.vpnStartGeneration;
        } catch (Exception error) {
            Log.e(TAG, "VPN process recovery probe failed", error);
            result = (stopAfterRecovery ? "TUN_NETWORK_RECOVERY=FAIL " : "TUN_PROCESS_RECOVERY=FAIL ")
                    + error.getClass().getSimpleName() + ": " + error.getMessage();
        } finally {
            if (stopAfterRecovery) {
                try {
                    Intent stop = new Intent(this, DataThrottleVpnService.class)
                            .setAction(DataThrottleVpnService.ACTION_STOP);
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(stop);
                    else startService(stop);
                } catch (Exception ignored) {}
            }
        }
        writeResult(result);
        Log.i(TAG, result);
        runOnUiThread(this::finish);
    }

    private void testProxyTlsPinning() throws Exception {
        RuleStore store = RuleStore.get(this);
        store.hotspotLegacyCleartextEnabled = false;
        if (HotspotProxyServer.isRunning) {
            throw new IllegalStateException("Hotspot proxy already running before isolated TLS integration test");
        }
        HotspotProxyServer proxy = new HotspotProxyServer(this, store,
                (java.net.Inet4Address) InetAddress.getByAddress(new byte[] { 127, 0, 0, 1 }), 0);
        try {
            if (!proxy.start() || !proxy.isTlsRunning()) {
                throw new IllegalStateException("Production hotspot TLS listener failed to start");
            }
            int port = proxy.getTlsPort();
            String pin = proxy.getTlsFingerprint();
            if (port <= 0 || pin == null || pin.isEmpty()) {
                throw new IllegalStateException("Production hotspot TLS listener did not expose its port/pin");
            }

            boolean rejected = false;
            String wrongPin = "0000000000000000000000000000000000000000000000000000000000000000";
            try {
                javax.net.ssl.SSLSocket unexpected =
                        ProxyTlsIdentity.connectPinned("127.0.0.1", port, wrongPin);
                unexpected.close();
            } catch (javax.net.ssl.SSLException expected) {
                rejected = true;
            }
            if (!rejected) throw new IllegalStateException("Hotspot TLS listener accepted a mismatched certificate pin");

            String token = store.getHotspotProxyToken();
            String badAuth = android.util.Base64.encodeToString(
                    "mahbas:wrong-test-token".getBytes(StandardCharsets.UTF_8), android.util.Base64.NO_WRAP);
            String goodAuth = android.util.Base64.encodeToString(
                    ("mahbas:" + token).getBytes(StandardCharsets.UTF_8), android.util.Base64.NO_WRAP);
            String badStatus = sendPinnedProxyConnect(port, pin, badAuth);
            if (!badStatus.startsWith("HTTP/1.1 407")) {
                throw new IllegalStateException("Hotspot TLS listener did not reject bad proxy credentials: " + badStatus);
            }
            // Correct credentials pass the production proxy auth gate. The private
            // loopback destination is then rejected by its SSRF guard (502), proving
            // the authenticated request reached the real proxy handler without egress.
            String goodStatus = sendPinnedProxyConnect(port, pin, goodAuth);
            if (!goodStatus.startsWith("HTTP/1.1 502")) {
                throw new IllegalStateException("Hotspot TLS listener did not accept pinned/authenticated request before SSRF guard: " + goodStatus);
            }
            probeHotspotTlsConcurrency(proxy, port, pin, goodAuth);
            Log.i(TAG, "TLS_HOTSPOT_E2E=PASS REAL_LISTENER ACCEPT_PIN REJECT_WRONG_PIN REJECT_BAD_AUTH ACCEPT_GOOD_AUTH");
            Log.i(TAG, "TLS_PIN_TEST=PASS ACCEPT_MATCHING_PIN REJECT_MISMATCHED_PIN");
        } finally {
            proxy.stop();
        }
    }

    /** Stress the production TLS listener with eight simultaneous authenticated clients. */
    private void probeHotspotTlsConcurrency(HotspotProxyServer proxy, int port,
                                            String pin, String authorization) throws Exception {
        final int clients = 8;
        java.util.concurrent.ExecutorService workers =
                java.util.concurrent.Executors.newFixedThreadPool(clients);
        java.util.concurrent.CountDownLatch start = new java.util.concurrent.CountDownLatch(1);
        java.util.List<java.util.concurrent.Future<String>> results = new java.util.ArrayList<>();
        try {
            for (int i = 0; i < clients; i++) {
                results.add(workers.submit(() -> {
                    start.await();
                    return sendPinnedProxyConnect(port, pin, authorization);
                }));
            }
            start.countDown();
            for (java.util.concurrent.Future<String> result : results) {
                String status = result.get(10, java.util.concurrent.TimeUnit.SECONDS);
                if (!status.startsWith("HTTP/1.1 502")) {
                    throw new IllegalStateException("Concurrent hotspot TLS client did not reach authenticated proxy handler: "
                            + status);
                }
            }
            if (!proxy.isTlsRunning() || !HotspotProxyServer.isRunning) {
                throw new IllegalStateException("Hotspot TLS listener stopped during concurrent client load");
            }
            Log.i(TAG, "HOTSPOT_TLS_STABILITY=PASS concurrentClients=" + clients
                    + " authenticatedRequests=" + clients + " listenerRemainedRunning=true");
        } finally {
            start.countDown();
            workers.shutdownNow();
        }
    }

    private String sendPinnedProxyConnect(int port, String pin, String authorization) throws Exception {
        try (javax.net.ssl.SSLSocket client = ProxyTlsIdentity.connectPinned("127.0.0.1", port, pin)) {
            client.setSoTimeout(5000);
            String request = "CONNECT 127.0.0.1:1 HTTP/1.1\r\n"
                    + "Host: 127.0.0.1:1\r\n"
                    + "Proxy-Authorization: Basic " + authorization + "\r\n\r\n";
            client.getOutputStream().write(request.getBytes(StandardCharsets.US_ASCII));
            client.getOutputStream().flush();
            ByteArrayOutputStream line = new ByteArrayOutputStream();
            int value;
            while ((value = client.getInputStream().read()) != -1) {
                if (value == '\n') break;
                if (value != '\r') line.write(value);
                if (line.size() > 512) throw new IllegalStateException("Oversized proxy status line");
            }
            return line.toString("US-ASCII");
        }
    }

    private void probeIpv6TunCapture() throws Exception {
        assertActiveVpnIpv6DefaultRoute();
        TunProxyEngine.armLiveTestIpv6CaptureProbe();
        Socket socket = null;
        try {
            android.net.ConnectivityManager cm = (android.net.ConnectivityManager)
                    getSystemService(CONNECTIVITY_SERVICE);
            android.net.Network vpnNetwork = cm != null ? cm.getActiveNetwork() : null;
            if (vpnNetwork == null) {
                throw new IllegalStateException("Active VPN network disappeared before IPv6 socket creation");
            }
            // Create the socket from the VPN Network's factory, not the process default.
            // This forces Android's network-bound socket routing on emulator images whose
            // physical wlan0 network has no global IPv6 default route.
            socket = vpnNetwork.getSocketFactory().createSocket();
            try {
                socket.connect(new InetSocketAddress(
                        InetAddress.getByName("2606:4700:4700::1111"), 443), 2500);
            } catch (java.io.IOException expectedUnreachableGlobalAddress) {
                Log.i(TAG, "IPV6_PROBE_CONNECT=EXPECTED_UPSTREAM_UNAVAILABLE "
                        + expectedUnreachableGlobalAddress.getClass().getSimpleName());
            }
            // The kernel may report ConnectException before the TUN reader thread has
            // drained the SYN from its descriptor. Wait for the observed translation, not
            // for Internet reachability, while retaining a hard upper bound on the probe.
            long captureDeadline = System.currentTimeMillis() + 1_500L;
            while (TunProxyEngine.getLiveTestIpv6CapturedPacketCount() < 1
                    && System.currentTimeMillis() < captureDeadline) Thread.sleep(50L);
            int captured = TunProxyEngine.getLiveTestIpv6CapturedPacketCount();
            if (captured < 1) {
                throw new IllegalStateException("Global IPv6 TCP packet did not enter the active TUN translator; captured="
                        + captured + " vpnNetwork=" + vpnNetwork);
            }
            Log.i(TAG, "IPV6_TUN_CAPTURE=PASS translatedPackets=" + captured + " route=::/0");
        } finally {
            TunProxyEngine.disarmLiveTestIpv6CaptureProbe();
            if (socket != null) try { socket.close(); } catch (Exception ignored) {}
        }
        probeIpv6FailClosed();
    }

    /** A ULA TCP packet must enter the real TUN and be dropped before upstream socket creation. */
    private void probeIpv6FailClosed() throws Exception {
        android.net.ConnectivityManager cm = (android.net.ConnectivityManager)
                getSystemService(CONNECTIVITY_SERVICE);
        android.net.Network vpnNetwork = cm != null ? cm.getActiveNetwork() : null;
        if (vpnNetwork == null) throw new IllegalStateException("VPN network unavailable for IPv6 fail-closed probe");
        TunProxyEngine.armLiveTestIpv6CaptureProbe();
        Socket socket = null;
        try {
            socket = vpnNetwork.getSocketFactory().createSocket();
            try {
                socket.connect(new InetSocketAddress(
                        InetAddress.getByName("fd42:6d61:6862:6173::2"), 443), 1500);
            } catch (java.io.IOException expectedUlaDrop) {
                // The TUN engine must reject this ULA destination before upstream egress.
            }
            long deadline = System.currentTimeMillis() + 2000L;
            while (TunProxyEngine.getLiveTestIpv6FailClosedPacketCount() == 0
                    && System.currentTimeMillis() < deadline) Thread.sleep(50L);
            int dropped = TunProxyEngine.getLiveTestIpv6FailClosedPacketCount();
            if (dropped < 1) {
                throw new IllegalStateException("ULA IPv6 packet was not observed and dropped in the live TUN");
            }
            Log.i(TAG, "IPV6_FAIL_CLOSED=PASS ulaPacketsDropped=" + dropped
                    + " upstreamSocketCreated=false route=::/0");
        } finally {
            TunProxyEngine.disarmLiveTestIpv6CaptureProbe();
            if (socket != null) try { socket.close(); } catch (Exception ignored) {}
        }
    }

    private void assertActiveVpnIpv6DefaultRoute() throws Exception {
        android.net.ConnectivityManager cm = (android.net.ConnectivityManager)
                getSystemService(CONNECTIVITY_SERVICE);
        if (cm == null) throw new IllegalStateException("ConnectivityManager unavailable");
        long deadline = System.currentTimeMillis() + 15_000L;
        String last = "no active network";
        while (System.currentTimeMillis() < deadline) {
            android.net.Network active = cm.getActiveNetwork();
            android.net.NetworkCapabilities caps = active != null ? cm.getNetworkCapabilities(active) : null;
            android.net.LinkProperties lp = active != null ? cm.getLinkProperties(active) : null;
            boolean vpn = caps != null && caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_VPN);
            boolean defaultV4 = false;
            boolean defaultV6 = false;
            if (lp != null) {
                for (android.net.RouteInfo route : lp.getRoutes()) {
                    android.net.IpPrefix dst = route.getDestination();
                    if (dst == null || dst.getPrefixLength() != 0
                            || !dst.getAddress().isAnyLocalAddress()) continue;
                    if (dst.getAddress() instanceof java.net.Inet4Address) defaultV4 = true;
                    if (dst.getAddress() instanceof java.net.Inet6Address) defaultV6 = true;
                }
            }
            String iface = lp != null ? lp.getInterfaceName() : null;
            last = "active=" + active + " caps=" + caps + " iface=" + iface
                    + " ipv4Default=" + defaultV4 + " ipv6Default=" + defaultV6
                    + " routes=" + (lp != null ? lp.getRoutes() : "null");
            if (vpn && lp != null && defaultV4 && defaultV6 && iface != null
                    && iface.startsWith("tun")) {
                Log.i(TAG, "IPV4_IPV6_ROUTE_ACTIVE=PASS iface=" + iface
                        + " routes=" + lp.getRoutes());
                Log.i(TAG, "IPV6_ROUTE_ACTIVE=PASS iface=" + iface + " routes=" + lp.getRoutes());
                return;
            }
            Thread.sleep(250L);
        }
        StringBuilder networks = new StringBuilder();
        for (android.net.Network network : cm.getAllNetworks()) {
            android.net.NetworkCapabilities nc = cm.getNetworkCapabilities(network);
            android.net.LinkProperties props = cm.getLinkProperties(network);
            networks.append(" [").append(network).append(" caps=").append(nc)
                    .append(" iface=").append(props != null ? props.getInterfaceName() : "null")
                    .append(" routes=").append(props != null ? props.getRoutes() : "null").append("]");
        }
        throw new IllegalStateException("Active app network lacks VPN IPv4/IPv6 default routes after wait: "
                + last + " allNetworks=" + networks);
    }

    /** Verifies Android UID attribution and the configured per-app cap on a real TUN TCP flow. */
    private void probePerAppRateCap() throws Exception {
        RuleStore store = RuleStore.get(this);
        String pkg = getPackageName();
        RuleStore.AppRule previous = store.getRule(pkg);
        store.setRule(pkg, RuleStore.MODE_THROTTLE, 100, 0,
                RuleStore.CAP_ACTION_THROTTLE_100, false, false);
        try {
            android.net.ConnectivityManager cm = (android.net.ConnectivityManager)
                    getSystemService(CONNECTIVITY_SERVICE);
            if (cm == null || Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
                throw new IllegalStateException("Android connection-owner UID attribution is unavailable");
            }
            long startedNs = System.nanoTime();
            int total = 0;
            try (Socket socket = new Socket()) {
                socket.connect(new InetSocketAddress("10.0.2.2", TCP_PORT), 8_000);
                socket.setSoTimeout(15_000);
                int ownerUid = cm.getConnectionOwnerUid(android.system.OsConstants.IPPROTO_TCP,
                        (InetSocketAddress) socket.getLocalSocketAddress(),
                        (InetSocketAddress) socket.getRemoteSocketAddress());
                if (ownerUid != android.os.Process.myUid()) {
                    throw new IllegalStateException("Per-app probe UID mismatch expected="
                            + android.os.Process.myUid() + " actual=" + ownerUid);
                }
                String[] packages = getPackageManager().getPackagesForUid(ownerUid);
                if (packages == null || packages.length != 1 || !pkg.equals(packages[0])) {
                    throw new IllegalStateException("Per-app probe UID is shared or not attributable: "
                            + java.util.Arrays.toString(packages));
                }
                OutputStream out = socket.getOutputStream();
                out.write("live-tun-per-app-cap".getBytes(StandardCharsets.US_ASCII));
                out.flush();
                socket.shutdownOutput();
                InputStream in = socket.getInputStream();
                byte[] buffer = new byte[8192];
                int n;
                while ((n = in.read(buffer)) != -1) total += n;
            }
            long elapsedMs = Math.max(1L, (System.nanoTime() - startedNs) / 1_000_000L);
            double measuredKBps = total * 1000.0 / elapsedMs / 1024.0;
            if (total != EXPECTED_TCP_BYTES) {
                throw new IllegalStateException("Per-app capped TCP payload mismatch: " + total);
            }
            // 100 KiB/s cap with a bounded initial token burst; allow emulator scheduling jitter.
            if (elapsedMs < 1_700L || measuredKBps > 150.0 || measuredKBps < 45.0) {
                throw new IllegalStateException("Per-app 100 KiB/s cap outside measured envelope: "
                        + measuredKBps + " KiB/s over " + elapsedMs + "ms");
            }
            Log.i(TAG, "APP_RATE_CAP_TEST=PASS UID_ATTRIBUTED bytes=" + total
                    + " limitKBps=100 measuredKBps="
                    + String.format(java.util.Locale.US, "%.1f", measuredKBps)
                    + " elapsedMs=" + elapsedMs);
        } finally {
            if (previous == null) {
                store.setRule(pkg, RuleStore.MODE_UNLIMITED, 0, 0,
                        RuleStore.CAP_ACTION_BLOCK, false, false);
            } else {
                store.setRule(pkg, previous.mode, previous.limitKBps, previous.dailyCapMB,
                        previous.onCapAction, previous.exemptBgLock, previous.frozenViaShizuku);
                store.setBackgroundRule(pkg, previous.backgroundManaged,
                        previous.backgroundLimitKBps, previous.backgroundPolicy);
            }
        }
    }

    private int probeTcp() throws Exception {
        Socket socket = new Socket();
        socket.connect(new InetSocketAddress("10.0.2.2", TCP_PORT), 8_000);
        socket.setSoTimeout(15_000);
        try {
            OutputStream out = socket.getOutputStream();
            out.write("live-tun-tcp-probe".getBytes(StandardCharsets.US_ASCII));
            out.flush();
            socket.shutdownOutput();
            InputStream in = socket.getInputStream();
            byte[] buffer = new byte[8192];
            int total = 0;
            int n;
            try {
                while ((n = in.read(buffer)) != -1) total += n;
            } catch (java.net.SocketTimeoutException timeout) {
                java.net.SocketTimeoutException progress =
                        new java.net.SocketTimeoutException("Read timed out after " + total
                                + " of " + EXPECTED_TCP_BYTES + " TCP bytes");
                progress.initCause(timeout);
                throw progress;
            }
            return total;
        } finally {
            try { socket.close(); } catch (Exception ignored) {}
        }
    }

    private int probeUdp() throws Exception {
        byte[] payload = "live-tun-udp-echo".getBytes(StandardCharsets.US_ASCII);
        InetAddress host = InetAddress.getByName("10.0.2.2");
        try (DatagramSocket socket = new DatagramSocket()) {
            socket.setSoTimeout(8_000);
            socket.send(new DatagramPacket(payload, payload.length, host, UDP_PORT));
            byte[] response = new byte[128];
            DatagramPacket packet = new DatagramPacket(response, response.length);
            socket.receive(packet);
            byte[] actual = Arrays.copyOf(packet.getData(), packet.getLength());
            if (!Arrays.equals(payload, actual)) throw new IllegalStateException("UDP echo payload mismatch");
            return packet.getLength();
        }
    }

    private void writeResult(String value) {
        try (FileOutputStream out = new FileOutputStream(getFilesDir() + "/live_tun_result.txt")) {
            out.write(value.getBytes(StandardCharsets.UTF_8));
            out.flush();
        } catch (Exception error) {
            Log.e(TAG, "Unable to persist live TUN result", error);
        }
    }
}
