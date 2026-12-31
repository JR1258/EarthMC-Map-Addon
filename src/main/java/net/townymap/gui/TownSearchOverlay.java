package net.townymap.gui;

import net.minecraft.client.MinecraftClient;
import net.minecraft.client.font.TextRenderer;
import net.minecraft.client.gui.DrawContext;
import net.minecraft.client.gui.widget.ButtonWidget;
import net.minecraft.text.Style;
import net.minecraft.text.Text;
import net.townymap.TownyMapConfig;
import net.townymap.TownyMapMod;
import net.townymap.model.EarthMcNationData;
import net.townymap.model.EarthMcPlayerData;
import net.townymap.model.MapJumpTarget;
import net.townymap.model.NationBonusProjection;
import net.townymap.model.PlayerHistoryEntry;
import net.townymap.model.PlayerMarker;
import net.townymap.model.TownData;
import net.townymap.model.TownPopupData;
import net.townymap.util.DiscordUrl;
import org.lwjgl.glfw.GLFW;

import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.Map;
import java.util.Set;

public final class TownSearchOverlay {

    private static final int WIDTH = 180;          // minimum; the bar grows to fit its contents
    private static final int MAX_WIDTH = 460;
    /** Current bar width, recomputed each frame from the query and results so nothing is cut off. */
    private static volatile int panelWidth = WIDTH;
    /**
     * What an empty bar advertises, top row first -- the stack reads downward now, so this list does
     * too. The archive row stays at the very top where it has always been drawn, and the filters sit
     * under it, nearest the history and the bar.
     */
    private static final List<String> HINTS = List.of(
            "§7Type §fdd/mm/yyyy §7= archive",
            "§7Filter: §fr>30,<60§7, §fchunks>500",
            "§7Filter: §fnationless§7, §fn:germany,france");
    /**
     * How many rows of the empty-bar stack are on screen at once: the three hints plus one more.
     *
     * <p>That extra row is the whole advertisement for the history -- it holds your newest search, so it
     * both says "there is history here" and is already clickable, where a row reading "scroll for recents"
     * would cost the same space and give you nothing to click. The cap is what keeps a long history from
     * climbing the screen; the rest arrives by scrolling.
     */
    private static final int STACK_ROWS = 4;
    private static final int FAVORITES_WIDTH = 74;
    private static final int ROW_HEIGHT = 20;
    private static final int MAX_RESULTS = 7;
    private static final int MAX_PER_TYPE = 3;
    /** How wide a view a player jump frames, in blocks. They have no outline to fit, but arriving at
     *  whole-map zoom is no more useful for a player than for a town. */
    private static final int PLAYER_FRAME_BLOCKS = 512;
    private static final int MAX_INFO_LINES = 11;
    private static final int SCROLL_TRACK = 0xFF24282D;
    private static final int SCROLL_THUMB = 0xFF6E757D;
    private static final int SCROLLBAR_W = 3;
    /** Gap between the scrollbar and the stack's right border, top and bottom too. */
    private static final int SCROLLBAR_PAD = 2;
    private static final int BG = 0xD8101010;
    private static final int BORDER = 0xFF333333;
    private static final int ACTIVE_BORDER = 0xFFDDDDDD;
    private static final int HOVER = 0x553BFF3B;
    private static final DateTimeFormatter DATE_FMT =
            DateTimeFormatter.ofPattern("MMM d, yyyy", Locale.ENGLISH);

    private static boolean focused;

    /** True while the search bar has keyboard focus (typing goes to it, not to map shortcuts). */
    public static boolean isFocused() { return focused; }
    private static String query = "";
    private static int caret = 0;             // cursor position within query (0..length)
    private static int selAnchor = -1;        // other end of a selection; -1 = none. Selection = [lo, hi]
    private static boolean textDragging = false;   // a left-drag started in the bar is extending the selection
    private static int selected;
    private static String selectedType = "";
    private static String selectedName = "";
    private static boolean favoritesOpen;
    /** First visible row of the empty-bar stack, counting up from the bar. 0 = the hints as they were. */
    private static int stackOffset = 0;
    /** Absolute index of the highlighted stack row, or -1 for none. Only history rows can hold it. */
    private static int stackSelected = -1;
    /** A left-drag that started on the scrollbar is moving the thumb. */
    private static boolean stackDragging = false;
    /** How long a filter has to stand in the bar before typing over it means you were done with it. */
    private static final long FILTER_READ_MS = 2_000L;
    /** Typed text the history has not been offered yet, and when it was last changed -- see noteEdit. */
    private static String unsavedQuery = "";
    private static long unsavedSince = 0L;
    /** A history row from another snapshot, waiting for that archive to load -- see openRecent. */
    private static TownyMapConfig.RecentSearch pendingRecent = null;
    /** Where the map goes once it has. A click hands its jump straight back; this one has no click left. */
    private static MapJumpTarget pendingJump = null;

    /** The nation currently selected in the panel (via a capital-star click or a nation search), else null. */
    public static String selectedNationName() {
        return "nation".equals(selectedType) && selectedName != null && !selectedName.isBlank()
                ? selectedName : null;
    }

    // The nation whose join-range zone is being shown, toggled by the ◯ button in the panel's top-right.
    // Explicit rather than "whatever is selected", so the zone stays up while you look around the map.
    private static String rangeNation = null;

    /** The nation whose join range should be drawn, or null when the overlay is off. */
    public static String rangeNationName() { return rangeNation; }

    /** Turns the join-range overlay on for {@code nation} (null/blank clears it). */
    public static void showNationRange(String nation) {
        rangeNation = nation == null || nation.isBlank() ? null : nation;
    }

    /**
     * Entering Planning puts the bar straight into typing mode as a nation picker — unless a nation is
     * already on screen (e.g. you came from the info panel's range button), in which case it adopts that one
     * and skips the search entirely. Leaving the mode throws the plan away.
     */
    public static void onStatusModeChanged(int before, int after) {
        if (after == PlanningOverlay.MODE) {
            String preset = selectedNationName();
            if (preset == null) preset = rangeNation;
            if (preset != null && !preset.isBlank()) {
                PlanningOverlay.setNation(preset);   // already know the nation: no search step needed
                return;
            }
            query = "";
            clearFilterHighlight();
            focused = true;                          // straight into typing
            selected = 0;
            resetStack();
        } else if (before == PlanningOverlay.MODE) {
            PlanningOverlay.reset();
            rangeNation = null;
        }
    }

    private static void toggleNationRange(String nation) {
        rangeNation = nation.equalsIgnoreCase(rangeNation == null ? "" : rangeNation) ? null : nation;
    }
    private static String cachedNeedle = null;
    private static int cachedTownCount = -1;
    private static int cachedTownDetailCount = -1;
    private static int cachedMarkerCount = -1;
    private static int cachedApiPlayerCount = -1;
    private static int cachedPlayerDetailCount = -1;
    private static int cachedPlayerHistoryCount = -1;
    private static int cachedNationCount = -1;
    private static int cachedNationDetailCount = -1;
    /** The ruin set the cached results were built from -- ruins arrive on their own ten-minute clock,
     *  so a query typed before they land must rebuild once they do. */
    private static int cachedRuinVersion = -1;
    private static List<Result> cachedResults = List.of();
    private static int infoDiscordX, infoDiscordY, infoDiscordW, infoDiscordH;
    private static int infoExpandX, infoExpandY, infoExpandW, infoExpandH;
    private static boolean infoExpandVisible;
    private static int infoRangeX, infoRangeY, infoRangeW, infoRangeH;
    private static int infoStarX, infoStarY, infoStarW, infoStarH;
    private static boolean infoStarVisible;
    // Hover labels are drawn after everything else in the panel: the info rows are drawn last and were
    // painting over them (the player's name sat straight across "Favourite").
    private static String pendingTipText;
    private static int pendingTipX, pendingTipY;
    private static boolean infoRangeVisible;
    private static int infoAnchorX, infoAnchorY;   // the right-side panel's top-left, for UI-Scale hit-testing
    private static boolean infoDiscordVisible;
    private static String infoDiscordUrl = "";
    // Clickable name spans inside the selected-info panel (Mayor/King → player,
    // Nation/Capital → nation/town).  Rebuilt every render; consumed on click.
    private static final List<InfoLink> infoLinks = new ArrayList<>();
    private static final int LINK_COLOR = 0xFF8FB7FF;
    private static final int LINK_HOVER_COLOR = 0xFFFFE066;

    private TownSearchOverlay() {}

    public static void render(DrawContext ctx, int sw, int sh,
                              List<TownData> towns, List<PlayerMarker> players,
                              Map<String, TownPopupData> townDetails,
                              List<EarthMcPlayerData> apiPlayers,
                              Map<String, EarthMcPlayerData> playerDetails,
                              Map<String, PlayerHistoryEntry> playerHistory,
                              List<EarthMcNationData> apiNations,
                              Map<String, EarthMcNationData> nationDetails,
                              List<String> favoriteTowns) {
        MinecraftClient mc = MinecraftClient.getInstance();
        TextRenderer tr = mc.textRenderer;
        tickTextDrag(mc, sw);    // follow a left-drag over the bar (updates the caret/selection)
        tickStackDrag(mc);       // follow a left-drag down the stack's scrollbar
        tickPendingRecent(towns);

        if (!focused) refreshDynamicFilter(towns, townDetails);
        // Results are needed before layout: the bar widens to fit the longest row, so nothing is ellipsised.
        List<Result> results = focused
                ? results(towns, players, townDetails, apiPlayers, playerDetails, playerHistory,
                          apiNations, nationDetails)
                : List.of();
        panelWidth = computePanelWidth(tr, results, sw);
        final int W = panelWidth;

        int x = left(sw);
        int y = top();
        boolean scaled = UiScale.active();   // shrink around the bar's CENTRE so a centred bar stays centred
        barScaleCx = x + W / 2.0;
        barScaleCy = y + ROW_HEIGHT / 2.0;
        if (scaled) UiScale.push(ctx, x + W / 2f, y + ROW_HEIGHT / 2f);
        int border = focused ? ACTIVE_BORDER : BORDER;

        ctx.fill(x - 1, y - 1, x + W + 1, y + ROW_HEIGHT + 1, border);
        ctx.fill(x, y, x + W, y + ROW_HEIGHT, BG);

        // Expand button, same frame and fill as the bar so the two read as one control. Two diagonal
        // arrows pointing out of opposite corners -- the usual "open this bigger" glyph.
        int ex = x + W + 4;
        expandX1 = ex; expandY1 = y; expandX2 = ex + ROW_HEIGHT; expandY2 = y + ROW_HEIGHT;
        // Cursor comes from the mouse handler rather than a render parameter: threading mouseX/mouseY
        // through this signature would touch every caller for one highlight.
        boolean eh = false;
        // Clear button, in the bar's own right end, whenever there is something to clear. Laid out before
        // the hover test below so that one mouse read serves both buttons.
        clearVisible = !query.isEmpty() || filterActive;
        clearX1 = x + W - ROW_HEIGHT; clearY1 = y; clearX2 = x + W; clearY2 = y + ROW_HEIGHT;
        boolean ch = false;
        net.minecraft.client.MinecraftClient hmc = net.minecraft.client.MinecraftClient.getInstance();
        if (hmc != null && hmc.getWindow() != null && hmc.getWindow().getWidth() > 0) {
            // Into the bar's own space, the one these rects are laid out in -- the same move the click
            // makes. Read raw, the highlight lit up where the button would sit at 100 %, not where it is.
            double hmx = unscaleBarX(hmc.mouse.getX() * hmc.getWindow().getScaledWidth()
                    / (double) hmc.getWindow().getWidth());
            double hmy = unscaleBarY(hmc.mouse.getY() * hmc.getWindow().getScaledHeight()
                    / (double) hmc.getWindow().getHeight());
            eh = hmx >= ex && hmx <= expandX2 && hmy >= y && hmy <= expandY2;
            ch = clearVisible && hmx >= clearX1 && hmx <= clearX2 && hmy >= clearY1 && hmy <= clearY2;
        }
        ctx.fill(ex - 1, y - 1, expandX2 + 1, expandY2 + 1, eh ? ACTIVE_BORDER : border);
        ctx.fill(ex, y, expandX2, expandY2, eh ? 0xFF2A2E33 : BG);
        int gc = eh ? 0xFFFFFFFF : 0xFFCCCCCC;
        int pad = 4, arm = 4;
        int lx = ex + pad, ty = y + pad, rx = expandX2 - pad - 1, by = expandY2 - pad - 1;
        for (int i = 0; i < arm; i++) {                       // top-left and bottom-right diagonals
            ctx.fill(lx + i, ty + i, lx + i + 1, ty + i + 1, gc);
            ctx.fill(rx - i, by - i, rx - i + 1, by - i + 1, gc);
        }
        for (int i = 0; i < 3; i++) {                         // the little corner ticks that read as arrows
            ctx.fill(lx + i, ty, lx + i + 1, ty + 1, gc);
            ctx.fill(lx, ty + i, lx + 1, ty + i + 1, gc);
            ctx.fill(rx - i, by, rx - i + 1, by + 1, gc);
            ctx.fill(rx, by - i, rx + 1, by - i + 1, gc);
        }

        String display = query.isEmpty() && !focused ? "Search towns/nations/players" : query;
        int color = query.isEmpty() && !focused ? 0xFFAAAAAA : 0xFFFFFFFF;
        int textLeft = x + 7;
        if (focused && hasSelection()) {   // drag / Ctrl+A selection highlight behind the text
            int a = textLeft + tr.getWidth(query.substring(0, selLo()));
            int b = textLeft + tr.getWidth(query.substring(0, selHi()));
            ctx.fill(a, y + 3, b, y + ROW_HEIGHT - 2, 0x993B6FE0);
        }
        ctx.drawText(tr, display, textLeft, y + 5, color, true);
        if (focused && (System.currentTimeMillis() / 500) % 2 == 0) {   // blinking caret, only as tall as the text
            int cx = textLeft + tr.getWidth(query.substring(0, Math.min(caret, query.length())));
            ctx.fill(cx, y + 5, cx + 1, y + 4 + tr.fontHeight, 0xFFFFFFFF);
        }
        if (clearVisible) {
            // Its own cell, darker than the bar, drawn over any text long enough to run this far. An X of
            // single pixels, like the expand glyph beside it, so it is the same on every branch.
            ctx.fill(clearX1, clearY1, clearX2, clearY2, BG);
            int cc = ch ? 0xFFFFFFFF : 0xFF9A9A9A;
            int gx = clearX1 + 6, gy = clearY1 + 6, n = ROW_HEIGHT - 12;
            for (int i = 0; i < n; i++) {
                ctx.fill(gx + i, gy + i, gx + i + 1, gy + i + 1, cc);
                ctx.fill(gx + n - 1 - i, gy + i, gx + n - i, gy + i + 1, cc);
            }
        }
        renderFavorites(ctx, tr, favoritesX(x), y, sw, towns, favoriteTowns);

        // The results dropdown shows only while the bar is focused (actively
        // searching); once a result is chosen the info panel takes over.  The two
        // are mutually exclusive — focusing clears the selection, selecting unfocuses
        // — so they are never on screen at the same time.
        if (focused) {
            for (int i = 0; i < results.size(); i++) {
                Result result = results.get(i);
                int rowY = resultRowY(y, i);
                ctx.fill(x - 1, rowY - 1, x + W + 1, rowY + ROW_HEIGHT + 1, BORDER);
                ctx.fill(x, rowY, x + W, rowY + ROW_HEIGHT, i == selected ? HOVER : BG);
                ctx.drawText(tr, trimToWidth(tr, result.label(), W - 14), x + 7, rowY + 5, 0xFFFFFFFF, true);
            }
            // Empty bar: the hints advertise what it can do beyond names, and your recent searches hang
            // underneath them, nearest the bar. Only STACK_ROWS rows show at once -- the wheel, the arrow
            // keys and the scrollbar walk the rest, scrolling down into older searches.
            if (query.isEmpty()) {
                List<StackRow> rows = stackRows();
                int shown = Math.min(STACK_ROWS, rows.size());
                stackOffset = clampStackOffset(stackOffset, rows.size());
                boolean bar = rows.size() > shown;
                refreshStaleRecents(rows, towns);
                for (int slot = 0; slot < shown; slot++) {
                    int index = stackIndexAt(slot, shown);
                    StackRow row = rows.get(index);
                    int rowY = resultRowY(y, slot);
                    ctx.fill(x - 1, rowY - 1, x + W + 1, rowY + ROW_HEIGHT + 1, BORDER);
                    ctx.fill(x, rowY, x + W, rowY + ROW_HEIGHT, index == stackSelected ? HOVER : BG);
                    String text = row.label(isStale(row));
                    int room = W - 14 - (bar ? SCROLLBAR_W + SCROLLBAR_PAD * 2 : 0);
                    ctx.drawText(tr, trimToWidth(tr, text, room), x + 7, rowY + 5, 0xFFFFFFFF, true);
                }
                if (bar) {
                    int sx = scrollbarX(x, W);
                    int trackTop = trackTop(y, shown);
                    int trackH = trackHeight(shown);
                    ctx.fill(sx, trackTop, sx + SCROLLBAR_W, trackTop + trackH, SCROLL_TRACK);
                    int th = thumbHeight(trackH, shown, rows.size());
                    int thumbY = thumbY(trackTop, trackH, shown, rows.size());
                    ctx.fill(sx, thumbY, sx + SCROLLBAR_W, thumbY + th,
                            stackDragging ? ACTIVE_BORDER : SCROLL_THUMB);
                }
            }
        }
        // The selected info panel is tied to the search bar: an empty bar means no lingering right-clicked
        // or searched selection. (A real selection always keeps the bar populated — openSearch/select set
        // the query — so this only fires once the bar has actually been cleared.)
        if (scaled) UiScale.pop(ctx);   // end the bar/dropdown scale; the right-side info panel scales itself
        if (query.isEmpty()) clearSelection();
        renderSelectedInfo(ctx, tr, sw, sh,
                towns, players, townDetails, playerDetails, playerHistory, nationDetails);
    }

