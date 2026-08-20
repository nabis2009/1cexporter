package com.onec.log.server.util;

import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.security.util.matcher.InetAddressMatcher;
import org.springframework.security.util.matcher.InetAddressMatchers;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/**
 * Resolves the client IP address from an HTTP request, walking the {@code X-Forwarded-For} chain
 * from the right against a list of trusted proxies.
 *
 * <p><strong>Why right to left.</strong> Each proxy appends the address it received the request
 * from, so the chain grows on the right and the leftmost entry is whatever the original client
 * put there — pure attacker input. Reading it (as this class used to) let a client mint a new
 * rate-limit bucket per request and forge the {@code clientIp} recorded in the audit trail. The
 * rightmost entries were written by our own infrastructure, so walking from the right and
 * stopping at the first address that is not a trusted proxy yields the earliest address we have
 * a reason to believe.
 *
 * <p><strong>Modes.</strong>
 * <ul>
 *   <li>{@code trustForwardedHeaders=false} (default) — headers are ignored entirely;</li>
 *   <li>{@code trustForwardedHeaders=true}, no trusted proxies configured — exactly one proxy is
 *       assumed, so the <em>rightmost</em> entry is taken. Safe by construction: that entry was
 *       written by our directly-connected peer, not by the client;</li>
 *   <li>{@code trustForwardedHeaders=true} with trusted proxies — the walk described above.</li>
 * </ul>
 *
 * <p><strong>When every entry is trusted</strong> the peer address is returned rather than the
 * leftmost entry — the same choice Tomcat's {@code RemoteIpValve} makes. An internal host inside
 * a trusted range could otherwise claim any address within it, which is exactly the spoofing this
 * class exists to prevent.
 *
 * <p><strong>Validation before matching.</strong> Only bare IP literals are accepted, and that
 * check runs <em>before</em> the address reaches the matcher: {@code InetAddressMatcher} parses
 * through {@code InetAddress}, and although the library rejects plain host names, its heuristic
 * still admits shapes like {@code abc:evil.example.com} — a header must never become an outbound
 * DNS lookup.
 */
public final class ClientIpResolver {

    /** Returned when there is no request to inspect, or when the container reports no peer. */
    public static final String UNKNOWN = "unknown";

    /** Default cap on chain length; a legitimate deployment has a handful of hops, not dozens. */
    public static final int DEFAULT_MAX_FORWARDED_HOPS = 10;

    private static final Logger log = LoggerFactory.getLogger(ClientIpResolver.class);

    private static final String HEADER_X_FORWARDED_FOR = "X-Forwarded-For";
    private static final String HEADER_X_REAL_IP = "X-Real-IP";

    /**
     * Guards {@code split} itself: a single header can carry thousands of entries, and the hop
     * limit is only checked after splitting.
     */
    private static final int MAX_HEADER_LENGTH = 2048;

    private static final Pattern IPV4 = Pattern.compile(
            "^((25[0-5]|2[0-4]\\d|1\\d\\d|[1-9]?\\d)\\.){3}(25[0-5]|2[0-4]\\d|1\\d\\d|[1-9]?\\d)$");

    /** Deliberately permissive in shape but strict in alphabet: hex groups, colons, IPv4 tail. */
    private static final Pattern IPV6 = Pattern.compile("^[0-9A-Fa-f:.]{2,45}$");

    private static final String OBFUSCATED_PREFIX = "_";
    private static final String UNKNOWN_IDENTIFIER = "unknown";

    private final boolean trustForwardedHeaders;
    private final List<InetAddressMatcher> trustedProxies;
    private final int maxForwardedHops;

    /**
     * Single-proxy configuration: forwarded headers are either ignored or read as if exactly one
     * reverse proxy sits in front of the application.
     *
     * @param trustForwardedHeaders whether {@code X-Forwarded-For}/{@code X-Real-IP} may be read
     */
    public ClientIpResolver(boolean trustForwardedHeaders) {
        this(trustForwardedHeaders, List.of(), DEFAULT_MAX_FORWARDED_HOPS);
    }

