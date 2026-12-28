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
import java.util.concurrent.atomic.AtomicBoolean;

/** CI-only live TUN probe. The manifest protects this activity with android.permission.DUMP. */
public final class TunLiveProbeActivity extends Activity {
    private static final String TAG = "TUN_LIVE_TEST";
    private static final int TCP_PORT = 18888;
    private static final int UDP_PORT = 18889;
    private static final int TCP_SOAK_PORT = 18890;
    private static final long SOAK_DURATION_MS = 600_000L;
    private static final int EXPECTED_TCP_BYTES = 256 * 1024;
    private static final int LIVE_TCP_CONNECT_TIMEOUT_MS = 20_000;
    private static final int LIVE_TCP_READ_TIMEOUT_MS = 45_000;
    private static final int LIVE_UDP_READ_TIMEOUT_MS = 20_000;
    private static final long LIVE_TCP_RETRANSMIT_DEADLINE_MS = 20_000L;
    private static final String EXTRA_RECOVERY_ONLY = "recovery_only";
    private static final AtomicBoolean ACTIVE_PROBE = new AtomicBoolean(false);
    private AtomicBoolean ownedProbeGate;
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
        if (!ACTIVE_PROBE.compareAndSet(false, true)) {
            Log.w(TAG, "DUPLICATE_PROBE_ACTIVITY_REJECTED recovery=" + recoveryOnly + " soak=" + soakOnly);
            finish();
            return;
        }
        ownedProbeGate = ACTIVE_PROBE;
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
            // Prove the host endpoint route is on the active VPN before opening any probe socket.
            assertActiveVpnIpv6DefaultRoute();

