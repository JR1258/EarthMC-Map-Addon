package net.townymap.util;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.concurrent.Executors;

/**
 * One HTTP client for the whole addon, able to change address family when one of them is broken.
 *
 * <p>Java's {@code HttpClient} resolves a host and connects to a single address. It does not try
 * the others, and it certainly does not do what every browser does -- race IPv4 and IPv6 and keep
 * whichever answers first. So on a machine whose IPv6 is advertised but not routed, the browser
 * papers over it in a few hundred milliseconds and Java sits there until the connect timeout, every
 * request, forever. The map goes blank, nothing else on the machine misbehaves, and the addon looks
 * broken. That is not a hypothetical: it cost a player two days and a reinstall.
 *
 * <p>Which family is tried first is not ours to choose either. It comes from the platform's address
 * ordering, so the same build works on one machine and fails on another with no difference in the
 * addon at all.
 *
 * <p>What can be chosen is the local address to bind, and binding an IPv4 one confines a client to
 * IPv4. So: three clients, and when a connection fails in a way that looks like the network rather
 * than the server, both families are probed directly and the working one is kept. Not a true race
 * -- the first request of a session still pays the timeout -- but the outcome is the same, it costs
 * nothing when the network is healthy, and it needs no flags from anybody.
 */
public final class HttpStack {

    private static final Logger LOGGER = LoggerFactory.getLogger("townymapaddon");

    public enum Family {
        DUAL("the system default"), IPV4("IPv4 only"), IPV6("IPv6 only");
        public final String label;
        Family(String label) { this.label = label; }
    }

    /** Long enough to cross an ocean, short enough that a dead family is not a visible stall. */
    private static final int PROBE_TIMEOUT_MS = 3_000;
    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(10);

    private static volatile Family family = Family.DUAL;
    private static volatile HttpClient client = build(Family.DUAL);
    /** Set once a probe has run, so a genuinely unreachable server is not re-probed on every request. */
    private static volatile boolean probed = false;
    private static volatile String diagnosis = null;

    private HttpStack() {}

    public static HttpClient client() { return client; }
    public static Family family()     { return family; }

    /** A short phrase naming a broken family, or null while nothing is known to be wrong. */
    public static String diagnosis()  { return diagnosis; }

    private static HttpClient build(Family f) {
        HttpClient.Builder b = HttpClient.newBuilder()
                .connectTimeout(CONNECT_TIMEOUT)
                // NORMAL, because two of the callers folded into this needed redirects followed and
                // one of them asked for ALWAYS. ALWAYS also follows https down to http, which is a
                // downgrade none of them actually wants and which this is not the place to grant.
                .followRedirects(HttpClient.Redirect.NORMAL)
                .executor(Executors.newVirtualThreadPerTaskExecutor());
        try {
            // 0.0.0.0 and :: are the wildcard addresses of each family: binding one does not pin the
            // route, only the protocol the socket speaks.
            if (f == Family.IPV4) b = b.localAddress(InetAddress.getByName("0.0.0.0"));
            if (f == Family.IPV6) b = b.localAddress(InetAddress.getByName("::"));
        } catch (Exception e) {
            // A machine with no address of that family at all. The dual-stack client is still right.
            LOGGER.warn("[TownyMap] Could not bind a {} client: {}", f.label, e.toString());
        }
        return b.build();
    }

    /**
     * Whether a failure looks like the network rather than the server.
     *
     * <p>A refusal, a 500 or a parse error all mean the far end answered, and changing which family
     * carries the question would not change the answer. Only a connection that never completed is
     * worth re-asking over a different path.
     */
    public static boolean isConnectFailure(Throwable t) {
        for (Throwable e = t; e != null; e = e.getCause()) {
            if (e instanceof java.net.http.HttpConnectTimeoutException) return true;
            if (e instanceof java.net.ConnectException) return true;
            if (e instanceof java.net.SocketTimeoutException) return true;
            if (e instanceof java.net.NoRouteToHostException) return true;
        }
        return false;
    }

    /**
     * Probes both families against a host and keeps the one that answers.
     *
     * @return true if the family changed, so the caller's request is worth retrying.
     */
    public static synchronized boolean onConnectFailure(String host) {
        if (probed || host == null || host.isBlank()) return false;
        probed = true;
        Probe v4 = probe(host, false);
        Probe v6 = probe(host, true);
        // A family is only broken if the host offers it and none of its addresses answer. A host
        // with no AAAA record at all is not evidence of anything -- calling that broken IPv6 would
        // be a confident, wrong diagnosis, and this exists precisely to stop people chasing those.
        boolean useV4 = v4 == Probe.OK && v6 == Probe.UNREACHABLE;
        boolean useV6 = v6 == Probe.OK && v4 == Probe.UNREACHABLE;
        if (!useV4 && !useV6) return false;
        Family pick = useV4 ? Family.IPV4 : Family.IPV6;
        diagnosis = useV4 ? "IPv6 is not working on this network" : "IPv4 is not working on this network";
        family = pick;
        client = build(pick);
        LOGGER.warn("[TownyMap] {} -- {} answered and the other did not, so all requests will use"
                + " {} from now on. Nothing needs changing; this is handled.",
                diagnosis, useV4 ? "IPv4" : "IPv6", pick.label);
        return true;
    }

    /** Whether a family is usable, unusable, or simply not offered by this host. */
    private enum Probe { ABSENT, UNREACHABLE, OK }

    /** A plain TCP connect on 443, which is the question being asked and nothing more. */
    private static Probe probe(String host, boolean wantV6) {
        boolean any = false;
        try {
            for (InetAddress a : InetAddress.getAllByName(host)) {
                if ((a instanceof Inet6Address) != wantV6) continue;
                any = true;
                try (Socket s = new Socket()) {
                    s.connect(new InetSocketAddress(a, 443), PROBE_TIMEOUT_MS);
                    return Probe.OK;
                } catch (Exception ignored) {
                    // Try the next address of this family before giving up on the family itself.
                }
            }
        } catch (Exception ignored) {
            // Resolution failed, which is a different problem and not one a family switch fixes.
        }
        return any ? Probe.UNREACHABLE : Probe.ABSENT;
    }
}
