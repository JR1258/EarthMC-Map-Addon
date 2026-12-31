package net.townymap.api;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.reflect.TypeToken;
import net.fabricmc.loader.api.FabricLoader;
import net.townymap.TownyMapMod;
import net.townymap.TownyMapConfig;
import net.townymap.model.PlayerHistoryEntry;
import net.townymap.model.PlayerMarker;
import net.townymap.model.TownData;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.lang.reflect.Type;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Fetches town polygon data and online-player positions from EarthMC's squaremap instance.
 */
public class SquaremapApiClient {

    private static final Logger LOGGER = LoggerFactory.getLogger("TownyMapAddon");
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    private static final Type PLAYER_HISTORY_TYPE = new TypeToken<Map<String, PlayerHistoryEntry>>() {}.getType();
    private static final String PLAYER_HISTORY_FILE = "townymapaddon-player-history.json";
    private static final int MAX_PLAYER_HISTORY = 800;
    private static final long TOWN_MARKER_REFRESH_MS = 60_000L;
    // The player feed regenerates about once a second (max-age=1), so fetching at ~1s captures
    // essentially every update — faster just re-asks for data we already have. This is the live player
    // rate, independent of the (coarser, non-UI) refreshPlayersSecs config.
    private static final long PLAYER_REFRESH_MS = 1_000L;
    /** Cadence with only the minimap up -- see {@link #tickPlayers()}. */
    private static final long PLAYER_REFRESH_IDLE_MS = 3_000L;

    /** Standing still and looking at nothing for this long starts the backoff. */
    private static final long IDLE_AFTER_MS = 120_000L;          // 2 minutes
    /** And this long moves to the slowest rate. */
    private static final long LONG_IDLE_AFTER_MS = 600_000L;     // 10 minutes
    private static final int IDLE_FACTOR = 5;
    private static final int LONG_IDLE_FACTOR = 15;

    /**
     * Stretches a poll interval when nobody is doing anything.
     *
     * <p>A client left running overnight asks for claims and players exactly as often as one being
     * played, and that is most of what a 24/7 install costs. Standing still with no map open is also
     * precisely when the data matters least, so the longer that goes on the slower both feeds get.
     * Any movement or opening a map resets it, so coming back is immediate rather than waiting out
     * whatever interval was in force.
     */
    private static long idleScaled(long base) {
        long idle = TownyMapMod.idleMillis();
        if (idle < IDLE_AFTER_MS) return base;
        return base * (idle < LONG_IDLE_AFTER_MS ? IDLE_FACTOR : LONG_IDLE_FACTOR);
    }
    /**
     * How long a change to the last-seen history waits before it is written. The feed changes every
     * poll -- once a second on the world map -- and two seconds here meant the whole 150 KB file was
     * rewritten every few seconds for as long as the game ran. A minute loses nothing that matters, and
     * the history is also written on the way out, see {@link #stop()}.
     */
    private static final long PLAYER_HISTORY_SAVE_DELAY_MS = 60_000L;
    private static final Pattern BOLD_TEXT =
            Pattern.compile("(?is)<b[^>]*>(.*?)</b>");
    private static final Pattern HTML_TAG =
            Pattern.compile("(?is)<[^>]+>");
    // The same popups carry "Residents: <b>N</b>". Parsing it here gives a resident count for EVERY town
    // for free, where the /towns API would only cover the handful of towns we have fetched details for.
    private static final Pattern POPUP_RESIDENTS =
            Pattern.compile("(?is)Residents\\s*:?\\s*</?[^>]*>?\\s*(\\d+)");
    // squaremap town popups carry "Mayor: <b>Name</b>" — parse it so hover can show the mayor instantly
    // (no per-town API call). See parseMarkers / getTownMayor.
    private static final Pattern POPUP_MAYOR =
            Pattern.compile("(?is)Mayor:\\s*<b[^>]*>(.*?)</b>");
    // Nation from the tooltip: "<b>Town</b> (Member of X)" or "(Capital of X)". Absent for nationless towns.
    // Group 1 = Member|Capital, group 2 = the nation, and the two are deliberately kept APART. Group 2
    // alone goes into townNations, because nearly everything that asks a town for its nation is matching,
    // grouping or counting it -- and a capital whose nation read "Capital of X" matched nothing, split its
    // nation's row in the Stats tables in two and left its residents colourless on the map. Group 1 goes
    // into capitalTowns, and getTownNationLabel puts the two back together for the titles that want it.
    /** The town board, the one italic line in the popup: "<i>De Nile is a river in Egypt.</i>".
     *  Exactly one {@code <i>} appears per popup across all 5,801 of them, and its text matches the
     *  API's own {@code board} verbatim. No unescaping: squaremap emits no HTML entities at all in
     *  this file, and the mayor, nation and founded parsers beside this one make the same assumption. */
    private static final Pattern POPUP_BOARD =
            Pattern.compile("(?is)<i>(.*?)</i>");
    /** "Founded: <b>May 8 2026</b>" -- the same date string the API's timestamps format to. */
    private static final Pattern POPUP_FOUNDED =
            Pattern.compile("(?is)Founded:\\s*<b[^>]*>(.*?)</b>");
    private static final Pattern POPUP_PVP =
            Pattern.compile("(?is)PVP:\\s*<b[^>]*>\\s*(true|false)\\s*</b>");
    private static final Pattern POPUP_PUBLIC =
            Pattern.compile("(?is)Public:\\s*<b[^>]*>\\s*(true|false)\\s*</b>");

    private static final Pattern POPUP_NATION =
            Pattern.compile("(?is)\\(\\s*(Member|Capital) of\\s+(.*?)\\)");

    private final TownyMapConfig config;
    private final ScheduledExecutorService scheduler;
    private final ExecutorService fetchExecutor;

    /**
     * Town polygons per squaremap world.
     *
     * <p>Two worlds are held at once whenever the map is pinned to a world the player is not in: the
     * world map draws the active world while the minimap draws the one the player is standing in, and
     * a single list could only ever satisfy one of them. Terra Nostra carries ~5,500 towns and the Moon
     * 47, so the second world is nearly free.
     */
    private volatile Map<String, List<TownData>> townsByWorld = Map.of();
    /**
     * Serialises every read-modify-write of townsByWorld and the overrides. They are published as
     * immutable copies, which makes reads safe, but two writers -- a markers fetch on its thread and an
     * API claim override on the client thread -- could each copy the old map and the later write would
     * silently undo the earlier one.
     */
    private final Object townsLock = new Object();
    /**
     * world + town key -> geometry the API gave us, standing in until the map publishes the same claims.
     *
     * <p>Keyed by WORLD as well as town, because a Moon outpost is the same town entity as its Earth
     * claim and carries the same name -- all 374 of the Moon's towns share a name with an Earth one. A
     * name-only key therefore collided for every one of them, and an Earth override would replace the
     * Moon town's outline with Earth geometry at Earth coordinates: the Moon claim vanished and its real
     * location read as wilderness.
     */
    private volatile Map<String, TownData> townGeometryOverrides = Map.of();
    private final Map<String, Long> townGeometryOverrideAt = new ConcurrentHashMap<>();

    /** Overrides are per world; a bare town name is ambiguous across Earth and the Moon. */
    private static String overrideKey(String world, String townKey) {
        return world + '\0' + townKey;   // \0, not \u0000: a unicode escape is processed before lexing
    }
    /** An override stands in for publish lag. Past this it is the suspect one, not the map. */
    private static final long GEOMETRY_OVERRIDE_MAX_AGE_MS = 180_000L;
    private volatile List<PlayerMarker> players      = List.of();
    private volatile Map<String, PlayerHistoryEntry> playerHistory = Map.of();
    private volatile Map<String, String> townMayors  = Map.of();   // townKey → mayor, parsed from popups
    private volatile Map<String, Integer> townResidents = Map.of(); // townKey → resident count, from popups
    /** townKey -> chunks claimed, counted from the map's own borders. See {@link #getTownChunks}. */
    private volatile Map<String, Integer> townChunks = Map.of();
    /** townKey -> the rest of what the popup states outright. See {@link MapTownFacts}. */
    private volatile Map<String, MapTownFacts> townFacts = Map.of();
    /** nation (lower case) -> the totals across its towns. See {@link MapNationFacts}. */
    private volatile Map<String, MapNationFacts> nationFacts = Map.of();
    /**
     * Lower-cased player name → the town whose roster lists them, built from the same popups.
     *
     * <p>This is TOWN data, so unlike the EarthMC API it has no opt-out: a player who has opted out of
     * the API still appears on their town's resident list. It is the only way to say anything about
     * those players, and it costs nothing -- we already download and parse these popups.
     */
    private volatile Map<String, String> residentTowns = Map.of();
    private volatile Map<String, String> residentNations = Map.of();
    private volatile Map<String, String> townNations = Map.of();   // townKey → nation, parsed from tooltips
    /** Town keys whose tooltip read "Capital of" rather than "Member of". The nation's name is in
     *  townNations either way; only a title and the capital test itself need to know which it was. */
    private volatile Set<String> capitalTowns = Set.of();
    /** townKey -> the capital's name as the map spells it, for display beside its star. */
    private volatile Map<String, String> capitalDisplayNames = Map.of();

