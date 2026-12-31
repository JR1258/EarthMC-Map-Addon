package net.townymap.boot;

import net.fabricmc.api.ClientModInitializer;

/** The mod's start: hands over to the build for the running Minecraft. */
public final class Boot implements ClientModInitializer {
    @Override
    public void onInitializeClient() {
        Variants.Variant v = Variants.current();
        if (v == null || !Variants.problems(v).isEmpty()) return; // PreLaunch has already stopped the game
        Variants.create(v.entrypoints.get("client"), ClientModInitializer.class).onInitializeClient();
    }
}
