package net.townymap.input;

import com.mojang.blaze3d.platform.InputConstants;
import net.minecraft.client.Minecraft;
import net.minecraft.client.input.MouseButtonInfo;
import net.townymap.mixin.MouseButtonAccessor;

/**
 * Which mouse button is being held, for the overlays that poll it outside the event callbacks.
 *
 * <p>Not {@code MouseHandler.isLeftPressed()}/{@code isRightPressed()}: on 26.3 those only change while
 * no screen is open, so on the world map they stay false and every drag ends on the frame it starts. The
 * nullable {@link MouseButtonInfo} for whichever button is down is kept up to date with a screen open,
 * but it is private, so it is read through an accessor. The buttons are compared with the named
 * constants because SDL numbers them 1/2/3 (left/middle/right), not GLFW's 0/1/2.
 */
public final class MouseButtons {

    private MouseButtons() {
    }

    public static boolean leftHeld(Minecraft client) {
        MouseButtonInfo active = active(client);
        return active != null && active.button() == InputConstants.MOUSE_BUTTON_LEFT;
    }

    public static boolean rightHeld(Minecraft client) {
        MouseButtonInfo active = active(client);
        return active != null && active.button() == InputConstants.MOUSE_BUTTON_RIGHT;
    }

    private static MouseButtonInfo active(Minecraft client) {
        if (client == null || client.mouseHandler == null) return null;
        return ((MouseButtonAccessor) (Object) client.mouseHandler).townymap$activeButton();
    }
}