    /**
     * @param trustForwardedHeaders whether {@code X-Forwarded-For}/{@code X-Real-IP} may be read
     * @param trustedProxies        CIDR blocks or plain addresses of proxies in front of the
     *                              application; empty means the single-proxy model
     * @param maxForwardedHops      chains longer than this are discarded as implausible
     * @throws IllegalArgumentException if a configured proxy entry is not a valid address or CIDR
     */
    public ClientIpResolver(boolean trustForwardedHeaders, List<String> trustedProxies, int maxForwardedHops) {
        this.trustForwardedHeaders = trustForwardedHeaders;
        this.maxForwardedHops = maxForwardedHops;
        this.trustedProxies = compile(trustedProxies);

        if (trustForwardedHeaders && this.trustedProxies.isEmpty()) {
            log.warn("onec.log.server.trust-forwarded-headers is enabled without trusted-proxies: "
                    + "assuming a single reverse proxy and reading the rightmost X-Forwarded-For entry. "
                    + "Configure onec.log.server.trusted-proxies when more than one proxy is in front.");
        }
    }

    /**
     * Fails fast at startup: a typo in a CIDR would otherwise degrade silently into "nothing is
     * trusted", and the deployment would keep running with every client attributed to the proxy.
     */
    private static List<InetAddressMatcher> compile(List<String> trustedProxies) {
        if (trustedProxies == null || trustedProxies.isEmpty()) {
            return List.of();
        }
        List<InetAddressMatcher> matchers = new ArrayList<>(trustedProxies.size());
        for (String proxy : trustedProxies) {
            if (proxy == null || proxy.isBlank()) {
                continue;
            }
            try {
                matchers.add(InetAddressMatchers.fromIpAddress(proxy.trim()));
            } catch (RuntimeException e) {
                throw new IllegalArgumentException(
                        "Invalid onec.log.server.trusted-proxies entry: " + proxy, e);
            }
        }
        return List.copyOf(matchers);
    }

    /**
     * Extracts the client IP address from the HTTP request.
     *
     * @param request the HTTP request, may be {@code null}
     * @return a bare IP literal, or {@link #UNKNOWN} when none can be established
     */
    public String resolve(HttpServletRequest request) {
        if (request == null) {
            return UNKNOWN;
        }
        if (!trustForwardedHeaders) {
            return peerAddress(request);
        }
        if (!trustedProxies.isEmpty() && !isTrustedProxy(normalize(request.getRemoteAddr()))) {
            // The immediate peer is not one of ours, so anything it claims about the chain is
            // client-controlled. Only the address the container observed is worth anything here.
            return peerAddress(request);
        }

        String forwardedFor = request.getHeader(HEADER_X_FORWARDED_FOR);
        if (forwardedFor != null && !forwardedFor.isBlank()) {
            return resolveFromChain(forwardedFor, request);
        }

        String realIp = normalize(request.getHeader(HEADER_X_REAL_IP));
        return realIp != null ? realIp : peerAddress(request);
    }

    private String resolveFromChain(String forwardedFor, HttpServletRequest request) {
        if (forwardedFor.length() > MAX_HEADER_LENGTH) {
            log.debug("X-Forwarded-For exceeds {} characters, falling back to the peer address",
                    MAX_HEADER_LENGTH);
            return peerAddress(request);
        }

        String[] entries = forwardedFor.split(",", -1);
        if (entries.length > maxForwardedHops) {
            log.debug("X-Forwarded-For carries {} entries (limit {}), falling back to the peer address",
                    entries.length, maxForwardedHops);
            return peerAddress(request);
        }

        if (trustedProxies.isEmpty()) {
            String rightmost = normalize(entries[entries.length - 1]);
            return rightmost != null ? rightmost : peerAddress(request);
        }

        for (int i = entries.length - 1; i >= 0; i--) {
            String entry = normalize(entries[i]);
            if (entry == null) {
                // A malformed entry means the chain cannot be trusted any further left.
                return peerAddress(request);
            }
            if (!isTrustedProxy(entry)) {
                return entry;
            }
        }
        // Every hop is one of ours: the request originated inside the trusted perimeter, so the
        // peer address is the most specific thing we know that a client could not have written.
        return peerAddress(request);
    }

    private String peerAddress(HttpServletRequest request) {
        String remoteAddr = request.getRemoteAddr();
        return remoteAddr != null ? remoteAddr : UNKNOWN;
    }

