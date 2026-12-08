package net.townymap.mixin;

import net.minecraft.client.gui.components.AbstractCycleButton;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Invoker;

/**
 * Exposes the private {@code cycleValue(int)} so the settings screen can step a cycling button
 * backward on right-click. {@code cycleValue(-1)} updates the value and fires the value-change
 * callback (which saves config), exactly like a forward left-click.
 *
 * <p>Targets {@link AbstractCycleButton}, not {@code CycleButton}: 26.4 split the class and the
 * cycling logic went to the new base. Instances are still {@code CycleButton}, so the cast at the call
 * site is unchanged.
 */
@Mixin(value = AbstractCycleButton.class, remap = false)
public interface CycleButtonAccessor {
    @Invoker("cycleValue")
    void townymap$cycle(int amount);
}
