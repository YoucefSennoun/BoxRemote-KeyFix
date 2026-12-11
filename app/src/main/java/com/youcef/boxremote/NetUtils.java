package com.youcef.boxremote;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.LinkAddress;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;

import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.util.Collections;
import java.util.List;

/** Finds the LAN address shown to the user, without needing location permission. */
final class NetUtils {

    private NetUtils() {
    }

    static String localIp(Context context) {
        try {
            ConnectivityManager cm =
                    (ConnectivityManager) context.getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm != null) {
                String fallback = null;
                for (Network network : cm.getAllNetworks()) {
                    NetworkCapabilities caps = cm.getNetworkCapabilities(network);
                    LinkProperties lp = cm.getLinkProperties(network);
                    if (caps == null || lp == null) {
                        continue;
                    }
                    String ip = firstIpv4(lp);
                    if (ip == null) {
                        continue;
                    }
                    if (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
                            || caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) {
                        return ip;
                    }
                    if (fallback == null) {
                        fallback = ip;
                    }
                }
                if (fallback != null) {
                    return fallback;
                }
            }
        } catch (Throwable ignored) {
            // Fall through to the interface scan below.
        }

        try {
            List<NetworkInterface> ifaces =
                    Collections.list(NetworkInterface.getNetworkInterfaces());
            String fallback = null;
            for (NetworkInterface iface : ifaces) {
                if (!iface.isUp() || iface.isLoopback()) {
                    continue;
                }
                String name = iface.getName();
                for (InetAddress address : Collections.list(iface.getInetAddresses())) {
                    if (!(address instanceof Inet4Address)
                            || address.isLoopbackAddress()
                            || address.isLinkLocalAddress()) {
                        continue;
                    }
                    String ip = address.getHostAddress();
                    if (name.startsWith("wlan") || name.startsWith("eth")) {
                        return ip;
                    }
                    if (fallback == null) {
                        fallback = ip;
                    }
                }
            }
            if (fallback != null) {
                return fallback;
            }
        } catch (Throwable ignored) {
            // No usable network.
        }
        return null;
    }

    private static String firstIpv4(LinkProperties lp) {
        for (LinkAddress linkAddress : lp.getLinkAddresses()) {
            InetAddress address = linkAddress.getAddress();
            if (address instanceof Inet4Address
                    && !address.isLoopbackAddress()
                    && !address.isLinkLocalAddress()) {
                return address.getHostAddress();
            }
        }
        return null;
    }
}
