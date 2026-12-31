package net.townymap.api;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonParser;
import net.townymap.util.HttpStack;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Gets archived days from the Wayback Machine, keeps them, and fetches the likely next ones early.
 *
 * <p>The waiting is nearly all on Wayback's side and cannot be argued with. Measured in December 2026,
 * every page request stood in its queue for five seconds before anything happened, then took one to nine
 * more, and now and then was turned away with a 503 instead. So what can be done is to ask less often,
 * and before the player does:
 * <ul>
 *   <li>The list of captures answers in about a second, without that queue, and says exactly which copy
 *       to ask for. Asking by date alone gets a redirect first: a second trip through the same queue.
 *   <li>A day that has been downloaded is kept for the session. The past does not change.
 *   <li>While one day is being looked at, the ones its arrows lead to are fetched in the background.
 * </ul>
 */
final class ArchiveDownloads {

    private static final Logger LOGGER = LoggerFactory.getLogger("TownyMapAddon");
    private static final String UA = "JR1258/EarthMC-Map-Addon archive";
    private static final String MARKERS = "map.earthmc.net/tiles/%s/markers.json";
    private static final String LIST_URL = "https://web.archive.org/cdx/search/cdx?url=" + MARKERS
            + "&output=json&fl=timestamp,statuscode,length&from=%d";
    private static final String COPY_URL = "https://web.archive.org/web/%sid_/https://" + MARKERS;

    /** Downloads at once: a day and its four arrows. Nearly all that time is spent queueing, so side by side. */
    private static final int MAX_RUNNING = 5;
    /**
     * How long a day being waited for has to itself. Long enough for the ones started after it to be still
     * standing in Wayback's queue while it comes down the line, instead of sharing the line with it.
     */
    private static final Duration HEAD_START = Duration.ofSeconds(2);
    /** About a month of days: one is 1.6 MB compressed, as kept here, against 11 MB once parsed. */
    private static final long KEEP_BYTES = 48L * 1024 * 1024;

    private static final int ATTEMPTS = 3;
    private static final Duration RETRY_PAUSE = Duration.ofMillis(1_500);
    /** No new attempt after this long; past it an honest "not answering" beats more waiting. */
    private static final Duration PATIENCE = Duration.ofSeconds(45);
    private static final Duration HEADERS_TIMEOUT = Duration.ofSeconds(40);
    /** For the whole answer. The request's own timeout ends with the headers, so a stalled body never would. */
    private static final Duration COPY_TIMEOUT = Duration.ofSeconds(90);
    /** The list is a shortcut. Slower than this and it saves nothing over the redirect it avoids. */
    private static final Duration LIST_TIMEOUT = Duration.ofSeconds(6);
    private static final Duration LIST_REFRESH = Duration.ofMinutes(30), LIST_RETRY = Duration.ofMinutes(1);

    private static final String NOT_ANSWERING = "The Wayback Machine is not answering. Try again soon.";

    /** One saved copy of the map: when it was taken (yyyyMMddHHmmss, UTC), that day, and its size in bytes. */
    record Capture(String stamp, int date, int size) {
        private static final DateTimeFormatter STAMP = DateTimeFormatter.ofPattern("yyyyMMddHHmmss");
        LocalDateTime time() { return LocalDateTime.parse(stamp, STAMP); }
    }

    /** A downloaded copy, still compressed, and the day it is really from. */
    record Day(String key, byte[] body, int date) {}

    /** Why there is no day to show, worded for the player. */
    static final class Failure extends IOException {
        private final boolean passing;   // worth asking again

        Failure(String message, boolean passing, Throwable cause) {
            super(message, cause);
            this.passing = passing;
        }
    }

    private record Listing(CompletableFuture<List<Capture>> captures, long askedMs) {}

