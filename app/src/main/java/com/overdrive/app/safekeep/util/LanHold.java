package com.overdrive.app.safekeep.util;

import java.util.Locale;

/**
 * LAN-only destinations (#1748): a destination whose host is a private address or a local name
 * (see {@code HttpFactory.isLanHost}) is only reachable from the home network or through a VPN.
 * When the car is parked at home but not on Wi-Fi, trying it over mobile data only times out, again
 * and again for every clip, and spends mobile data and wake-ups. Such a destination is held (not
 * attempted, not counted as a failure) until a local route appears.
 */
public final class LanHold {

    private LanHold() {}

    /**
     * @param lanOnlyHost   the destination's host is a LAN address or local name
     * @param reachable     the cached 1 s TCP probe to it succeeded
     * @param egress        the interface the kernel would use to reach it (or the default route
     *                      when the host isn't an address literal)
     * @param tunnelUp      a VPN tunnel interface is up (it may carry the LAN)
     */
    public static boolean shouldHold(boolean lanOnlyHost, boolean reachable,
                                     NetRoute.Snapshot egress, boolean tunnelUp) {
        if (!lanOnlyHost || reachable || tunnelUp) return false;
        return egress == null || !localEgress(egress.transport, egress.iface);
    }

    /** Wi-Fi, Ethernet or a VPN tunnel can carry a LAN destination; mobile data and nothing can't. */
    static boolean localEgress(NetRoute.Transport transport, String iface) {
        if (transport == NetRoute.Transport.WIFI || transport == NetRoute.Transport.ETHERNET) return true;
        return isTunnel(iface);
    }

    /** WireGuard ({@code wg*}), Tailscale ({@code tailscale*}), OpenVPN / Android VPN ({@code tun*}), IPsec. */
    public static boolean isTunnel(String iface) {
        if (iface == null || iface.isEmpty()) return false;
        String n = iface.toLowerCase(Locale.ROOT);
        return n.startsWith("tun") || n.startsWith("wg") || n.startsWith("tailscale")
                || n.startsWith("utun") || n.startsWith("ipsec") || n.startsWith("xfrm");
    }
}
