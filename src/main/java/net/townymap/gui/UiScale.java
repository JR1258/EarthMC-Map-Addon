package net.townymap.gui;

import net.minecraft.client.input.MouseButtonEvent;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.townymap.TownyMapMod;
import net.townymap.mixin.GuiMouseAccessor;
import org.joml.Matrix3x2fStack;

import java.util.ArrayDeque;

/**
 * The user's "UI Scale" setting, applied to every GUI this mod draws. Each component scales its own drawing
 * around an anchor point (so it stays put and shrinks toward that anchor) and un-scales the mouse around the
 * same anchor for hit-testing. 1.0 = unchanged; lower shrinks text and gaps alike.
 */
public final class UiScale {
    private UiScale() {}

    /** The current scale (0.7–1.0). Below 70% the GUIs get unreadable, so that's the floor. */
    public static float get() {
        return Math.max(0.7f, Math.min(1.0f, TownyMapMod.infoPanelScale()));
    }

    /** Whether any scaling is in effect (avoid the matrix work at 100%). */
    public static boolean active() {
        return get() < 0.999f;
    }

    /** Push a scale transform around (cx, cy). Balance with {@link #pop}. */
    public static void push(GuiGraphicsExtractor ctx, float cx, float cy) {
        push(ctx, get(), cx, cy);
    }

    public static void push(GuiGraphicsExtractor ctx, float s, float cx, float cy) {
        Matrix3x2fStack m = ctx.pose();
        m.pushMatrix();
        m.translate(cx, cy);
        m.scale(s, s);
        m.translate(-cx, -cy);
        pushMouse(ctx, cx - cx * s, cy - cy * s, s);
    }

    public static void pop(GuiGraphicsExtractor ctx) {
        popMouse(ctx);
        ctx.pose().popMatrix();
    }

    /** The mouse each pushMouse moved, as {x, y}, for its popMouse to put back. */
    private static final ArrayDeque<int[]> savedMouse = new ArrayDeque<>();
    private static GuiGraphicsExtractor savedFrom;

    /**
     * Moves the context's mouse into a panel's own coordinates, until {@link #popMouse}.
     *
     * <p>The game's buttons light up when the context's mouse is inside their bounds. A panel that draws
     * itself with the matrix has bounds measured from its own corner, and without this they are compared
     * with a position on the screen: the button under the cursor stays dark.
     *
     * @param originX where the panel's (0, 0) lands, in the coordinates drawn in so far
     * @param s       how far the panel is shrunk
     */
    public static void pushMouse(GuiGraphicsExtractor ctx, double originX, double originY, double s) {
        if (!(ctx instanceof GuiMouseAccessor mouse) || s <= 0) return;
        if (savedFrom != ctx) {   // each frame has its own context; a draw that threw left its mouse behind
            savedMouse.clear();
            savedFrom = ctx;
        }
        int x = mouse.townymap$mouseX(), y = mouse.townymap$mouseY();
        savedMouse.push(new int[]{x, y});
        mouse.townymap$setMouseX((int) Math.round((x - originX) / s));
        mouse.townymap$setMouseY((int) Math.round((y - originY) / s));
    }

    public static void popMouse(GuiGraphicsExtractor ctx) {
        if (!(ctx instanceof GuiMouseAccessor mouse) || savedFrom != ctx || savedMouse.isEmpty()) return;
        int[] was = savedMouse.pop();
        mouse.townymap$setMouseX(was[0]);
        mouse.townymap$setMouseY(was[1]);
    }

    /** Maps a screen coordinate back into the pre-scale space around {@code center}, for hit-testing. */
    public static double unscale(double v, double center) {
        return center + (v - center) / get();
    }

    /** A copy of {@code click} with its coordinates un-scaled around (cx, cy). */
    public static MouseButtonEvent unscaleClick(MouseButtonEvent click, double cx, double cy) {
        return new MouseButtonEvent(unscale(click.x(), cx), unscale(click.y(), cy), click.buttonInfo());
    }
}