    // Everything below is guarded by this.
    private final Map<String, Listing> listings = new HashMap<>();
    private final LinkedHashMap<String, Day> kept = new LinkedHashMap<>(16, 0.75f, true);   // least recently used first
    private long keptBytes;
    private final LinkedHashMap<String, Download> running = new LinkedHashMap<>();   // oldest first
    private final Deque<Integer> queue = new ArrayDeque<>();
    private String queueWorld = "";
    private int wants, placed;   // calls to want(), and the last one that got its day or its download
    /** The download behind the loading banner, or null when that day needed none, and the day it is for. */
    private volatile Download awaited;
    private volatile int awaitedDate;

    /**
     * The day the player is waiting for: from memory, from a download already on its way, or from one that
     * starts now. Only the newest call counts; an older one that had not got as far as a download fails.
     */
    CompletableFuture<Day> want(String world, int date) {
        final int want;
        synchronized (this) {
            want = ++wants;
            if (awaited != null) awaited.wanted = false;
            awaited = null;
        }
        return captures(world, date).thenCompose(list -> {
            CompletableFuture<Day> day = place(want, world, date, list);
            startQueued();
            return day;
        });
    }

    private synchronized CompletableFuture<Day> place(int want, String world, int date, List<Capture> list) {
        if (want != wants) return CompletableFuture.failedFuture(new Failure("Overtaken.", false, null));
        placed = want;
        Capture capture = pick(list, date);
        Day have = kept.get(key(world, capture));
        if (have != null) return CompletableFuture.completedFuture(have);
        Download download = running.get(key(world, capture));
        if (download == null) {
            // Make room for it. The newest of the others has got the least far.
            if (running.size() >= MAX_RUNNING) running.pollLastEntry().getValue().thread.interrupt();
            download = start(world, capture);
        }
        download.wanted = true;
        awaitedDate = date;
        awaited = download;
        return download.result;
    }

    /** Nobody is waiting any more. What is already on its way may land, but nothing new is started for them. */
    synchronized void release() {
        placed = ++wants;
        if (awaited != null) awaited.wanted = false;
        awaited = null;
        queue.clear();
    }

    /** Fetches these days in the background, most likely first, in place of whatever was still queued. */
    void ahead(String world, List<Integer> dates) {
        synchronized (this) {
            queue.clear();
            queue.addAll(dates);
            queueWorld = world;
        }
        if (!dates.isEmpty()) captures(world, dates.get(0)).thenRun(this::startQueued);
    }

    private synchronized void startQueued() {
        List<Capture> list = known(queueWorld);
        // No list means Wayback is struggling, and each of these would then cost it two requests. They
        // are only a convenience, so they are what gives way.
        if (list.isEmpty() || queue.isEmpty()) return;
        if (placed != wants) return;   // the day being waited for goes first, and want() comes back here
        Download first = awaited;
        if (first != null && running.get(first.key) == first) {
            long left = HEAD_START.toNanos() - (System.nanoTime() - first.began);
            if (left > 0) {
                CompletableFuture.delayedExecutor(left, TimeUnit.NANOSECONDS).execute(this::startQueued);
                return;
            }
        }
        while (running.size() < MAX_RUNNING && !queue.isEmpty()) {
            Capture capture = pick(list, queue.poll());
            String key = key(queueWorld, capture);
            if (!kept.containsKey(key) && !running.containsKey(key)) start(queueWorld, capture);
        }
    }

    private Download start(String world, Capture capture) {
        Download download = new Download(world, capture);
        running.put(download.key, download);
        download.thread = Thread.ofVirtual().name("TownyMap-Archive").start(download);
        return download;
    }

    /** Whether a day is here or already on its way, so that asking for it starts no download. */
    synchronized boolean has(String world, int date) {
        String key = key(world, pick(known(world), date));
        return kept.containsKey(key) || running.containsKey(key);
    }

    /** Drops a day that turned out to be unreadable, so asking for it again gets a new copy. */
    synchronized void forget(Day day) {
        if (kept.remove(day.key(), day)) keptBytes -= day.body().length;
    }

    private void keep(Day day) {
        kept.put(day.key(), day);
        keptBytes += day.body().length;
        for (Iterator<Day> oldest = kept.values().iterator(); keptBytes > KEEP_BYTES && kept.size() > 1; ) {
            keptBytes -= oldest.next().body().length;
            oldest.remove();
        }
    }

