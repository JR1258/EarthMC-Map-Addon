package net.townymap.api;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import net.townymap.util.HttpStack;
import net.townymap.util.UserAgent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.CompletableFuture;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Looks on GitHub for a newer release of this mod, for the Minecraft version being played.
 *
 * <p>Publishing a release is all it takes, because the tag says everything: {@code v1.4.15-26.4} is
 * 1.4.15 for 26.4, {@code v1.4.15-26.1.x} is for any 26.1, and a bare {@code v1.4.15} is for 1.21.11.
 * {@code v1.4.15-all} is for all of them: one jar with every build in it, see tools/combine/combine.sh.
 * Somebody whose Minecraft a release skipped hears nothing, as there would be nothing to download.
 * Drafts and pre-releases do not count, so either is a way to put a build up without announcing it.
 *
 * <p>GitHub answers 60 anonymous requests an hour per address. One per launch is far below that, but the
 * address may be a VPN's, shared with strangers, so a refusal is normal and only means asking later.
 */
public final class UpdateCheck {

    private static final Logger LOGGER = LoggerFactory.getLogger("TownyMapAddon");

    private static final String REPO = "JR1258/EarthMC-Map-Addon";
    /** Thirty are the last six rounds of five, so one version's string of fixes cannot hide another's. */
    private static final String RELEASES = "https://api.github.com/repos/" + REPO + "/releases?per_page=30";
    private static final Pattern TAG = Pattern.compile("v(\\d+(?:\\.\\d+)*)(?:-([\\w.]+))?");
    private static final Pattern NUMBER = Pattern.compile("\\d{1,8}(?:\\.\\d{1,8})*");
    /** The Minecraft version of a tag that names none: the first one this mod was made for. */
    private static final String BARE_TAG = "1.21.11";
    private static final String EVERY_VERSION = "all";
    /** How long a release is out before anyone is told: Modrinth gets it minutes after GitHub does. */
    private static final Duration SETTLE = Duration.ofMinutes(30);

    public enum State { UNKNOWN, CHECKING, CURRENT, NEWER, FAILED }

    /**
     * What is known so far.
     *
     * @param version the newer version, when there is one
     * @param page    its page on GitHub
     * @param notes   its release notes, in markdown
     * @param atMs    when this was found out
     */
    public record Status(State state, String version, String page, String notes, long atMs) {
        Status(State state, long atMs) { this(state, "", "", "", atMs); }
    }

    record Release(String version, String tag, String notes) {}

    private static volatile Status status = new Status(State.UNKNOWN, 0L);

    private UpdateCheck() {}

    public static Status status() { return status; }

    /** The version of this mod that is running, e.g. 1.4.14. */
    public static String installed() { return UserAgent.version("townymapaddon"); }

    /** Asks GitHub, unless an answer is already on its way. Returns at once. */
    public static void run() {
        if (status.state() == State.CHECKING) return;
        status = new Status(State.CHECKING, System.currentTimeMillis());
        CompletableFuture.supplyAsync(() -> {
            try {
                return ask();
            } catch (Throwable t) {   // whatever it was, the state must not stay at CHECKING
                LOGGER.info("[TownyMap] Could not check for a new version: {}", t.toString());
                return new Status(State.FAILED, System.currentTimeMillis());
            }
        }).thenAccept(found -> status = found);
    }

    private static Status ask() throws Exception {
        HttpResponse<byte[]> response = HttpStack.client().send(
                HttpRequest.newBuilder(URI.create(RELEASES))
                        .timeout(Duration.ofSeconds(15))
                        .header("User-Agent", REPO + " update check")
                        .header("Accept", "application/vnd.github+json")
                        .header("Accept-Encoding", "gzip")
                        .GET().build(),
                HttpResponse.BodyHandlers.ofByteArray());
        if (response.statusCode() != 200) throw new IOException("HTTP " + response.statusCode());

        long now = System.currentTimeMillis();
        String installed = installed(), minecraft = UserAgent.version("minecraft");
        Release newest = newest(JsonParser.parseString(SquaremapApiClient.decodeBody(response)).getAsJsonArray(),
                minecraft, now);
        boolean newer = newest != null && compare(newest.version(), installed) > 0;
        LOGGER.info("[TownyMap] Version {} for Minecraft {}: {}", installed, minecraft,
                newer ? newest.version() + " is out" : "up to date");
        return newer
                ? new Status(State.NEWER, newest.version(),
                        "https://github.com/" + REPO + "/releases/tag/" + newest.tag(),
                        newest.notes(), now)
                : new Status(State.CURRENT, now);
    }

    /** The highest version released for a Minecraft version, or null if none of these are for it. */
    static Release newest(JsonArray releases, String minecraft, long nowMs) {
        Release best = null;
        for (JsonElement element : releases) {
            JsonObject release = element.getAsJsonObject();
            if (release.get("draft").getAsBoolean() || release.get("prerelease").getAsBoolean()) continue;
            Matcher tag = TAG.matcher(release.get("tag_name").getAsString());
            if (!tag.matches() || !covers(tag.group(2), minecraft)) continue;
            long published = Instant.parse(release.get("published_at").getAsString()).toEpochMilli();
            if (nowMs - published < SETTLE.toMillis()) continue;
            if (best != null && compare(tag.group(1), best.version()) <= 0) continue;
            JsonElement notes = release.get("body");
            best = new Release(tag.group(1), tag.group(),
                    notes != null && notes.isJsonPrimitive() ? notes.getAsString() : "");
        }
        return best;
    }

    /** Whether a tag's ending is for a Minecraft version: "26.4" is for 26.4 and any 26.4.1, "26.1.x" for any 26.1. */
    static boolean covers(String ending, String minecraft) {
        if (EVERY_VERSION.equals(ending)) return true;
        String line = ending == null ? BARE_TAG : ending.endsWith(".x") ? ending.substring(0, ending.length() - 2) : ending;
        return minecraft.equals(line) || minecraft.startsWith(line + ".");
    }

    /** Above zero when {@code a} is the later version. As numbers, so that 1.4.14 comes after 1.4.9. */
    static int compare(String a, String b) {
        Matcher x = NUMBER.matcher(a), y = NUMBER.matcher(b);
        if (!x.lookingAt() || !y.lookingAt()) return 0;   // a development build: nothing to say about it
        String[] p = x.group().split("\\."), q = y.group().split("\\.");
        for (int i = 0; i < Math.max(p.length, q.length); i++) {
            int c = Integer.compare(i < p.length ? Integer.parseInt(p[i]) : 0, i < q.length ? Integer.parseInt(q[i]) : 0);
            if (c != 0) return c;
        }
        return 0;
    }
}
