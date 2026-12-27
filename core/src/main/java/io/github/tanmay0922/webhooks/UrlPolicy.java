package io.github.tanmay0922.webhooks;

import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;

/**
 * Decides which customer URLs may be called. Without this, a customer could register an internal
 * address and make your server read your own network.
 *
 * <p>Known gap: the address is checked just before connecting, not on the connection itself. A name
 * that changes its address in between can still slip through. Closing it needs a different HTTP client.
 */
public final class UrlPolicy {
    private final boolean allowInternal;

    private UrlPolicy(boolean allowInternal) {
        this.allowInternal = allowInternal;
    }

    public static UrlPolicy publicHttpsOnly() {
        return new UrlPolicy(false);
    }

    /** For local development and tests only. Allows http and internal addresses. */
    public static UrlPolicy unsafeAllowAll() {
        return new UrlPolicy(true);
    }

    /** Checks the parts that do not need DNS. */
    void checkFormat(URI url) {
        String scheme = url.getScheme();
        boolean ok = "https".equalsIgnoreCase(scheme) || (allowInternal && "http".equalsIgnoreCase(scheme));
        if (!ok) {
            throw new IllegalArgumentException("Webhook URLs must start with https://");
        }
        if (url.getHost() == null) {
            throw new IllegalArgumentException("Webhook URL has no valid host");
        }
        if (url.getRawUserInfo() != null) {
            throw new IllegalArgumentException("Webhook URLs must not contain a user name or password");
        }
    }

    /** @return the reason the address is blocked, or null when it is allowed */
    String blockedReason(URI url) throws UnknownHostException {
        if (allowInternal) {
            return null;
        }
        String host = url.getHost();
        if (host.startsWith("[")) {
            host = host.substring(1, host.length() - 1);
        }
        for (InetAddress address : InetAddress.getAllByName(host)) {
            if (isInternal(address)) {
                return "The URL points to an internal address (" + address.getHostAddress() + ")";
            }
        }
        return null;
    }

    static boolean isInternal(InetAddress a) {
        if (a.isAnyLocalAddress() || a.isLoopbackAddress() || a.isLinkLocalAddress() || a.isSiteLocalAddress()
                || a.isMulticastAddress()) {
            return true;
        }
        byte[] b = a.getAddress();
        int b0 = b[0] & 0xff;
        int b1 = b[1] & 0xff;
        if (a instanceof Inet4Address) {
            return b0 == 0                                          // "this" network
                    || (b0 == 100 && (b1 & 0xc0) == 64)             // carrier-grade NAT
                    || (b0 == 192 && b1 == 0 && b[2] == 0)          // protocol assignments
                    || (b0 == 198 && (b1 & 0xfe) == 18)             // benchmarking
                    || b0 >= 240;                                   // reserved and broadcast
        }
        // Only 2000::/3 is public IPv6. Inside it, block the ranges that wrap an IPv4 address.
        boolean global = (b0 & 0xe0) == 0x20;
        boolean sixToFour = b0 == 0x20 && b1 == 0x02;
        boolean teredo = b0 == 0x20 && b1 == 0x01 && b[2] == 0 && b[3] == 0;
        return !global || sixToFour || teredo;
    }
}
