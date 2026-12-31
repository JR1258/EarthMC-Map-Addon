package net.townymap.mixin;

import net.minecraft.client.MouseHandler;
import net.minecraft.client.input.MouseButtonInfo;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/**
 * Exposes {@link MouseHandler}'s private {@code activeButton}.
 *
 * <p>26.3 still has {@code isLeftPressed()} and {@code isRightPressed()}, but {@code onButton} only
 * updates them while no screen is open, so on the world map they never change. {@code activeButton} is
 * set on every press and cleared on every release, screen or not. Several overlays here poll "is the
 * button still held" outside the event callbacks -- a right-drag paints chunks, a left-drag moves a
 * scroll thumb -- so they read this field instead. 26.4 removed the two booleans and reads it the same way.
 */
@Mixin(MouseHandler.class)
public interface MouseButtonAccessor {
    @Accessor("activeButton")
    MouseButtonInfo townymap$activeButton();
}
