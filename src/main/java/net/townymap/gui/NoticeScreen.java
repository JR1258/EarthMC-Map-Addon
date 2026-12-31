package net.townymap.gui;

import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;
import net.minecraft.util.FormattedCharSequence;

import java.util.ArrayList;
import java.util.List;

/**
 * A notice in the middle of the screen: a dark panel with an accent line, text, and buttons.
 *
 * <p>The panel measures itself: width comes from the longest line it actually holds and height from
 * the lines it actually draws, both at the font in use. Nothing is positioned by a hand-tuned
 * constant, because the first version was, and its last line was clipped off the bottom edge.
 *
 * <p>Text wider than the window wraps. When it is taller, the rows in the middle scroll, between a
 * head and a foot that stay put with the buttons.
 *
 * <p>{@link BlockedScreen} looks like one of these but is not: it carries a message from the developer,
 * of any length, and an appeal route.
 */
abstract class NoticeScreen extends Screen {

    private static final int PANEL_BG     = 0xF00E1013;
    private static final int PANEL_BORDER = 0xCC3A3D42;
    private static final int ACCENT       = 0xFF57A8FF;
    private static final int BULLET       = 0xFF4D5560;
    private static final int FADE         = 0xAA0E1013;
    private static final int TRACK        = 0x553A3D42;
    private static final int THUMB        = 0xFF9CA3AF;
    protected static final int TITLE      = 0xFFFFFFFF;
    protected static final int SUBTITLE   = 0xFF9AA2AD;
    protected static final int LABEL      = 0xFF6F9FD8;
    protected static final int BODY       = 0xFFC9CDD3;
    protected static final int DIM        = 0xFF7D838C;
    protected static final int COMMAND    = 0xFFFFD866;

    protected static final int INDENT = 10;
    protected static final int GAP = 7;
    private static final int PAD = 14;
    private static final int LINE = 11;
    private static final int BTN_H = 20;
    private static final int BTN_GAP = 8;
    /** Window left free beside the panel, and above and below it. */
    private static final int SIDE_MARGIN = 20, TOP_MARGIN = 12;
    /** Never less to read than this, however small the window. */
    private static final int MIN_LINES = 3;

    /** Some text in one colour, unless parts of it bring their own. An indent puts a dash before it. */
    protected record Row(Component text, int color, int indent, int gapBefore) {
        static Row of(String t, int c)              { return new Row(Component.literal(t), c, 0, 0); }
        static Row gap(String t, int c)             { return new Row(Component.literal(t), c, 0, GAP); }
        static Row bullet(String t)                 { return new Row(Component.literal(t), BODY, INDENT, 0); }
        static Row step(String n, String t, String cmd) {
            return new Row(Component.literal(n + "  " + t).append(colored(cmd, COMMAND)), BODY, INDENT, 0);
        }
    }

    /** A row, or as much of one as fits across the panel. */
    private record Line(FormattedCharSequence text, int color, int indent, int gapBefore, boolean dash) {}

    private record Choice(String label, Runnable onClick) {}

    protected final Screen parent;
    /** What to show: above the part that scrolls, in it, and below it. */
    protected final List<Row> head = new ArrayList<>(), rows = new ArrayList<>(), foot = new ArrayList<>();
    private final List<Choice> choices = new ArrayList<>();

    // Worked out by init().
    private List<Line> headLines = List.of(), bodyLines = List.of(), footLines = List.of();
    private int left, top, panelWidth, panelHeight, bodyTop, bodyBottom;
    private int scroll;

    protected NoticeScreen(Screen parent) {
        super(Component.literal("EarthMC Map Addon"));
        this.parent = parent;
    }

    /** Adds the rows and the buttons. Runs on every init, so the font and the window size are known. */
    protected abstract void build();

    /** Records that the player has read it, so that it is not owed to them any more. */
    protected abstract void markSeen();

    /** How wide the panel may get. Long text reads badly across a whole screen; short rows need no limit. */
    protected int maxWidth() { return Integer.MAX_VALUE; }

    protected void button(String label, Runnable onClick) { choices.add(new Choice(label, onClick)); }

    protected static Component colored(String text, int argb) {
        return Component.literal(text).withStyle(st -> st.withColor(argb & 0xFFFFFF));
    }

    private int buttonWidth(String label) {
        return this.font.width(label) + 22;
    }

    private int buttonRowWidth() {
        int w = BTN_GAP * (choices.size() - 1);
        for (Choice c : choices) w += buttonWidth(c.label());
        return w;
    }

    private List<Line> wrap(List<Row> from, int width) {
        List<Line> out = new ArrayList<>();
        for (Row r : from) {
            boolean first = true;
            for (FormattedCharSequence part : this.font.split(r.text(), width - r.indent())) {
                out.add(new Line(part, r.color(), r.indent(), first ? r.gapBefore() : 0, first && r.indent() > 0));
                first = false;
            }
        }
        return out;
    }

    private static int height(List<Line> lines) {
        int h = 0;
        for (Line l : lines) h += l.gapBefore() + LINE;
        return h;
    }

