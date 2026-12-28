package com.hamza.kemet.throttle;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.os.Build;
import android.os.PowerManager;

/**
 * Accurate Android 7-15 real-internet detector that ignores our own VPN interface
 * and inspects all active networks (crucial during cellular attach races).
 */
public final class NetworkStateHelper {
    private NetworkStateHelper() {}

    public static boolean hasRealInternet(Context ctx) {
        if (ctx == null) return false;
        try {
            ConnectivityManager cm = (ConnectivityManager) ctx.getApplicationContext()
                    .getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm == null) return false;
            Network[] all = cm.getAllNetworks();
            if (all != null) {
                for (Network net : all) {
                    if (isRealInternetNetwork(cm, net)) return true;
                }
            }
            Network active = cm.getActiveNetwork();
            if (active != null && isRealInternetNetwork(cm, active)) return true;
        } catch (Exception ignored) {}
        return false;
    }

    /** Detect an Internet-capable non-VPN transport; test mode may allow it before validation completes. */
    public static boolean hasInternetNetwork(Context ctx, boolean requireValidated) {
        if (ctx == null) return false;
        try {
            ConnectivityManager cm = (ConnectivityManager) ctx.getApplicationContext()
                    .getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm == null) return false;
            Network[] all = cm.getAllNetworks();
            if (all != null) {
                for (Network net : all) {
                    NetworkCapabilities nc = cm.getNetworkCapabilities(net);
                    if (nc == null
                            || !nc.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                            || !nc.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                            || (requireValidated && !nc.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED))) {
                        continue;
                    }
                    if (nc.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
                            || nc.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)
                            || nc.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) return true;
                }
            }
        } catch (Exception ignored) {}
        return false;
    }

    /**
     * Returns every non-VPN Internet-capable transport, including networks still
     * validating. Advertising all of them as VPN underlays prevents Android from
     * disconnecting the VPN Network when Wi-Fi hands over to cellular (or vice versa).
     */
    public static Network[] getUnderlyingInternetNetworks(Context ctx) {
        if (ctx == null) return new Network[0];
        try {
            ConnectivityManager cm = (ConnectivityManager) ctx.getApplicationContext()
                    .getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm == null) return new Network[0];
            java.util.ArrayList<Network> result = new java.util.ArrayList<>();
            Network[] all = cm.getAllNetworks();
            if (all != null) {
                for (Network net : all) {
                    NetworkCapabilities nc = cm.getNetworkCapabilities(net);
                    if (nc == null
                            || !nc.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                            || !nc.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)) continue;
                    if (nc.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
                            || nc.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)
                            || nc.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) {
                        result.add(net);
                    }
                }
            }
            return result.toArray(new Network[0]);
        } catch (Exception ignored) {
            return new Network[0];
        }
    }

    public static boolean isRealInternetNetwork(ConnectivityManager cm, Network net) {
        if (cm == null || net == null) return false;
        try {
            NetworkCapabilities nc = cm.getNetworkCapabilities(net);
            if (nc == null) return false;
            if (!nc.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) return false;
            if (!nc.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)) return false;
            if (!nc.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)) return false;
            return nc.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
                    || nc.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)
                    || nc.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET);
        } catch (Exception ignored) {
            return false;
        }
    }

    public static boolean isOnWifi(Context ctx) {
        if (ctx == null) return false;
        try {
            ConnectivityManager cm = (ConnectivityManager) ctx.getApplicationContext()
                    .getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm == null) return false;
            // Classify the default route only. A secondary Wi-Fi network may be
            // connected while the phone is actually routing traffic over cellular.
            Network active = cm.getActiveNetwork();
            if (active == null) return false;
            NetworkCapabilities nc = cm.getNetworkCapabilities(active);
            return nc != null
                    && nc.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                    && nc.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
                    && nc.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                    && nc.hasTransport(NetworkCapabilities.TRANSPORT_WIFI);
        } catch (Exception ignored) {}
        return false;
    }

    public static String describeNetworks(Context ctx) {
        if (ctx == null) return "NULL_CTX";
        try {
            ConnectivityManager cm = (ConnectivityManager) ctx.getApplicationContext()
                    .getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm == null) return "NO_CM";
            boolean wifi = false, cell = false, eth = false;
            Network[] all = cm.getAllNetworks();
            if (all != null) {
                for (Network n : all) {
                    NetworkCapabilities nc = cm.getNetworkCapabilities(n);
                    if (nc == null) continue;
                    if (!nc.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) continue;
                    if (!nc.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)) continue;
                    if (!nc.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)) continue;
                    if (nc.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) wifi = true;
                    if (nc.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) cell = true;
                    if (nc.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) eth = true;
                }
            }
            StringBuilder sb = new StringBuilder();
            if (wifi) sb.append("WIFI");
            if (cell) { if (sb.length() > 0) sb.append("+"); sb.append("CELL"); }
            if (eth) { if (sb.length() > 0) sb.append("+"); sb.append("ETH"); }
            return sb.length() > 0 ? sb.toString() : "NONE";
        } catch (Exception t) {
            return "ERR:" + t.getClass().getSimpleName();
        }
    }

    public static boolean isIgnoringBatteryOptimizations(Context ctx) {
        if (ctx == null) return false;
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                PowerManager pm = (PowerManager) ctx.getApplicationContext().getSystemService(Context.POWER_SERVICE);
                return pm != null && pm.isIgnoringBatteryOptimizations(ctx.getPackageName());
            }
            return true;
        } catch (Exception ignored) {
            return false;
        }
    }
}
