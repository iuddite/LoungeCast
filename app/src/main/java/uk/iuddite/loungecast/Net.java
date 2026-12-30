package uk.iuddite.loungecast;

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

final class Net {
    private Net() {}

    /** The phone's address on the home network, ignoring any VPN; null when there is none. */
    static String localIp(Context c) {
        ConnectivityManager cm = c.getSystemService(ConnectivityManager.class);
        for (Network n : cm.getAllNetworks()) {
            NetworkCapabilities k = cm.getNetworkCapabilities(n);
            LinkProperties l = cm.getLinkProperties(n);
            if (k == null || l == null || k.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) continue;
            if (!k.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
                    && !k.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) continue;
            for (LinkAddress a : l.getLinkAddresses()) {
                if (a.getAddress() instanceof Inet4Address) return a.getAddress().getHostAddress();
            }
        }
        // The phone may itself be the hotspot that the TV is on.
        try {
            for (NetworkInterface i : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                String name = i.getName();
                if (!i.isUp() || !(name.startsWith("wlan") || name.startsWith("ap") || name.startsWith("swlan"))) continue;
                for (InetAddress a : Collections.list(i.getInetAddresses())) {
                    if (a instanceof Inet4Address) return a.getHostAddress();
                }
            }
        } catch (java.net.SocketException ignored) { }
        return null;
    }

    static boolean vpnActive(Context c) {
        ConnectivityManager cm = c.getSystemService(ConnectivityManager.class);
        for (Network n : cm.getAllNetworks()) {
            NetworkCapabilities k = cm.getNetworkCapabilities(n);
            if (k != null && k.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) return true;
        }
        return false;
    }
}