    public static ClickResult click(double mouseX, double mouseY, int sw,
                                    List<TownData> towns, List<PlayerMarker> players,
                                    Map<String, TownPopupData> townDetails,
                                    List<EarthMcPlayerData> apiPlayers,
                                    Map<String, EarthMcPlayerData> playerDetails,
                                    Map<String, PlayerHistoryEntry> playerHistory,
                                    List<EarthMcNationData> apiNations,
                                    Map<String, EarthMcNationData> nationDetails,
                                    List<String> favoriteTowns) {
        int x = left(sw);
        int y = top();
        // The bar/dropdown and the right-side info panel scale around different anchors, so un-scale the
        // mouse for each separately. The caret uses the RAW mouse (charIndexAtX un-scales it itself).
        double barMx = mouseX, barMy = mouseY, infoMx = mouseX, infoMy = mouseY;
        if (UiScale.active()) {
            barMx = UiScale.unscale(mouseX, x + panelWidth / 2.0); barMy = UiScale.unscale(mouseY, y + ROW_HEIGHT / 2.0);
            infoMx = UiScale.unscale(mouseX, infoAnchorX);    infoMy = UiScale.unscale(mouseY, infoAnchorY);
        }
        // First, ahead of the bar's own click handling, which would otherwise take it as a caret move.
        if (clearVisible && inside(barMx, barMy, clearX1, clearY1, clearX2 - clearX1, clearY2 - clearY1)) {
            reset();   // query, filter, selection and focus -- the whole search, gone in one click
            return ClickResult.consumedResult();
        }
        ClickResult favoriteClick = favoriteClick(barMx, barMy, favoritesX(x), y, towns, favoriteTowns);
        if (favoriteClick.consumed()) return favoriteClick;
        if (infoDiscordVisible && inside(infoMx, infoMy, infoDiscordX, infoDiscordY, infoDiscordW, infoDiscordH)) {
            TownInfoOverlay.openDiscord(infoDiscordUrl);
            return ClickResult.consumedResult();
        }
        if (infoStarVisible && inside(infoMx, infoMy, infoStarX, infoStarY, infoStarW, infoStarH)) {
            TownyMapMod.toggleFavoriteEntity(selectedType, selectedName);
            return ClickResult.consumedResult();
        }
        if (infoRangeVisible && inside(infoMx, infoMy, infoRangeX, infoRangeY, infoRangeW, infoRangeH)) {
            toggleNationRange(selectedName);
            return ClickResult.consumedResult();
        }
        if (infoExpandVisible && inside(infoMx, infoMy, infoExpandX, infoExpandY, infoExpandW, infoExpandH)) {
            DetailScreen.Kind kind = switch (selectedType) {
                case "nation" -> DetailScreen.Kind.NATION;
                case "player" -> DetailScreen.Kind.PLAYER;
                default -> DetailScreen.Kind.TOWN;
            };
            TownyMapMod.openDetail(kind, selectedName, null);
            return ClickResult.consumedResult();
        }
        // Clicking a name inside the info panel re-searches for that entity.
        for (InfoLink link : infoLinks) {
            if (link.contains(infoMx, infoMy)) {
                activateLink(link);
                return ClickResult.consumedResult();
            }
        }

        if (inside(barMx, barMy, x, y, panelWidth, ROW_HEIGHT)) {
            focused = true;
            selected = 0;
            resetStack();                       // never reopen the stack scrolled somewhere you left it
            caret = charIndexAtX(sw, mouseX);   // place the cursor where they clicked (raw mouse)
            selAnchor = caret;                  // anchor a potential drag-select
            textDragging = true;
            clearSelection();                   // hide the info panel while typing a new search
            return ClickResult.consumedResult();
        }

        // An empty focused bar shows the hint/history stack in place of results, so it owns these rows.
        if (focused && query.isEmpty()) {
            List<StackRow> rows = stackRows();
            int shown = Math.min(STACK_ROWS, rows.size());
            stackOffset = clampStackOffset(stackOffset, rows.size());
            // The scrollbar sits on top of the rows, so it gets first refusal. Its hit area reaches a
            // few pixels past the bar itself: three pixels of track is not something you can aim at.
            if (rows.size() > shown) {
                int sx = scrollbarX(x, panelWidth);
                int trackTop = trackTop(y, shown);
                int trackH = trackHeight(shown);
                if (inside(barMx, barMy, sx - 4, trackTop - SCROLLBAR_PAD,
                           SCROLLBAR_W + 4 + SCROLLBAR_PAD, trackH + SCROLLBAR_PAD * 2)) {
                    stackDragging = true;
                    dragStackTo(barMy, trackTop, trackH, shown, rows.size());
                    return ClickResult.consumedResult();
                }
            }
            for (int slot = 0; slot < shown; slot++) {
                if (!inside(barMx, barMy, x, resultRowY(y, slot), panelWidth, ROW_HEIGHT)) continue;
                StackRow row = rows.get(stackIndexAt(slot, shown));
                // A hint row is inert, but it still swallows the click: falling through would read as
                // "clicked outside" and close the bar the player was aiming at.
                return row.isHistory() ? openRecent(row, towns) : ClickResult.consumedResult();
            }
        }

        if (focused) {
            List<Result> results = results(towns, players, townDetails, apiPlayers,
                    playerDetails, playerHistory, apiNations, nationDetails);
            for (int i = 0; i < results.size(); i++) {
                int rowY = resultRowY(y, i);
                if (inside(barMx, barMy, x, rowY, panelWidth, ROW_HEIGHT)) {
                    selected = i;
                    Result result = results.get(i);
                    unfocus();
                    select(result);
                    return ClickResult.jump(result.target());
                }
            }
        }

        // Click landed outside the search UI: just close the dropdown. Do NOT clear the selected info here —
        // that's deferred to the map click-away dismiss (armMapClickDismiss), so panning keeps the result up.
        unfocus();
        textDragging = false;
        selAnchor = -1;
        return ClickResult.none();
    }

    /**
     * While a text-drag is active, follow the live mouse each frame (Xaero's GuiMap doesn't forward
     * mouseDragged to us, and the map can't pan because our click cancelled its press handler). Ends the drag
     * when the button is released — a press with no movement leaves just a caret.
     */
    private static void tickTextDrag(MinecraftClient mc, int sw) {
        if (!textDragging) return;
        boolean held = focused && leftMouseHeld(mc);
        if (held) {
            caret = charIndexAtX(sw, mc.mouse.getX() * sw / (double) mc.getWindow().getWidth());
        } else {
            textDragging = false;
            if (selAnchor == caret) selAnchor = -1;
        }
    }

    private static boolean hasSelection() { return selAnchor >= 0 && selAnchor != caret; }
    private static int selLo() { return Math.min(caret, selAnchor); }
    private static int selHi() { return Math.max(caret, selAnchor); }

    /** The caret index nearest a screen-space x within the bar (0..length). */
    private static int charIndexAtX(int sw, double mouseX) {
        TextRenderer tr = MinecraftClient.getInstance().textRenderer;
        if (UiScale.active()) mouseX = UiScale.unscale(mouseX, left(sw) + panelWidth / 2.0);   // scaled around the bar centre
        double target = mouseX - (left(sw) + 7);
        if (target <= 0) return 0;
        for (int i = 1; i <= query.length(); i++) {
            double mid = (tr.getWidth(query.substring(0, i - 1)) + tr.getWidth(query.substring(0, i))) / 2.0;
            if (target < mid) return i - 1;
        }
        return query.length();
    }

    private static void deleteSelection() {
        int lo = selLo(), hi = selHi();
        query = query.substring(0, lo) + query.substring(hi);
        caret = lo;
        selAnchor = -1;
    }

    /** Inserts text at the caret (replacing any selection), respecting the length cap. */
    private static void insertText(String s) {
        if (hasSelection()) deleteSelection();
        int room = MAX_QUERY - query.length();
        if (room <= 0 || s.isEmpty()) return;
        if (s.length() > room) s = s.substring(0, room);
        query = query.substring(0, caret) + s + query.substring(caret);
        caret += s.length();
        selAnchor = -1;
    }

    public static ClickResult keyPressed(int keyCode, List<TownData> towns, List<PlayerMarker> players,
                                         Map<String, TownPopupData> townDetails,
                                         List<EarthMcPlayerData> apiPlayers,
                                         Map<String, EarthMcPlayerData> playerDetails,
                                         Map<String, PlayerHistoryEntry> playerHistory,
                                         List<EarthMcNationData> apiNations,
                                         Map<String, EarthMcNationData> nationDetails) {
        if (!focused) return ClickResult.none();
        List<Result> results = results(towns, players, townDetails, apiPlayers,
                playerDetails, playerHistory, apiNations, nationDetails);

        if (keyCode == GLFW.GLFW_KEY_ESCAPE) {
            unfocus();
            selAnchor = -1;
            return ClickResult.consumedResult();
        }
        // Ctrl+A selects the whole query.
        if (keyCode == GLFW.GLFW_KEY_A && ctrlDown()) {
            selAnchor = 0;
            caret = query.length();
            return ClickResult.consumedResult();
        }
        // Clipboard: Ctrl+C copy, Ctrl+X cut, Ctrl+V paste — on the selection if there is one, else the whole query.
        if (keyCode == GLFW.GLFW_KEY_C && ctrlDown()) {
            setClipboard(hasSelection() ? query.substring(selLo(), selHi()) : query);
            return ClickResult.consumedResult();
        }
        if (keyCode == GLFW.GLFW_KEY_X && ctrlDown()) {
            setClipboard(hasSelection() ? query.substring(selLo(), selHi()) : query);
            if (hasSelection()) deleteSelection(); else { query = ""; caret = 0; selAnchor = -1; }
            afterEdit();
            return ClickResult.consumedResult();
        }
        if (keyCode == GLFW.GLFW_KEY_V && ctrlDown()) {
            insertText(sanitizePaste(getClipboard()));
            afterEdit();
            return ClickResult.consumedResult();
        }
        if (keyCode == GLFW.GLFW_KEY_BACKSPACE) {
            if (hasSelection()) deleteSelection();
            else if (ctrlDown()) deleteWordBackward();
            else if (caret > 0) { query = query.substring(0, caret - 1) + query.substring(caret); caret--; }
            selAnchor = -1;
            afterEdit();
            return ClickResult.consumedResult();
        }
        if (keyCode == GLFW.GLFW_KEY_DELETE) {
            if (hasSelection()) deleteSelection();
            else if (caret < query.length()) query = query.substring(0, caret) + query.substring(caret + 1);
            selAnchor = -1;
            afterEdit();
            return ClickResult.consumedResult();
        }
        if (keyCode == GLFW.GLFW_KEY_LEFT || keyCode == GLFW.GLFW_KEY_RIGHT) {
            int to = keyCode == GLFW.GLFW_KEY_LEFT ? caret - 1 : caret + 1;
            moveCaret(Math.max(0, Math.min(query.length(), to)), shiftDown());
            return ClickResult.consumedResult();
        }
        if (keyCode == GLFW.GLFW_KEY_HOME) { moveCaret(0, shiftDown()); return ClickResult.consumedResult(); }
        if (keyCode == GLFW.GLFW_KEY_END)  { moveCaret(query.length(), shiftDown()); return ClickResult.consumedResult(); }
        if (keyCode == GLFW.GLFW_KEY_DOWN) {
            if (query.isEmpty()) { moveStackSelection(1); return ClickResult.consumedResult(); }
            if (!results.isEmpty()) selected = Math.min(results.size() - 1, selected + 1);
            return ClickResult.consumedResult();
        }
        if (keyCode == GLFW.GLFW_KEY_UP) {
            if (query.isEmpty()) { moveStackSelection(-1); return ClickResult.consumedResult(); }
            selected = Math.max(0, selected - 1);
            return ClickResult.consumedResult();
        }
        if (keyCode == GLFW.GLFW_KEY_ENTER || keyCode == GLFW.GLFW_KEY_KP_ENTER) {
            if (query.isEmpty() && stackSelected >= 0) {
                List<StackRow> rows = stackRows();
                if (stackSelected < rows.size() && rows.get(stackSelected).isHistory()) {
                    return openRecent(rows.get(stackSelected), towns);
                }
            }
            if (!results.isEmpty()) {
                Result result = results.get(Math.min(selected, results.size() - 1));
                unfocus();
                select(result);
                return ClickResult.jump(result.target());
            }
            return ClickResult.consumedResult();
        }
        return ClickResult.consumedResult();
    }

    public static boolean charTyped(char chr) {
        if (!focused) return false;
        if (Character.isISOControl(chr)) return true;
        insertText(String.valueOf(chr));   // replaces any selection, inserts at the caret
        afterEdit();
        return true;
    }

    /** Post-edit housekeeping: reset the result cursor and rebuild the dropdown. */
    private static void afterEdit() {
        noteEdit();
        pendingRecent = null;   // searching for something else now
        selected = 0;
        resetStack();
        invalidateResults();
        clearSelection();
    }

