package net.townymap.api;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import net.townymap.model.EarthMcNationData;
import net.townymap.model.TownData;
import net.townymap.model.TownPopupData;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.zip.GZIPInputStream;

/**
 * Loads historical EarthMC town claims from the Internet Archive's Wayback Machine.
 *
 * <p>EarthMC serves a public squaremap markers file of every town's claim polygon; Wayback snapshots it.
 * This takes the snapshot for a chosen date and parses it into the same {@link TownData} the live map uses,
 * so archive mode reuses the whole renderer. Scoped to the current world (Terra Nostra), whose markers file
 * is exactly today's format — so no schema conversion is needed.
 *
 * <p>A desktop mod has no CORS restriction, so it hits web.archive.org directly with no proxy. The getting,
 * and the keeping, is {@link ArchiveDownloads}. Wayback preserves the original gzip encoding, which is
 * decompressed here.
 */
public final class ArchiveClient {

    private static final Logger LOGGER = LoggerFactory.getLogger("TownyMapAddon");

    private final ArchiveDownloads downloads = new ArchiveDownloads();

    /** The first date Terra Nostra's map existed — earlier queries have no snapshot to find. */
    public static final int MIN_DATE = 20260417;

    /**
     * The first date the Moon existed. It launched on 2026-08-30, and Wayback holds nothing for it before
     * the first capture was requested by hand — nothing crawls that URL on its own.
     */
    public static final int MIN_DATE_MOON = 20260830;

    /** Earliest date worth asking about for a world, so the search bar can reject the rest up front. */
    public static int minDateFor(String worldKey) {
        return net.townymap.TownyMapMod.WORLD_MOON.equals(worldKey) ? MIN_DATE_MOON : MIN_DATE;
    }

    /**
     * A resolved snapshot: the towns, their historical popup info (mayor/residents/founded/etc. as they
     * were on that date, keyed by lower-case town name), the nations that existed on that date (synthesized
     * from the towns' "Member/Capital of" tooltips, keyed by lower-case nation name), and the actual date
     * Wayback returned.
     */
    public record Snapshot(List<TownData> towns, java.util.Map<String, TownPopupData> details,
                           java.util.Map<String, ArchiveTown> fullDetails,
                           java.util.Map<String, EarthMcNationData> nations, int actualDate) {}

    /**
     * Everything the Wayback popup HTML actually carries for a town on the snapshot date — used by the
     * expanded panel. Fields the archive does NOT record (chunks, bank, open/for-sale, spawn, discord…) are
     * deliberately absent rather than shown as zeroes.
     */
    public record ArchiveTown(String name, String nation, boolean capital, String mayor, String founded,
                              boolean pvp, boolean isPublic, int residentCount, int chunks,
                              List<String> residents, List<String> councillors, String board) {}

    /**
     * Loads one world's towns as they were on a day, from the saved copy nearest to it. Never blocks, and
     * completes off the render thread. The Moon has its own captures and its own history.
     *
     * <p>Meant for the one day the player is waiting for: a newer call makes an older one give up its place.
     * If it fails, {@link #reason} says why.
     */
    public CompletableFuture<Snapshot> load(int yyyymmdd, String worldKey) {
        return downloads.want(worldKey, yyyymmdd).thenApplyAsync(day -> {
            try {
                List<TownData> towns = new ArrayList<>();
                java.util.Map<String, TownPopupData> details = new java.util.HashMap<>();
                java.util.Map<String, ArchiveTown> fullDetails = new java.util.HashMap<>();
                java.util.Map<String, EarthMcNationData> nations = new java.util.HashMap<>();
                parseSquaremap(JsonParser.parseString(decode(day.body())), towns, details, fullDetails, nations);
                LOGGER.info("[TownyMap] Archive {} → snapshot {} , {} towns, {} nations",
                        yyyymmdd, day.date(), towns.size(), nations.size());
                if (!towns.isEmpty()) return new Snapshot(towns, details, fullDetails, nations, day.date());
            } catch (Exception e) {
                LOGGER.warn("[TownyMap] Archive {} could not be read: {}", yyyymmdd, e.toString());
            }
            downloads.forget(day);
            throw new CompletionException(
                    new ArchiveDownloads.Failure("The copy saved that day cannot be read.", false, null));
        });
    }