            TunProxyEngine.armLiveTestLossInjection();
            tcpBytes = probeTcp();
            Log.i(TAG, "TCP_PROBE=PASS bytes=" + tcpBytes);
            probeTcpFinClose();
            udpBytes = probeUdp();
            Log.i(TAG, "UDP_PROBE=PASS bytes=" + udpBytes);
            long fastDeadline = System.currentTimeMillis() + LIVE_TCP_RETRANSMIT_DEADLINE_MS;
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
            // Exercise IPv6 only after real IPv4 TCP/UDP and UID-cap flows have warmed
            // the same TUN reader and proven the app's normal socket routing.
            probeIpv6TunCapture();
            result = "TUN_LIVE_TEST=PASS TCP_BYTES=" + tcpBytes + " UDP_BYTES=" + udpBytes
                    + " DROPPED_TCP=" + dropped + " FAST_RETRANSMITS=" + fastRetransmits
                    + " RTO_RETRANSMITS=" + rtoRetransmits;
            leaveVpnRunningForProcessRestart = true;
        } catch (Exception error) {
            Log.e(TAG, "Live TUN probe failed", error);
            result = "TUN_LIVE_TEST=FAIL " + error.getClass().getSimpleName() + ": " + error.getMessage()
                    + " TCP_BYTES=" + tcpBytes + " UDP_BYTES=" + udpBytes
                    + " DROPPED_AFTER_PAYLOADS=" + TunProxyEngine.getLiveTestPayloadsPassedBeforeDrop()
                    + " DROPPED_TCP=" + TunProxyEngine.getLiveTestDroppedPacketCount()
                    + " FAST_RETRANSMITS=" + TunProxyEngine.getLiveTestFastRetransmitCount()
                    + " RTO_RETRANSMITS=" + TunProxyEngine.getLiveTestRtoRetransmitCount()
                    + " TUN_WRITE_PACKETS=" + TunProxyEngine.getLiveTestTunWritePacketCount()
                    + " TCP_CLASSIFIER_PACKETS=" + TunProxyEngine.getLiveTestTcpClassifierPacketCount()
                    + " HOST_TCP_PAYLOAD_CANDIDATES=" + TunProxyEngine.getLiveTestHostTcpPayloadCandidateCount()
                    + " REMOTE_READ_EVENTS=" + TunProxyEngine.getLiveTestRemoteReadEventCount()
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
                unbindProbeProcessFromVpn();
            }
        }

        writeResult(result);
        releaseProbeGate();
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
            assertActiveVpnIpv6DefaultRoute();
            try (Socket socket = new Socket()) {
                bindProbeSocketToVpn(socket);
                socket.connect(new InetSocketAddress("10.0.2.2", TCP_SOAK_PORT), LIVE_TCP_CONNECT_TIMEOUT_MS);
                socket.setSoTimeout(LIVE_TCP_READ_TIMEOUT_MS);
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
                    Log.i(TAG, "SOAK_PING_SENT exchange=" + (exchanges + 1) + " generation=" + generation);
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
                    Log.i(TAG, "SOAK_PONG_RECEIVED exchange=" + (exchanges + 1));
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
            unbindProbeProcessFromVpn();
        }
        writeResult(result);
        releaseProbeGate();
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
                unbindProbeProcessFromVpn();
            }
        }
        writeResult(result);
        releaseProbeGate();
        Log.i(TAG, result);
        runOnUiThread(this::finish);
    }

    private void releaseProbeGate() {
        AtomicBoolean gate = ownedProbeGate;
        ownedProbeGate = null;
        if (gate != null) gate.set(false);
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
            // Use the same process-default socket route as the proven TCP/UDP probes.
            // Binding to the VPN Network's SocketFactory can fail before an IPv6 SYN is
            // queued on emulator images whose physical underlay has no global IPv6 route.
            socket = new Socket();
            bindProbeSocketToVpn(socket);
            try {
                socket.connect(new InetSocketAddress(
                        InetAddress.getByName("2606:4700:4700::1111"), 443), 5_000);
            } catch (java.io.IOException expectedUnreachableGlobalAddress) {
                Log.i(TAG, "IPV6_PROBE_CONNECT=EXPECTED_UPSTREAM_UNAVAILABLE "
                        + expectedUnreachableGlobalAddress.getClass().getSimpleName());
            }
            long captureDeadline = System.currentTimeMillis() + 5_000L;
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
        probeIpv6UdpTunCapture();
        probeIpv6UdpFailClosed();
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
            // Use the app's default VPN route; ULA must be observed and dropped in TUN.
            socket = new Socket();
            bindProbeSocketToVpn(socket);
            try {
                socket.connect(new InetSocketAddress(
                        InetAddress.getByName("fd42:6d61:6862:6173::2"), 443), 3_000);
            } catch (java.io.IOException expectedUlaDrop) {
                // The TUN engine must reject this ULA destination before upstream egress.
            }
            long deadline = System.currentTimeMillis() + 5_000L;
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

    /** A global IPv6 UDP datagram must be translated from the live TUN reader. */
    private void probeIpv6UdpTunCapture() throws Exception {
        assertActiveVpnIpv6DefaultRoute();
        TunProxyEngine.armLiveTestIpv6CaptureProbe();
        DatagramSocket socket = new DatagramSocket();
        try {
            bindProbeSocketToVpn(socket);
            byte[] payload = "3araby-ipv6-udp".getBytes(StandardCharsets.US_ASCII);
            DatagramPacket datagram = new DatagramPacket(payload, payload.length,
                    InetAddress.getByName("2606:4700:4700::1111"), 53);
            try {
                socket.send(datagram);
            } catch (java.io.IOException expectedUpstreamUnavailable) {
                Log.i(TAG, "IPV6_UDP_PROBE_SEND=EXPECTED_UPSTREAM_UNAVAILABLE "
                        + expectedUpstreamUnavailable.getClass().getSimpleName());
            }
            long deadline = System.currentTimeMillis() + 5_000L;
            while (TunProxyEngine.getLiveTestIpv6UdpCapturedPacketCount() < 1
                    && System.currentTimeMillis() < deadline) Thread.sleep(50L);
            int captured = TunProxyEngine.getLiveTestIpv6UdpCapturedPacketCount();
            if (captured < 1) {
                throw new IllegalStateException("Global IPv6 UDP datagram did not enter the live TUN translator");
            }
            Log.i(TAG, "IPV6_UDP_TUN_CAPTURE=PASS translatedPackets=" + captured + " route=::/0");
        } finally {
            TunProxyEngine.disarmLiveTestIpv6CaptureProbe();
            socket.close();
        }
    }

    /** A ULA IPv6 UDP datagram must be rejected inside TUN before upstream socket creation. */
    private void probeIpv6UdpFailClosed() throws Exception {
        TunProxyEngine.armLiveTestIpv6CaptureProbe();
        DatagramSocket socket = new DatagramSocket();
        try {
            bindProbeSocketToVpn(socket);
            byte[] payload = "blocked-ula".getBytes(StandardCharsets.US_ASCII);
            DatagramPacket datagram = new DatagramPacket(payload, payload.length,
                    InetAddress.getByName("fd42:6d61:6862:6173::2"), 53);
            try {
                socket.send(datagram);
            } catch (java.io.IOException expectedUlaDrop) {
                // The packet must still be observed by TUN and rejected before upstream egress.
            }
            long deadline = System.currentTimeMillis() + 5_000L;
            while (TunProxyEngine.getLiveTestIpv6UdpFailClosedPacketCount() < 1
                    && System.currentTimeMillis() < deadline) Thread.sleep(50L);
            int dropped = TunProxyEngine.getLiveTestIpv6UdpFailClosedPacketCount();
            if (dropped < 1) {
                throw new IllegalStateException("ULA IPv6 UDP datagram was not observed and dropped in live TUN");
            }
            Log.i(TAG, "IPV6_UDP_FAIL_CLOSED=PASS ulaPacketsDropped=" + dropped
                    + " upstreamSocketCreated=false route=::/0");
        } finally {
            TunProxyEngine.disarmLiveTestIpv6CaptureProbe();
            socket.close();
        }
    }

    private boolean ifaceIsTun(String iface) {
        return iface != null && iface.startsWith("tun");
    }

    private android.net.Network requireActiveVpnNetwork() throws Exception {
        android.net.ConnectivityManager cm = (android.net.ConnectivityManager)
                getSystemService(CONNECTIVITY_SERVICE);
        if (cm == null) throw new IllegalStateException("ConnectivityManager unavailable");
        long deadline = System.currentTimeMillis() + 15_000L;
        String last = "no registered VPN network";
        while (System.currentTimeMillis() < deadline) {
            for (android.net.Network network : cm.getAllNetworks()) {
                android.net.NetworkCapabilities caps = cm.getNetworkCapabilities(network);
                if (caps == null || !caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_VPN)) continue;
                android.net.LinkProperties lp = cm.getLinkProperties(network);
                boolean defaultV4 = false;
                boolean defaultV6 = false;
                boolean hostProbeRoute = false;
                if (lp != null) {
                    for (android.net.RouteInfo route : lp.getRoutes()) {
                        android.net.IpPrefix dst = route.getDestination();
                        if (dst == null) continue;
                        if (dst.getPrefixLength() == 0 && dst.getAddress().isAnyLocalAddress()) {
                            if (dst.getAddress() instanceof java.net.Inet4Address) defaultV4 = true;
                            if (dst.getAddress() instanceof java.net.Inet6Address) defaultV6 = true;
                        }
                        if (dst.getPrefixLength() == 32
                                && "10.0.2.2".equals(dst.getAddress().getHostAddress())
                                && ifaceIsTun(route.getInterface())) hostProbeRoute = true;
                    }
                }
                String iface = lp != null ? lp.getInterfaceName() : null;
                last = "vpnNetwork=" + network + " caps=" + caps + " iface=" + iface
                        + " ipv4Default=" + defaultV4 + " ipv6Default=" + defaultV6
                        + " hostProbeRoute=" + hostProbeRoute
                        + " routes=" + (lp != null ? lp.getRoutes() : "null");
                if (lp != null && defaultV4 && defaultV6 && hostProbeRoute && ifaceIsTun(iface)) {
                    return network;
                }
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
        throw new IllegalStateException("No registered VPN Network with live IPv4/IPv6 and host routes: "
                + last + " allNetworks=" + networks);
    }

    private void bindProbeSocketToVpn(Socket socket) throws Exception {
        android.net.Network vpnNetwork = requireActiveVpnNetwork();
        vpnNetwork.bindSocket(socket);
        Log.i(TAG, "PROBE_SOCKET_BOUND_TO_VPN=PASS transport=TCP network=" + vpnNetwork);
    }

    private void bindProbeSocketToVpn(DatagramSocket socket) throws Exception {
        android.net.Network vpnNetwork = requireActiveVpnNetwork();
        vpnNetwork.bindSocket(socket);
        Log.i(TAG, "PROBE_SOCKET_BOUND_TO_VPN=PASS transport=UDP network=" + vpnNetwork);
    }

    private void unbindProbeProcessFromVpn() {
        try {
            android.net.ConnectivityManager cm = (android.net.ConnectivityManager)
                    getSystemService(CONNECTIVITY_SERVICE);
            if (cm != null) {
                cm.bindProcessToNetwork(null);
                Log.i(TAG, "PROCESS_UNBOUND_FROM_VPN=PASS");
            }
        } catch (Exception error) {
            Log.w(TAG, "Unable to unbind probe process from VPN", error);
        }
    }

    private void assertActiveVpnIpv6DefaultRoute() throws Exception {
        android.net.Network vpnNetwork = requireActiveVpnNetwork();
        android.net.ConnectivityManager cm = (android.net.ConnectivityManager)
                getSystemService(CONNECTIVITY_SERVICE);
        android.net.LinkProperties lp = cm != null ? cm.getLinkProperties(vpnNetwork) : null;
        if (lp == null) throw new IllegalStateException("VPN LinkProperties unavailable for " + vpnNetwork);
        if (!cm.bindProcessToNetwork(vpnNetwork)) {
            throw new IllegalStateException("Unable to bind probe process to the active VPN network " + vpnNetwork);
        }
        android.net.Network boundNetwork = cm.getBoundNetworkForProcess();
        if (!vpnNetwork.equals(boundNetwork)) {
            throw new IllegalStateException("Probe process network binding mismatch expected="
                    + vpnNetwork + " actual=" + boundNetwork);
        }
        String iface = lp.getInterfaceName();
        Log.i(TAG, "PROCESS_BOUND_TO_VPN=PASS network=" + vpnNetwork);
        Log.i(TAG, "TUN_HOST_PROBE_ROUTE=PASS destination=10.0.2.2/32 iface=" + iface);
        Log.i(TAG, "IPV4_IPV6_ROUTE_ACTIVE=PASS iface=" + iface + " routes=" + lp.getRoutes());
        Log.i(TAG, "IPV6_ROUTE_ACTIVE=PASS iface=" + iface + " routes=" + lp.getRoutes());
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
            assertActiveVpnIpv6DefaultRoute();
            long startedNs = System.nanoTime();
            int total = 0;
            try (Socket socket = new Socket()) {
                bindProbeSocketToVpn(socket);
                socket.connect(new InetSocketAddress("10.0.2.2", TCP_PORT), LIVE_TCP_CONNECT_TIMEOUT_MS);
                socket.setSoTimeout(LIVE_TCP_READ_TIMEOUT_MS);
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
                out.write("BULK".getBytes(StandardCharsets.US_ASCII));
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
        assertActiveVpnIpv6DefaultRoute();
        Socket socket = new Socket();
        bindProbeSocketToVpn(socket);
        socket.connect(new InetSocketAddress("10.0.2.2", TCP_PORT), LIVE_TCP_CONNECT_TIMEOUT_MS);
        socket.setSoTimeout(LIVE_TCP_READ_TIMEOUT_MS);
        try {
            OutputStream out = socket.getOutputStream();
            out.write("BULK".getBytes(StandardCharsets.US_ASCII));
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

    /** Verifies the remote TCP peer observes the client's FIN before replying. */
    private void probeTcpFinClose() throws Exception {
        assertActiveVpnIpv6DefaultRoute();
        Socket socket = new Socket();
        try {
            bindProbeSocketToVpn(socket);
            socket.connect(new InetSocketAddress("10.0.2.2", TCP_PORT), LIVE_TCP_CONNECT_TIMEOUT_MS);
            socket.setSoTimeout(25_000);
            byte[] request = "FIN".getBytes(StandardCharsets.US_ASCII);
            OutputStream out = socket.getOutputStream();
            out.write(request);
            out.flush();
            socket.shutdownOutput();
            byte[] expected = "FIN_OK".getBytes(StandardCharsets.US_ASCII);
            byte[] actual = new byte[expected.length];
            InputStream in = socket.getInputStream();
            int offset = 0;
            while (offset < actual.length) {
                int n = in.read(actual, offset, actual.length - offset);
                if (n < 0) throw new java.io.EOFException("FIN peer closed before its acknowledgement");
                offset += n;
            }
            if (!Arrays.equals(expected, actual)) throw new IllegalStateException("TCP FIN acknowledgement mismatch");
            if (in.read() != -1) throw new IllegalStateException("TCP FIN peer sent unexpected trailing bytes");
            Log.i(TAG, "TCP_FIN_CLOSE=PASS requestBytes=" + request.length + " responseBytes=" + actual.length);
        } finally {
            try { socket.close(); } catch (Exception ignored) {}
        }
    }

    private int probeUdp() throws Exception {
        assertActiveVpnIpv6DefaultRoute();
        byte[] payload = "live-tun-udp-echo".getBytes(StandardCharsets.US_ASCII);
        InetAddress host = InetAddress.getByName("10.0.2.2");
        try (DatagramSocket socket = new DatagramSocket()) {
            bindProbeSocketToVpn(socket);
            socket.setSoTimeout(LIVE_UDP_READ_TIMEOUT_MS);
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
