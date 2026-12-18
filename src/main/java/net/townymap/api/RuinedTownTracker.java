package net.townymap.api;

import net.townymap.TownyMapConfig;
import net.townymap.TownyMapMod;
import net.townymap.model.TownData;
import net.townymap.util.ChunkRings;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Keeps towns that have fallen into ruin on the map, which EarthMC's own map does not.
 *
 * <p>squaremap drops a ruined town from {@code markers.json} the moment it falls -- measured on
 * 2026-12-12, 67 towns were in ruin and not one appeared there. The EarthMC API still has all of
 * them, shapes included: {@code GET /v4/towns} is Towny's whole town list with nothing filtered out,
 * and the town record serialises {@code coordinates.townBlocks} for a ruined town exactly as for a
 * living one (both read from EMCAPI's source). What the API lacks is a filter, so this asks the
 * cheapest question that has the answer:
 *
 * <ol>
 *   <li>{@code GET /v4/towns} -- every town name, ruined ones among them;</li>
 *   <li>minus every town the live map draws -- leaving the ruined, plus a stray or two the map has
 *       not caught up with yet;</li>
 *   <li>{@code POST /v4/towns} on that short list, templated down to name, status, timestamps and
 *       coordinates -- {@code status.isRuined} settles each one and {@code townBlocks} is its outline.</li>
 * </ol>
 *
 * <p>Two requests every ten minutes while a map is drawing. Nothing is written to disk: each answer
 * simply replaces the last, so a ruin that is reclaimed or deleted is gone at the next check with no
 * bookkeeping. Needs an API key, as every /v4 call has since 2026-11-19.
 */
public final class RuinedTownTracker {

    private static final Logger LOGGER = LoggerFactory.getLogger("TownyMapAddon");

    /** Ruins change slowly -- about one town an hour falls -- and this costs two requests a time. */
    private static final long REFRESH_MS = 10L * 60 * 1000;

    /**
     * The most "listed but not on the map" names worth querying. A normal difference is the ruins
     * plus a handful; a map list that is partial or still loading makes thousands of towns look
     * missing, and querying them all would be dozens of requests for a wrong answer. Three
     * templated POSTs at most.
     */
    static final int MAX_CANDIDATES = 300;

    /** Grey, outside EarthMC's palette of saturated nation colours. Judged composited, not neat -- the
     *  fill lands at about a quarter opacity over terrain, the outline at about two thirds. What the
     *  minimap shows; the world map draws ruins live in the map-mode colour instead (renderRuinsLayer). */
    private static final int RUIN_OUTLINE_RGB = 0xA8A8A8;
    private static final int RUIN_FILL_RGB    = 0x454545;

    /**
     * Atomic because the render thread reads it while the fetch completes on another. The world
     * map's tile cache and the minimap's render cache key on list identity, so a version that moved
     * without the list changing -- or the reverse -- would either re-bake for nothing or never show
     * the new ruins.
     */
    private static final AtomicInteger version = new AtomicInteger();
    /** Terra Nostra only: {@code coordinates.townBlocks} is a town's Earth claim and nothing else. */
    private static volatile List<TownData> ruins = List.of();
    private static volatile Set<String> ruinKeys = Set.of();
    /** key -> when the town fell (epoch ms), from the API's {@code timestamps.ruinedAt}. */
    private static volatile java.util.Map<String, Long> ruinedAtByKey = java.util.Map.of();
    /** Identity of the last published set, so an unchanged answer keeps the same list instance. */
    private static volatile long publishedSignature = 0L;
    /** Set while the search bar holds an m:ruins filter -- see setRequestedBySearch. */
    private static volatile boolean requestedBySearch = false;
    /** Whether an answer has landed since the last clear -- separates "no ruins" from "not asked yet". */
    private static volatile boolean loaded = false;

    /** Stamped on the ATTEMPT, never on success -- a guard that only arms when the call works runs at
     *  frame rate when it doesn't, which has bitten this codebase twice. */
    private static volatile long lastAttemptMs = 0L;
    private static final AtomicBoolean running = new AtomicBoolean(false);

    private RuinedTownTracker() {}

    /**
     * Refreshes the ruin set if it is due. Called from the world map and minimap render paths, so it
     * runs only while something is drawing; everything past the first few checks is off-thread.
     */
    public static void maybeRefresh(EarthMcApiClient api, SquaremapApiClient map) {
        if (api == null || map == null) return;
        if (!enabled()) {
            clear();
            return;
        }
        if (!api.hasApiKey()) return;
        long now = System.currentTimeMillis();
        if (now - lastAttemptMs < REFRESH_MS) return;
        // Earth's list must be in hand before the difference means anything. Checked without stamping:
        // it costs nothing and opens no socket, so it may as well be asked again next frame.
        if (map.getLiveTowns(TownyMapMod.WORLD_OVERWORLD).isEmpty()) return;
        if (!running.compareAndSet(false, true)) return;
        lastAttemptMs = now;

        // Keys from EVERY world held, not Earth alone: a town whose only claims are on the Moon is not
        // on Earth's map either, and without this it would be queried every ten minutes for nothing.
        Set<String> onMap = map.liveTownKeys();
        api.fetchRuinedTowns(onMap, MAX_CANDIDATES).whenComplete((found, err) -> {
            try {
                // A failed or refused answer keeps what is on screen. Clearing would make every ruin
                // blink out for ten minutes whenever the API hiccupped.
                if (err == null && found != null) publish(found);
            } catch (Exception e) {
                LOGGER.warn("[TownyMap] Ruins: could not build the outlines: {}", e.toString());
            } finally {
                running.set(false);
            }
        });
    }

    /** Drops everything, e.g. when the setting is turned off, so turning it back on starts clean. */
    public static void clear() {
        lastAttemptMs = 0L;
        loaded = false;
        if (ruins.isEmpty()) return;
        ruins = List.of();
        ruinKeys = Set.of();
        ruinedAtByKey = java.util.Map.of();
        publishedSignature = 0L;
        version.incrementAndGet();
    }

    public static int version() { return version.get(); }

    public static int heldCount() { return ruins.size(); }

    /** An m:ruins filter asks for ruins the way the Ruins mode does, whatever the layer toggle says. */
    public static void setRequestedBySearch(boolean requested) { requestedBySearch = requested; }

    /** True once the API has answered since the layer was last switched on. */
    public static boolean hasLoaded() { return loaded; }

    /**
     * The ruins to draw for one world, grey. The same instance is returned until the set really
     * changes -- see {@link #version}.
     */
    public static List<TownData> ruinedFor(String world) {
        if (!enabled() || !TownyMapMod.WORLD_OVERWORLD.equals(world)) return List.of();
        return ruins;
    }

    /**
     * Whether this world and town key name a ruin being drawn -- for passes that run over the
     * drawing list but mean only living towns, above all the visible-detail sweep, which spends keyed
     * /v4 lookups on things a ruin does not have.
     */
    public static boolean isRuin(String world, String key) {
        Set<String> keys = ruinKeys;
        return !keys.isEmpty() && TownyMapMod.WORLD_OVERWORLD.equals(world) && keys.contains(key);
    }

    /** When the town with this key fell, in epoch ms, or 0 when unknown. */
    public static long ruinedAtMs(String key) {
        Long at = ruinedAtByKey.get(key);
        return at == null ? 0L : at;
    }

    /** "fell 14h ago" for the town with this key, or "" when the fall time is unknown. */
    public static String fellAgo(String key) {
        long at = ruinedAtMs(key);
        if (at <= 0) return "";
        long hours = Math.max(0, (System.currentTimeMillis() - at) / 3_600_000L);
        return "fell " + (hours < 1 ? "under 1h ago" : hours < 48 ? hours + "h ago" : (hours / 24) + "d ago");
    }

    /** On when the always-on layer is, or while the Ruins map mode is selected -- choosing the mode is
     *  asking to see ruins, whatever the layer toggle says. */
    private static boolean enabled() {
        TownyMapConfig cfg = TownyMapMod.getConfig();
        return cfg != null && (cfg.ruinedTownsEnabled || cfg.townStatusOverlayMode == TownyMapMod.RUINED_MODE
                || requestedBySearch);
    }

    private static void publish(List<EarthMcApiClient.RuinedTown> found) {
        List<TownData> out = new ArrayList<>(found.size());
        Set<String> keys = new HashSet<>(found.size() * 2);
        java.util.Map<String, Long> fellAt = new java.util.HashMap<>(found.size() * 2);
        for (EarthMcApiClient.RuinedTown r : found) {
            List<int[][]> rings = ChunkRings.trace(r.chunks());
            if (rings.isEmpty()) continue;   // ruined with no Earth claim -- nothing to draw here
            TownData t = new TownData(r.name(), RUIN_OUTLINE_RGB, RUIN_FILL_RGB, rings);
            out.add(t);
            keys.add(t.key());
            if (r.ruinedAtMs() > 0) fellAt.put(t.key(), r.ruinedAtMs());
        }
        // Outside the signature check below: the fall time never changes once a town is in ruin, so it
        // can be refreshed every time without disturbing the list identity the render caches key on.
        ruinedAtByKey = java.util.Map.copyOf(fellAt);
        loaded = true;
        // Stable order, so the same answer always produces the same signature.
        out.sort(Comparator.comparing(TownData::key));
        long signature = 1L;
        for (TownData t : out) signature = 31L * signature + t.renderSignature();
        if (signature == publishedSignature && out.size() == ruins.size()) return;   // unchanged: keep identity

        int before = ruins.size();
        ruins = List.copyOf(out);
        ruinKeys = Set.copyOf(keys);
        publishedSignature = signature;
        version.incrementAndGet();
        LOGGER.info("[TownyMap] Ruins: {} towns in ruin on Terra Nostra (was {}).", out.size(), before);
    }
}
