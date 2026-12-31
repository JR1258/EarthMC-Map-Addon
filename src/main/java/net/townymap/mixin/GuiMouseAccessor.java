package net.townymap.mixin;

import net.minecraft.client.gui.GuiGraphicsExtractor;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Mutable;
import org.spongepowered.asm.mixin.gen.Accessor;

/**
 * Lets a panel that is drawn shifted or shrunk take the context's mouse along with it.
 *
 * <p>Up to 26.3 a widget was handed the mouse as it was drawn, so ours could be given it in the panel's
 * own coordinates. 26.4 has every widget read it off the context instead, and the context only knows
 * where the mouse is on the screen. The public getters are no use for putting it back afterwards: they
 * answer -1 while the game is drawing a screen that should not react to the mouse.
 *
 * @see net.townymap.gui.UiScale#pushMouse
 */
@Mixin(GuiGraphicsExtractor.class)
public interface GuiMouseAccessor {
    @Accessor("mouseX")
    int townymap$mouseX();

    @Accessor("mouseY")
    int townymap$mouseY();

    @Mutable
    @Accessor("mouseX")
    void townymap$setMouseX(int x);

    @Mutable
    @Accessor("mouseY")
    void townymap$setMouseY(int y);
}