    /** How much of a day being waited for has arrived, in percent, or 0 until some of it has. */
    int percent(int date) {
        Download download = awaited;
        if (download == null || awaitedDate != date || download.capture.size() <= 0) return 0;
        return (int) Math.min(99, download.received * 100L / download.capture.size());
    }

    private static String key(String world, Capture capture) { return world + '/' + capture.stamp(); }

    // ── Which copy ───────────────────────────────────────────────────────────

    /**
     * The copy nearest to the last second of a day: the one Wayback sends a bare date to, and so the one
     * this always showed. It can be the next morning's. Without a list the bare date is all there is.
     */
    static Capture pick(List<Capture> list, int date) {
        Capture before = null, after = null;
        for (Capture c : list) {   // oldest first
            if (c.date() <= date) before = c;
            else { after = c; break; }
        }
        if (before == null && after == null) return new Capture(String.valueOf(date), date, 0);
        if (before == null) return after;
        if (after == null) return before;
        LocalDateTime midnight = LocalDate.of(date / 10000, date / 100 % 100, 1)
                .plusDays(date % 100).atStartOfDay();
        return Duration.between(before.time(), midnight).compareTo(Duration.between(midnight, after.time())) <= 0
                ? before : after;
    }

    private synchronized List<Capture> known(String world) {
        Listing listing = listings.get(world);
        List<Capture> list = listing == null ? null : listing.captures().getNow(null);
        return list == null ? List.of() : list;
    }

    /** Every copy there is of one world, oldest first. Empty, never failed, when Wayback will not say. */
    private synchronized CompletableFuture<List<Capture>> captures(String world, int date) {
        Listing have = listings.get(world);
        List<Capture> known = known(world);
        if (have != null) {
            long age = System.currentTimeMillis() - have.askedMs();
            boolean current = known.isEmpty() ? age < LIST_RETRY.toMillis()
                    // With a copy from after that day, one made since can only be further from it.
                    : known.get(known.size() - 1).date() > date || age < LIST_REFRESH.toMillis();
            if (current || !have.captures().isDone()) return have.captures();
        }
        CompletableFuture<List<Capture>> list = new CompletableFuture<>();
        listings.put(world, new Listing(list, System.currentTimeMillis()));
        Thread.ofVirtual().name("TownyMap-ArchiveList").start(() -> {
            List<Capture> fresh = List.of();
            try {
                fresh = fetchList(world);
            } catch (Throwable t) {
                LOGGER.warn("[TownyMap] Archive: no list of saved days for {}, asking by date instead: {}",
                        world, t.toString());
            }
            list.complete(fresh.isEmpty() ? known : fresh);
        });
        return list;
    }