    /**
     * Saves a filter that is being typed over.
     *
     * <p>A filter works from the keystroke that completes it, so there is no Enter to say it was meant. It
     * is saved when you leave the bar, and here, when it stood long enough to have been read and is then
     * changed. Adding to it is not changing it, or n:ger would be saved on the way to n:germany.
     */
    private static void noteEdit() {
        long now = System.currentTimeMillis();
        if (now - unsavedSince >= FILTER_READ_MS && !query.startsWith(unsavedQuery)) rememberFilter();
        unsavedQuery = query;
        unsavedSince = now;
    }

    /**
     * Puts the filter in the bar into the history, once each time it is typed.
     *
     * <p>Not one that matched nothing: that is a typo, like a name with no results, which is not saved
     * either. An m: filter always is, because the town cards it reads only load as you pan.
     */
    private static void rememberFilter() {
        String text = unsavedQuery.trim();
        unsavedQuery = "";
        Filters f = activeFilters;
        if (f == null || Filters.parse(text) == null) return;   // a name, or nothing typed at all
        if (filterMatchKeys.isEmpty() && f.modes().isEmpty()) return;
        TownyMapMod.rememberSearch("filter", text);
    }

    /** Closes the dropdown. Every way out of the bar comes through here, so no filter slips past the history. */
    private static void unfocus() {
        if (focused) rememberFilter();
        focused = false;
    }

    private static void moveCaret(int to, boolean extend) {
        if (extend) { if (selAnchor < 0) selAnchor = caret; }
        else selAnchor = -1;
        caret = Math.max(0, Math.min(query.length(), to));
    }

    /** Ctrl+Backspace: deletes the word (and any whitespace right before it) just before the caret. */
    private static void deleteWordBackward() {
        int i = caret;
        while (i > 0 && Character.isWhitespace(query.charAt(i - 1))) i--;
        while (i > 0 && !Character.isWhitespace(query.charAt(i - 1))) i--;
        query = query.substring(0, i) + query.substring(caret);
        caret = i;
    }

    /** Shift state, for other overlays -- each branch reads the keyboard its own way, so share this. */
    public static boolean shiftHeld() { return shiftDown(); }

    private static boolean shiftDown() {
        MinecraftClient mc = MinecraftClient.getInstance();
        if (mc == null || mc.getWindow() == null) return false;
        long h = mc.getWindow().getHandle();
        return GLFW.glfwGetKey(h, GLFW.GLFW_KEY_LEFT_SHIFT) == GLFW.GLFW_PRESS
                || GLFW.glfwGetKey(h, GLFW.GLFW_KEY_RIGHT_SHIFT) == GLFW.GLFW_PRESS;
    }

    private static final int MAX_QUERY = 60;

    private static void setClipboard(String s) {
        MinecraftClient mc = MinecraftClient.getInstance();
        if (mc != null && mc.keyboard != null && s != null) mc.keyboard.setClipboard(s);
    }

    private static String getClipboard() {
        MinecraftClient mc = MinecraftClient.getInstance();
        return mc != null && mc.keyboard != null ? mc.keyboard.getClipboard() : "";
    }

