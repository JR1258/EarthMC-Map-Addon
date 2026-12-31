package net.townymap.boot;

import java.util.ArrayList;
import java.util.List;

import net.fabricmc.loader.api.FabricLoader;
import net.fabricmc.loader.api.entrypoint.PreLaunchEntrypoint;

/**
 * Runs before the game starts. When this Minecraft's build cannot run, because Xaero is older than that build needs,
 * stops the game with a message saying what to update. Fabric would have refused the separate jar for the same reason.
 */
public final class PreLaunch implements PreLaunchEntrypoint {
    @Override
    public void onPreLaunch() {
        String us = "EarthMC Map Addon " + FabricLoader.getInstance().getModContainer("townymapaddon")
                .map(m -> m.getMetadata().getVersion().getFriendlyString()).orElse("");
        Variants.Variant v = Variants.current();
        if (v == null) {
            List<String> names = new ArrayList<>();
            for (Variants.Variant x : Variants.all()) names.add(x.name);
            throw new IllegalStateException(us + " has no build for Minecraft " + Variants.minecraft()
                    + " (it has builds for " + String.join(", ", names) + ").");
        }
        List<String> missing = Variants.problems(v);
        if (!missing.isEmpty()) {
            throw new IllegalStateException(us + " on Minecraft " + Variants.minecraft() + " needs "
                    + String.join(" and ", missing) + ". Update it, then start the game again.");
        }
    }
}