    private static List<Capture> fetchList(String world) throws Exception {
        String url = String.format(LIST_URL, world, ArchiveClient.minDateFor(world));
        CompletableFuture<HttpResponse<String>> answer = HttpStack.client().sendAsync(
                HttpRequest.newBuilder(URI.create(url)).timeout(LIST_TIMEOUT).header("User-Agent", UA).GET().build(),
                HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        HttpResponse<String> response;
        try {
            response = answer.get(LIST_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
        } finally {
            answer.cancel(true);   // does nothing to one that has finished
        }
        if (response.statusCode() != 200) throw new IOException("HTTP " + response.statusCode());
        List<Capture> out = new ArrayList<>();
        for (JsonElement row : JsonParser.parseString(response.body()).getAsJsonArray()) {
            JsonArray field = row.getAsJsonArray();   // timestamp, statuscode, length; the first row is their names
            String stamp = field.get(0).getAsString(), size = field.get(2).getAsString();
            if (!stamp.matches("\\d{14}") || !"200".equals(field.get(1).getAsString())) continue;
            out.add(new Capture(stamp, Integer.parseInt(stamp.substring(0, 8)),
                    size.matches("\\d{1,9}") ? Integer.parseInt(size) : 0));
        }
        out.sort(Comparator.comparing(Capture::stamp));
        LOGGER.info("[TownyMap] Archive: {} saved copies of {}", out.size(), world);
        return List.copyOf(out);
    }

    // ── Getting it ───────────────────────────────────────────────────────────

    /** One copy on its way, shared by everybody who wants it. */
    private final class Download implements Runnable {
        private final String key, url;
        private final Capture capture;
        private final CompletableFuture<Day> result = new CompletableFuture<>();
        private final long began = System.nanoTime();
        private Thread thread;
        /** Somebody is looking at a loading banner, so a refusal is worth another try. */
        private volatile boolean wanted;
        private volatile int received;

        Download(String world, Capture capture) {
            this.key = key(world, capture);
            this.url = String.format(COPY_URL, capture.stamp(), world);
            this.capture = capture;
        }

        @Override
        public void run() {
            Day day = null;
            Throwable problem = null;
            try {
                day = download();
                LOGGER.info("[TownyMap] Archive: got the copy from {} in {} s{}", capture.stamp(),
                        String.format(java.util.Locale.ROOT, "%.1f", (System.nanoTime() - began) / 1e9),
                        wanted ? "" : ", ahead of time");
            } catch (Throwable t) {
                problem = t;
            }
            boolean overtaken = problem instanceof InterruptedException;
            if (problem != null && !overtaken) {
                Throwable why = problem.getCause() == null ? problem : problem.getCause();
                LOGGER.warn("[TownyMap] Archive: no copy from {}: {}", capture.stamp(), why.toString());
            }
            synchronized (ArchiveDownloads.this) {
                running.remove(key, this);
                if (day != null) keep(day);
                else if (!overtaken) queue.clear();   // it is struggling; leave it be until somebody asks
            }
            if (day != null) result.complete(day);
            else result.completeExceptionally(problem);
            startQueued();
        }

        private Day download() throws Exception {
            for (int attempt = 1; ; attempt++) {
                try {
                    return get();
                } catch (Failure f) {
                    if (!f.passing || !wanted || attempt >= ATTEMPTS
                            || System.nanoTime() - began > PATIENCE.toNanos()) throw f;
                }
                Thread.sleep(RETRY_PAUSE);
            }
        }

        private Day get() throws Exception {
            ByteArrayOutputStream body = new ByteArrayOutputStream(Math.clamp(capture.size(), 1 << 16, 1 << 23));
            received = 0;
            HttpRequest request = HttpRequest.newBuilder(URI.create(url)).timeout(HEADERS_TIMEOUT)
                    .header("User-Agent", UA).header("Accept-Encoding", "gzip").GET().build();
            CompletableFuture<HttpResponse<Void>> answer = HttpStack.client().sendAsync(request,
                    HttpResponse.BodyHandlers.ofByteArrayConsumer(part -> part.ifPresent(bytes -> {
                        body.writeBytes(bytes);
                        received = body.size();
                    })));
            HttpResponse<Void> response;
            try {
                response = answer.get(COPY_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
            } catch (ExecutionException e) {
                throw new Failure(NOT_ANSWERING, true, e.getCause());
            } catch (TimeoutException e) {
                throw new Failure(NOT_ANSWERING, true, e);
            } finally {
                answer.cancel(true);   // a timeout or an interrupt; does nothing to one that has finished
            }
            int status = response.statusCode();
            if (status == 200) return new Day(key, body.toByteArray(), dateOf(response.uri().toString()));
            Throwable why = new IOException("HTTP " + status);
            if (status == 404) throw new Failure("No snapshot found near that date.", false, why);
            if (status == 429) {
                throw new Failure("Wayback Machine limit reached. Try again in a few minutes.", false, why);
            }
            throw new Failure(NOT_ANSWERING, true, why);
        }

        /** The day in the final address (.../web/20261117140000id_/...), which a redirect may have changed. */
        private int dateOf(String address) {
            java.util.regex.Matcher m = java.util.regex.Pattern.compile("/web/(\\d{8})").matcher(address);
            return m.find() ? Integer.parseInt(m.group(1)) : capture.date();
        }
    }
}