    private final AtomicBoolean markerFetchRunning = new AtomicBoolean(false);
    private final AtomicBoolean playerFetchRunning = new AtomicBoolean(false);
    private final AtomicBoolean playerHistorySaveScheduled = new AtomicBoolean(false);
    private volatile long lastMarkerFetchMs = 0;
    // lastMarkerFetchMs records when a fetch STARTED, so it cannot answer "how old is the data on
    // screen" -- a run of failures keeps bumping it while the claims go stale. These two track the
    // outcome instead, per world: the last time claims actually landed, and why the newest attempt
    // failed. Per world because the status line describes the world on screen, and a Moon file that
    // came back empty says nothing about Terra Nostra's claims.
    private final Map<String, Long> markerSuccessByWorld = new ConcurrentHashMap<>();
    /** world -> why its last claims fetch failed ("" when no reason is known); absent while it works. */
    private final Map<String, String> markerFailureByWorld = new ConcurrentHashMap<>();
    /** world -> how many suspect markers files in a row -- see {@link #suspectMarkers}. */
    private final Map<String, Integer> suspectMarkerRuns = new ConcurrentHashMap<>();
    /** A readable but suspect file is believed once it has come back this many times in a row. */
    private static final int SUSPECT_MARKERS_BELIEVED_AFTER = 3;
    /** Server-stated minimum seconds between fetches, per URL -- see {@link #cacheFloorMs(String)}. */
    private final Map<String, Long> maxAgeMs = new ConcurrentHashMap<>();

    private static final java.util.regex.Pattern MAX_AGE =
            java.util.regex.Pattern.compile("max-age\\s*=\\s*(\\d+)", java.util.regex.Pattern.CASE_INSENSITIVE);

    /**
     * Remembers how long the server said this document stays fresh.
     *
     * <p>Both hosts publish their intent on every response -- markers.json says {@code max-age=120},
     * the player feed says {@code max-age=1} -- and we were polling markers every 60 seconds, twice as
     * often as asked. Those extra polls come back 304 so they cost little, but they are still requests
     * nobody wanted, and reading the header means that if EarthMC ever raises it to shed load we slow
     * down on our own instead of waiting for a mod update.
     */
    /**
     * Records how long a document may be reused, from responses that actually are that document.
     *
     * <p>Errors are skipped, and the reason is sharp. This value becomes a floor on how often the
     * resource is fetched, and an error page is entitled to its own caching rules -- a Cloudflare
     * block or a rate-limit page carrying max-age=86400 would have pinned the claims poll to once a
     * day for the rest of the session. The failure would then outlive whatever caused it, with the
     * addon quietly declining to retry for hours and nothing on screen to say why.
     */
    private void noteCachePolicy(String url, HttpResponse<byte[]> resp) {
        int code = resp.statusCode();
        if (code != 200 && code != 304) return;
        String cc = resp.headers().firstValue("Cache-Control").orElse(null);
        if (cc == null) return;
        String lower = cc.toLowerCase(java.util.Locale.ROOT);
        if (lower.contains("no-store") || lower.contains("no-cache")) {
            maxAgeMs.remove(url);
            return;
        }
        java.util.regex.Matcher m = MAX_AGE.matcher(lower);
        if (m.find()) {
            try {
                maxAgeMs.put(url, Long.parseLong(m.group(1)) * 1000L);
            } catch (NumberFormatException ignored) {
                // Unparseable: leave whatever we had rather than guessing.
            }
        }
    }

    /**
     * The server's own minimum interval for this document, or 0 if it has not said.
     *
     * <p>Only ever used as a floor. Our intervals already exceed it in most states, and a server that
     * wants to be asked more often is not a reason for us to oblige.
     */
    private long cacheFloorMs(String url) {
        Long v = maxAgeMs.get(url);
        return v == null ? 0L : v;
    }

    /** Last ETag seen per URL, so we can ask the server to skip sending unchanged data. */
    private final Map<String, String> etags = new ConcurrentHashMap<>();
    /** Last-Modified per URL, for documents that revalidate by date instead of ETag -- the EarthMC
     *  player feed offers no ETag, and at one poll a second the 304s are the whole saving. */
    private final Map<String, String> lastModified = new ConcurrentHashMap<>();
    /** Unique instance: get() returns this when the server said 304, so it is distinct from any body. */
    private static final String NOT_MODIFIED = new String("__not_modified__");
    private volatile long lastMarkerTickCheckMs = 0;
    private volatile long lastPlayerFetchMs = 0;

