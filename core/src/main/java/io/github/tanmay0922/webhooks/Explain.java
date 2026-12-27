package io.github.tanmay0922.webhooks;

import java.io.EOFException;
import java.net.ConnectException;
import java.net.NoRouteToHostException;
import java.net.SocketTimeoutException;
import java.security.cert.CertificateExpiredException;
import java.security.cert.CertificateNotYetValidException;
import javax.net.ssl.SSLException;

/** Turns failures into sentences that say what went wrong and, where possible, who should fix it. */
final class Explain {
    private Explain() {}

    static String status(int code) {
        String hint = switch (code) {
            case 401, 403 -> "It refused access. Check for a login, firewall or IP allow list in front of the URL";
            case 404 -> "The server is up, but nothing exists at this path";
            case 405 -> "The path exists, but does not accept POST";
            case 408, 504 -> "It took too long inside the receiver's own systems";
            case 410 -> "The receiver says this URL is gone for good, so the endpoint was disabled";
            case 413 -> "The event is larger than the receiver allows";
            case 429 -> "It asked us to slow down";
            case 502, 503 -> "The receiver's app is probably down or restarting";
            default -> code >= 500 ? "The receiver's own code failed while handling the event"
                    : code >= 400 ? "The receiver rejected the event"
                    : "It redirected. Redirects are not followed; register the final URL instead";
        };
        return "The receiver replied " + code + ". " + hint;
    }

    static String failure(Throwable error, String host) {
        for (Throwable t = error; t != null; t = t.getCause()) {
            if (t instanceof CertificateExpiredException) {
                return "The security certificate of " + host + " has expired (" + t.getMessage() + ")";
            }
            if (t instanceof CertificateNotYetValidException) {
                return "The security certificate of " + host + " is not valid yet (" + t.getMessage() + ")";
            }
            String message = String.valueOf(t.getMessage());
            if (message.contains("subject alternative")) {
                return "The security certificate does not belong to " + host;
            }
            if (message.contains("unable to find valid certification path")) {
                return "The security certificate of " + host + " is not from a trusted authority. "
                        + "It may be self-signed or missing an intermediate certificate";
            }
        }
        return switch (error) {
            case PinnedHttp.NotHttpException e -> host + " answered, but not with a valid HTTP reply";
            case SSLException e -> "A secure connection to " + host + " failed: " + e.getMessage();
            case ConnectException e -> host + " refused the connection. Its server is probably not running";
            case NoRouteToHostException e -> host + " cannot be reached over the network";
            case SocketTimeoutException e -> "Connecting to " + host + " took too long";
            case EOFException e -> host + " closed the connection without replying";
            default -> "The connection to " + host + " broke: " + error.getMessage();
        };
    }
}