    private int maxScroll() { return height(bodyLines) - (bodyBottom - bodyTop); }

    @Override
    protected void init() {
        for (List<?> part : List.of(head, rows, foot, choices)) part.clear();
        build();

        int widest = Math.min(this.width - SIDE_MARGIN * 2, maxWidth());
        headLines = wrap(head, widest - PAD * 2);
        bodyLines = wrap(rows, widest - PAD * 2);
        footLines = wrap(foot, widest - PAD * 2);
        // The buttons are contents too. Three of them can out-measure every line of text, and a
        // panel sized to the text alone would put the last one over its own edge.
        int longest = buttonRowWidth();
        for (List<Line> part : List.of(headLines, bodyLines, footLines)) {
            for (Line l : part) longest = Math.max(longest, l.indent() + this.font.width(l.text()));
        }
        panelWidth = Math.min(widest, longest + PAD * 2);
        left = (this.width - panelWidth) / 2;

        int fixed = PAD + height(headLines) + height(footLines) + GAP + BTN_H + PAD;
        int room = Math.max(MIN_LINES * LINE, this.height - TOP_MARGIN * 2 - fixed);
        panelHeight = fixed + Math.min(height(bodyLines), room);
        top = (this.height - panelHeight) / 2;
        bodyTop = top + PAD + height(headLines);
        bodyBottom = top + panelHeight - PAD - BTN_H - GAP - height(footLines);
        scroll = Math.min(scroll, maxScroll());

        // Each sized to its own label so none crowds the next, and the row centred as a whole.
        int x = left + (panelWidth - buttonRowWidth()) / 2;
        for (Choice c : choices) {
            int bw = buttonWidth(c.label());
            this.addRenderableWidget(Button.builder(Component.literal(c.label()), b -> c.onClick().run())
                    .bounds(x, top + panelHeight - PAD - BTN_H, bw, BTN_H).build());
            x += bw + BTN_GAP;
        }
    }

    @Override
    public void extractRenderState(GuiGraphicsExtractor ctx, int mouseX, int mouseY, float delta) {
        int right = left + panelWidth, bottom = top + panelHeight;
        ctx.fill(left - 1, top - 1, right + 1, bottom + 1, PANEL_BORDER);
        ctx.fill(left, top, right, bottom, PANEL_BG);
        ctx.fill(left, top, right, top + 2, ACCENT);

        draw(ctx, headLines, top + PAD);
        int max = maxScroll();
        if (max > 0) ctx.enableScissor(left, bodyTop, right, bodyBottom);
        draw(ctx, bodyLines, bodyTop - scroll);
        if (max > 0) {
            if (scroll > 0) ctx.fill(left, bodyTop, right, bodyTop + LINE, FADE);
            if (scroll < max) ctx.fill(left, bodyBottom - LINE, right, bodyBottom, FADE);
            ctx.disableScissor();
            int track = bodyBottom - bodyTop, thumb = Math.max(20, track * track / height(bodyLines));
            int thumbY = bodyTop + (track - thumb) * scroll / max;
            ctx.fill(right - 7, bodyTop, right - 5, bodyBottom, TRACK);
            ctx.fill(right - 7, thumbY, right - 5, thumbY + thumb, THUMB);
        }
        draw(ctx, footLines, bodyBottom);

        // Widgets last, so the panel sits under the buttons rather than over them.
        //
        // Drawn first, they were painted out by a background that is 94% opaque: present, hovering,
        // clickable, and all but invisible. That is how the API key notice shipped, and why its two
        // buttons were never found -- not clipped, not mispositioned, just buried. TownyMapConfigScreen
        // draws in this order for the same reason, and says so above its row highlight.
        super.extractRenderState(ctx, mouseX, mouseY, delta);
    }

    private void draw(GuiGraphicsExtractor ctx, List<Line> lines, int y) {
        for (Line l : lines) {
            y += l.gapBefore();
            int x = left + PAD + l.indent();
            if (l.dash()) ctx.text(this.font, "-", x - INDENT, y, BULLET, false);
            ctx.text(this.font, l.text(), x, y, l.color(), false);
            y += LINE;
        }
    }

    @Override
    public boolean mouseScrolled(double mouseX, double mouseY, double horizontal, double vertical) {
        int max = maxScroll();
        if (max <= 0) return super.mouseScrolled(mouseX, mouseY, horizontal, vertical);
        scroll = Math.max(0, Math.min(max, scroll - (int) Math.round(vertical * LINE * 2)));
        return true;
    }

    /**
     * Esc dismisses it like the button; this is a notice, not a wall.
     *
     * <p>Dismissing is also what marks it read. That is deliberately not done when the panel is
     * posted: a notice cleared off the screen by a join that had not finished settling was never
     * read, and marking it then spent the only showing there would ever be. Both ways out of this
     * screen are a player's own action, so both are safe places to record it.
     */
    @Override
    public void onClose() {
        markSeen();
        this.minecraft.gui.setScreen(parent);
    }

    @Override
    public boolean isPauseScreen() {
        return false;
    }
}