    /** Fetches days in the background, the likeliest first, so they open at once if the player goes there. */
    public void ahead(List<Integer> days, String worldKey) { downloads.ahead(worldKey, days); }

    /** The player has stopped waiting, or left the archive. */
    public void release() { downloads.release(); }

    /** Whether a day is here or already on its way, so that asking for it starts no download. */
    public boolean has(int yyyymmdd, String worldKey) { return downloads.has(worldKey, yyyymmdd); }

    /** How much of a day being loaded has arrived, in percent, or 0 until some of it has. */
    public int percent(int yyyymmdd) { return downloads.percent(yyyymmdd); }

    /** Why {@link #load} failed, worded for the player. */
    public static String reason(Throwable error) {
        for (Throwable t = error; t != null; t = t.getCause()) {
            if (t instanceof ArchiveDownloads.Failure) return t.getMessage();
        }
        return "That day could not be loaded.";
    }

    /** The text of a downloaded copy, which is gzip if EarthMC sent it that way (it always has). */
    private static String decode(byte[] body) throws IOException {
        boolean gzip = body.length > 1 && (body[0] & 0xFF) == 0x1F && (body[1] & 0xFF) == 0x8B;
        if (!gzip) return new String(body, StandardCharsets.UTF_8);
        try (GZIPInputStream in = new GZIPInputStream(new ByteArrayInputStream(body))) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    /**
     * squaremap schema. Only the "towny" layer is read — a snapshot also carries a "folia-regions" layer
     * of region polygons and chunk-border polylines, which are not towns and must not be drawn. Each town's
     * popup HTML is parsed into a historical {@link TownPopupData} so clicking it shows that date's info.
     */
    private static void parseSquaremap(JsonElement root, List<TownData> towns,
                                       java.util.Map<String, TownPopupData> details,
                                       java.util.Map<String, ArchiveTown> fullDetails,
                                       java.util.Map<String, EarthMcNationData> nations) {
        if (!root.isJsonArray()) return;
        for (JsonElement layerEl : root.getAsJsonArray()) {
            if (!layerEl.isJsonObject()) continue;
            JsonObject layer = layerEl.getAsJsonObject();
            if (!"towny".equalsIgnoreCase(str(layer, "id"))) continue;   // towns only, no regions/borders
            JsonElement markersEl = layer.get("markers");
            if (markersEl == null || !markersEl.isJsonArray()) continue;
            for (JsonElement mEl : markersEl.getAsJsonArray()) {
                if (!mEl.isJsonObject()) continue;
                JsonObject m = mEl.getAsJsonObject();
                if (!"polygon".equalsIgnoreCase(str(m, "type"))) continue;
                String tooltip = str(m, "tooltip"), popup = str(m, "popup");
                String name = markerName(tooltip, popup);
                int rgb = TownData.parseHexColor(firstNonBlank(str(m, "color"), str(m, "fillColor")), 0x3BFF3B);
                int fillRgb = TownData.parseHexColor(firstNonBlank(str(m, "fillColor"), str(m, "color")), rgb);
                List<int[][]> rings = new ArrayList<>();
                JsonElement pts = m.get("points");
                if (pts != null && pts.isJsonArray()) {
                    for (JsonElement grp : pts.getAsJsonArray()) {
                        if (!grp.isJsonArray()) continue;
                        for (JsonElement ringEl : grp.getAsJsonArray()) {
                            if (ringEl.isJsonArray()) addRing(rings, ringEl.getAsJsonArray());
                        }
                    }
                }
                if (rings.isEmpty()) continue;
                TownData town = new TownData(name, rgb, fillRgb, rings);
                towns.add(town);
                String key = name.toLowerCase(java.util.Locale.ROOT);
                // The live map's own count, so an archived day and today agree on how a claim is
                // measured. This used a signed-area sum, which depends on which way squaremap winds each
                // ring and so could count an enclave as claimed or cancel an outpost out; the live count
                // goes by how deeply each ring is nested, whichever way it is wound.
                ArchiveTown at = parseArchiveTown(name, tooltip, popup, town.approximateChunks());
                fullDetails.putIfAbsent(key, at);
                details.putIfAbsent(key, toPopupData(at));
            }
        }
        buildNations(fullDetails.values(), nations);
    }

    /**
     * Synthesizes each nation from its member towns — capital, town count, and the residents/chunks summed
     * across them (a resident belongs to exactly one town, so the sum is the nation's resident count). Only
     * nations that actually existed on the snapshot date appear, with that date's totals.
     */
    private static void buildNations(java.util.Collection<ArchiveTown> towns,
                                     java.util.Map<String, EarthMcNationData> nations) {
        java.util.Map<String, int[]> agg = new java.util.HashMap<>();       // key → {towns, residents, chunks}
        java.util.Map<String, String> display = new java.util.HashMap<>();  // key → original-case name
        java.util.Map<String, String> capital = new java.util.HashMap<>();  // key → capital town name
        for (ArchiveTown t : towns) {
            if (t.nation() == null || t.nation().isBlank()) continue;
            String key = t.nation().toLowerCase(java.util.Locale.ROOT);
            display.putIfAbsent(key, t.nation());
            int[] a = agg.computeIfAbsent(key, k -> new int[3]);
            a[0]++;
            a[1] += t.residentCount();
            a[2] += t.chunks();
            if (t.capital()) capital.put(key, t.name());
        }
        for (java.util.Map.Entry<String, int[]> e : agg.entrySet()) {
            int[] a = e.getValue();
            nations.put(e.getKey(), archiveNation(display.get(e.getKey()),
                    capital.getOrDefault(e.getKey(), ""), a[0], a[1], a[2]));
        }
    }

    /** A nation record synthesized from the snapshot: name, capital, and the town/resident/chunk totals for
     *  that date. The rest (king, bank, allies, spawn, bonus…) isn't in the markers, so it stays empty. */
    private static EarthMcNationData archiveNation(String name, String capitalTown,
                                                   int townCount, int residentCount, int chunkCount) {
        return new EarthMcNationData(name, "", "", "", "", capitalTown, "",
                townCount, residentCount, chunkCount, 0, 0, 0, 0.0, false, false, false, false, 0, 0, -1, -1, 0L);
    }

    private static final String DEFAULT_BOARD = "/town set board [msg]";

    /** Parses everything the archived popup HTML records for a town — the info as it was on that date. */
    private static ArchiveTown parseArchiveTown(String name, String tooltip, String popup, int chunks) {
        String mayor = group(popup, "Mayor:\\s*<b[^>]*>(.*?)</b>");
        String founded = group(popup, "Founded:\\s*<b[^>]*>(.*?)</b>");
        boolean pvp = "true".equalsIgnoreCase(group(popup, "PVP:\\s*<b[^>]*>(.*?)</b>"));
        boolean isPublic = "true".equalsIgnoreCase(group(popup, "Public:\\s*<b[^>]*>(.*?)</b>"));
        int residentCount = parseIntOr(group(popup, "Residents:\\s*<b[^>]*>(\\d+)</b>"), 0);
        List<String> residents = splitNames(group(popup, "</summary>(.*?)</details>"));
        List<String> councillors = splitNames(group(popup, "Councillors:\\s*<b[^>]*>(.*?)</b>"));

        // The <i>…</i> line is the town board; the default placeholder means no board is set.
        String board = group(popup, "<i>(.*?)</i>");
        if (DEFAULT_BOARD.equalsIgnoreCase(board)) board = "";

        String nation = "";
        boolean capital = false;
        java.util.regex.Matcher nm = java.util.regex.Pattern
                .compile("\\(\\s*(Member|Capital) of\\s+(.*?)\\)", java.util.regex.Pattern.CASE_INSENSITIVE)
                .matcher(tooltip == null ? "" : tooltip);
        if (nm.find()) { capital = "capital".equalsIgnoreCase(nm.group(1)); nation = nm.group(2).trim(); }

        return new ArchiveTown(name, nation, capital, mayor, founded, pvp, isPublic,
                residentCount, chunks, residents, councillors, board);
    }

    /** The compact {@link TownPopupData} the right-click popup uses; unknown fields stay at their sentinels
     *  (maxChunks stays -1 — the archive knows the claimed count, not the town's claim limit). */
    private static TownPopupData toPopupData(ArchiveTown a) {
        return new TownPopupData(a.name(), a.nation(), "", a.board(), a.mayor(), a.chunks(), a.founded(), a.pvp(),
                a.isPublic(), false, false, false, false, !a.nation().isBlank(), a.residentCount(), 0, -1, -1, false, false);
    }

    /** Splits a comma-separated name list, dropping the "None" placeholder and blanks. */
    private static List<String> splitNames(String csv) {
        List<String> out = new ArrayList<>();
        if (csv == null) return out;
        for (String part : csv.split(",")) {
            String n = part.replaceAll("<[^>]+>", "").trim();
            if (!n.isEmpty() && !"None".equalsIgnoreCase(n)) out.add(n);
        }
        return out;
    }

    private static String group(String html, String regex) {
        if (html == null) return "";
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile(regex, java.util.regex.Pattern.CASE_INSENSITIVE | java.util.regex.Pattern.DOTALL)
                .matcher(html);
        return m.find() ? m.group(1).replaceAll("<[^>]+>", "").trim() : "";
    }

    private static int parseIntOr(String s, int fallback) {
        try { return Integer.parseInt(s.trim()); } catch (Exception e) { return fallback; }
    }

    private static void addRing(List<int[][]> rings, JsonArray ringArr) {
        List<int[]> pts = new ArrayList<>();
        for (JsonElement el : ringArr) {
            if (!el.isJsonObject()) continue;
            JsonObject o = el.getAsJsonObject();
            if (o.has("x") && o.has("z")) {
                pts.add(new int[]{intOf(o, "x", 0), intOf(o, "z", 0)});
            }
        }
        if (pts.size() >= 3) rings.add(pts.toArray(new int[pts.size()][]));
    }

    /** Null-safe int read: has() is true for a JSON null, and getAsInt() on that throws. */
    private static int intOf(JsonObject obj, String key, int fallback) {
        try {
            JsonElement el = obj.get(key);
            return el != null && el.isJsonPrimitive() ? el.getAsInt() : fallback;
        } catch (Exception e) {
            return fallback;
        }
    }

    private static String str(JsonObject o, String key) {
        JsonElement el = o.get(key);
        return el != null && el.isJsonPrimitive() ? el.getAsString() : "";
    }

    private static String firstNonBlank(String a, String b) {
        return a != null && !a.isBlank() ? a : (b != null ? b : "");
    }

    private static String markerName(String tooltip, String popup) {
        String n = boldText(tooltip);
        if (n == null) n = boldText(popup);
        return n != null ? n : "?";
    }

    private static String boldText(String html) {
        if (html == null || html.isBlank()) return null;
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("<b>(.*?)</b>", java.util.regex.Pattern.CASE_INSENSITIVE).matcher(html);
        if (m.find()) {
            String s = m.group(1).replaceAll("<[^>]+>", "").trim();
            if (!s.isBlank()) return s;
        }
        String stripped = html.replaceAll("<[^>]+>", "").trim();
        return stripped.isBlank() ? null : stripped.split("\\n")[0].trim();
    }
}
