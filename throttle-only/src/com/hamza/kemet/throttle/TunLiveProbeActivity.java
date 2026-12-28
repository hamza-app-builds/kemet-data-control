package com.hamza.kemet.throttle;

import android.app.Activity;
import android.content.Intent;
import android.net.VpnService;
import android.os.Build;
import android.os.Bundle;
import android.util.Log;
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
    private static final int EXPECTED_TCP_BYTES = 256 * 1024;
    private static final String EXTRA_RECOVERY_ONLY = "recovery_only";
    private volatile boolean stopAfterRecovery = false;

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        boolean recoveryOnly = getIntent() != null
                && getIntent().getBooleanExtra(EXTRA_RECOVERY_ONLY, false);
        stopAfterRecovery = getIntent() != null
                && getIntent().getBooleanExtra("stop_after_recovery", false);
        new Thread(recoveryOnly ? this::runProcessRecoveryProbe : this::runLiveProbe,
                recoveryOnly ? "LiveTunRecoveryProbe" : "LiveTunProbe").start();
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
        javax.net.ssl.SSLServerSocket server = ProxyTlsIdentity.createServerSocket(
                this, InetAddress.getByAddress(new byte[] { 127, 0, 0, 1 }), 0);
        String pin = ProxyTlsIdentity.fingerprint(this);
        Log.i(TAG, "TLS_PIN_TEST=SERVER_READY PORT=" + server.getLocalPort());
        java.util.concurrent.atomic.AtomicReference<Throwable> serverFailure =
                new java.util.concurrent.atomic.AtomicReference<>();
        Thread accept = new Thread(() -> {
            Log.i(TAG, "TLS_PIN_TEST=SERVER_WAITING_FOR_MATCHING_CLIENT");
            try (javax.net.ssl.SSLSocket socket =
                         (javax.net.ssl.SSLSocket) server.accept()) {
                Log.i(TAG, "TLS_PIN_TEST=SERVER_ACCEPTED_MATCHING_CLIENT");
                socket.setSoTimeout(5000);
                socket.setUseClientMode(false);
                socket.startHandshake();
                Log.i(TAG, "TLS_PIN_TEST=SERVER_HANDSHAKE_ACCEPTED");
                byte[] request = new byte[4];
                int read = 0;
                while (read < request.length) {
                    int n = socket.getInputStream().read(request, read, request.length - read);
                    if (n < 0) break;
                    read += n;
                }
                if (read != 4 || !"ping".equals(new String(request, StandardCharsets.US_ASCII))) {
                    throw new IllegalStateException("TLS client request mismatch");
                }
                socket.getOutputStream().write("pong".getBytes(StandardCharsets.US_ASCII));
                socket.getOutputStream().flush();
            } catch (Exception error) {
                serverFailure.set(error);
                Log.e(TAG, "TLS pin probe server handshake/data failed", error);
            }
        }, "PinnedTlsAccept");
        accept.start();
        Log.i(TAG, "TLS_PIN_TEST=CLIENT_CONNECTING_WITH_MATCHING_PIN");
        try (javax.net.ssl.SSLSocket client =
                     ProxyTlsIdentity.connectPinned("127.0.0.1", server.getLocalPort(), pin)) {
            Log.i(TAG, "TLS_PIN_TEST=CLIENT_HANDSHAKE_ACCEPTED");
            client.getOutputStream().write("ping".getBytes(StandardCharsets.US_ASCII));
            client.getOutputStream().flush();
            byte[] response = new byte[4];
            int read = 0;
            while (read < response.length) {
                int n = client.getInputStream().read(response, read, response.length - read);
                if (n < 0) break;
                read += n;
            }
            if (read != 4 || !"pong".equals(new String(response, StandardCharsets.US_ASCII))) {
                throw new IllegalStateException("TLS pinned client did not receive expected response");
            }
        }
        accept.join(5000L);
        if (accept.isAlive()) throw new IllegalStateException("TLS acceptance test timed out");
        if (serverFailure.get() != null) throw new IllegalStateException("TLS server test failed", serverFailure.get());

        java.util.concurrent.atomic.AtomicReference<Throwable> rejectServerFailure =
                new java.util.concurrent.atomic.AtomicReference<>();
        Thread rejectAccept = new Thread(() -> {
            try (javax.net.ssl.SSLSocket socket =
                         (javax.net.ssl.SSLSocket) server.accept()) {
                socket.setSoTimeout(5000);
                socket.startHandshake();
                rejectServerFailure.set(new IllegalStateException("Mismatched TLS pin was accepted"));
            } catch (javax.net.ssl.SSLException expected) {
                Log.i(TAG, "TLS_PIN_TEST=SERVER_OBSERVED_CLIENT_REJECTION");
            } catch (Exception error) {
                rejectServerFailure.set(error);
                Log.e(TAG, "TLS pin mismatch server-side failure", error);
            }
        }, "PinnedTlsReject");
        rejectAccept.start();
        boolean rejected = false;
        String wrongPin = "0000000000000000000000000000000000000000000000000000000000000000";
        try {
            javax.net.ssl.SSLSocket unexpected =
                    ProxyTlsIdentity.connectPinned("127.0.0.1", server.getLocalPort(), wrongPin);
            unexpected.close();
        } catch (javax.net.ssl.SSLException expected) {
            rejected = true;
        }
        rejectAccept.join(5000L);
        server.close();
        if (!rejected) throw new IllegalStateException("TLS client accepted a mismatched certificate pin");
        Log.i(TAG, "TLS_PIN_TEST=CLIENT_REJECTED_MISMATCH");
        if (rejectAccept.isAlive()) throw new IllegalStateException("TLS rejection test timed out");
        if (rejectServerFailure.get() != null) throw new IllegalStateException("TLS rejection server test failed", rejectServerFailure.get());
        Log.i(TAG, "TLS_PIN_TEST=PASS ACCEPT_MATCHING_PIN REJECT_MISMATCHED_PIN");
    }

    private void probeIpv6TunCapture() throws Exception {
        assertActiveVpnIpv6DefaultRoute();
        TunProxyEngine.armLiveTestIpv6CaptureProbe();
        Socket socket = new Socket();
        try {
            try {
                socket.connect(new InetSocketAddress(
                        InetAddress.getByName("2001:db8::2"), 443), 2500);
            } catch (java.io.IOException expectedUnreachableDocumentationAddress) {
                // The documentation prefix is intentionally unreachable; the proof is
                // that its TCP packet was translated by the TUN engine before upstream failure.
            }
            int captured = TunProxyEngine.getLiveTestIpv6CapturedPacketCount();
            if (captured < 1) {
                throw new IllegalStateException("Global IPv6 TCP packet did not enter the active TUN translator; captured=" + captured);
            }
            Log.i(TAG, "IPV6_TUN_CAPTURE=PASS translatedPackets=" + captured + " route=::/0");
        } finally {
            TunProxyEngine.disarmLiveTestIpv6CaptureProbe();
            try { socket.close(); } catch (Exception ignored) {}
        }
    }

    private void assertActiveVpnIpv6DefaultRoute() throws Exception {
        android.net.ConnectivityManager cm = (android.net.ConnectivityManager)
                getSystemService(CONNECTIVITY_SERVICE);
        if (cm == null) throw new IllegalStateException("ConnectivityManager unavailable");
        // establish() returns the TUN descriptor before ConnectivityService necessarily
        // publishes the VPN network as this application's active default. Wait for the
        // app-scoped VPN network, but never accept the physical Wi-Fi/cellular route.
        long deadline = System.currentTimeMillis() + 15_000L;
        String lastState = "no active network";
        while (System.currentTimeMillis() < deadline) {
            android.net.Network active = cm.getActiveNetwork();
            android.net.NetworkCapabilities caps = active != null ? cm.getNetworkCapabilities(active) : null;
            android.net.LinkProperties lp = active != null ? cm.getLinkProperties(active) : null;
            boolean vpn = caps != null && caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_VPN);
            boolean defaultV6 = false;
            if (lp != null) {
                for (android.net.RouteInfo route : lp.getRoutes()) {
                    android.net.IpPrefix dst = route.getDestination();
                    if (dst != null && dst.getPrefixLength() == 0
                            && dst.getAddress() instanceof java.net.Inet6Address
                            && dst.getAddress().isAnyLocalAddress()) {
                        defaultV6 = true;
                        break;
                    }
                }
            }
            String iface = lp != null ? lp.getInterfaceName() : null;
            lastState = "active=" + active + " caps=" + caps + " iface=" + iface
                    + " routes=" + (lp != null ? lp.getRoutes() : "null");
            if (vpn && lp != null && defaultV6 && iface != null) {
                // Emulator VPN interfaces may be dummy0 rather than tun0. The VPN
                // transport plus the actual ::/0 route is the security property.
                Log.i(TAG, "IPV6_ROUTE_ACTIVE=PASS iface=" + iface + " routes=" + lp.getRoutes());
                return;
            }
            Thread.sleep(250L);
        }
        StringBuilder networks = new StringBuilder();
        for (android.net.Network network : cm.getAllNetworks()) {
            android.net.NetworkCapabilities nc = cm.getNetworkCapabilities(network);
            android.net.LinkProperties props = cm.getLinkProperties(network);
            networks.append(" {network=").append(network).append(" caps=").append(nc)
                    .append(" iface=").append(props != null ? props.getInterfaceName() : "null")
                    .append(" routes=").append(props != null ? props.getRoutes() : "null").append("}");
        }
        Log.i(TAG, "VPN_STATE running=" + DataThrottleVpnService.isRunning
                + " ready=" + DataThrottleVpnService.liveTunTestReady
                + " generation=" + DataThrottleVpnService.vpnStartGeneration
                + " liveMode=" + DataThrottleVpnService.liveTunTestMode
                + " networks=" + networks);
        throw new IllegalStateException("Active app network did not publish VPN IPv6 ::/0 within 15s: "
                + lastState);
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
            while ((n = in.read(buffer)) != -1) total += n;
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
