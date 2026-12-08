package net.townymap.input;

import net.minecraft.client.Minecraft;
import net.minecraft.client.input.MouseButtonInfo;
import net.townymap.mixin.MouseButtonAccessor;

/**
 * Which mouse button is being held, for the overlays that poll it outside the event callbacks.
 *
 * <p>26.4 replaced {@code MouseHandler.isLeftPressed()}/{@code isRightPressed()} with a single
 * nullable {@link MouseButtonInfo} describing whichever button is down, and made it private. A
 * right-drag that paints chunks and a left-drag that moves a scroll thumb both need to ask "still
 * held?" on a frame that is not an input event, so the field is read through an accessor here rather
 * than every caller keeping its own press/release state.
 */
public final class MouseButtons {

    private MouseButtons() {
    }

    public static boolean leftHeld(Minecraft client) {
        MouseButtonInfo active = active(client);
        return active != null && active.isLeftMouse();
    }

    public static boolean rightHeld(Minecraft client) {
        MouseButtonInfo active = active(client);
        return active != null && active.isRightMouse();
    }

    private static MouseButtonInfo active(Minecraft client) {
        if (client == null || client.mouseHandler == null) return null;
        return ((MouseButtonAccessor) (Object) client.mouseHandler).townymap$activeButton();
    }
}
