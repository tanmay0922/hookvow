package io.github.tanmay0922.webhooks;

import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;

/**
 * Decides which customer URLs may be called. Without this, a customer could register an internal
 * address and make your server read your own network.
 *
 * <p>The name is looked up once per attempt. The addresses that passed the check are the ones that get
 * connected to, so a name that changes its address in between gains nothing.
 */
public final class UrlPolicy {
    interface Lookup {
        InetAddress[] find(String host) throws UnknownHostException;
    }

    private final boolean allowInternal;
    private final Lookup lookup;

    UrlPolicy(boolean allowInternal, Lookup lookup) {
        this.allowInternal = allowInternal;
        this.lookup = lookup;
    }

    public static UrlPolicy publicHttpsOnly() {
        return new UrlPolicy(false, InetAddress::getAllByName);
    }

    /** For local development and tests only. Allows http and internal addresses. */
    public static UrlPolicy unsafeAllowAll() {
        return new UrlPolicy(true, InetAddress::getAllByName);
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

    /**
     * Looks up the host and returns the only addresses that may be connected to.
     *
     * @throws BlockedException if any address is internal
     */
    InetAddress[] resolve(URI url) throws UnknownHostException, BlockedException {
        String host = url.getHost();
        if (host.startsWith("[")) {
            host = host.substring(1, host.length() - 1);
        }
        InetAddress[] addresses = lookup.find(host);
        if (!allowInternal) {
            for (InetAddress address : addresses) {
                if (isInternal(address)) {
                    throw new BlockedException("The URL points to an internal address (" + address.getHostAddress() + ")");
                }
            }
        }
        return addresses;
    }

    static final class BlockedException extends Exception {
        private static final long serialVersionUID = 1;

        BlockedException(String message) {
            super(message);
        }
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
