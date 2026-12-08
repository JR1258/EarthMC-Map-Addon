package net.townymap.mixin;

import net.minecraft.client.MouseHandler;
import net.minecraft.client.input.MouseButtonInfo;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/**
 * Exposes {@link MouseHandler}'s private {@code activeButton}.
 *
 * <p>26.4 dropped {@code isLeftPressed()} and {@code isRightPressed()} and replaced the pair of
 * booleans with one nullable {@link MouseButtonInfo} for whichever button is currently down. Several
 * overlays here poll "is the button still held" outside the event callbacks -- a right-drag paints
 * chunks, a left-drag moves a scroll thumb -- and there is no public read of that any more, so the
 * field is read directly rather than each of them growing its own press/release bookkeeping.
 */
@Mixin(MouseHandler.class)
public interface MouseButtonAccessor {
    @Accessor("activeButton")
    MouseButtonInfo townymap$activeButton();
}
