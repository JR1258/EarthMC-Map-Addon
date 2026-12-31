package net.townymap.api;

import net.minecraft.network.chat.ClickEvent;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.Style;

import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Reads an EarthMC API key out of chat, inside a short window the player opens by hand.
 *
 * <p>Pasting a 171-character token into a text box is the step people get wrong: it arrives cut
 * short, or lands in the wrong field, or the box is left without submitting. Running
 * {@code /api key create} -- or {@code /api key copy} for a key that already exists -- and having
 * the addon take the key straight out of the reply skips all of that.
 *
 * <p>Reading chat is not something a mod should do quietly, so this does none of it until the
 * player asks. The window is opened only from the settings button, behind a prompt that says what
 * will be read and for how long; it lasts {@link #WINDOW_MS}; it closes the moment a key is found;
 * and nothing it sees is stored, echoed or logged except the key itself, which goes to the config
 * exactly as a typed one would. Messages are never altered or hidden from the player.
 */
public final class ApiKeyCapture {

    /** Long enough to alt-tab back and type the command, short enough that a forgotten window lapses. */
    public static final long WINDOW_MS = 90_000L;

    /** Legacy section-sign colour codes, which servers embed in the raw string. */
    private static final Pattern LEGACY_COLOR = Pattern.compile("\u00a7[0-9a-fk-orA-FK-OR]");

    /**
     * A key is one unbroken run of the URL-safe base64 alphabet.
     *
     * <p>48 is the floor rather than the 171 a live key measured: pinning it to the length we
     * happen to have seen would miss a shorter one EarthMC might start issuing, while nothing a
     * player or a plugin writes in chat is 48 characters of letters, digits, hyphen and underscore
     * with no space anywhere in it. A dashed UUID is 36, so it cannot collide.
     */
    private static final Pattern KEY = Pattern.compile("[A-Za-z0-9_-]{48,}");

    /**
     * Whether a key-shaped run is plausibly a key rather than a line of punctuation or a keyboard mash.
     *
     * <p>The alphabet alone let a row of dashes through: QuickShop draws its "Shop Information" box with a
     * 51-dash border, which appeared sixteen times in one evening's log, and EarthMC delivers players'
     * chat as system messages too. Any of them arriving inside the window was saved as the key, closed
     * the window, and turned the real key away. A random key mixes letters and digits and repeats little;
     * the chance of a genuine 171-character key having no digit at all is about one in four trillion.
     */
    static boolean plausibleKey(String run) {
        if (run == null || run.length() < 48) return false;
        boolean letter = false, digit = false;
        java.util.BitSet seen = new java.util.BitSet(128);
        for (int i = 0; i < run.length(); i++) {
            char c = run.charAt(i);
            if (Character.isLetter(c)) letter = true;
            else if (Character.isDigit(c)) digit = true;
            if (c < 128) seen.set(c);
        }
        return letter && digit && seen.cardinality() >= 16;
    }

    /**
     * How long to wait after the command goes out before concluding EarthMC had nothing to hand
     * back.
     *
     * <p>Six seconds was a guess and the logs disagreed with it. Two live captures took 12 and 13
     * seconds from the window opening to the key landing, with nothing in between but a keypress,
     * which puts {@code /api key copy} itself at the better part of ten. So ten is a floor, not a
     * margin: raise it before ever lowering it.
     *
     * <p>Firing early is not fatal, only wrong-sounding -- the key still saves when it does arrive.
     * That is why the message it triggers asks rather than announces.
     */
    private static final long ANSWER_GRACE_MS = 10_000L;

    private static volatile long armedUntilMs = 0L;
    private static volatile long copySentAtMs = 0L;
    private static volatile boolean copyAnswered = false;

    private ApiKeyCapture() {}

    /** Opens the window. Called only from the settings prompt. */
    public static void arm() {
        armedUntilMs = System.currentTimeMillis() + WINDOW_MS;
        copySentAtMs = 0L;
        copyAnswered = false;
    }

    public static void cancel() { armedUntilMs = 0L; copySentAtMs = 0L; }

    /** Starts the clock on a {@code /api key copy} the player has just sent. */
    public static void noteCopyRequested() {
        if (!armed()) return;
        copySentAtMs = System.currentTimeMillis();
        copyAnswered = false;
    }

    /**
     * True exactly once, when a {@code copy} has gone long enough without producing a key.
     *
     * <p>This is how the addon learns something it cannot ask: whether the player has a key at all.
     * Nothing it can read says so -- a config with no key covers a fresh install, a new machine and
     * a key made for some other tool just as well as it covers a player who has never made one, and
     * no keyless endpoint will answer the question. So it does not guess. It runs the command that
     * is safe either way and lets the absence of a reply be the answer.
     *
     * <p>Deliberately a timeout rather than a match on what EarthMC said. The refusal's wording is
     * not documented, could be translated, and could change; "no key arrived" cannot.
     */
    public static boolean copyWentUnanswered() {
        if (copySentAtMs == 0L || copyAnswered) return false;
        if (!armed()) { copySentAtMs = 0L; return false; }
        if (System.currentTimeMillis() - copySentAtMs < ANSWER_GRACE_MS) return false;
        copyAnswered = true;
        return true;
    }

    public static boolean armed() { return System.currentTimeMillis() < armedUntilMs; }

    public static int secondsLeft() {
        long left = armedUntilMs - System.currentTimeMillis();
        return left <= 0 ? 0 : (int) Math.ceil(left / 1000.0);
    }

    /**
     * The key this message carries, or null if it carries none.
     *
     * <p>Deliberately looks past what is drawn on screen. EarthMC's {@code /api key copy} is named
     * for the way it hands a key over: a line you click, with the key in the click event and
     * something like "click to copy" in the text. A matcher that read only the visible string
     * would find nothing there, so this walks every run of the message and reads the three
     * carriers a key can actually reach a player through -- the text itself, a copy-to-clipboard
     * value, and a shift-click insertion.
     *
     * <p>Run and suggested commands are skipped on purpose. They are things a player sends, not
     * things a player copies, so no server puts a secret in one; reading them would only widen the
     * chance of catching some other long token and closing the window on it.
     *
     * <p>The longest match wins, so a key printed beside an id or a URL fragment is still the one
     * taken. The value is returned, never logged.
     */
    public static String findKey(Component message) {
        if (message == null) return null;
        // One slot rather than a field: the visitor is called inline and the result is read on the
        // same thread before this returns, so there is nothing to share.
        // [0] what a copy-to-clipboard handed over, [1] what the text or an insertion said. The click
        // event is how EarthMC actually delivers the key ("Click to copy your API key."), so it wins
        // over anything that merely appears in the text of the same message.
        final String[] best = { null, null };
        // 26.4 split the visitors: visit(..) now also takes the initial value it threads through,
        // and visitWithoutResult is the form for a walk like this one that never short-circuits.
        message.visitWithoutResult((style, text) -> {
            best[1] = longer(best[1], findKey(text));
            if (style != null) {
                if (style.getClickEvent() instanceof ClickEvent.CopyToClipboard copy) {
                    best[0] = longer(best[0], findKey(copy.value()));
                }
                best[1] = longer(best[1], findKey(style.getInsertion()));
            }
            return Optional.empty();   // never short-circuit; the longest match may be the last run
        }, Style.EMPTY);
        return best[0] != null ? best[0] : best[1];
    }

    /** The longest key-shaped run in one string, or null. */
    private static String findKey(String raw) {
        if (raw == null || raw.isEmpty()) return null;
        String clean = LEGACY_COLOR.matcher(raw).replaceAll("");
        Matcher m = KEY.matcher(clean);
        String best = null;
        while (m.find()) {
            if (plausibleKey(m.group())) best = longer(best, m.group());
        }
        return best;
    }

    private static String longer(String a, String b) {
        if (a == null) return b;
        if (b == null) return a;
        return b.length() > a.length() ? b : a;
    }
}