    private boolean isTrustedProxy(String address) {
        if (address == null) {
            return false;
        }
        for (InetAddressMatcher matcher : trustedProxies) {
            try {
                if (matcher.matches(address)) {
                    return true;
                }
            } catch (RuntimeException _) {
                // Address family mismatch or an unparseable literal: not a match, never a failure.
            }
        }
        return false;
    }

    /**
     * Reduces a chain entry to a bare IP literal, or {@code null} when it is not one.
     *
     * <p>Handles the forms proxies actually emit: {@code 203.0.113.7}, {@code 203.0.113.7:1234},
     * {@code [2001:db8::1]}, {@code [2001:db8::1]:443}, {@code 2001:db8::1}. RFC 7239 obfuscated
     * identifiers ({@code _hidden}) and the literal {@code unknown} are rejected — they carry no
     * address, and passing them through would make them rate-limit bucket keys.
     */
    private static String normalize(String entry) {
        if (entry == null) {
            return null;
        }
        String value = entry.trim();
        if (value.isEmpty()
                || value.startsWith(OBFUSCATED_PREFIX)
                || UNKNOWN_IDENTIFIER.equalsIgnoreCase(value)) {
            return null;
        }

        if (value.startsWith("[")) {
            int bracketEnd = value.indexOf(']');
            if (bracketEnd < 0) {
                return null;
            }
            // What follows the bracket must be nothing or ":port" — anything else means the entry
            // is not the form it pretends to be, and truncating it would launder junk into a
            // valid-looking address.
            String suffix = value.substring(bracketEnd + 1);
            if (!suffix.isEmpty() && !(suffix.startsWith(":") && isPort(suffix.substring(1)))) {
                return null;
            }
            value = value.substring(1, bracketEnd);
        } else {
            int firstColon = value.indexOf(':');
            // A single colon means "IPv4:port"; several mean a bare IPv6 address, where the colons
            // are part of the address and must not be cut.
            if (firstColon > 0 && value.indexOf(':', firstColon + 1) < 0) {
                value = value.substring(0, firstColon);
            }
        }

        return isIpLiteral(value) ? value : null;
    }

    private static boolean isPort(String value) {
        if (value.isEmpty() || value.length() > 5) {
            return false;
        }
        for (int i = 0; i < value.length(); i++) {
            if (!Character.isDigit(value.charAt(i))) {
                return false;
            }
        }
        return true;
    }

    private static boolean isIpLiteral(String value) {
        return IPV4.matcher(value).matches() || isIpv6Literal(value);
    }

    /**
     * Validates an IPv6 literal structurally instead of delegating to {@code InetAddress}, which
     * falls back to name resolution for anything it cannot parse — that is exactly the outbound
     * DNS lookup a request header must never trigger.
     */
    private static boolean isIpv6Literal(String value) {
        if (value.indexOf(':') < 0 || !IPV6.matcher(value).matches()) {
            return false;
        }
        int compression = value.indexOf("::");
        if (compression >= 0 && value.indexOf("::", compression + 1) >= 0) {
            return false; // "::" may appear at most once
        }
        // A colon on either edge is only legal as part of "::". Without this, the empty part that
        // split produces would simply be skipped below, and "1:2:3:4:5:6:7:8:" would still count
        // eight groups and pass — a near-miss literal that would then become a bucket key.
        if ((value.startsWith(":") && compression != 0)
                || (value.endsWith(":") && compression != value.length() - 2)) {
            return false;
        }

        String[] parts = value.split(":", -1);
        int groups = 0;
        for (int i = 0; i < parts.length; i++) {
            String part = parts[i];
            if (part.isEmpty()) {
                continue; // produced by "::" or by a leading/trailing colon
            }
            if (part.indexOf('.') >= 0) {
                // An embedded IPv4 tail is only legal as the final element and counts as two groups.
                if (i != parts.length - 1 || !IPV4.matcher(part).matches()) {
                    return false;
                }
                groups += 2;
                continue;
            }
            if (part.length() > 4) {
                return false;
            }
            groups++;
        }

        return compression >= 0 ? groups < 8 : groups == 8;
    }
}