    /** Strips control characters (newlines, tabs…) so a multi-line paste stays a single search line. */
    private static String sanitizePaste(String s) {
        if (s == null) return "";
        StringBuilder b = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (!Character.isISOControl(c)) b.append(c);
        }
        return b.toString();
    }

    /** True while Ctrl (or Cmd on macOS) is held — via raw GLFW, matching how this mod reads Shift elsewhere. */
    private static boolean ctrlDown() {
        MinecraftClient mc = MinecraftClient.getInstance();
        if (mc == null || mc.getWindow() == null) return false;
        long h = mc.getWindow().getHandle();
        return GLFW.glfwGetKey(h, GLFW.GLFW_KEY_LEFT_CONTROL) == GLFW.GLFW_PRESS
                || GLFW.glfwGetKey(h, GLFW.GLFW_KEY_RIGHT_CONTROL) == GLFW.GLFW_PRESS
                || GLFW.glfwGetKey(h, GLFW.GLFW_KEY_LEFT_SUPER) == GLFW.GLFW_PRESS
                || GLFW.glfwGetKey(h, GLFW.GLFW_KEY_RIGHT_SUPER) == GLFW.GLFW_PRESS;
    }


    public static String query() {
        return query;
    }

    public static String exactPlayerQuery() {
        String trimmed = query.trim();
        if (trimmed.length() < 3) return "";
        if (!trimmed.matches("[A-Za-z0-9_]{3,16}")) return "";
        return trimmed;
    }

    public static List<String> visibleApiPlayerMatches(List<EarthMcPlayerData> apiPlayers) {
        String needle = query.trim().toLowerCase(Locale.ROOT);
        if (needle.length() < 2) return List.of();

        ArrayList<EarthMcPlayerData> matches = new ArrayList<>();
        for (EarthMcPlayerData player : apiPlayers) {
            if (player.name().toLowerCase(Locale.ROOT).contains(needle)) matches.add(player);
        }
        matches.sort(Comparator
                .comparingInt((EarthMcPlayerData p) -> score(p.name(), needle))
                .thenComparing(EarthMcPlayerData::name, String.CASE_INSENSITIVE_ORDER));

        ArrayList<String> names = new ArrayList<>();
        int limit = Math.min(MAX_RESULTS, matches.size());
        for (int i = 0; i < limit; i++) names.add(matches.get(i).name());
        return List.copyOf(names);
    }

    public static List<String> visibleTownMatches(List<TownData> towns) {
        String needle = query.trim().toLowerCase(Locale.ROOT);
        if (needle.length() < 2) return List.of();

        ArrayList<TownData> matches = new ArrayList<>();
        for (TownData town : towns) {
            String lowerName = town.name().toLowerCase(Locale.ROOT);
            if (lowerName.contains(needle)) matches.add(town);
        }
        matches.sort(Comparator
                .comparingInt((TownData t) -> score(t.name(), needle))
                .thenComparing(TownData::name, String.CASE_INSENSITIVE_ORDER));

        ArrayList<String> names = new ArrayList<>();
        int limit = Math.min(MAX_RESULTS, matches.size());
        for (int i = 0; i < limit; i++) names.add(matches.get(i).name());
        return List.copyOf(names);
    }

    public static List<String> visibleNationMatches(List<EarthMcNationData> apiNations) {
        String needle = query.trim().toLowerCase(Locale.ROOT);
        if (needle.length() < 2) return List.of();

        ArrayList<EarthMcNationData> matches = new ArrayList<>();
        for (EarthMcNationData nation : apiNations) {
            if (nation.name().toLowerCase(Locale.ROOT).contains(needle)) matches.add(nation);
        }
        matches.sort(Comparator
                .comparingInt((EarthMcNationData n) -> score(n.name(), needle))
                .thenComparing(EarthMcNationData::name, String.CASE_INSENSITIVE_ORDER));

        ArrayList<String> names = new ArrayList<>();
        int limit = Math.min(MAX_RESULTS, matches.size());
        for (int i = 0; i < limit; i++) names.add(matches.get(i).name());
        return List.copyOf(names);
    }

    private static List<Result> results(List<TownData> towns, List<PlayerMarker> players,
                                        Map<String, TownPopupData> townDetails,
                                        List<EarthMcPlayerData> apiPlayers,
                                        Map<String, EarthMcPlayerData> playerDetails,
                                        Map<String, PlayerHistoryEntry> playerHistory,
                                        List<EarthMcNationData> apiNations,
                                        Map<String, EarthMcNationData> nationDetails) {
        String needle = query.trim().toLowerCase(Locale.ROOT);
        if (needle.isEmpty()) {
            // An emptied bar ends the filter it held. Returning without saying so is what left a cleared
            // n:egypt on the map -- and because clicking away deliberately keeps an ACTIVE filter, no
            // click could clear it afterwards either: the only way out was to search for something else.
            if (filterActive || activeFilters != null) clearFilterHighlight();
            return List.of();
        }

        // While Planning waits for a nation the bar is a nation picker: no archive shortcut, no other types.
        boolean planningPick = PlanningOverlay.isActive() && !PlanningOverlay.hasNation();
        if (planningPick) {
            List<Result> out = new ArrayList<>();
            for (EarthMcNationData n : apiNations) {
                if (n.name() == null || !n.name().toLowerCase(Locale.ROOT).contains(needle)) continue;
                out.add(new Result(n.name(), null, 0, "nation", n.name()));
                if (out.size() >= MAX_RESULTS) break;
            }
            return out;
        }

        // A dd/mm/yyyy query is an archive request: load the Wayback snapshot nearest that date.
        int archiveDate = parseArchiveDate(query.trim());
        if (archiveDate > 0) {
            // Not a filter either, so whatever filter came before it goes -- same reason as the empty bar.
            if (filterActive || activeFilters != null) clearFilterHighlight();
            TownyMapMod.prepareArchive(archiveDate);
            return List.of(new Result("View archive: " + TownyMapMod.formatArchiveDate(archiveDate),
                    null, 0, "archive", String.valueOf(archiveDate)));
        }
        // Filter query ("nationless", "residents>20", "chunks<10", "nation:Germany") — searches by property
        // rather than by name. Everything it needs is already parsed from the squaremap markers, so filtering
        // all 5,600 towns costs nothing extra.
        Filters filters = Filters.parse(query);
        if (filters != null) {
            if (activeFilters == null || !filters.equals(activeFilters)) setActiveFilters(filters);
            return filterTowns(towns, filters, townDetails);
        }
        if (activeFilters != null) setActiveFilters(null);
        publishFilterMatches(false, java.util.Set.of());

        if (needle.equals(cachedNeedle)
                && cachedTownCount == towns.size()
                && cachedTownDetailCount == townDetails.size()
                && cachedMarkerCount == players.size()
                && cachedApiPlayerCount == apiPlayers.size()
                && cachedPlayerDetailCount == playerDetails.size()
                && cachedPlayerHistoryCount == playerHistory.size()
                && cachedNationCount == apiNations.size()
                && cachedNationDetailCount == nationDetails.size()
                && cachedRuinVersion == net.townymap.api.RuinedTownTracker.version()) {
            return cachedResults;
        }

        Comparator<Result> byScore = Comparator
                .comparingInt(Result::score)
                .thenComparing(Result::label, String.CASE_INSENSITIVE_ORDER);
        Map<String, TownData> townIndex = new HashMap<>(Math.max(16, towns.size() * 2));
        for (TownData town : towns) {
            townIndex.put(town.name().toLowerCase(Locale.ROOT), town);
        }
        Map<String, PlayerMarker> markerIndex = new HashMap<>(Math.max(16, players.size() * 2));
        for (PlayerMarker player : players) {
            markerIndex.put(player.name().toLowerCase(Locale.ROOT), player);
        }
        Set<String> apiPlayerNames = new HashSet<>(Math.max(16, apiPlayers.size() * 2));
        for (EarthMcPlayerData player : apiPlayers) {
            apiPlayerNames.add(player.name().toLowerCase(Locale.ROOT));
        }
        Set<String> playerDetailNames = new HashSet<>(Math.max(16, playerDetails.size() * 2));
        for (EarthMcPlayerData player : playerDetails.values()) {
            playerDetailNames.add(player.name().toLowerCase(Locale.ROOT));
        }

        // ── Towns ────────────────────────────────────────────────────────────
        ArrayList<Result> townMatches = new ArrayList<>();
        for (TownData town : towns) {
            String lowerName = town.name().toLowerCase(Locale.ROOT);
            if (lowerName.contains(needle)) {
                townMatches.add(new Result("Town: " + town.name(),
                        MapJumpTarget.ofTown(town),
                        score(town.name(), needle), "town", town.name()));
            }
        }
        townMatches.sort(byScore);
        if (townMatches.size() > MAX_PER_TYPE) townMatches.subList(MAX_PER_TYPE, townMatches.size()).clear();

        // ── Ruins ────────────────────────────────────────────────────────────
        // Towns standing in ruin: gone from EarthMC's map, still drawn on ours (RuinedTownTracker). Read
        // from the tracker rather than passed in with `towns`, which is the live list and stays that way
        // -- the town card, history and property filters all assume a town has a living mayor. Their own
        // type, so choosing one jumps and flashes the outline instead of opening a live town's popup.
        int ruinVersion = net.townymap.api.RuinedTownTracker.version();
        ArrayList<Result> ruinMatches = new ArrayList<>();
        for (TownData ruin : ruinsOnMap()) {
            if (!ruin.name().toLowerCase(Locale.ROOT).contains(needle)) continue;
            ruinMatches.add(new Result(ruinLabel(ruin), MapJumpTarget.ofTown(ruin),
                    score(ruin.name(), needle), "ruin", ruin.name()));
        }
        ruinMatches.sort(byScore);
        if (ruinMatches.size() > MAX_PER_TYPE) ruinMatches.subList(MAX_PER_TYPE, ruinMatches.size()).clear();

        // ── Nations ──────────────────────────────────────────────────────────
        ArrayList<Result> nationMatches = new ArrayList<>();
        for (EarthMcNationData nation : apiNations) {
            String lowerName = nation.name().toLowerCase(Locale.ROOT);
            if (!lowerName.contains(needle)) continue;

            EarthMcNationData details = nationDetails.get(lowerName);
            String suffix = details == null ? "Checking" : capitalLabel(details);
            String allianceTag = TownyMapMod.allianceTagForNation(nation.name());
            if (!allianceTag.isEmpty()) suffix += " · " + allianceTag;
            nationMatches.add(new Result("Nation: " + nation.name() + " (" + suffix + ")",
                    nationTarget(nation.name(), details, townIndex),
                    score(nation.name(), needle), "nation", nation.name()));
        }
        nationMatches.sort(byScore);
        if (nationMatches.size() > MAX_PER_TYPE) nationMatches.subList(MAX_PER_TYPE, nationMatches.size()).clear();

        // ── Players ──────────────────────────────────────────────────────────
        ArrayList<Result> playerMatches = new ArrayList<>();
        for (EarthMcPlayerData player : apiPlayers) {
            String lowerName = player.name().toLowerCase(Locale.ROOT);
            if (!lowerName.contains(needle)) continue;

            PlayerMarker marker = markerIndex.get(lowerName);
            EarthMcPlayerData details = playerDetails.get(lowerName);
            String status = playerStatus(details, marker);
            PlayerHistoryEntry history = playerHistory.get(lowerName);
            MapJumpTarget target = playerTarget(player.name(), marker, details, history, townIndex);
            playerMatches.add(new Result("Player: " + player.name() + " (" + status + ")",
                    target, score(player.name(), needle), "player", player.name()));
        }
        for (PlayerMarker player : players) {
            String lowerName = player.name().toLowerCase(Locale.ROOT);
            if (lowerName.contains(needle)
                    && !apiPlayerNames.contains(lowerName)) {
                playerMatches.add(new Result("Player: " + player.name() + " (Online)",
                        MapJumpTarget.ofPoint(player.name(), player.x(), player.z(), PLAYER_FRAME_BLOCKS),
                        score(player.name(), needle), "player", player.name()));
            }
        }
        for (EarthMcPlayerData player : playerDetails.values()) {
            String lowerName = player.name().toLowerCase(Locale.ROOT);
            if (!lowerName.contains(needle)) continue;
            if (apiPlayerNames.contains(lowerName)) continue;
            if (markerIndex.containsKey(lowerName)) continue;
            PlayerMarker marker = markerIndex.get(lowerName);
            PlayerHistoryEntry history = playerHistory.get(lowerName);
            playerMatches.add(new Result("Player: " + player.name() + " (" + playerStatus(player, marker) + ")",
                    playerTarget(player.name(), marker, player, history, townIndex),
                    score(player.name(), needle), "player", player.name()));
        }
        for (PlayerHistoryEntry history : playerHistory.values()) {
            String lowerName = history.name().toLowerCase(Locale.ROOT);
            if (!lowerName.contains(needle)) continue;
            if (apiPlayerNames.contains(lowerName)) continue;
            if (markerIndex.containsKey(lowerName)) continue;
            if (playerDetailNames.contains(lowerName)) continue;
            playerMatches.add(new Result("Player: " + history.name() + " (Last seen)",
                    MapJumpTarget.ofPoint(history.name(), history.x(), history.z(), PLAYER_FRAME_BLOCKS),
                    score(history.name(), needle), "player", history.name()));
        }
        String exact = exactPlayerQuery();
        String exactKey = exact.toLowerCase(Locale.ROOT);
        if (!exact.isBlank()
                && playerMatches.stream().noneMatch(r -> r.name().equalsIgnoreCase(exact))
                && !apiPlayerNames.contains(exactKey)
                && !markerIndex.containsKey(exactKey)) {
            playerMatches.add(new Result("Player: " + exact + " (Checking)",
                    null, score(exact, needle), "player", exact));
        }
        playerMatches.sort(byScore);
        if (playerMatches.size() > MAX_PER_TYPE) playerMatches.subList(MAX_PER_TYPE, playerMatches.size()).clear();

        // ── Combine: interleave by rank so each type gets fair representation ─
        ArrayList<Result> combined = new ArrayList<>(townMatches.size() + ruinMatches.size()
                + nationMatches.size() + playerMatches.size());
        int ti = 0, ri = 0, ni = 0, pi = 0;
        while (combined.size() < MAX_RESULTS) {
            boolean added = false;
            if (ti < townMatches.size())   { combined.add(townMatches.get(ti++));   added = true; }
            if (combined.size() < MAX_RESULTS && ri < ruinMatches.size())    { combined.add(ruinMatches.get(ri++));    added = true; }
            if (combined.size() < MAX_RESULTS && ni < nationMatches.size())  { combined.add(nationMatches.get(ni++));  added = true; }
            if (combined.size() < MAX_RESULTS && pi < playerMatches.size())  { combined.add(playerMatches.get(pi++));  added = true; }
            if (!added) break;
        }
        List<Result> result = List.copyOf(combined);
        cachedNeedle = needle;
        cachedTownCount = towns.size();
        cachedTownDetailCount = townDetails.size();
        cachedMarkerCount = players.size();
        cachedApiPlayerCount = apiPlayers.size();
        cachedPlayerDetailCount = playerDetails.size();
        cachedPlayerHistoryCount = playerHistory.size();
        cachedNationCount = apiNations.size();
        cachedNationDetailCount = nationDetails.size();
        cachedRuinVersion = ruinVersion;
        cachedResults = result;
        return result;
    }

    /** The ruins the map is drawing. None inside an archive: they are what is falling now, not on its date. */
    private static List<TownData> ruinsOnMap() {
        return TownyMapMod.isArchiveMode() ? List.of()
                : net.townymap.api.RuinedTownTracker.ruinedFor(TownyMapMod.activeWorldKey());
    }

    /** "Ruin: Mochizuki (fell 14h ago)" -- how long ago is what tells you whether it is still claimable. */
    private static String ruinLabel(TownData ruin) {
        String fell = net.townymap.api.RuinedTownTracker.fellAgo(ruin.key());
        return fell.isEmpty() ? "Ruin: " + ruin.name() : "Ruin: " + ruin.name() + " (" + fell + ")";
    }

    /** Public so external data loads (e.g. the alliance roster) can force the result labels to rebuild. */
    public static void invalidateResults() {
        cachedNeedle = null;
        cachedResults = List.of();
    }

    private static int score(String name, String needle) {
        if (needle.isEmpty()) return 0;
        String lower = name.toLowerCase(Locale.ROOT);
        if (lower.equals(needle)) return 0;
        if (lower.startsWith(needle)) return 1;
        return 2 + lower.indexOf(needle);
    }

    private static PlayerMarker visibleMarker(String name, List<PlayerMarker> players) {
        for (PlayerMarker marker : players) {
            if (marker.name().equalsIgnoreCase(name)) return marker;
        }
        return null;
    }

    private static String playerStatus(EarthMcPlayerData details, PlayerMarker marker) {
        if (marker != null) return "Online";
        if (details == null) return "Checking";
        if (details.online()) return "Hidden";
        return "Offline";
    }

    private static MapJumpTarget playerTarget(String name, PlayerMarker marker,
                                              EarthMcPlayerData details, PlayerHistoryEntry history,
                                              Map<String, TownData> townIndex) {
        // A live position is where they ARE; frame it tightly rather than framing their home town.
        if (marker != null) return MapJumpTarget.ofPoint(name, marker.x(), marker.z(), PLAYER_FRAME_BLOCKS);
        if (history != null) return MapJumpTarget.ofPoint(name, history.x(), history.z(), PLAYER_FRAME_BLOCKS);
        // Offline and unseen: their town is the only place worth going, so frame and flash that instead.
        if (details != null && !details.townName().isBlank()) {
            TownData town = townIndex.get(details.townName().toLowerCase(Locale.ROOT));
            if (town != null) {
                return MapJumpTarget.ofTown(name, town);
            }
        }
        return null;
    }

    private static MapJumpTarget nationTarget(String name, EarthMcNationData details, Map<String, TownData> townIndex) {
        TownData capital = details != null && !details.capitalName().isBlank()
                ? townIndex.get(details.capitalName().toLowerCase(Locale.ROOT))
                : null;
        return nationTarget(name, details, capital);
    }

    /**
     * Where a nation jump goes: its capital, framed and flashed exactly as if you had searched that town.
     *
     * <p>It used to frame the whole nation when it fitted and flash every member claim. On EarthMC that
     * almost never applies -- Japan is 182 towns across 13,584 blocks, and a nation's extent is usually
     * set by scattered outposts rather than by anything you would want in view -- so the common case was
     * a size test that always failed, plus a scan of every town on the map to answer it. The capital is
     * the one place a nation jump can reliably mean.
     */
    private static MapJumpTarget nationTarget(String name, EarthMcNationData details, TownData capital) {
        if (capital != null) return MapJumpTarget.ofTown(name, capital);
        // Only on Earth: the API spawn is an Earth coordinate, so jumping to it while viewing the Moon
        // would land somewhere unrelated rather than at the nation's outpost.
        if (details != null && details.hasSpawn() && TownyMapMod.viewingEarth()) {
            return new MapJumpTarget(name, details.spawnX(), details.spawnZ());
        }
        return null;
    }

    private static String capitalLabel(EarthMcNationData details) {
        if (details == null || details.capitalName().isBlank()) return "No capital";
        return "Capital: " + details.capitalName();
    }

    /** Parses a dd/mm/yyyy date (lenient) to yyyymmdd, or 0 if invalid / before MIN_DATE. Public so the
     *  settings screen can offer the same entry point. */
    public static int parseArchiveDate(String s) {
        // Lenient dd/mm/yyyy: no leading zero needed (17/4/2026); the separator may be / . , - OR a space
        // (17 4 2026); and the year may be 2 or 4 digits (17 4 26 → 2026).
        String sep = "(?:\\s*[/.,-]\\s*|\\s+)";
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("^\\s*(\\d{1,2})" + sep + "(\\d{1,2})" + sep + "(\\d{4}|\\d{2})\\s*$").matcher(s);
        if (!m.matches()) return 0;
        int d = Integer.parseInt(m.group(1)), mo = Integer.parseInt(m.group(2)), y = Integer.parseInt(m.group(3));
        if (y < 100) y += 2000;   // two-digit year → 20xx
        if (mo < 1 || mo > 12 || d < 1 || d > java.time.YearMonth.of(y, mo).lengthOfMonth()) return 0;
        int yyyymmdd = y * 10000 + mo * 100 + d;
        // Per world: the Moon launched on 2026-08-30, so Terra Nostra's floor would accept dates it has
        // no captures for and send the user to an empty snapshot.
        int floor = net.townymap.api.ArchiveClient.minDateFor(net.townymap.TownyMapMod.activeWorldKey());
        return yyyymmdd >= floor ? yyyymmdd : 0;
    }

    /** Empties the bar and shows the map as it was on a date. */
    private static void openArchive(int yyyymmdd) {
        clearSelection();
        query = "";
        clearFilterHighlight();
        caret = 0;
        selAnchor = -1;
        invalidateResults();
        TownyMapMod.openArchive(yyyymmdd);
    }

    private static void select(Result result) {
        pendingRecent = null;   // this is the newer choice
        if ("archive".equals(result.type())) {
            openArchive(Integer.parseInt(result.name()));   // which remembers the date itself
            return;
        }
        // Whatever you picked joins the history under the bar. Deliberately here and not in openSearch(),
        // which info-panel links and the favourites dropdown also route through: those are browsing, not
        // searching.
        TownyMapMod.rememberSearch(result.type(), result.name());
        if ("ruin".equals(result.type())) {
            // The jump and the flash ARE the answer: the caller frames the outline from result.target().
            clearSelection();
            TownInfoOverlay.dismiss();
            return;
        }
        if ("town".equals(result.type())) {
            // Towns use the same rich popup as right-clicking the map (Route button + full details),
            // so the search bar and the map share one town GUI instead of a separate inline panel.
            clearSelection();
            TownyMapMod.openTownPopupFromSearch(result.name());
            return;
        }
        selectedType = result.type();
        selectedName = result.name();
        if ("nation".equals(result.type()) && PlanningOverlay.isActive()) {
            PlanningOverlay.setNation(result.name());   // the prompt clears once a nation is picked
        }
        TownInfoOverlay.dismiss();
    }

    private static void clearSelection() {
        // The join-range zone belongs to the panel that switched it on, so it goes when that panel does:
        // dismissing the panel, opening the right-click popup, selecting something else, or reopening the
        // map (reset() routes through here) all leave the map clean instead of stranding a zone on screen.
        rangeNation = null;
        selectedType = "";
        selectedName = "";
        infoDiscordVisible = false;
        infoExpandVisible = false;
        infoDiscordUrl = "";
        infoLinks.clear();
    }

    /** Fully clears the search bar — query, focus, and any selected info panel. Called when the world
     *  map is reopened or panned, so a stale search/selection doesn't linger. */
    public static void reset() {
        unfocus();   // first: it saves the filter, which the next lines take off the map
        query = "";
        clearFilterHighlight();
        selected = 0;
        caret = 0;
        selAnchor = -1;
        textDragging = false;
        favoritesOpen = false;
        cachedNeedle = null;
        resetStack();
        clearSelection();
    }

    /** A newly opened map starts with a clean bar, and forgets a row still waiting for its archive. */
    public static void onMapOpened() {
        pendingRecent = null;
        pendingJump = null;
        reset();
    }

    /**
     * Hides the search result info panel.  Called when the right-click town popup
     * (TownInfoOverlay) opens, so the two info panels are never shown at once.
     */
    public static void dismissSelection() {
        clearSelection();
    }

    /**
     * Switches the info panel to a name clicked inside it (Mayor/King → that
     * player, Nation/Capital → that nation/town), mirroring a search-bar lookup:
     * the query is updated so detail fetching kicks in, and the panel re-renders
     * for the clicked entity.  The camera is left where it is.
     */
    private static void activateLink(InfoLink link) {
        // A bloc has no search entry of its own — go straight to its expanded panel.
        if ("alliance".equals(link.type())) {
            TownyMapMod.openDetail(DetailScreen.Kind.ALLIANCE, link.name(), null);
            return;
        }
        openSearch(link.type(), link.name());
    }

    /**
     * Opens the search info panel for a given entity, as if it had been typed and
     * selected in the search bar.  Used by the in-panel name links and by the
     * right-click town popup's clickable names.
     */
    public static void openSearch(String type, String name) {
        if (name == null || name.isBlank()) return;
        pendingRecent = null;
        unfocus();
        query = name;
        selected = 0;
        caret = query.length();
        selAnchor = -1;
        textDragging = false;
        invalidateResults();
        if ("town".equals(type)) {
            // Town links resolve to the shared rich popup, matching a search selection / right-click.
            clearSelection();
            TownyMapMod.openTownPopupFromSearch(name);
            return;
        }
        selectedType = type;
        selectedName = name;
        infoLinks.clear();
    }

    /** A smooth 1px ring, drawn as short rotated quads so it reads as a circle rather than a stair-stepped box. */
    private static void drawRing(DrawContext ctx, double cx, double cy, double r, int color) {
        if (r < 1.0) return;
        int segments = Math.max(16, Math.min(64, (int) Math.round(r * 6)));
        org.joml.Matrix3x2fStack m = ctx.getMatrices();
        double px = cx + r, py = cy;
        for (int i = 1; i <= segments; i++) {
            double a = Math.PI * 2 * i / segments;
            double nx = cx + Math.cos(a) * r, ny = cy + Math.sin(a) * r;
            double dx = nx - px, dy = ny - py;
            double len = Math.hypot(dx, dy);
            if (len >= 0.01) {
                m.pushMatrix();
                try {
                    m.translate((float) px, (float) py);
                    m.rotate((float) Math.atan2(dy, dx));
                    m.scale((float) len, 1f);
                    ctx.fill(0, 0, 1, 1, color);
                } finally {
                    m.popMatrix();
                }
            }
            px = nx; py = ny;
        }
    }

    private static void renderSelectedInfo(DrawContext ctx, TextRenderer tr, int sw, int sh,
                                           List<TownData> towns, List<PlayerMarker> players,
                                           Map<String, TownPopupData> townDetails,
                                           Map<String, EarthMcPlayerData> playerDetails,
                                           Map<String, PlayerHistoryEntry> playerHistory,
                                           Map<String, EarthMcNationData> nationDetails) {
        infoDiscordVisible = false;
        infoExpandVisible = false;
        infoDiscordUrl = "";
        infoLinks.clear();
        if (selectedName.isBlank()) return;
        List<InfoRow> lines = selectedInfo(towns, players, townDetails, playerDetails,
                playerHistory, nationDetails);
        if (lines.isEmpty()) return;
        String discordUrl = selectedDiscordUrl(townDetails, nationDetails);
        boolean showDiscordButton = !discordUrl.isBlank();
        // Every entity the search panel can show has a full panel behind it, so Expand is always offered.
        boolean showExpand = !selectedType.isBlank();
        if (lines.size() > MAX_INFO_LINES) {
            lines = new ArrayList<>(lines.subList(0, MAX_INFO_LINES));
        }

        int maxW = 0;
        for (InfoRow row : lines) maxW = Math.max(maxW, rowWidth(tr, row));
        int boxW = Math.min(Math.max(WIDTH, maxW + 16), Math.max(WIDTH, sw - 24));
        int buttonRowHeight = (showDiscordButton || showExpand) ? ROW_HEIGHT + 7 : 0;
        int boxH = lines.size() * 12 + 14 + buttonRowHeight;
        int x = Math.max(8, sw - boxW - 12);
        int y = Math.max(36, Math.min(sh - boxH - 36, sh / 2 - boxH / 2));
        // Scale around the panel's RIGHT-MIDDLE so it stays pinned to the right edge and vertically centred.
        infoAnchorX = x + boxW; infoAnchorY = y + boxH / 2;
        boolean scaled = UiScale.active();
        if (scaled) UiScale.push(ctx, infoAnchorX, infoAnchorY);

        ctx.fill(x - 1, y - 1, x + boxW + 1, y + boxH + 1, BORDER);
        ctx.fill(x, y, x + boxW, y + boxH, BG);
        if ("player".equals(selectedType)) {   // player head in the top-right corner
            int hs = 16;
            net.townymap.render.PlayerHeadRenderer.drawMenuHead(ctx, selectedName, x + boxW - 5 - hs / 2, y + 5 + hs / 2, hs);
        }

        int mx = scaled ? (int) Math.round(UiScale.unscale(scaledMouseX(), infoAnchorX)) : scaledMouseX();
        int my = scaled ? (int) Math.round(UiScale.unscale(scaledMouseY(), infoAnchorY)) : scaledMouseY();

        // Star (favourite). Worked out before the range ring so the ring's hover label knows to clear it.
        // On players it sits left of the head rather than over it.
        pendingTipText = null;
        infoStarVisible = false;
        int starD = 13;
        if ("nation".equals(selectedType) || "player".equals(selectedType)) {
            infoStarVisible = true;
            infoStarW = starD;
            infoStarH = starD;
            infoStarY = y + 5;
            boolean nationRing = "nation".equals(selectedType)
                    && TownyMapMod.getConfig().nationRangeEnabled;
            if (nationRing) {
                infoStarX = x + boxW - 6 - 13 - 4 - starD;      // left of the range ring
            } else if ("player".equals(selectedType)) {
                infoStarX = x + boxW - 5 - 16 - 4 - starD;      // left of the 16px head
            } else {
                infoStarX = x + boxW - 6 - starD;
            }
        }

        // Join-range toggle: a small ring in the top-right of a nation's panel. Labels itself on hover so the
        // icon doesn't need explaining, and stays lit while its zone is on the map.
        infoRangeVisible = false;
        if ("nation".equals(selectedType) && TownyMapMod.getConfig().nationRangeEnabled) {
            int d = 13;
            infoRangeX = x + boxW - 6 - d;
            infoRangeY = y + 5;
            infoRangeW = d;
            infoRangeH = d;
            infoRangeVisible = true;
            boolean on = selectedName.equalsIgnoreCase(rangeNation == null ? "" : rangeNation);
            boolean hov = inside(mx, my, infoRangeX, infoRangeY, d, d);
            int ring = on ? 0xFF6FD3A0 : hov ? 0xFFFFFFFF : 0xFF9AA0A8;
            drawRing(ctx, infoRangeX + d / 2.0, infoRangeY + d / 2.0, d / 2.0 - 1.0, ring);
            if (on) ctx.fill(infoRangeX + d / 2 - 1, infoRangeY + d / 2 - 1,
                             infoRangeX + d / 2 + 1, infoRangeY + d / 2 + 1, ring);
            if (hov) {   // left of the ring, so it never runs off the screen edge
                pendingTipText = "Nation Range";
                pendingTipX = (infoStarVisible ? infoStarX : infoRangeX) - 4;
                pendingTipY = infoRangeY + 3;
            }
        }
        // Star: nations and players can be favourited too, not just towns. Sits left of the range ring
        // when there is one, otherwise takes the top-right corner itself.
        if (infoStarVisible) {
            boolean on = TownyMapMod.isFavoriteEntity(selectedType, selectedName);
            boolean hov = inside(mx, my, infoStarX, infoStarY, starD, starD);
            int col = on ? 0xFFFFD24A : hov ? 0xFFFFFFFF : 0xFF9AA0A8;
            String star = on ? "\u2605" : "\u2606";
            int swid = tr.getWidth(star);
            ctx.drawText(tr, star, infoStarX + (starD - swid) / 2, infoStarY + 3, col, false);
            if (hov) {
                pendingTipText = on ? "Unfavourite" : "Favourite";
                pendingTipX = infoStarX - 4;
                pendingTipY = infoStarY + 3;
            }
        }

        int ty = y + 7;
        for (InfoRow row : lines) {
            if (row.hasLink()) {
                int prefixW = tr.getWidth(row.prefix());
                ctx.drawText(tr, row.prefix(), x + 7, ty, 0xFFFFFFFF, true);
                int nameX = x + 7 + prefixW;
                int nameW = tr.getWidth(row.name());
                boolean hovered = mx >= nameX && mx <= nameX + nameW && my >= ty - 1 && my <= ty + 9;
                ctx.drawText(tr, row.name(), nameX, ty, hovered ? LINK_HOVER_COLOR : LINK_COLOR, true);
                infoLinks.add(new InfoLink(nameX, ty - 1, nameW, 10, row.linkType(), row.name()));
            } else {
                ctx.drawText(tr, trimToWidth(tr, row.prefix(), boxW - 14), x + 7, ty, 0xFFFFFFFF, true);
            }
            ty += 12;
        }
        if (showDiscordButton || showExpand) {
            int btnY = y + boxH - ROW_HEIGHT - 7;
            int avail = boxW - 14;
            int gap = 5;
            int btnW = (showDiscordButton && showExpand)
                    ? Math.min(82, (avail - gap) / 2) : Math.min(82, avail);
            int bx = x + 7;
            if (showDiscordButton) {
                infoDiscordX = bx;
                infoDiscordY = btnY;
                infoDiscordW = btnW;
                infoDiscordH = ROW_HEIGHT;
                infoDiscordVisible = true;
                infoDiscordUrl = discordUrl;
                drawPanelButton(ctx, infoDiscordX, infoDiscordY, infoDiscordW, infoDiscordH, "Discord");
                bx += btnW + gap;
            }
            if (showExpand) {
                infoExpandX = bx;
                infoExpandY = btnY;
                infoExpandW = btnW;
                infoExpandH = ROW_HEIGHT;
                infoExpandVisible = true;
                drawPanelButton(ctx, infoExpandX, infoExpandY, infoExpandW, infoExpandH, "Expand");
            }
        }
        // Hover labels last, so nothing in the panel can paint over them.
        if (pendingTipText != null) {
            int lw = tr.getWidth(pendingTipText);
            int lx = pendingTipX - lw;
            int ly = pendingTipY;
            ctx.fill(lx - 3, ly - 3, lx + lw + 3, ly + 10, 0xF0101114);
            ctx.drawText(tr, pendingTipText, lx, ly, 0xFFFFFFFF, false);
        }
        if (scaled) UiScale.pop(ctx);
    }

    private static void drawPanelButton(DrawContext ctx, int bx, int by, int bw, int bh, String label) {
        if (DarkButtons.enabled()) {
            DarkButtons.draw(ctx, bx, by, bw, bh, label, true, 0xFFFFFFFF, scaledMouseX(), scaledMouseY());
        } else {
            ButtonWidget button = ButtonWidget.builder(coloredText(label, 0xFFFFFF), ignored -> {})
                    .dimensions(bx, by, bw, bh).build();
            button.render(ctx, scaledMouseX(), scaledMouseY(), 0.0F);
        }
    }

    private static String selectedDiscordUrl(Map<String, TownPopupData> townDetails,
                                             Map<String, EarthMcNationData> nationDetails) {
        String key = selectedName.toLowerCase(Locale.ROOT);
        if ("town".equals(selectedType)) {
            TownPopupData details = townDetails.get(key);
            return details == null ? "" : normalizeDiscordUrl(details.discord());
        }
        if ("nation".equals(selectedType)) {
            EarthMcNationData details = nationDetails.get(key);
            return details == null ? "" : normalizeDiscordUrl(details.discord());
        }
        return "";
    }

    private static List<InfoRow> selectedInfo(List<TownData> towns, List<PlayerMarker> players,
                                              Map<String, TownPopupData> townDetails,
                                              Map<String, EarthMcPlayerData> playerDetails,
                                              Map<String, PlayerHistoryEntry> playerHistory,
                                              Map<String, EarthMcNationData> nationDetails) {
        if ("town".equals(selectedType)) {
            for (TownData town : towns) {
                if (town.name().equalsIgnoreCase(selectedName)) {
                    TownPopupData details = townDetails.get(selectedName.toLowerCase(Locale.ROOT));
                    return townInfo(town, details, nationDetails);
                }
            }
            return List.of();
        }
        if ("nation".equals(selectedType)) {
            EarthMcNationData details = nationDetails.get(selectedName.toLowerCase(Locale.ROOT));
            ArrayList<InfoRow> lines = new ArrayList<>();
            lines.add(InfoRow.text("§f§lNation: " + selectedName));
            if (details == null) {
                // While a usable key means the real record is moments away, wait for it: filling the
                // card from the map first and swapping it a moment later makes the panel change shape
                // under the reader, which is more distracting than a brief "Checking...".
                if (TownyMapMod.apiKeyState().usable() && !TownyMapMod.nationLookupFailed(selectedName)) {
                    lines.add(InfoRow.text("§7Details: §fChecking..."));
                    return List.copyOf(lines);
                }
                // Otherwise this is the answer. Nations are not markers, but their towns are, and
                // every town's tooltip names its nation -- so the capital, the town count and the
                // totals across them are all on the map already.
                net.townymap.api.SquaremapApiClient api = TownyMapMod.getApiClient();
                net.townymap.api.SquaremapApiClient.MapNationFacts f =
                        api == null ? null : api.getNationFacts(selectedName);
                if (f == null || f.townCount() == 0) {
                    lines.add(InfoRow.text("§7Details: §fChecking..."));
                    return List.copyOf(lines);
                }
                if (!f.capital().isBlank()) lines.add(InfoRow.link("§7Capital: §f", f.capital(), "town"));
                if (!TownyMapMod.isArchiveMode()) {
                    for (String mega : TownyMapMod.meganationsForNation(selectedName)) {
                        lines.add(InfoRow.link("§7Meganation: §f", mega, "alliance"));
                    }
                    for (String alli : TownyMapMod.alliancesForNation(selectedName)) {
                        lines.add(InfoRow.link("§7Alliance: §f", alli, "alliance"));
                    }
                }
                lines.add(InfoRow.text("§7Towns: §f" + f.townCount()));
                lines.add(InfoRow.text("§7Residents: §f" + f.residentCount()));
                lines.add(InfoRow.text("§7Chunks: §f" + f.chunkCount()));
                lines.add(InfoRow.text(TownyMapMod.apiKeyState().usable()
                        ? "§8From map data - EarthMC has no record of this nation"
                        : "§8From map data - set an API key for king, founded and bonus"));
                return List.copyOf(lines);
            }
            boolean archive = TownyMapMod.isArchiveMode();
            if (!details.capitalName().isBlank()) lines.add(InfoRow.link("§7Capital: §f", details.capitalName(), "town"));
            if (!archive) {   // alliance/meganation membership is only known live, not for the archived date
                // One row per bloc, each a link straight into that bloc's own panel.
                for (String mega : TownyMapMod.meganationsForNation(selectedName)) {
                    lines.add(InfoRow.link("§7Meganation: §f", mega, "alliance"));
                }
                for (String alli : TownyMapMod.alliancesForNation(selectedName)) {
                    lines.add(InfoRow.link("§7Alliance: §f", alli, "alliance"));
                }
            }
            if (!details.kingName().isBlank()) lines.add(InfoRow.link("§7King: §f", details.kingName(), "player"));
            if (!details.founded().isBlank()) lines.add(InfoRow.text("§7Founded: §f" + details.founded()));
            if (details.townCount() > 0) lines.add(InfoRow.text("§7Towns: §f" + details.townCount()));
            if (details.residentCount() > 0) {
                String inactive = details.activeResidentCount() >= 0
                        && details.activeResidentCount() < details.residentCount()
                        ? " §8(" + (details.residentCount() - details.activeResidentCount()) + " Inactive)" : "";
                lines.add(InfoRow.text("§7Residents: §f" + details.residentCount() + inactive));
                // Nation bonus on its own row, with a projection of the next level drop when known.
                // EarthMC computes the bonus on ACTIVE residents (inactive members are still counted in
                // residentCount but don't earn bonus), so use its authoritative stats.nationBonus — the
                // local tier-of-total-residents is only a fallback when the API didn't send it. Omitted in
                // archive mode: it's a formula on the total, not a value the snapshot actually recorded.
                if (!archive) {
                    int bonusValue = details.nationBonus() >= 0
                            ? details.nationBonus() : nationBonus(details.residentCount());
                    String bonusLine = "§7Bonus: §f" + bonusValue;
                    NationBonusProjection proj = TownyMapMod.nationBonusProjection(selectedName);
                    if (proj != null && proj.daysUntilDrop() >= 0) {
                        // Cascade the countdown: days → hours (<24h) → minutes (<1h). Sub-day units come from
                        // the absolute instant, so they're already offset-correct vs the ~noon-Berlin purge.
                        String when;
                        if (proj.minutesUntilDrop() < 60) when = proj.minutesUntilDrop() + "m";
                        else if (proj.minutesUntilDrop() < 1440) when = proj.hoursUntilDrop() + "h";
                        else when = proj.daysUntilDrop() + "d";
                        bonusLine += " §8(→" + proj.nextBonus() + " in " + when + ", " + proj.dropDate() + ")";
                    }
                    lines.add(InfoRow.text(bonusLine));
                }
            }
            if (details.chunkCount() > 0) lines.add(InfoRow.text("§7Chunks: §f" + details.chunkCount()));
            if (!archive) lines.add(InfoRow.text("§7Gold: §f" + formatGold(details.balance())));
            if (details.outlawCount() > 0) lines.add(InfoRow.text("§7Outlaws: §f" + details.outlawCount()));
            if (details.enemyCount() > 0) lines.add(InfoRow.text("§7Enemies: §f" + details.enemyCount()));
            return List.copyOf(lines);
        }
        if (!"player".equals(selectedType)) return List.of();

        // Archive mode: a player is only what the snapshot reveals — their town, its nation, and their rank.
        // Nothing live (status, last seen, gold, last online…) is shown.
        if (TownyMapMod.isArchiveMode()) {
            ArrayList<InfoRow> lines = new ArrayList<>();
            lines.add(InfoRow.text("§f§lPlayer: " + selectedName));
            TownyMapMod.ArchivePlayerInfo info = TownyMapMod.archivePlayerInfo(selectedName);
            if (info == null) {
                lines.add(InfoRow.text("§7Not in this snapshot"));
            } else {
                lines.add(InfoRow.link("§7Town: §f", info.town(), "town"));
                if (!info.nation().isBlank()) lines.add(InfoRow.link("§7Nation: §f", info.nation(), "nation"));
                lines.add(InfoRow.text("§7Rank: §f" + info.role()));
            }
            return List.copyOf(lines);
        }

        PlayerMarker marker = visibleMarker(selectedName, players);
        EarthMcPlayerData details = playerDetails.get(selectedName.toLowerCase(Locale.ROOT));
        PlayerHistoryEntry history = playerHistory.get(selectedName.toLowerCase(Locale.ROOT));
        String status = playerStatus(details, marker);

        ArrayList<InfoRow> lines = new ArrayList<>();
        lines.add(InfoRow.text("§f§lPlayer: " + selectedName));
        lines.add(InfoRow.text("§7Status: §f" + status));
        if (marker != null) lines.add(InfoRow.text("§7Location: §f" + marker.x() + ", " + marker.z()));
        else if (history != null) {
            lines.add(InfoRow.text("§7Last seen: §f" + history.x() + ", " + history.z()));
            lines.add(InfoRow.text("§7On map: §f" + dateWithAgo(history.lastSeenMs())));
        }
        if (details == null) {
            // Same reasoning as the nation card: with a usable key and no failure recorded yet, the
            // record is still coming, so wait rather than drawing a roster card that is about to be
            // replaced.
            if (TownyMapMod.apiKeyState().usable() && !TownyMapMod.playerLookupFailed(selectedName)) {
                lines.add(InfoRow.text("§7Details: §fChecking..."));
                return List.copyOf(lines);
            }
            // The EarthMC API has an opt-out, and for those players the lookup never returns -- the card
            // used to sit on "Checking..." forever. Town rosters in markers.json are TOWN data with no
            // opt-out, so fall back to those: it gives the town, and the nation through it. Labelled as
            // map data, because someone who opted out deserves to see where this came from.
            String rosterTown = null;
            net.townymap.api.SquaremapApiClient api = TownyMapMod.getApiClient();
            if (api != null) rosterTown = api.townOfResident(selectedName);
            if (rosterTown != null) {
                lines.add(InfoRow.link("§7Town: §f", rosterTown, "town"));
                String rosterKey = rosterTown.toLowerCase(Locale.ROOT);
                String rosterNation = api.getTownNation(rosterKey);
                if (rosterNation != null && !rosterNation.isBlank()) {
                    // Same shape as the API-backed card above: the capital is said in the label, so the
                    // value stays the nation's own name and the link still resolves to it.
                    String label = api.isTownCapital(rosterKey) ? "§7Capital of: §f" : "§7Nation: §f";
                    lines.add(InfoRow.link(label, rosterNation, "nation"));
                }
                // Reached only when the lookup has already failed, or there is no key to make it
                // with, so this is the card's final state and the note cannot flash up and vanish.
                lines.add(InfoRow.text("§8From map data (not on the API)"));
            } else {
                // Still say something terminal. An endless "Checking..." reads as broken.
                lines.add(InfoRow.text("§7Details: §fNot available"));
            }
            return List.copyOf(lines);
        }
        if (!details.townName().isBlank()) lines.add(InfoRow.link("§7Town: §f", details.townName(), "town"));
        if (!details.nationName().isBlank()) lines.add(InfoRow.link("§7Nation: §f", details.nationName(), "nation"));
        if (details.king()) {
            lines.add(InfoRow.text("§7Role: §fKing"));
        } else if (details.mayor()) {
            lines.add(InfoRow.text("§7Role: §fMayor"));
        }
        lines.add(InfoRow.text("§7Gold: §f" + formatGold(details.balance())));
        if (!details.registered().isBlank()) lines.add(InfoRow.text("§7Registered: §f" + details.registered()));
        // Always say something about presence. This used to be skipped entirely for a player visible on the
        // map, so the one case where the answer is simply "right now" showed nothing at all.
        if (marker != null || details.online()) {
            lines.add(InfoRow.text("§7Online: §anow"));
        } else if (details.lastOnlineMs() > 0) {
            lines.add(InfoRow.text("§7Last online: §f" + ageLabel(details.lastOnlineMs())
                    + " §7(" + details.lastOnline() + ")"));
        } else if (!details.lastOnline().isBlank()) {
            lines.add(InfoRow.text("§7Last online: §f" + details.lastOnline()));
        }
        return List.copyOf(lines);
    }

    private static boolean isNationCapital(String townName, String nationName,
                                           Map<String, EarthMcNationData> nationDetails) {
        if (nationName == null || nationName.isBlank() || nationDetails == null) return false;
        EarthMcNationData nation = nationDetails.get(nationName.toLowerCase(Locale.ROOT));
        return nation != null && nation.capitalName() != null
                && nation.capitalName().equalsIgnoreCase(townName);
    }

    private static List<InfoRow> townInfo(TownData town, TownPopupData details,
                                          Map<String, EarthMcNationData> nationDetails) {
        ArrayList<InfoRow> lines = new ArrayList<>();
        lines.add(InfoRow.text("§f§lTown: " + town.name()));
        if (details == null) {
            lines.add(InfoRow.text("§7Chunks: §f" + town.approximateChunks()));
            lines.add(InfoRow.text("§7Details: §fChecking..."));
            return List.copyOf(lines);
        }
        if (!details.nationName().isBlank()) {
            boolean capital = isNationCapital(town.name(), details.nationName(), nationDetails);
            String label = capital ? "§7Capital of: §f" : "§7Nation: §f";
            lines.add(InfoRow.link(label, details.nationName(), "nation"));
        }
        if (!details.mayor().isBlank()) lines.add(InfoRow.link("§7Mayor: §f", details.mayor(), "player"));
        boolean overLimit = details.isOverClaimed()
                || (details.maxChunks() > 0 && details.numChunks() > details.maxChunks());
        String sizeColor = overLimit ? "§c" : "§f";
        String maxStr = details.maxChunks() > 0 ? " / " + details.maxChunks() : "";
        if (!TownyMapMod.viewingEarth()) {
            // maxTownBlocks is a town-wide allowance shared with the Earth claim, so pairing it with
            // an outpost-only count would read as a limit that is nowhere near being reached.
            lines.add(InfoRow.text("§7Outpost: §f" + town.approximateChunks() + " chunks"));
            lines.add(InfoRow.text("§8Town total: " + details.numChunks() + maxStr));
        } else {
            lines.add(InfoRow.text("§7Chunks: " + sizeColor + details.numChunks() + maxStr));
        }
        if (!details.founded().isBlank()) lines.add(InfoRow.text("§7Founded: §f" + details.founded()));
        // Active count first, inactive remainder in the bracket -- the same shape as the town card in
        // TownInfoOverlay, and the same way EarthMC's own map states it.
        if (details.activeResidentCount() >= 0 && details.activeResidentCount() <= details.residentCount()) {
            int townInactive = details.residentCount() - details.activeResidentCount();
            lines.add(InfoRow.text("§7Residents: §f" + details.activeResidentCount()
                    + (townInactive > 0 ? " §8(Inactive: " + townInactive + ")" : "")));
        } else {
            lines.add(InfoRow.text("§7Residents: §f" + details.residentCount() + " §8(total)"));
        }
        lines.add(InfoRow.text("§7Gold: §f" + formatGold(details.balance())));
        lines.add(InfoRow.text("§7Open: §f" + yesNo(details.isOpen())));
        lines.add(InfoRow.text("§7Public: §f" + yesNo(details.isPublic())));
        return List.copyOf(lines);
    }

    /** "MMM d, yyyy (5h ago)" — absolute date plus relative age for a timestamp. */
    private static String dateWithAgo(long timestampMs) {
        if (timestampMs <= 0) return "Unknown";
        String date = Instant.ofEpochMilli(timestampMs).atZone(ZoneOffset.UTC).toLocalDate().format(DATE_FMT);
        return date + " §7(" + ageLabel(timestampMs) + ")";
    }

    private static int rowWidth(TextRenderer tr, InfoRow row) {
        int w = tr.getWidth(row.prefix());
        if (row.hasLink()) w += tr.getWidth(row.name());
        return w;
    }

    private static String yesNo(boolean value) {
        return value ? "Yes" : "No";
    }

    private static String formatGold(double gold) {
        return Long.toString(Math.round(gold));
    }

    private static String normalizeDiscordUrl(String discord) {
        return DiscordUrl.normalize(discord);
    }

    private static int nationBonus(int residents) {
        if (residents >= 200) return 100;
        if (residents >= 120) return 80;
        if (residents >= 80) return 60;
        if (residents >= 60) return 50;
        if (residents >= 40) return 30;
        if (residents >= 20) return 10;
        return 0;
    }

    private static int possibleTownChunks(TownPopupData town, Map<String, EarthMcNationData> nationDetails) {
        int residentChunks = Math.max(0, town.residentCount()) * 12;
        if (town.nationName().isBlank()) return residentChunks;
        EarthMcNationData nation = nationDetails.get(town.nationName().toLowerCase(Locale.ROOT));
        return nation == null ? residentChunks : residentChunks + nationBonus(nation.residentCount());
    }

    private static String ageLabel(long timestampMs) {
        long seconds = Math.max(0, (System.currentTimeMillis() - timestampMs) / 1000);
        if (seconds < 60) return seconds + "s ago";
        long minutes = seconds / 60;
        if (minutes < 60) return minutes + "m ago";
        long hours = minutes / 60;
        if (hours < 48) return hours + "h ago";
        return (hours / 24) + "d ago";
    }

    private static void renderFavorites(DrawContext ctx, TextRenderer tr, int x, int y, int sw,
                                        List<TownData> towns, List<String> favoriteTowns) {
        String label = "Favorites";
        if (DarkButtons.enabled()) {
            DarkButtons.draw(ctx, x, y, FAVORITES_WIDTH, ROW_HEIGHT, label, true, 0xFFFFFFFF,
                    scaledMouseX(), scaledMouseY());
        } else {
            ButtonWidget button = ButtonWidget.builder(coloredText(label, 0xFFFFFF), ignored -> {})
                    .dimensions(x, y, FAVORITES_WIDTH, ROW_HEIGHT)
                    .build();
            button.render(ctx, scaledMouseX(), scaledMouseY(), 0.0F);
        }
        if (!favoritesOpen) return;

        List<FavEntry> favorites = favoriteEntries(towns, favoriteTowns);
        int rows = Math.min(MAX_RESULTS, favorites.size());
        for (int i = 0; i < rows; i++) {
            FavEntry fav = favorites.get(i);
            int ty = resultRowY(y, i);
            ctx.fill(x - 1, ty - 1, x + FAVORITES_WIDTH + 1, ty + ROW_HEIGHT + 1, BORDER);
            ctx.fill(x, ty, x + FAVORITES_WIDTH, ty + ROW_HEIGHT, BG);
            // A one-letter tag keeps the narrow row readable when the three kinds share a name.
            int tag = switch (fav.type()) {
                case "nation" -> 0xFF7FB2FF;
                case "player" -> 0xFFFFD24A;
                default -> 0xFF9AA0A8;
            };
            String letter = fav.type().substring(0, 1).toUpperCase(Locale.ROOT);
            ctx.drawText(tr, letter, x + 5, ty + 5, tag, true);
            ctx.drawText(tr, trimToWidth(tr, fav.name(), FAVORITES_WIDTH - 22), x + 14, ty + 5, 0xFFFFFFFF, true);
        }
        if (favorites.isEmpty()) {
            int rowY = resultRowY(y, 0);
            ctx.fill(x - 1, rowY - 1, x + FAVORITES_WIDTH + 1, rowY + ROW_HEIGHT + 1, BORDER);
            ctx.fill(x, rowY, x + FAVORITES_WIDTH, rowY + ROW_HEIGHT, BG);
            ctx.drawText(tr, trimToWidth(tr, "No favorites", FAVORITES_WIDTH - 14), x + 7, rowY + 5, 0xFFAAAAAA, true);
        }
    }

    private static ClickResult favoriteClick(double mouseX, double mouseY, int x, int y,
                                             List<TownData> towns, List<String> favoriteTowns) {
        if (inside(mouseX, mouseY, x, y, FAVORITES_WIDTH, ROW_HEIGHT)) {
            favoritesOpen = !favoritesOpen;
            unfocus();
            return ClickResult.consumedResult();
        }

        if (favoritesOpen) {
            List<FavEntry> favorites = favoriteEntries(towns, favoriteTowns);
            int rows = Math.min(MAX_RESULTS, favorites.size());
            for (int i = 0; i < rows; i++) {
                int ty = resultRowY(y, i);
                if (inside(mouseX, mouseY, x, ty, FAVORITES_WIDTH, ROW_HEIGHT)) {
                    FavEntry fav = favorites.get(i);
                    favoritesOpen = false;
                    unfocus();
                    if (fav.town() != null) return ClickResult.jump(fav.town());
                    // Nations go to their capital, players to where they are — a favourite should take you
                    // somewhere, the same way a favourite town does.
                    MapJumpTarget target = favoriteTarget(fav, towns);
                    if (target != null) {
                        openSearch(fav.type(), fav.name());   // also show the panel for what we jumped to
                        return ClickResult.jump(target);
                    }
                    openSearch(fav.type(), fav.name());
                    return ClickResult.consumedResult();
                }
            }
        }
        return ClickResult.none();
    }

    /** One row of the favourites dropdown. Towns jump straight to their claim; the other kinds open a panel. */
    private record FavEntry(String type, String name, TownData town) {}

    /**
     * Where a favourited nation or player lives on the map: a nation's capital, a player's current position.
     * Falls back to their last-seen spot, so a player who has just gone offline (or hidden) still leads
     * somewhere rather than doing nothing.
     */
    private static MapJumpTarget favoriteTarget(FavEntry fav, List<TownData> towns) {
        if ("nation".equals(fav.type())) {
            EarthMcNationData nd = TownyMapMod.nationDetails(fav.name());
            TownData capital = nd != null && !nd.capitalName().isBlank()
                    ? townByName(towns, nd.capitalName())
                    : null;
            return nationTarget(fav.name(), nd, capital);
        }
        if ("player".equals(fav.type())) {
            if (!TownyMapMod.isArchiveMode()) return TownyMapMod.playerJumpTarget(fav.name());
            // A snapshot holds no positions, only which town each player lived in on that date.
            TownyMapMod.ArchivePlayerInfo info = TownyMapMod.archivePlayerInfo(fav.name());
            TownData home = info == null ? null : townByName(towns, info.town());
            return home == null ? null : MapJumpTarget.ofTown(fav.name(), home);
        }
        return null;
    }

    /** Towns, then nations, then players — each alphabetical, so the list is stable as it grows. */
    private static List<FavEntry> favoriteEntries(List<TownData> towns, List<String> favoriteNames) {
        List<FavEntry> out = new ArrayList<>();
        for (TownData t : favoriteTowns(towns, favoriteNames)) out.add(new FavEntry("town", t.name(), t));
        List<String> nations = new ArrayList<>(TownyMapMod.favoriteNations());
        nations.sort(String.CASE_INSENSITIVE_ORDER);
        for (String n : nations) out.add(new FavEntry("nation", n, null));
        List<String> players = new ArrayList<>(TownyMapMod.favoritePlayers());
        players.sort(String.CASE_INSENSITIVE_ORDER);
        for (String pl : players) out.add(new FavEntry("player", pl, null));
        return out;
    }

    private static List<TownData> favoriteTowns(List<TownData> towns, List<String> favoriteNames) {
        ArrayList<TownData> favorites = new ArrayList<>();
        for (String name : favoriteNames) {
            TownData town = townByName(towns, name);
            if (town != null) favorites.add(town);
        }
        favorites.sort(Comparator.comparing(TownData::name, String.CASE_INSENSITIVE_ORDER));
        return List.copyOf(favorites);
    }

    private static TownData townByName(List<TownData> towns, String name) {
        for (TownData town : towns) {
            if (town.name().equalsIgnoreCase(name)) return town;
        }
        return null;
    }

    private static String trimToWidth(TextRenderer tr, String text, int width) {
        if (tr.getWidth(text) <= width) return text;
        String ellipsis = "...";
        int max = Math.max(1, width - tr.getWidth(ellipsis));
        return tr.trimToWidth(text, max) + ellipsis;
    }

    private static Text coloredText(String label, int textColor) {
        return Text.literal(label).setStyle(Style.EMPTY.withColor(textColor & 0xFFFFFF));
    }

    private static int scaledMouseX() {
        MinecraftClient mc = MinecraftClient.getInstance();
        return (int) (mc.mouse.getX() * mc.getWindow().getScaledWidth() / mc.getWindow().getWidth());
    }

    private static int scaledMouseY() {
        MinecraftClient mc = MinecraftClient.getInstance();
        return (int) (mc.mouse.getY() * mc.getWindow().getScaledHeight() / mc.getWindow().getHeight());
    }

    private static boolean inside(double mouseX, double mouseY, int x, int y, int w, int h) {
        return mouseX >= x && mouseX <= x + w && mouseY >= y && mouseY <= y + h;
    }

    private static int expandX1, expandY1, expandX2, expandY2;
    /** The clear button's cell, laid out each frame; only clickable while it is drawn. */
    private static int clearX1, clearY1, clearX2, clearY2;
    private static boolean clearVisible = false;

    /** Where the bar was last scaled around, so a click can be taken back into its layout space. */
    private static double barScaleCx, barScaleCy;

    private static double unscaleBarX(double x) { return UiScale.active() ? UiScale.unscale(x, barScaleCx) : x; }
    private static double unscaleBarY(double y) { return UiScale.active() ? UiScale.unscale(y, barScaleCy) : y; }

    /**
     * True if the click landed on the expand button; the caller opens the info panel.
     *
     * <p>The button is drawn inside the bar's scale, around the bar's centre, while its rect is kept in
     * the bar's unscaled layout -- so the click has to be unscaled the same way first. Compared raw, the
     * two stopped overlapping at all at UI Scale 80 % and below: the button could not be clicked.
     */
    public static boolean isExpandClick(double mx, double my) {
        double x = unscaleBarX(mx), y = unscaleBarY(my);
        return expandX2 > expandX1 && x >= expandX1 && x <= expandX2 && y >= expandY1 && y <= expandY2;
    }

    private static int left(int sw) {
        return Math.max(8, sw / 2 - panelWidth / 2);
    }

    /** Widens the bar to fit whichever is longest: the typed query or a result row. Capped, and grows only. */
    private static int computePanelWidth(TextRenderer tr, List<Result> results, int sw) {
        int needed = tr.getWidth(query) + 20;
        for (Result r : results) needed = Math.max(needed, tr.getWidth(r.label()) + 20);
        // An empty focused bar shows the hint/history stack, whose rows are wider than the default bar
        // and give up a column to the scrollbar. Every row counts, not just the four on screen, so the
        // bar keeps one width while you scroll it.
        if (focused && query.isEmpty()) {
            needed = Math.max(needed, stackWidth() + 20 + SCROLLBAR_W + SCROLLBAR_PAD * 2);
        }
        return Math.max(WIDTH, Math.min(Math.min(MAX_WIDTH, Math.max(WIDTH, sw - 24)), needed));
    }

    private static int top() {
        MinecraftClient mc = MinecraftClient.getInstance();
        int sh = mc == null ? 360 : mc.getWindow().getScaledHeight();
        return Math.max(36, sh - ROW_HEIGHT - 18);
    }

    private static int favoritesX(int searchX) {
        return Math.max(8, searchX - FAVORITES_WIDTH - 7);
    }

    private static int resultRowY(int searchY, int index) {
        return searchY - 3 - (index + 1) * ROW_HEIGHT;
    }

    private record Result(String label, MapJumpTarget target, int score, String type, String name) {}

    // ── Hint / history stack ─────────────────────────────────────────────────

    /**
     * One row of the empty-bar stack: first the filter hints, then what you last searched for. A hint
     * carries only its text and is inert; a history row carries the search itself, which never holds a
     * position -- a town's centre moves as it claims and unclaims.
     */
    private record StackRow(String hint, TownyMapConfig.RecentSearch recent) {

        boolean isHistory() { return recent != null; }

        String label(boolean stale) {
            if (hint != null) return hint;
            // A one-letter tag, the same one the favourites dropdown uses, so the kinds stay apart when
            // they share a name.
            String kind = recent.kind();
            String letter = kind.substring(0, 1).toUpperCase(Locale.ROOT);
            // Something looked up in an archive says which day it was. An archive's own name is its day.
            String day = recent.archiveDate() > 0 && !"archive".equals(kind)
                    ? "  " + TownyMapMod.formatArchiveDate(recent.archiveDate()) : "";
            String age = "  " + ageLabel(recent.atMs());
            if (stale) return "§8" + letter + " " + recent.name() + day + age;
            String tag = switch (kind) {
                case "nation" -> "§9";
                case "player" -> "§e";
                case "ruin" -> "§c";
                case "filter" -> "§a";
                case "archive" -> "§d";
                default -> "§7";
            };
            return tag + letter + " §f" + recent.name() + "§d" + day + "§8" + age;
        }
    }

    private static List<StackRow> cachedStack = List.of();
    private static int cachedStackWidth = 0;
    private static long stackBuiltAt = 0L;
    private static int stackBuiltKey = Integer.MIN_VALUE;

    /**
     * The stack, top row first, rebuilt at most once a second.
     *
     * <p>It is read several times a frame -- the bar measures it, draws it and hit-tests it -- and a
     * rebuild is a dozen records, a dozen formatted strings and, through {@link #stackWidth()}, a dozen
     * font measurements. None of it changes between frames: the only moving part is the "3h ago" on each
     * row, and a second of staleness cannot show on that. Anything that does change the list on the spot
     * -- opening a row, clearing the history -- bumps the version and is picked up immediately.
     */
    private static List<StackRow> stackRows() {
        boolean prompt = PlanningOverlay.isActive() && !PlanningOverlay.hasNation();
        int key = TownyMapMod.searchHistoryVersion() * 2 + (prompt ? 1 : 0);
        long now = System.currentTimeMillis();
        if (key == stackBuiltKey && now - stackBuiltAt < 1000L) return cachedStack;
        stackBuiltKey = key;
        stackBuiltAt = now;

        List<StackRow> rows = new ArrayList<>();
        // Mid-prompt the stack is the prompt: history underneath would just be somewhere else to look.
        if (prompt) {
            rows.add(new StackRow("§fPlease enter a nation", null));
        } else {
            for (String hint : HINTS) rows.add(new StackRow(hint, null));
            for (TownyMapConfig.RecentSearch r : TownyMapMod.recentSearches()) rows.add(new StackRow(null, r));
        }
        cachedStack = rows;
        TextRenderer tr = MinecraftClient.getInstance().textRenderer;
        int widest = 0;
        for (StackRow row : rows) widest = Math.max(widest, tr.getWidth(row.label(false)));
        cachedStackWidth = widest;
        return cachedStack;
    }

    /** Width of the widest row, measured when the stack was built rather than on every frame. */
    private static int stackWidth() {
        stackRows();
        return cachedStackWidth;
    }

    /** Remembered searches with nothing left to open, refreshed on a slow tick (never per frame). */
    private static Set<TownyMapConfig.RecentSearch> staleRecents = Set.of();
    private static long staleCheckedAt = 0L;

    /**
     * Works out which remembered searches lead nowhere now.
     *
     * <p>Most answers are a scan of the whole town list -- getting on for six thousand entries -- so
     * asking once per visible row per frame was over a million string comparisons a second to grey out
     * at most four rows. Towns do not come and go between frames.
     */
    private static void refreshStaleRecents(List<StackRow> rows, List<TownData> towns) {
        long now = System.currentTimeMillis();
        if (now - staleCheckedAt < 2000L) return;
        staleCheckedAt = now;
        if (towns.isEmpty()) { staleRecents = Set.of(); return; }   // still loading: nothing is "gone" yet
        Set<TownyMapConfig.RecentSearch> stale = new HashSet<>();
        for (StackRow row : rows) {
            if (row.isHistory() && leadsNowhere(row.recent(), towns)) stale.add(row.recent());
        }
        staleRecents = stale;
    }

    /**
     * Towns and ruins that are gone, and dates from before the world on screen had an archive. Nations and
     * players resolve lazily, so a missing one usually means the detail has not arrived yet rather than
     * that it is gone; and a filter always has something to run over.
     */
    private static boolean leadsNowhere(TownyMapConfig.RecentSearch r, List<TownData> towns) {
        if (r.archiveDate() > 0) {   // what else its snapshot holds is not known until it has loaded
            return r.archiveDate() < net.townymap.api.ArchiveClient.minDateFor(TownyMapMod.activeWorldKey());
        }
        boolean ruin = "ruin".equals(r.kind());
        if (!ruin && !"town".equals(r.kind())) return false;
        if (townByName(towns, r.name()) != null) return false;
        // No ruins at all is not the same as this one being gone: the layer may be off, or still loading.
        return !ruin || (net.townymap.api.RuinedTownTracker.hasLoaded()
                && townByName(ruinsOnMap(), r.name()) == null);
    }

    private static boolean isStale(StackRow row) {
        return row.isHistory() && staleRecents.contains(row.recent());
    }

    private static int clampStackOffset(int offset, int total) {
        return Math.max(0, Math.min(Math.max(0, total - STACK_ROWS), offset));
    }

    // The stack reads downward -- hints, then history -- while the rows are drawn upward from the bar,
    // so slot 0 sits nearest the bar and holds the LAST visible entry. Everything below converts
    // between the two; nothing else in the file needs to know which way round they are.

    /** The content index drawn in {@code slot}, counting slots up from the search bar. */
    private static int stackIndexAt(int slot, int shown) {
        return stackOffset + (shown - 1 - slot);
    }

    /** Top edge of the whole stack. The rows are contiguous, so it is one block {@code shown} tall. */
    private static int stackTop(int searchY, int shown) {
        return resultRowY(searchY, shown - 1);
    }

    private static int scrollbarX(int x, int w) {
        return x + w - SCROLLBAR_PAD - SCROLLBAR_W;
    }

    private static int trackTop(int searchY, int shown) {
        return stackTop(searchY, shown) + SCROLLBAR_PAD;
    }

    private static int trackHeight(int shown) {
        return shown * ROW_HEIGHT - SCROLLBAR_PAD * 2;
    }

    /** Thumb length as its share of the list, with a floor so a long history still leaves it grabbable. */
    private static int thumbHeight(int trackH, int shown, int total) {
        return Math.max(12, Math.min(trackH, trackH * shown / Math.max(1, total)));
    }

    private static int thumbY(int trackTop, int trackH, int shown, int total) {
        int max = total - shown;
        if (max <= 0) return trackTop;
        return trackTop + (trackH - thumbHeight(trackH, shown, total)) * stackOffset / max;
    }

    /** Puts the thumb's centre under the cursor, clamped to the track. */
    private static void dragStackTo(double my, int trackTop, int trackH, int shown, int total) {
        int max = total - shown;
        if (max <= 0) { stackOffset = 0; return; }
        double span = trackH - thumbHeight(trackH, shown, total);
        double frac = span <= 0 ? 0 : (my - trackTop - thumbHeight(trackH, shown, total) / 2.0) / span;
        stackOffset = clampStackOffset((int) Math.round(Math.max(0, Math.min(1, frac)) * max), total);
    }

    /**
     * Follows a left-drag down the scrollbar.
     *
     * <p>Polled rather than handled: the press arrives through Xaero's screen but the release never
     * does, so without this the thumb would stay stuck to the cursor after the button came up. The
     * text selection below drags the same way, for the same reason.
     */
    private static void tickStackDrag(MinecraftClient mc) {
        if (!stackDragging) return;
        List<StackRow> rows = stackRows();
        int shown = Math.min(STACK_ROWS, rows.size());
        if (!focused || !query.isEmpty() || rows.size() <= shown || !leftMouseHeld(mc)) {
            stackDragging = false;
            return;
        }
        int y = top();
        double my = mc.mouse.getY() * mc.getWindow().getScaledHeight()
                / (double) mc.getWindow().getHeight();
        if (UiScale.active()) my = UiScale.unscale(my, y + ROW_HEIGHT / 2.0);
        dragStackTo(my, trackTop(y, shown), trackHeight(shown), shown, rows.size());
    }

    private static boolean leftMouseHeld(MinecraftClient mc) {
        return mc.getWindow() != null
                && GLFW.glfwGetMouseButton(mc.getWindow().getHandle(), GLFW.GLFW_MOUSE_BUTTON_LEFT)
                        == GLFW.GLFW_PRESS;
    }

    private static void resetStack() {
        stackOffset = 0;
        stackSelected = -1;
        stackDragging = false;
    }

    /**
     * Wheel over the stack. True only when the cursor is actually on it, so everywhere else the wheel
     * still zooms Xaero's map -- swallowing it over the middle of the screen would be unusable.
     */
    public static boolean mouseScrolled(double mouseX, double mouseY, double amount, int sw) {
        if (!focused || !query.isEmpty() || amount == 0) return false;
        List<StackRow> rows = stackRows();
        int shown = Math.min(STACK_ROWS, rows.size());
        if (rows.size() <= shown) return false;          // nothing to scroll: leave the zoom alone
        int x = left(sw);
        int y = top();
        double mx = mouseX, my = mouseY;
        if (UiScale.active()) {
            mx = UiScale.unscale(mouseX, x + panelWidth / 2.0);
            my = UiScale.unscale(mouseY, y + ROW_HEIGHT / 2.0);
        }
        if (!inside(mx, my, x, stackTop(y, shown), panelWidth, shown * ROW_HEIGHT)) return false;
        stackOffset = clampStackOffset(stackOffset + (amount > 0 ? -1 : 1), rows.size());
        return true;
    }

    /**
     * Arrows over the stack, which only the history rows accept. The stack reads downward -- hints on
     * top, newest search under them, older ones below that -- so DOWN goes further back through the
     * history and UP climbs out through the hints and off the list, the same way the results read.
     */
    private static void moveStackSelection(int screenDelta) {
        List<StackRow> rows = stackRows();
        // The history can shrink under a selection -- cleared from the settings, or the planning prompt
        // taking the stack over -- which would otherwise leave the index stranded past the last row,
        // where neither direction can reach it again.
        if (stackSelected >= rows.size()) stackSelected = -1;
        if (stackSelected < 0 && screenDelta < 0) return;   // nothing selected: only DOWN enters the stack
        int i = stackSelected < 0 ? -1 : stackSelected;
        do {
            i += screenDelta;
            if (i < 0) { resetStack(); return; }             // climbed out past the top hint
            if (i >= rows.size()) return;                    // already on the oldest: stay put
        } while (!rows.get(i).isHistory());
        stackSelected = i;
        if (stackSelected < stackOffset) stackOffset = stackSelected;
        else if (stackSelected >= stackOffset + STACK_ROWS) stackOffset = stackSelected - STACK_ROWS + 1;
        stackOffset = clampStackOffset(stackOffset, rows.size());
    }

    /** Re-opens a remembered search, going back to the archive it was made in first if it has to. */
    private static ClickResult openRecent(StackRow row, List<TownData> towns) {
        TownyMapConfig.RecentSearch r = row.recent();
        resetStack();
        unfocus();
        pendingRecent = null;
        if ("archive".equals(r.kind())) {
            openArchive(r.archiveDate());
            return ClickResult.consumedResult();
        }
        // Re-using a row is a search too, so it moves back to the top; otherwise the row you open most
        // would drift down the list while rows you opened once sat above it.
        TownyMapMod.rememberSearch(r.kind(), r.name(), r.archiveDate());
        if (r.archiveDate() > 0 && r.archiveDate() != TownyMapMod.archiveDate()) {
            TownInfoOverlay.dismiss();   // a card from the date being left
            pendingRecent = r;
            TownyMapMod.enterArchive(r.archiveDate());
            return ClickResult.consumedResult();
        }
        return reopen(r, towns);
    }

    /** Opens a row that had to wait for its archive. If that never loaded, the banner is saying why. */
    private static void tickPendingRecent(List<TownData> towns) {
        if (pendingRecent == null || TownyMapMod.isArchiveLoading()) return;
        TownyMapConfig.RecentSearch r = pendingRecent;
        pendingRecent = null;
        if (TownyMapMod.archiveDate() == r.archiveDate()) pendingJump = reopen(r, towns).target();
    }

    /** The jump for a row that has just been opened that way, or null. The map asks once a frame. */
    public static MapJumpTarget takePendingJump() {
        MapJumpTarget jump = pendingJump;
        pendingJump = null;
        return jump;
    }

    /** Runs a remembered search on the map as it is: its popup, panel or filter, and a jump to it. */
    private static ClickResult reopen(TownyMapConfig.RecentSearch r, List<TownData> towns) {
        TownInfoOverlay.dismiss();
        if ("filter".equals(r.kind())) {
            // As though it had just been typed. The bar stays open, and the next frame reads it, filters
            // the map and lists what matched.
            query = r.name();
            caret = query.length();
            selAnchor = -1;
            selected = 0;
            focused = true;
            invalidateResults();
            return ClickResult.consumedResult();
        }
        String kind = r.kind();
        if ("ruin".equals(kind)) {
            TownData ruin = townByName(ruinsOnMap(), r.name());
            if (ruin != null) {
                openSearch(kind, r.name());
                clearSelection();   // no panel for a ruin: as when you first picked it, the flash is the answer
                return ClickResult.jump(ruin);
            }
            // Reclaimed, deleted, or just not being shown. The town's card tells those apart.
            kind = "town";
        }
        openSearch(kind, r.name());   // fills the bar and raises the popup or panel
        TownData town = "town".equals(kind) ? townByName(towns, r.name()) : null;
        if (town != null) return ClickResult.jump(town);
        MapJumpTarget target = favoriteTarget(new FavEntry(kind, r.name(), null), towns);
        return target != null ? ClickResult.jump(target) : ClickResult.consumedResult();
    }

    // ── Property filters ─────────────────────────────────────────────────────

    /**
     * A property search over towns, e.g. {@code nationless}, {@code residents>20 nation:Germany}.
     *
     * <p>Every field here comes from the squaremap markers the map already downloads — the resident count is
     * parsed out of the town popup — so a filter never triggers an API call, however many towns it scans.
     */
    private record Filters(boolean nationless, List<String> nations,
                           List<int[]> residents, List<int[]> chunks, String text,
                           List<String> modes) {

        // "residents>30", and "residents>30,<60" for a range — each comma-separated clause must hold.
        // "residents>30" or the short "r>30" / "r:>30"; chunks keeps its full name.
        private static final Pattern NUMERIC =
                Pattern.compile("^(residents|r|chunks):?((?:(?:>=|<=|>|<|=)\\d+)(?:,(?:>=|<=|>|<|=)?\\d+)*)$",
                        Pattern.CASE_INSENSITIVE);
        private static final Pattern CLAUSE = Pattern.compile("(>=|<=|>|<|=)?(\\d+)");

        static final int OP_GT = 0, OP_LT = 1, OP_GE = 2, OP_LE = 3, OP_EQ = 4;

        /** Parses a query, or returns null if it holds no filter terms (so the normal name search runs). */
        static Filters parse(String raw) {
            if (raw == null || raw.isBlank()) return null;
            boolean nationless = false;
            List<String> nations = new ArrayList<>();
            List<int[]> residents = new ArrayList<>();
            List<int[]> chunks = new ArrayList<>();
            List<String> modes = new ArrayList<>();
            StringBuilder text = new StringBuilder();
            boolean any = false;

            for (String tok : raw.trim().split("\\s+")) {
                String low = tok.toLowerCase(Locale.ROOT);
                if (low.equals("nationless")) { nationless = true; any = true; continue; }
                // m:ruins, m:public,open -- the towns a map mode would light up, as a filter. A comma list
                // passes on ANY of its modes, the way nation:a,b does. Consumed even while incomplete
                // ("m:" mid-typing), so it never leaks into the name text and empties the results.
                if (low.startsWith("m:") || low.startsWith("mode:") || low.startsWith("mapmode:")) {
                    for (String v : low.substring(low.indexOf(':') + 1).split(",")) {
                        String k = modeKeyword(v.trim());
                        if (k != null && !modes.contains(k)) modes.add(k);
                    }
                    if (!modes.isEmpty()) any = true;
                    continue;
                }
                if (low.startsWith("nation:") || low.startsWith("nations:") || low.startsWith("n:")) {
                    String list = tok.substring(tok.indexOf(':') + 1);
                    for (String n : list.split(",")) {          // nation:germany,france,egypt
                        String t = n.trim();
                        if (!t.isEmpty()) nations.add(t.toLowerCase(Locale.ROOT));
                    }
                    if (!nations.isEmpty()) any = true;
                    continue;
                }
                Matcher m = NUMERIC.matcher(tok);
                if (m.matches()) {
                    String field = m.group(1).toLowerCase(Locale.ROOT);
                    List<int[]> target = field.equals("chunks") ? chunks : residents;   // "r" = residents
                    Matcher c = CLAUSE.matcher(m.group(2));
                    while (c.find()) {
                        int op = opOf(c.group(1));
                        try { target.add(new int[]{op, Integer.parseInt(c.group(2))}); }
                        catch (NumberFormatException ignored) { /* skip a clause we can't read */ }
                    }
                    any = true;
                    continue;
                }
                if (!text.isEmpty()) text.append(' ');
                text.append(low);
            }
            return any ? new Filters(nationless, List.copyOf(nations), List.copyOf(residents),
                    List.copyOf(chunks), text.toString(), List.copyOf(modes)) : null;
        }

        /**
         * The map modes a filter can name. Only the ones that are a property OF a town: Planning and
         * Ice Highways draw things on the map rather than picking towns out, so there is nothing for
         * m:planning to select.
         */
        static String modeKeyword(String v) {
            return switch (v) {
                case "ruins", "ruin", "ruined" -> "ruins";
                case "public" -> "public";
                case "open" -> "open";
                case "overclaim", "overclaimed", "oc" -> "overclaim";
                case "meganations", "meganation", "mega" -> "meganations";
                case "alliances", "alliance" -> "alliances";
                default -> null;
            };
        }

        /** Whether any m: mode reads a town card (public/open/overclaim) -- those load as you pan. */
        boolean needsTownCards() {
            for (String m : modes) {
                if (m.equals("public") || m.equals("open") || m.equals("overclaim")) return true;
            }
            return false;
        }

        private static int opOf(String op) {
            if (op == null) return OP_EQ;
            return switch (op) {
                case ">"  -> OP_GT;
                case "<"  -> OP_LT;
                case ">=" -> OP_GE;
                case "<=" -> OP_LE;
                default   -> OP_EQ;
            };
        }

        /** Every clause must hold, so ">30,<60" reads as a range rather than as alternatives. */
        static boolean passes(int actual, List<int[]> clauses) {
            for (int[] c : clauses) {
                boolean ok = switch (c[0]) {
                    case OP_GT -> actual > c[1];
                    case OP_LT -> actual < c[1];
                    case OP_GE -> actual >= c[1];
                    case OP_LE -> actual <= c[1];
                    default    -> actual == c[1];
                };
                if (!ok) return false;
            }
            return true;
        }
    }

    /** Runs a property filter over every town, newest-largest first, and labels each hit with why it matched. */
    // Towns matching the active property filter, published so the map can black out everything else.
    private static volatile java.util.Set<String> filterMatchKeys = java.util.Set.of();
    private static volatile int filterVersion = 0;
    private static volatile boolean filterActive = false;

    /** True while the search bar holds a property filter (so the map should dim non-matching towns). */
    public static boolean isFilterActive() { return filterActive; }

    /** Lower-case keys of the towns matching the active filter. */
    public static java.util.Set<String> filterMatches() { return filterMatchKeys; }

    /** Bumps whenever the filter or its matches change, so the map's recolour memo rebuilds. */
    public static int filterVersion() { return filterVersion; }

    /** The filter currently on the map, kept so the m: kinds can be re-run with the bar closed. */
    private static volatile Filters activeFilters = null;
    private static long activeFilterInputs = 0L;

    private static void setActiveFilters(Filters f) {
        activeFilters = f;
        activeFilterInputs = 0L;
        // m:ruins needs the ruin layer running even if its toggle is off -- the same as the Ruins mode.
        net.townymap.api.RuinedTownTracker.setRequestedBySearch(f != null && f.modes().contains("ruins"));
    }

    /** Whether the active filter reads town cards, so the map must keep fetching them for what is in view. */
    public static boolean filterNeedsTownDetails() {
        Filters f = activeFilters;
        return filterActive && f != null && f.needsTownCards();
    }

    /**
     * Re-runs an m: filter while the bar is closed, when what it reads has moved.
     *
     * <p>A plain filter never changes its answer, so the matches it published stand. An m: filter reads
     * town cards that load as you pan, ruins that arrive on their own clock and the alliance roster, so
     * with the bar closed it would otherwise freeze on whatever was known the moment you clicked away.
     */
    private static void refreshDynamicFilter(List<TownData> towns, Map<String, TownPopupData> townDetails) {
        Filters f = activeFilters;
        if (f == null || !filterActive || f.modes().isEmpty()) return;
        long inputs = 31L * (31L * (31L * System.identityHashCode(towns) + townDetails.size())
                + net.townymap.api.RuinedTownTracker.version()) + TownyMapMod.allianceDataVersion();
        if (inputs == activeFilterInputs) return;
        activeFilterInputs = inputs;
        filterTowns(towns, f, townDetails);
    }

    /** Closes the dropdown but keeps the query and the map dimming, so a filter survives panning. */
    public static void unfocusKeepingFilter() {
        unfocus();
        selAnchor = -1;
        textDragging = false;
        clearSelection();
    }

    /** Drops the filter highlight — called whenever the bar is cleared or dismissed. */
    public static void clearFilterHighlight() {
        setActiveFilters(null);
        publishFilterMatches(false, java.util.Set.of());
    }

    private static void publishFilterMatches(boolean active, java.util.Set<String> keys) {
        if (active == filterActive && keys.equals(filterMatchKeys)) return;
        filterActive = active;
        filterMatchKeys = keys;
        filterVersion++;
    }

    /** Runs a property filter over every town, biggest first, labelling each hit with why it matched. */
    private static List<Result> filterTowns(List<TownData> towns, Filters f,
                                            Map<String, TownPopupData> townDetails) {
        record Hit(Result result, int sortKey) {}
        List<Hit> hits = new ArrayList<>();
        java.util.Set<String> matched = new java.util.HashSet<>();

        for (TownData town : towns) {
            String key = town.key();
            String nation = TownyMapMod.townNationOf(key);
            if (f.nationless() && nation != null) continue;
            if (!f.nations().isEmpty()) {
                if (nation == null) continue;
                String low = nation.toLowerCase(Locale.ROOT);
                boolean hit = false;
                for (String want : f.nations()) if (low.contains(want)) { hit = true; break; }
                if (!hit) continue;                       // nation:a,b,c matches any of them
            }
            if (!f.text().isEmpty() && !town.name().toLowerCase(Locale.ROOT).contains(f.text())) continue;

            int residents = TownyMapMod.townResidentsOf(key);
            if (!f.residents().isEmpty()
                    && (residents < 0 || !Filters.passes(residents, f.residents()))) continue;

            int chunks = town.approximateChunks();
            if (!f.chunks().isEmpty() && !Filters.passes(chunks, f.chunks())) continue;

            String modeHit = null;
            if (!f.modes().isEmpty()) {
                modeHit = modeMatch(f.modes(), key, nation, townDetails);
                if (modeHit == null) continue;
            }

            StringBuilder detail = new StringBuilder();
            if (modeHit != null) detail.append(modeHit);
            if (residents >= 0) {
                if (!detail.isEmpty()) detail.append(", ");
                detail.append(residents).append(residents == 1 ? " resident" : " residents");
            }
            if (!f.chunks().isEmpty()) {
                if (!detail.isEmpty()) detail.append(", ");
                detail.append(chunks).append(" chunks");
            }
            if (nation == null) {
                if (!detail.isEmpty()) detail.append(", ");
                detail.append("nationless");
            }

            String label = "Town: " + town.name() + (detail.isEmpty() ? "" : "  (" + detail + ")");
            matched.add(key);
            hits.add(new Hit(new Result(label,
                    MapJumpTarget.ofTown(town),
                    0, "town", town.name()),
                    !f.chunks().isEmpty() ? chunks : Math.max(residents, 0)));
        }

        // m:ruins. Ruins are not in `towns` -- that is the live map -- so they are walked separately, and
        // only when asked for: a plain "nationless" means living towns, though every ruin is nationless.
        // A ruin has no nation and no residents, so it can pass only the terms a ruin can satisfy.
        if (f.modes().contains("ruins") && f.nations().isEmpty() && f.residents().isEmpty()) {
            for (TownData ruin : ruinsOnMap()) {
                if (!f.text().isEmpty() && !ruin.name().toLowerCase(Locale.ROOT).contains(f.text())) continue;
                int chunks = ruin.approximateChunks();
                if (!f.chunks().isEmpty() && !Filters.passes(chunks, f.chunks())) continue;
                String fell = net.townymap.api.RuinedTownTracker.fellAgo(ruin.key());
                matched.add(ruin.key());
                hits.add(new Hit(new Result("Ruin: " + ruin.name() + "  (" + chunks + " chunks"
                        + (fell.isEmpty() ? "" : ", " + fell) + ")",
                        MapJumpTarget.ofTown(ruin), 0, "ruin", ruin.name()), chunks));
            }
        }

        // The map hides everything that didn't match -- all of them, not just the ones that fit the list.
        publishFilterMatches(true, java.util.Set.copyOf(matched));

        // Biggest first — when you filter by a number, the extremes are what you were looking for.
        hits.sort(Comparator.comparingInt(Hit::sortKey).reversed()
                .thenComparing(h -> h.result().name(), String.CASE_INSENSITIVE_ORDER));
        List<Result> out = new ArrayList<>(Math.min(MAX_RESULTS, hits.size()));
        for (Hit h : hits) {
            if (out.size() >= MAX_RESULTS) break;
            out.add(h.result());
        }
        return out;
    }

    /**
     * Which of the m: modes this living town satisfies, or null for none. Each reads exactly what its
     * map mode reads, so m:open lists the towns the Open mode lights up and nothing else -- including
     * waiting on the same town cards, which is why a card not yet loaded is simply not a match yet.
     */
    private static String modeMatch(List<String> modes, String key, String nation,
                                    Map<String, TownPopupData> townDetails) {
        TownPopupData d = townDetails.get(key);
        for (String m : modes) {
            boolean hit = switch (m) {
                case "public" -> d != null && d.canOutsidersSpawn();
                case "open" -> d != null && d.isOpen();
                case "overclaim" -> d != null && d.isOverClaimed();
                case "meganations" -> TownyMapMod.allianceColorsForNation(nation, true) != null;
                case "alliances" -> TownyMapMod.allianceColorsForNation(nation, false) != null;
                default -> false;   // "ruins" never matches a living town; the ruins are walked apart
            };
            if (hit) return m;
        }
        return null;
    }

    /** A clickable name span in the info panel: bounds + what to search for. */
    private record InfoLink(int x, int y, int w, int h, String type, String name) {
        boolean contains(double mx, double my) {
            return mx >= x && mx <= x + w && my >= y && my <= y + h;
        }
    }

    /**
     * One line of the selected-info panel.  {@code prefix} is the formatted label
     * text; if {@code linkType} is non-empty, {@code name} is drawn after it as a
     * clickable span that re-searches for that town/nation/player.
     */
    private record InfoRow(String prefix, String name, String linkType) {
        static InfoRow text(String formatted) { return new InfoRow(formatted, "", ""); }
        static InfoRow link(String prefix, String name, String linkType) {
            return new InfoRow(prefix, name, linkType);
        }
        boolean hasLink() { return !linkType.isEmpty() && !name.isEmpty(); }
    }

    public record ClickResult(boolean consumed, MapJumpTarget target) {
        public static ClickResult none() {
            return new ClickResult(false, null);
        }

        public static ClickResult consumedResult() {
            return new ClickResult(true, null);
        }

        public static ClickResult jump(TownData town) {
            return new ClickResult(true, MapJumpTarget.ofTown(town));
        }

        public static ClickResult jump(MapJumpTarget target) {
            return new ClickResult(true, target);
        }
    }
}