    public SquaremapApiClient(TownyMapConfig config) {
        this.config = config;
        this.fetchExecutor = Executors.newVirtualThreadPerTaskExecutor();
        this.scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "TownyMap-Scheduler");
            t.setDaemon(true);
            return t;
        });
        loadPlayerHistory();
    }

    public void start() {
        // Refreshes are driven by tickWhileMapOpen() so gameplay outside the map
        // does not stutter from network calls or JSON parsing.
    }

    public void stop() {
        savePlayerHistoryNow();
        scheduler.shutdownNow();
        fetchExecutor.shutdownNow();
    }

    /** When non-null, archive mode is active: getTowns() serves this frozen snapshot and live refresh is
     *  paused, so the whole renderer shows the historical claims with no other changes. */
    private volatile List<TownData> archiveTowns = null;
    /** Bumped by onWorldChanged() so responses for the world just left can be recognised and dropped. */
    private volatile int worldGeneration = 0;
    /** Last parsed markers per world, kept so the identity maps can be rebuilt from every world held. */
    private volatile Map<String, ParsedMarkers> markersByWorld = Map.of();

    /** Towns of the world the map is showing. Archive snapshots override, and are Terra Nostra only. */
    public List<TownData> getTowns() { return getTowns(TownyMapMod.activeWorldKey()); }

    /** Towns of one specific world -- the minimap asks for the world the player is standing in. */
    public List<TownData> getTowns(String world) {
        if (archiveTowns != null) return archiveTowns;
        return townsByWorld.getOrDefault(world, List.of());
    }

    /** One world's towns from the live map, whether or not an archive snapshot is being shown. */
    public List<TownData> getLiveTowns(String world) {
        return townsByWorld.getOrDefault(world, List.of());
    }

    /**
     * Every town the live map holds, by its map name, each once across every world -- never an archive
     * snapshot. What a server-wide sweep should ask about: a town with a Moon outpost is one town.
     */
    public List<String> liveTownNames() {
        Map<String, String> byKey = new HashMap<>();
        for (List<TownData> towns : townsByWorld.values()) {
            for (TownData t : towns) byKey.putIfAbsent(t.key(), t.name());
        }
        return List.copyOf(byKey.values());
    }

    /** Lower-case keys of every town the live map holds, across every world loaded. */
    public Set<String> liveTownKeys() {
        Set<String> out = new HashSet<>();
        for (List<TownData> towns : townsByWorld.values()) {
            for (TownData t : towns) out.add(t.key());
        }
        return out;
    }

    /** One world's live towns plus the ruins kept for it -- see {@link #getRenderTowns(String)}. */
    public List<TownData> getRenderTowns() { return getRenderTowns(TownyMapMod.activeWorldKey()); }

    private record RenderTowns(List<TownData> live, int ruinVersion, List<TownData> combined) {}
    private final Map<String, RenderTowns> renderTownsCache = new ConcurrentHashMap<>();

    /**
     * The towns to DRAW for one world: the ruins, then the live list.
     *
     * <p>Deliberately separate from {@link #getTowns(String)}, which stays the live map and nothing
     * else -- search, the town cards, the chunk counter and the hover readout all run off that, and a
     * ruin is not a town you can visit, join or count against a nation.
     *
     * <p>Ruins come FIRST so they draw underneath: if someone has claimed over one since the last check,
     * the living claim wins the pixel.
     *
     * <p>The combined list is memoised on the identity of the live list and the ruin version, because
     * both the world map's tile cache and the minimap's visible-render cache test identity to decide
     * whether to re-bake. Returning a fresh list per frame would rebuild every tile, every frame.
     */
    public List<TownData> getRenderTowns(String world) {
        List<TownData> live = getTowns(world);
        // An archive snapshot is one moment in the past; ruins are what is falling now. Mixing them
        // would put today's grey over a map from April.
        if (archiveTowns != null) return live;
        // Version BEFORE the list. publish() swaps the list and then bumps the version, so reading in
        // this order can only ever pair a new list with an old version -- which the next frame sees as
        // a mismatch and rebuilds. The other order could pair the OLD list with the NEW version and
        // cache it as current, leaving stale ruins up until the set next changed.
        int ruinVersion = RuinedTownTracker.version();
        List<TownData> ruins = RuinedTownTracker.ruinedFor(world);
        if (ruins.isEmpty()) return live;
        RenderTowns cached = renderTownsCache.get(world);
        if (cached != null && cached.live() == live && cached.ruinVersion() == ruinVersion) {
            return cached.combined();
        }
        ArrayList<TownData> out = new ArrayList<>(live.size() + ruins.size());
        out.addAll(ruins);
        out.addAll(live);
        List<TownData> combined = List.copyOf(out);
        renderTownsCache.put(world, new RenderTowns(live, ruinVersion, combined));
        return combined;
    }

    /**
     * Replaces one town's outline with the shape the API reports, leaving everything else about the
     * town alone. The map is the source of truth for every town but this one, and reverts to being so
     * for this one as soon as it publishes the same claims.
     */
    public void overrideTownGeometry(String world, TownData replacement) {
        if (replacement == null || world == null) return;
        synchronized (townsLock) {
            String key = overrideKey(world, replacement.key());
            Map<String, TownData> next = new HashMap<>(townGeometryOverrides);
            next.put(key, replacement);
            townGeometryOverrides = Map.copyOf(next);
            townGeometryOverrideAt.put(key, System.currentTimeMillis());
            applyGeometryOverrides(world);
        }
    }

    /** Drops an override, so the town goes back to whatever the map says. */
    public void clearTownGeometryOverride(String world, String townKey) {
        if (townKey == null || world == null) return;
        synchronized (townsLock) {
            String key = overrideKey(world, townKey);
            if (!townGeometryOverrides.containsKey(key)) return;
            Map<String, TownData> next = new HashMap<>(townGeometryOverrides);
            next.remove(key);
            townGeometryOverrides = Map.copyOf(next);
            townGeometryOverrideAt.remove(key);
            applyGeometryOverrides(world);
        }
    }

    /**
     * Retires any override the map has caught up with.
     *
     * <p>An override is only standing in for claims squaremap had not published. Once the freshly
     * parsed town covers every chunk the API gave us, the two agree and the map can have the town back
     * -- which also means an override cannot outlive the lag it was compensating for.
     */
    private void dropSatisfiedOverrides(String world, List<TownData> parsed) {
        synchronized (townsLock) { dropSatisfiedOverridesLocked(world, parsed); }
    }

    private void dropSatisfiedOverridesLocked(String world, List<TownData> parsed) {
        Map<String, TownData> overrides = townGeometryOverrides;
        if (overrides.isEmpty()) return;
        List<String> done = new ArrayList<>();
        long now = System.currentTimeMillis();
        // An override that has outlived any plausible publish lag is more likely to be a stale read
        // from the API than the map being slow, and a wrong one would otherwise sit over good data
        // forever. Past the cut-off the map wins.
        for (Map.Entry<String, Long> e : townGeometryOverrideAt.entrySet()) {
            if (now - e.getValue() > GEOMETRY_OVERRIDE_MAX_AGE_MS) done.add(e.getKey());
        }
        for (TownData town : parsed) {
            TownData over = overrides.get(overrideKey(world, town.key()));
            if (over == null) continue;
            if (town.minX() <= over.minX() && town.maxX() >= over.maxX()
                    && town.minZ() <= over.minZ() && town.maxZ() >= over.maxZ()
                    && town.approximateChunks() == over.approximateChunks()) {
                done.add(overrideKey(world, town.key()));
            }
        }
        if (done.isEmpty()) return;
        Map<String, TownData> next = new HashMap<>(overrides);
        for (String k : done) { next.remove(k); townGeometryOverrideAt.remove(k); }
        townGeometryOverrides = Map.copyOf(next);
    }

    /** Swaps the overridden towns into the published list, so every reader sees one town list. */
    private void applyGeometryOverrides(String world) {
        synchronized (townsLock) { applyGeometryOverridesLocked(world); }
    }

    private void applyGeometryOverridesLocked(String world) {
        Map<String, TownData> overrides = townGeometryOverrides;
        List<TownData> current = townsByWorld.getOrDefault(world, List.of());
        if (current.isEmpty()) return;
        List<TownData> updated = new ArrayList<>(current.size());
        boolean changed = false;
        for (TownData town : current) {
            TownData over = overrides.get(overrideKey(world, town.key()));
            if (over != null && over != town) { updated.add(over); changed = true; }
            else updated.add(town);
        }
        if (!changed) return;
        Map<String, List<TownData>> next = new HashMap<>(townsByWorld);
        next.put(world, List.copyOf(updated));
        townsByWorld = Map.copyOf(next);
    }
    public boolean isArchiveActive()            { return archiveTowns != null; }
    /** When claims for the world on screen last actually landed, or 0 if none have yet. */
    public long lastClaimsSuccessMs() {
        return markerSuccessByWorld.getOrDefault(TownyMapMod.activeWorldKey(), 0L);
    }
    /** True if the newest claims fetch for the world on screen failed; cleared by the next good one. */
    public boolean isClaimsFetchFailing()       { return markerFailureByWorld.containsKey(TownyMapMod.activeWorldKey()); }
    /**
     * Why the claims fetch for the world on screen last failed, in a few words, or null when it works.
     *
     * <p>"Claims unavailable" on its own is a dead end for whoever has to act on it: a timeout, a
     * blocked host and an HTTP 403 all read identically, and only one of them is anybody's fault.
     */
    public String claimsFailure()               { return markerFailureByWorld.get(TownyMapMod.activeWorldKey()); }
    public void setArchiveTowns(List<TownData> t) { archiveTowns = t == null ? null : List.copyOf(t); }
    public void clearArchive()                  { archiveTowns = null; lastMarkerFetchMs = 0; }
    /** Resident count parsed from the squaremap popup, or -1 if that town's popup had none. */
    public int getTownResidents(String townKey) {
        if (townKey == null) return -1;
        Integer n = townResidents.get(townKey);
        return n == null ? -1 : n;
    }

    /** Mayor parsed from the squaremap popup for this town key, or null if unknown. */
    /**
     * Chunks claimed by one town, counted from the borders the map already publishes -- no request,
     * where the API would otherwise be asked.
     *
     * <p>The borders ARE the claim boundary, so the area they enclose divided by 256 (16x16 blocks to
     * a chunk) is the claim count. Summed over every world: a town's Moon outposts count toward its
     * total, and the overworld markers alone fall short by exactly those.
     *
     * <p>Measured against the API over 267 towns, including all 54 whose rings nest: 266 exact. The
     * one miss is a border that pinches shut around an unclaimed pocket, which no ring-level rule can
     * see. A caller holding a figure the API has already given should prefer that one.
     *
     * @return the chunk count, or -1 for a town the map has no geometry for.
     */
    public int getTownChunks(String townKey) {
        if (townKey == null) return -1;
        Integer n = townChunks.get(townKey);
        return n == null ? -1 : n;
    }

    /**
     * What a town's own popup states outright, with no API call behind any of it.
     *
     * <p>These are the fields squaremap prints in full; everything else on a town card -- its balance,
     * whether it is open or for sale, how much it may claim -- exists only in the API.
     */
    public record MapTownFacts(String board, String founded, boolean pvp, boolean isPublic) {}

    /**
     * What the map alone can say about a nation, added up from the towns that name it.
     *
     * <p>Nations are not markers -- only towns are -- so everything here is a total over the towns
     * whose tooltip says they belong. That covers the capital, the town count, the resident roll and
     * the claimed area. A nation's king, its founding date, its balance and its chunk bonus appear
     * nowhere on the map and need the API.
     *
     * <p>Built once per markers refresh rather than per frame: the card that reads it is rebuilt
     * every frame the panel is open, and this walks every town on the server.
     */
    public record MapNationFacts(String capital, int townCount, int residentCount, int chunkCount) {}

    /** @return the map's totals for this nation, or null if no town names it. */
    public MapNationFacts getNationFacts(String nationName) {
        if (nationName == null || nationName.isBlank()) return null;
        return nationFacts.get(nationName.toLowerCase(Locale.ROOT));
    }

    /** @return the popup's own facts for this town, or null if the map has none. */
    public MapTownFacts getTownFacts(String townKey) {
        return townKey == null ? null : townFacts.get(townKey);
    }

    /**
     * Each nation's capital, as the map itself names it: nation (lower case) -> capital town name.
     * Built from the "(Capital of X)" tooltips, so the capital stars can be drawn with no API key.
     */
    public Map<String, String> nationCapitals() {
        Map<String, String> out = new HashMap<>();
        for (String townKey : capitalTowns) {
            String nation = townNations.get(townKey);
            String display = capitalDisplayNames.get(townKey);
            if (nation != null && !nation.isBlank() && display != null) {
                out.put(nation.toLowerCase(Locale.ROOT), display);
            }
        }
        return out;
    }

    public String getTownMayor(String townKey) { return townKey == null ? null : townMayors.get(townKey); }
    /**
     * The town's nation, plain: "Switzerland", never "Capital of Switzerland".
     *
     * <p>This is the form to match, group and count by. {@link #getTownNationLabel} is for the two titles
     * that show the capital in words.
     */
    public String getTownNation(String townKey) { return townKey == null ? null : townNations.get(townKey); }

    /** Whether the town is its nation's capital, as its own squaremap tooltip said. */
    public boolean isTownCapital(String townKey) { return townKey != null && capitalTowns.contains(townKey); }

    /** The nation as a title -- "Capital of Switzerland" for a capital, otherwise just the nation. */
    public String getTownNationLabel(String townKey) {
        String nation = getTownNation(townKey);
        if (nation == null) return null;
        return isTownCapital(townKey) ? "Capital of " + nation : nation;
    }
    /** Players on the world the map is showing. */
    public List<PlayerMarker> getPlayers() { return getPlayers(TownyMapMod.activeWorldKey()); }

    /** Everyone online, whatever world they are in -- for server-wide counts and leaderboards. */
    public List<PlayerMarker> getAllPlayers() { return players; }

    /** Players on one specific world -- the minimap asks for the world the player is standing in. */
    public List<PlayerMarker> getPlayers(String world) {
        // Memoised per world against the feed it was built from. Both renderers call this every frame,
        // and filtering ~200 markers into a fresh list each time was pure garbage at frame rate; the
        // feed itself only changes once a second.
        List<PlayerMarker> all = players;
        PlayerFilterCache cache = playerFilterCache;
        if (cache.source() != all) {
            cache = new PlayerFilterCache(all, new ConcurrentHashMap<>());
            playerFilterCache = cache;   // a concurrent rebuild is harmless: same input, same output
        }
        return cache.byWorld().computeIfAbsent(world, w -> {
            List<PlayerMarker> out = new ArrayList<>(all.size());
            for (PlayerMarker m : all) if (m.inWorld(w)) out.add(m);
            return List.copyOf(out);
        });
    }

    /** The player feed plus its per-world filters, swapped as one so the two cannot disagree. */
    private record PlayerFilterCache(List<PlayerMarker> source, Map<String, List<PlayerMarker>> byWorld) {}
    private volatile PlayerFilterCache playerFilterCache =
            new PlayerFilterCache(List.of(), new ConcurrentHashMap<>());
    public Map<String, PlayerHistoryEntry> getPlayerHistory() { return playerHistory; }

    public void tickWhileMapOpen() {
        tickTownMarkers();
        tickPlayers();
    }

    public void tickTownMarkers() {
        tickTownMarkers(TOWN_MARKER_REFRESH_MS);
    }

    public void tickMinimapTownMarkers() {
        tickTownMarkers(TOWN_MARKER_REFRESH_MS);
    }

    private void tickTownMarkers(long refreshMs) {
        if (archiveTowns != null) return;   // archive snapshot is frozen — don't overwrite it with live data
        long now = System.currentTimeMillis();
        // Checked without building the needed-worlds set: this runs from the minimap render, so once a
        // frame, and allocating a set there to answer a question about two strings was wasteful.
        boolean missing = townsByWorld.getOrDefault(TownyMapMod.activeWorldKey(), List.of()).isEmpty()
                || townsByWorld.getOrDefault(TownyMapMod.playerWorldResolved(), List.of()).isEmpty();
        if (!missing && now - lastMarkerTickCheckMs < 1_000L) return;
        lastMarkerTickCheckMs = now;
        long markerInterval = Math.max(idleScaled(refreshMs),
                cacheFloorMs(TownyMapMod.getConfig() == null ? ""
                        : TownyMapMod.getConfig().markersUrl(TownyMapMod.activeWorldKey())));
        if ((missing || now - lastMarkerFetchMs >= markerInterval)
                && markerFetchRunning.compareAndSet(false, true)) {
            lastMarkerFetchMs = now;
            fetchExecutor.execute(this::fetchMarkers);
        }
    }

    /** squaremap's published world list: key -> display name. Empty map on any failure. */
    public java.util.concurrent.CompletableFuture<Map<String, String>> fetchWorlds() {
        return java.util.concurrent.CompletableFuture.supplyAsync(() -> {
            Map<String, String> out = new java.util.LinkedHashMap<>();
            try {
                String json = get(config.worldsUrl());
                if (json == null || json == NOT_MODIFIED) return out;
                JsonElement root = JsonParser.parseString(json);
                if (!root.isJsonObject()) return out;
                JsonElement worlds = root.getAsJsonObject().get("worlds");
                if (worlds == null || !worlds.isJsonArray()) return out;
                for (JsonElement el : worlds.getAsJsonArray()) {
                    if (!el.isJsonObject()) continue;
                    JsonObject w = el.getAsJsonObject();
                    String name = getString(w, "name");
                    if (name == null || name.isBlank()) continue;
                    String display = getString(w, "display_name");
                    out.put(name, display == null || display.isBlank() ? name : display);
                }
            } catch (Exception e) {
                LOGGER.warn("[TownyMap] Could not read the squaremap world list: {}", e.getMessage());
            }
            return out;
        }, fetchExecutor);
    }

    /**
     * Drops everything tied to the previous world and refetches.
     *
     * <p>Moon and Terra Nostra coordinates overlap numerically, so a stale town from one would render
     * as a real claim on the other. The ETags go too: they identify a document for a different world.
     */
    /**
     * Claims are filed per world now, so a switch throws nothing away -- both worlds stay valid and the
     * one being switched to is usually already loaded. Only the player list, which carries no world of
     * its own, has to go.
     */
    public void onWorldChanged() {
        worldGeneration++;
        // Positions are raw X/Z with no world attached, so the world we just left would keep drawing its
        // players at those coordinates until the next 1s poll lands.
        players = List.of();
        forceTownMarkerRefresh();
    }

    public void forceTownMarkerRefresh() {
        lastMarkerFetchMs = 0;
        if (markerFetchRunning.compareAndSet(false, true)) {
            lastMarkerFetchMs = System.currentTimeMillis();
            fetchExecutor.execute(this::fetchMarkers);
        }
    }

    public void forceTownMarkerRefreshDelayed(long delayMs) {
        scheduler.schedule(this::forceTownMarkerRefresh, Math.max(0, delayMs), TimeUnit.MILLISECONDS);
    }

    /** Refreshes player positions from EarthMC's map player feed. Driven by both the world map and the
     *  minimap at the live PLAYER_REFRESH_MS rate (~1s, matching the feed's own update cadence) and
     *  de-duped via playerFetchRunning, so positions stay live during normal play (minimap) and not
     *  just while the full map is open. */
    /**
     * Polls EarthMC's player feed, faster while the world map is open.
     *
     * <p>The squaremap file this replaced never revalidated, so every poll was a full body and the
     * interval was a straight multiplier on bandwidth -- roughly 24 MB an hour at one second. The
     * endpoint on the API host does honour If-Modified-Since, so polls landing inside the same second
     * now cost an empty 304. The interval still matters: a body is ~2.9 KB gzipped and the rate only
     * buys anything on the world map, where dots are watched moving across a wide view. On the minimap
     * alone, where they are a handful of pixels near the player, a slower poll is not visible.
     *
     * <p>It also spends the API rate limit (180 requests a minute, per client -- no key involved), and one
     * poll a second is a third of it before any town or nation lookup, which is the other reason not
     * to go faster.
     *
     * <p>markers.json is deliberately left alone: it carries an ETag and only regenerates every few
     * minutes, so the polls in between already cost nothing and slowing them down would buy staleness
     * for no saving.
     */
    public void tickPlayers() {
        long now = System.currentTimeMillis();
        // Nothing draws the dots, the ghosts or the nearby list: there is no one to show it to.
        if (!TownyMapMod.needsPlayerFeed()) return;
        long base = TownyMapMod.isWorldMapOpen() ? PLAYER_REFRESH_MS : PLAYER_REFRESH_IDLE_MS;
        // Standing still with the wilderness alert on is the one case where being idle is the whole
        // point: someone parked at their base wants to hear about an approaching player promptly, and
        // a backed-off feed would make the warning late exactly when it matters. Claims still back off.
        long interval = TownyMapMod.wantsLivePlayerFeed() ? base : idleScaled(base);
        interval = Math.max(interval, cacheFloorMs(
                TownyMapMod.getConfig() == null ? "" : TownyMapMod.getConfig().playersUrl()));
        if ((players.isEmpty() || now - lastPlayerFetchMs >= interval)
                && playerFetchRunning.compareAndSet(false, true)) {
            lastPlayerFetchMs = now;
            fetchExecutor.execute(this::fetchPlayers);
        }
    }

    // ── Fetchers ─────────────────────────────────────────────────────────────

    /**
     * The worlds whose claims have to be in memory right now: the one the map is showing, and the one
     * the player is standing in. Identical unless the map is pinned elsewhere, in which case the second
     * is what the minimap draws.
     */
    private java.util.Set<String> neededWorlds() {
        java.util.LinkedHashSet<String> out = new java.util.LinkedHashSet<>();
        out.add(TownyMapMod.activeWorldKey());
        out.add(TownyMapMod.playerWorldResolved());
        // Both of EarthMC's worlds, always -- a town's claim total spans them, and its roster is
        // published in each. Loading only the world on screen undercounted every town with a Moon
        // outpost: Nile read 465 chunks against the API's 484, the missing 19 being its Moon claim.
        // Cheap to keep current: these requests are conditional, so an unchanged world costs a 304,
        // and the Moon file is a fourteenth the size of the overworld's.
        out.add(TownyMapMod.WORLD_OVERWORLD);
        out.add(TownyMapMod.WORLD_MOON);
        return out;
    }

    private void fetchMarkers() {
        try {
            for (String world : neededWorlds()) fetchMarkersFor(world);
            // Once per cycle, not once per world: the union spans ~50,000 roster entries and rebuilding
            // it after each world did that work twice for a result only the last pass could be right.
            recomposeTownIdentity();
        } finally {
            markerFetchRunning.set(false);
        }
    }

    /**
     * Fetches one world's markers. No generation guard is needed any more: results are filed under the
     * world they were requested for, so a response that lands after a switch is stored correctly rather
     * than being mistaken for the new world's data -- and is worth keeping, not discarding.
     */
    private void fetchMarkersFor(String world) {
        String url = config.markersUrl(world);
        String json = get(url, reason -> markerFailureByWorld.put(world, reason == null ? "" : reason));
        if (json == NOT_MODIFIED) {
            // Unchanged is a success: the data on screen is current, there was just nothing to send.
            noteMarkersLanded(world);
            return;
        }
        if (json == null) {
            markerFailureByWorld.putIfAbsent(world, "");
            return;
        }
        ParsedMarkers parsed = parseMarkers(json);
        boolean applied;
        synchronized (townsLock) {
            List<TownData> current = townsByWorld.getOrDefault(world, List.of());
            String suspect = suspectMarkers(current.size(), parsed.towns().size(), parsed.readable());
            if (suspect != null) {
                int run = parsed.readable() ? suspectMarkerRuns.merge(world, 1, Integer::sum) : 0;
                if (!parsed.readable() || run < SUSPECT_MARKERS_BELIEVED_AFTER) {
                    // Keep what is on screen, and forget this copy's validators: kept, they would have the
                    // next poll answered "unchanged", and this copy would be all the server confirmed until
                    // it next regenerated the file.
                    etags.remove(url);
                    lastModified.remove(url);
                    markerFailureByWorld.put(world, suspect);
                    LOGGER.warn("[TownyMap] {} for {} while {} towns are held -- keeping the claims on screen",
                            suspect, world, current.size());
                    return;
                }
                LOGGER.warn("[TownyMap] {} for {}, {} times in a row -- taking it as the map's real state",
                        suspect, world, run);
            }
            suspectMarkerRuns.remove(world);
            List<TownData> updated = reuseUnchangedTowns(current, parsed.towns());
            applied = updated != current;
            if (applied) {
                Map<String, List<TownData>> next = new HashMap<>(townsByWorld);
                next.put(world, updated);
                townsByWorld = Map.copyOf(next);
                LOGGER.info("[TownyMap] Loaded {} town polygons for {}", updated.size(), world);
                dropSatisfiedOverrides(world, updated);
                applyGeometryOverrides(world);
            } else {
                LOGGER.debug("[TownyMap] Town polygons unchanged for {}", world);
            }
            Map<String, ParsedMarkers> nextMeta = new HashMap<>(markersByWorld);
            nextMeta.put(world, parsed);
            markersByWorld = Map.copyOf(nextMeta);
        }
        noteMarkersLanded(world);
        if (applied) TownyMapMod.onTownMarkersUpdated();
    }

    private void noteMarkersLanded(String world) {
        markerSuccessByWorld.put(world, System.currentTimeMillis());
        markerFailureByWorld.remove(world);
    }

    /**
     * Why a freshly read markers file should not replace the claims on screen, or null when it may.
     *
     * <p>On 2026-12-31, while EarthMC restarted, the Moon's file came back as a perfectly valid document
     * with no towns in it, and the mod replaced the Moon's 421 claims with nothing for two minutes --
     * reporting success all the while. A world does not lose every town, or half of them, between two
     * polls. So a file like that is held back, and only believed if it keeps coming back: a real reset
     * repeats, a restart does not. A file that cannot be read at all is never believed.
     */
    static String suspectMarkers(int held, int fresh, boolean readable) {
        if (!readable) return "the map file could not be read";
        if (held > 0 && fresh == 0) return "the map file came back empty";
        if (held >= 100 && fresh < held / 2) {
            return "the map file came back with " + fresh + " of " + held + " towns";
        }
        return null;
    }

    /**
     * Rebuilds the town-identity lookups from every world currently held.
     *
     * <p>Mayor, nation, resident count and the resident roster describe the TOWN, not its claim in one
     * world -- the Moon's popups carry a town's whole 437-resident roster, not the handful with an
     * outpost. Rebuilding from all worlds each time keeps the union available while still dropping
     * entries for towns that have disappeared, which a running merge could never do.
     */
    private void recomposeTownIdentity() {
        Map<String, String> mayors = new HashMap<>();
        Map<String, String> nations = new HashMap<>();
        Map<String, Integer> residents = new HashMap<>();
        Map<String, String> residentTown = new HashMap<>();
        Map<String, Integer> chunks = new HashMap<>();
        Set<String> capitals = new HashSet<>();
        Map<String, MapTownFacts> factsAll = new HashMap<>();
        Map<String, String> capitalNamesAll = new HashMap<>();
        for (ParsedMarkers m : markersByWorld.values()) {
            mayors.putAll(m.mayors());
            nations.putAll(m.nations());
            residents.putAll(m.residents());
            residentTown.putAll(m.residentTowns());
            capitals.addAll(m.capitals());
            factsAll.putAll(m.facts());
            capitalNamesAll.putAll(m.capitalNames());
            // Chunks are the one value that SUMS rather than replaces: the roster in a Moon popup is
            // the whole town's, but the claim drawn there is only the part of it on the Moon.
            for (TownData t : m.towns()) {
                chunks.merge(t.name().toLowerCase(Locale.ROOT), t.approximateChunks(), Integer::sum);
            }
        }
        townMayors = Map.copyOf(mayors);
        townNations = Map.copyOf(nations);
        capitalTowns = Set.copyOf(capitals);
        townResidents = Map.copyOf(residents);
        townChunks = Map.copyOf(chunks);
        townFacts = Map.copyOf(factsAll);
        capitalDisplayNames = Map.copyOf(capitalNamesAll);
        nationFacts = Map.copyOf(buildNationFacts(nations, residents, chunks, capitalNamesAll));
        residentTowns = Map.copyOf(residentTown);
        // Resident -> nation, resolved once here rather than per player per frame. The town value is a
        // display name and townNations is keyed lower-case, so this is where the one lower-casing goes.
        Map<String, String> residentNation = new HashMap<>(residentTown.size());
        for (Map.Entry<String, String> e : residentTown.entrySet()) {
            String nation = nations.get(e.getValue().toLowerCase(Locale.ROOT));
            if (nation != null && !nation.isBlank()) residentNation.put(e.getKey(), nation);
        }
        residentNations = Map.copyOf(residentNation);
    }

    private static List<TownData> reuseUnchangedTowns(List<TownData> current, List<TownData> parsed) {
        if (parsed.isEmpty()) return List.of();
        if (current.isEmpty()) return List.copyOf(parsed);

        Map<String, TownData> currentByKey = new HashMap<>(Math.max(16, current.size() * 2));
        for (TownData town : current) {
            currentByKey.put(town.key(), town);
        }

        ArrayList<TownData> merged = new ArrayList<>(parsed.size());
        boolean changed = parsed.size() != current.size();
        for (TownData town : parsed) {
            TownData existing = currentByKey.get(town.key());
            if (existing != null && existing.renderSignature() == town.renderSignature()) {
                merged.add(existing);
            } else {
                merged.add(town);
                changed = true;
            }
        }

        if (!changed) {
            for (int i = 0; i < current.size(); i++) {
                if (current.get(i) != merged.get(i)) {
                    changed = true;
                    break;
                }
            }
        }
        return changed ? List.copyOf(merged) : current;
    }

    /** How long EarthMC's copy is used after the map's fails, before the map's is tried again. */
    private static final long PLAYERS_FALLBACK_MS = 300_000L;
    private volatile long playersFallbackUntil = 0L;
    private final java.util.concurrent.atomic.AtomicBoolean playersFallbackLogged =
            new java.util.concurrent.atomic.AtomicBoolean();

    private void fetchPlayers() {
        try {
            long now = System.currentTimeMillis();
            // Exactly one request per poll either way. The switch is stamped before the request that
            // would justify it, so a feed that is simply down can never turn this into a retry loop.
            boolean onFallback = now < playersFallbackUntil;
            String url = onFallback ? config.playersFallbackUrl() : config.playersUrl();
            String json = get(url);
            if (json == NOT_MODIFIED) return;   // same positions as last poll; nothing to re-parse
            if (json == null) {
                if (!onFallback) {
                    playersFallbackUntil = now + PLAYERS_FALLBACK_MS;
                    if (playersFallbackLogged.compareAndSet(false, true)) {
                        LOGGER.info("[TownyMap] The map's player feed is not answering; falling back to"
                                + " EarthMC's copy. The map's will be tried again periodically.");
                    }
                }
                return;
            }
            List<PlayerMarker> parsed = List.copyOf(parsePlayers(json));
            players = parsed;
            rememberPlayers(parsed);
        } finally {
            playerFetchRunning.set(false);
        }
    }

    private void rememberPlayers(List<PlayerMarker> parsed) {
        if (parsed.isEmpty()) return;
        // Every world is recorded now that the entry carries one. Filtering positions out here was what
        // left the Moon with no last-seen markers at all.
        long now = System.currentTimeMillis();
        Map<String, PlayerHistoryEntry> updated = new HashMap<>(playerHistory);
        for (PlayerMarker marker : parsed) {
            if (marker.name() == null || marker.name().isBlank() || "?".equals(marker.name())) continue;
            updated.put(marker.name().toLowerCase(Locale.ROOT),
                    new PlayerHistoryEntry(marker.name(), marker.uuid(), marker.x(), marker.z(), now,
                            marker.world()));
        }
        if (updated.size() > MAX_PLAYER_HISTORY) {
            ArrayList<PlayerHistoryEntry> entries = new ArrayList<>(updated.values());
            entries.sort(Comparator.comparingLong(PlayerHistoryEntry::lastSeenMs).reversed());
            updated.clear();
            int limit = Math.min(MAX_PLAYER_HISTORY, entries.size());
            for (int i = 0; i < limit; i++) {
                PlayerHistoryEntry entry = entries.get(i);
                updated.put(entry.name().toLowerCase(Locale.ROOT), entry);
            }
        }
        playerHistory = Map.copyOf(updated);
        schedulePlayerHistorySave();
    }

    private void loadPlayerHistory() {
        Path path = FabricLoader.getInstance().getConfigDir().resolve(PLAYER_HISTORY_FILE);
        if (!Files.exists(path)) return;
        try {
            Map<String, PlayerHistoryEntry> loaded = GSON.fromJson(Files.readString(path), PLAYER_HISTORY_TYPE);
            if (loaded != null) playerHistory = Map.copyOf(loaded);
        } catch (Exception e) {
            LOGGER.warn("[TownyMap] Failed to read player history", e);
        }
    }

    private void schedulePlayerHistorySave() {
        if (!playerHistorySaveScheduled.compareAndSet(false, true)) return;
        scheduler.schedule(() -> {
            try {
                savePlayerHistoryNow();
            } finally {
                playerHistorySaveScheduled.set(false);
            }
        }, PLAYER_HISTORY_SAVE_DELAY_MS, TimeUnit.MILLISECONDS);
    }

    private void savePlayerHistoryNow() {
        Path path = FabricLoader.getInstance().getConfigDir().resolve(PLAYER_HISTORY_FILE);
        try {
            net.townymap.util.AtomicFiles.writeString(path, GSON.toJson(playerHistory));
        } catch (Exception e) {
            LOGGER.warn("[TownyMap] Failed to write player history", e);
        }
    }

    /**
     * Fetches a squaremap document, asking for gzip.
     *
     * <p>markers.json is ~10.7 MB uncompressed and ~1.4 MB gzipped, and we pull it every 60 seconds.
     * Without this header every client was moving roughly 640 MB an hour instead of 84 MB, which on a
     * marginal connection shows up as "Connection reset" or a timed-out tile part way through -- the
     * transfer simply does not finish. squaremap has always offered gzip; we just never asked.
     */
    private String get(String url) { return get(url, null); }

    /**
     * @param onFailure told why, in a few words, when this returns null. Passed in rather than kept
     *                  in a field because this method serves claims, the player feed and the tile
     *                  settings, and a shared field would have each overwriting the others' reason.
     */
    private String get(String url, java.util.function.Consumer<String> onFailure) {
        try {
            return unwrap(send(url), url, onFailure);
        } catch (Exception e) {
            // A connection that never completed may be the address family rather than the server.
            // Probing both and retrying costs one round trip, once, and is the difference between
            // a working map and a blank one on a machine whose IPv6 is advertised but not routed.
            if (net.townymap.util.HttpStack.isConnectFailure(e)
                    && net.townymap.util.HttpStack.onConnectFailure(hostOf(url))) {
                try {
                    return unwrap(send(url), url, onFailure);
                } catch (Exception retried) {
                    return reportFailure(url, retried, onFailure);
                }
            }
            return reportFailure(url, e, onFailure);
        }
    }

    /** The body, {@link #NOT_MODIFIED}, or a {@code failure} when the server answered with neither. */
    private record Fetch(String body, String failure) {}

    private Fetch send(String url) throws Exception {
        // Serves two hosts since 2026-11-03: squaremap for claims and imagery, EarthMC's API host for
        // the player feed that replaced tiles/players.json. Neither is authenticated.
        HttpRequest.Builder reqB = HttpRequest.newBuilder()
                .uri(URI.create(url))
                .timeout(Duration.ofSeconds(20))
                .header("User-Agent", net.townymap.util.UserAgent.get())
                .header("Accept-Encoding", "gzip")
                .GET();
        // "Only send it if it changed since the copy I already have." markers.json regenerates every
        // couple of minutes while we poll every 60s, so most polls come back 304 with an empty body
        // instead of 1.4 MB. The ETag must be the one from a gzipped response -- the server issues a
        // different tag per encoding, and mixing them silently defeats the whole thing.
        String prior = etags.get(url);
        if (prior != null) reqB.header("If-None-Match", prior);
        // The player feed revalidates by date instead: no ETag, but it does honour If-Modified-Since,
        // which the squaremap file it replaced never did. Worth asking for at a poll a second.
        String since = lastModified.get(url);
        if (prior == null && since != null) reqB.header("If-Modified-Since", since);
        // Taken per request rather than held, so a family switch reaches every caller at once.
        HttpResponse<byte[]> resp = net.townymap.util.HttpStack.client()
                .send(reqB.build(), HttpResponse.BodyHandlers.ofByteArray());
        noteCachePolicy(url, resp);
        if (resp.statusCode() == 304) return new Fetch(NOT_MODIFIED, null);
        if (resp.statusCode() == 200) {
            // Decoded BEFORE the validators are kept. A body that cannot be decoded must not leave its
            // ETag behind, or the next poll is answered "unchanged" and the bad copy is never replaced.
            String body = decodeBody(resp);
            resp.headers().firstValue("ETag").ifPresent(tag -> etags.put(url, tag));
            resp.headers().firstValue("Last-Modified").ifPresent(d -> lastModified.put(url, d));
            return new Fetch(body, null);
        }
        return new Fetch(null, statusReason(resp));
    }

    private String unwrap(Fetch f, String url, java.util.function.Consumer<String> onFailure) {
        if (f.failure() == null) {
            // The far end answered, so whatever path carried it is working.
            net.townymap.util.HttpStack.noteSuccess();
            failureLoggedAt.remove(url);   // the next failure is news again
            failuresSinceLogged.remove(url);
            return f.body();
        }
        logFailure(url, f.failure() + " from " + url);
        if (onFailure != null) onFailure.accept(f.failure());
        return null;
    }

    private String reportFailure(String url, Exception e, java.util.function.Consumer<String> onFailure) {
        logFailure(url, "Request failed for " + url + ": " + e.getMessage());
        if (onFailure != null) onFailure.accept(describeWithStack(e));
        return null;
    }

    /** url -> when a failure of it was last written to the log. */
    private final Map<String, Long> failureLoggedAt = new ConcurrentHashMap<>();
    /** url -> failures since that line, reported with the next one. */
    private final Map<String, Integer> failuresSinceLogged = new ConcurrentHashMap<>();
    private static final long FAILURE_LOG_EVERY_MS = 300_000L;

    /**
     * Logs a failed request, once per address every five minutes while it keeps failing.
     *
     * <p>The player feed is polled every one to three seconds, so an outage used to write a warning per
     * poll -- 34 of them in two minutes during EarthMC's restart on 2026-12-31 -- which buries everything
     * else in the log. The first failure is logged at once, and so is the first after a recovery.
     */
    private void logFailure(String url, String line) {
        long now = System.currentTimeMillis();
        Long last = failureLoggedAt.get(url);
        if (last != null && now - last < FAILURE_LOG_EVERY_MS) {
            failuresSinceLogged.merge(url, 1, Integer::sum);
            return;
        }
        failureLoggedAt.put(url, now);
        Integer quiet = failuresSinceLogged.remove(url);
        LOGGER.warn("[TownyMap] {}{}", line,
                quiet == null ? "" : " (and " + quiet + " more like it since the last report)");
    }

    private static String hostOf(String url) {
        try {
            return URI.create(url).getHost();
        } catch (RuntimeException e) {
            return null;
        }
    }

    /**
     * Names a Cloudflare block as one, because it is the one failure here that is nobody's bug.
     *
     * <p>The map sits behind Cloudflare, so a player whose address it has decided to challenge gets
     * a refusal on every request to that host -- markers, tiles, all of it -- which presents as the
     * addon being broken and survives reinstalling it, since the addon was never the problem. Left
     * as a bare "HTTP 403" that costs somebody an afternoon. Named, it is answerable in a sentence.
     *
     * <p>Only the statuses Cloudflare actually refuses with, so an ordinary 404 from a mistyped
     * world still reads as a 404.
     */
    private static String statusReason(HttpResponse<byte[]> resp) {
        int code = resp.statusCode();
        boolean cloudflare = resp.headers().firstValue("server")
                .map(v -> v.toLowerCase(java.util.Locale.ROOT).contains("cloudflare"))
                .orElse(false);
        if (cloudflare && (code == 403 || code == 429 || code == 503)) {
            return "blocked by Cloudflare (HTTP " + code + ")";
        }
        return "HTTP " + code;
    }

    /**
     * A failure in words a player can act on.
     *
     * <p>The exception's own message is either empty or a class name and a host, neither of which
     * tells somebody whether to wait, check their firewall, or report it.
     */
    private static String describe(Exception e) {
        if (e instanceof java.net.http.HttpTimeoutException
                || e instanceof java.net.SocketTimeoutException) return "timed out";
        if (e instanceof java.net.UnknownHostException) return "host not found";
        if (e instanceof java.net.ConnectException) return "connection refused";
        if (e instanceof javax.net.ssl.SSLException) return "TLS error";
        if (e instanceof java.io.IOException && e.getMessage() != null
                && e.getMessage().toLowerCase(java.util.Locale.ROOT).contains("reset")) {
            return "connection reset";
        }
        return e.getClass().getSimpleName();
    }

    /** The reason, plus what was learned about the network if anything was. */
    private static String describeWithStack(Exception e) {
        String why = describe(e);
        String diag = net.townymap.util.HttpStack.diagnosis();
        return diag == null ? why : why + " -- " + diag;
    }

    /** Inflates the body when the server honoured our gzip request; returns plain text otherwise. */
    static String decodeBody(HttpResponse<byte[]> resp) throws java.io.IOException {
        boolean gzip = resp.headers().firstValue("Content-Encoding")
                .map(v -> v.toLowerCase(java.util.Locale.ROOT).contains("gzip")).orElse(false);
        byte[] body = resp.body();
        if (!gzip) return new String(body, java.nio.charset.StandardCharsets.UTF_8);
        try (java.util.zip.GZIPInputStream in =
                     new java.util.zip.GZIPInputStream(new java.io.ByteArrayInputStream(body))) {
            return new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
        }
    }

    // ── Parsers ──────────────────────────────────────────────────────────────

    /**
     * Parses markers.json town polygons.
     * Points nesting: points [ polygon [ ring [ {x,z}, … ] ] ]
     */
    /** One world's parsed markers: polygons plus the town-identity maps read out of the popups. */
    private record ParsedMarkers(List<TownData> towns, Map<String, String> mayors,
                                 Map<String, String> nations, Set<String> capitals,
                                 Map<String, Integer> residents,
                                 Map<String, String> residentTowns,
                                 Map<String, MapTownFacts> facts,
                                 Map<String, String> capitalNames,
                                 boolean readable) {}

    private ParsedMarkers parseMarkers(String json) {
        List<TownData> towns = new ArrayList<>();
        Map<String, String> mayors = new HashMap<>();
        Map<String, Integer> residents = new HashMap<>();
        Map<String, MapTownFacts> facts = new HashMap<>();
        Map<String, String> capitalNames = new HashMap<>();
        Map<String, String> residentTown = new HashMap<>();
        int markerFailures = 0;
        Map<String, String> nations = new HashMap<>();
        Set<String> capitals = new HashSet<>();
        boolean readable = true;
        try {
            JsonElement root = JsonParser.parseString(json);
            if (!root.isJsonArray()) {
                LOGGER.warn("[TownyMap] markers.json: expected top-level array");
                return new ParsedMarkers(towns, Map.of(), Map.of(), Set.of(), Map.of(), Map.of(),
                        Map.of(), Map.of(), false);
            }

            for (JsonElement layerEl : root.getAsJsonArray()) {
                if (!layerEl.isJsonObject()) continue;
                JsonObject layer = layerEl.getAsJsonObject();

                JsonArray markers = getArray(layer, "markers");
                if (markers == null) continue;

                for (JsonElement markerEl : markers) {
                    if (!markerEl.isJsonObject()) continue;
                    JsonObject m = markerEl.getAsJsonObject();
                    try {

                    if (!"polygon".equalsIgnoreCase(getString(m, "type"))) continue;

                    String tooltip = getString(m, "tooltip");
                    String name = extractMarkerName(tooltip);
                    if (name == null) name = extractMarkerName(getString(m, "popup"));
                    if (name == null) name = "?";

                    String mayor = extractPopupMayor(getString(m, "popup"));
                    if (mayor != null && !name.equals("?")) {
                        mayors.put(name.toLowerCase(Locale.ROOT), mayor);
                    }

                    int res = extractPopupResidents(getString(m, "popup"));
                    if (res >= 0 && !name.equals("?")) {
                        residents.put(name.toLowerCase(Locale.ROOT), res);
                    }

                    if (!name.equals("?")) {
                        MapTownFacts f = extractPopupFacts(getString(m, "popup"));
                        if (f != null) facts.putIfAbsent(name.toLowerCase(Locale.ROOT), f);
                    }

                    if (!name.equals("?")) {
                        for (String r : extractPopupResidentNames(getString(m, "popup"))) {
                            residentTown.putIfAbsent(r.toLowerCase(Locale.ROOT), name);
                        }
                    }

                    String nation = extractNation(tooltip);
                    if (nation != null && !name.equals("?")) {
                        nations.put(name.toLowerCase(Locale.ROOT), nation);
                        if (isCapitalTooltip(tooltip)) {
                            capitals.add(name.toLowerCase(Locale.ROOT));
                            capitalNames.put(name.toLowerCase(Locale.ROOT), name);
                        }
                    }

                    // squaremap ships the stroke colour ("color") and the interior colour ("fillColor")
                    // separately — on EarthMC they're the nation's two-colour scheme and differ for most
                    // towns — so keep both instead of collapsing them into one.
                    String colorStr = coalesce(getString(m, "color"), getString(m, "fillColor"));
                    String fillStr  = coalesce(getString(m, "fillColor"), getString(m, "color"));
                    int rgb = TownData.parseHexColor(colorStr, 0x3BFF3B);
                    int fillRgb = TownData.parseHexColor(fillStr, rgb);

                    JsonArray outerPoints = getArray(m, "points");
                    if (outerPoints == null) continue;

                    List<int[][]> rings = new ArrayList<>();
                    for (JsonElement polygonEl : outerPoints) {
                        if (!polygonEl.isJsonArray()) continue;
                        for (JsonElement ringEl : polygonEl.getAsJsonArray()) {
                            if (!ringEl.isJsonArray()) continue;
                            int[][] ring = parseRing(ringEl.getAsJsonArray());
                            if (ring != null && ring.length >= 3) rings.add(ring);
                        }
                    }

                    if (!rings.isEmpty()) {
                        towns.add(new TownData(name, rgb, fillRgb, List.copyOf(rings)));
                    }
                    } catch (Exception e) {
                        // One malformed marker must not discard the rest of the map — this loop
                        // carries all 5,600 towns, and the outer catch would have dropped them all.
                        markerFailures++;
                    }
                }
            }
        } catch (Exception e) {
            readable = false;   // what was parsed before the fault is a fragment, not the map
            LOGGER.error("[TownyMap] Failed to parse markers.json", e);
        }
        if (markerFailures > 0) {
            LOGGER.warn("[TownyMap] Skipped {} unparseable town markers", markerFailures);
        }
        return new ParsedMarkers(towns, Map.copyOf(mayors), Map.copyOf(nations), Set.copyOf(capitals),
                Map.copyOf(residents), Map.copyOf(residentTown), Map.copyOf(facts),
                Map.copyOf(capitalNames), readable);
    }

    private int[][] parseRing(JsonArray arr) {
        List<int[]> pts = new ArrayList<>();
        for (JsonElement el : arr) {
            if (el.isJsonObject()) {
                JsonObject o = el.getAsJsonObject();
                if (o.has("x") && o.has("z")) {
                    pts.add(new int[]{intOf(o, "x", 0), intOf(o, "z", 0)});
                }
            } else if (el.isJsonArray()) {
                JsonArray a = el.getAsJsonArray();
                if (a.size() >= 2) {
                    pts.add(new int[]{a.get(0).getAsInt(), a.get(a.size() - 1).getAsInt()});
                }
            }
        }
        return pts.isEmpty() ? null : pts.toArray(new int[0][]);
    }

    private List<PlayerMarker> parsePlayers(String json) {
        List<PlayerMarker> result = new ArrayList<>();
        try {
            JsonElement root = JsonParser.parseString(json);

            JsonArray arr = null;
            if (root.isJsonObject()) {
                JsonObject obj = root.getAsJsonObject();
                if (obj.has("players")) arr = obj.getAsJsonArray("players");
            } else if (root.isJsonArray()) {
                arr = root.getAsJsonArray();
            }
            if (arr == null) return result;

            for (JsonElement el : arr) {
                if (!el.isJsonObject()) continue;
                JsonObject p = el.getAsJsonObject();

                // Kept on the marker, not filtered away here: the world map wants the world it is
                // showing and the minimap wants the one the player is standing in, and those differ
                // whenever the map is pinned. Callers choose with getPlayers(world).
                String world = getString(p, "world");

                boolean hidden = p.has("hidden") && p.get("hidden").getAsBoolean();
                if (hidden) continue;

                String name = getString(p, "name");
                String uuid = getString(p, "uuid");

                int x, z;
                if (p.has("position") && p.get("position").isJsonObject()) {
                    JsonObject pos = p.getAsJsonObject("position");
                    x = intOf(pos, "x", 0);
                    z = intOf(pos, "z", 0);
                } else if (p.has("x") && p.has("z")) {
                    x = intOf(p, "x", 0);
                    z = intOf(p, "z", 0);
                } else {
                    continue;
                }

                float yaw = 0f;
                if (p.has("yaw") && p.get("yaw").isJsonPrimitive()) {
                    try { yaw = p.get("yaw").getAsFloat(); } catch (Exception ignored) {}
                }

                String pname = name != null ? name : "?";
                result.add(new PlayerMarker(pname, uuid, x, z, yaw,
                        pname.toLowerCase(Locale.ROOT), world == null ? "" : world));
            }
        } catch (Exception e) {
            LOGGER.error("[TownyMap] Failed to parse the player feed", e);
        }
        return result;
    }

    // ── Helpers ──────────────────────────────────────────────────────────────

    private static String extractMarkerName(String html) {
        String bold = extractBoldText(html);
        if (bold != null) return bold;
        String stripped = stripHtml(html);
        return stripped == null || stripped.isBlank() ? null : stripped;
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

    /** The town whose roster lists this player, or null. Works for API opt-outs. */
    public String townOfResident(String playerName) {
        if (playerName == null || playerName.isBlank()) return null;
        return residentTowns.get(playerName.toLowerCase(Locale.ROOT));
    }

    /**
     * Town of a resident, by their already-lower-cased name -- for the per-frame render loop, which
     * has the key to hand and must not allocate a string per player per frame.
     */
    public String townOfResidentKey(String playerKey) {
        return playerKey == null ? null : residentTowns.get(playerKey);
    }

    /** Nation of a resident, by their already-lower-cased name. */
    public String nationOfResidentKey(String playerKey) {
        return playerKey == null ? null : residentNations.get(playerKey);
    }

    /**
     * True once a town roster has been parsed. Until then a null from the lookups above means "not
     * loaded yet"; afterwards it means the player really is in no town.
     */
    public boolean hasResidentRoster() { return !residentTowns.isEmpty(); }

    /**
     * Resident names from a town popup. They follow the "Residents: <b>N</b></summary>" line as a plain
     * comma-separated run, so we take everything up to the next tag and split it.
     */
    private static List<String> extractPopupResidentNames(String popupHtml) {
        if (popupHtml == null) return List.of();
        int marker = popupHtml.indexOf("Residents:");
        if (marker < 0) return List.of();
        int end = popupHtml.indexOf("</summary>", marker);
        if (end < 0) return List.of();
        int from = end + "</summary>".length();
        int stop = popupHtml.indexOf('<', from);
        String block = stop < 0 ? popupHtml.substring(from) : popupHtml.substring(from, stop);
        List<String> out = new ArrayList<>();
        for (String part : block.split(",")) {
            String n = part.trim();
            // Names are 3-16 characters of the usual Minecraft alphabet; anything else is stray markup.
            if (n.length() >= 3 && n.length() <= 16 && n.chars().allMatch(
                    c -> Character.isLetterOrDigit(c) || c == '_')) {
                out.add(n);
            }
        }
        return out;
    }

    private static int extractPopupResidents(String popupHtml) {
        if (popupHtml == null) return -1;
        Matcher m = POPUP_RESIDENTS.matcher(popupHtml);
        if (!m.find()) return -1;
        try {
            return Integer.parseInt(m.group(1));
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    private static String extractPopupMayor(String popupHtml) {
        if (popupHtml == null) return null;
        Matcher m = POPUP_MAYOR.matcher(popupHtml);
        if (!m.find()) return null;
        String mayor = stripHtml(m.group(1));
        if (mayor == null || mayor.isBlank() || mayor.equalsIgnoreCase("None")) return null;
        return mayor;
    }

    private static String extractNation(String tooltipHtml) {
        if (tooltipHtml == null) return null;
        Matcher m = POPUP_NATION.matcher(tooltipHtml);
        if (!m.find()) return null;
        String nation = stripHtml(m.group(2));
        if (nation == null || nation.isBlank() || nation.equalsIgnoreCase("None")) return null;
        return nation.trim();
    }

    /** Whether the tooltip's nation clause said "Capital of" -- see POPUP_NATION for why it is separate. */
    /**
     * Rolls the per-town lookups up into per-nation totals.
     *
     * <p>Takes the maps being built rather than the volatile fields, so it sees this refresh's data
     * and not whatever the last one happened to leave behind.
     */
    private static Map<String, MapNationFacts> buildNationFacts(Map<String, String> nations,
                                                                Map<String, Integer> residents,
                                                                Map<String, Integer> chunks,
                                                                Map<String, String> capitalNames) {
        record Acc(int towns, int residents, int chunks, String capital) {}
        Map<String, Acc> acc = new HashMap<>();
        for (Map.Entry<String, String> e : nations.entrySet()) {
            String townKey = e.getKey();
            String nationKey = e.getValue().toLowerCase(Locale.ROOT);
            Acc a = acc.getOrDefault(nationKey, new Acc(0, 0, 0, ""));
            String capital = capitalNames.containsKey(townKey) ? capitalNames.get(townKey) : a.capital();
            acc.put(nationKey, new Acc(
                    a.towns() + 1,
                    a.residents() + Math.max(0, residents.getOrDefault(townKey, 0)),
                    a.chunks() + Math.max(0, chunks.getOrDefault(townKey, 0)),
                    capital));
        }
        Map<String, MapNationFacts> out = new HashMap<>(acc.size());
        acc.forEach((k, a) -> out.put(k, new MapNationFacts(a.capital(), a.towns(), a.residents(), a.chunks())));
        return out;
    }

    /** Founded / PVP / Public, straight out of the popup. Null when the popup has none of them. */
    private static MapTownFacts extractPopupFacts(String popupHtml) {
        if (popupHtml == null || popupHtml.isEmpty()) return null;
        Matcher bd = POPUP_BOARD.matcher(popupHtml);
        String board = bd.find() ? HTML_TAG.matcher(bd.group(1)).replaceAll("").trim() : "";
        Matcher f = POPUP_FOUNDED.matcher(popupHtml);
        String founded = f.find() ? HTML_TAG.matcher(f.group(1)).replaceAll("").trim() : "";
        Matcher pv = POPUP_PVP.matcher(popupHtml);
        boolean pvp = pv.find() && "true".equalsIgnoreCase(pv.group(1));
        Matcher pb = POPUP_PUBLIC.matcher(popupHtml);
        boolean isPublic = pb.find() && "true".equalsIgnoreCase(pb.group(1));
        if (board.isEmpty() && founded.isEmpty() && !pvp && !isPublic) return null;   // nothing to store
        return new MapTownFacts(board, founded, pvp, isPublic);
    }

    private static boolean isCapitalTooltip(String tooltipHtml) {
        if (tooltipHtml == null) return false;
        Matcher m = POPUP_NATION.matcher(tooltipHtml);
        return m.find() && "Capital".equalsIgnoreCase(m.group(1));
    }

    private static String extractBoldText(String html) {
        if (html == null) return null;
        Matcher matcher = BOLD_TEXT.matcher(html);
        if (!matcher.find()) return null;
        String text = stripHtml(matcher.group(1));
        return text == null || text.isBlank() ? null : text;
    }

    private static String stripHtml(String html) {
        if (html == null) return null;
        return HTML_TAG.matcher(html)
                .replaceAll("")
                .replace("&nbsp;", " ")
                .replace("&amp;", "&")
                .replace("&lt;", "<")
                .replace("&gt;", ">")
                .replace("&quot;", "\"")
                .replace("&#39;", "'")
                .trim();
    }

    private static String getString(JsonObject obj, String key) {
        if (obj.has(key) && obj.get(key).isJsonPrimitive()) {
            return obj.get(key).getAsString();
        }
        return null;
    }

    private static JsonArray getArray(JsonObject obj, String key) {
        if (obj.has(key) && obj.get(key).isJsonArray()) {
            return obj.getAsJsonArray(key);
        }
        return null;
    }

    @SafeVarargs
    private static <T> T coalesce(T... values) {
        for (T v : values) if (v != null) return v;
        return null;
    }
}
