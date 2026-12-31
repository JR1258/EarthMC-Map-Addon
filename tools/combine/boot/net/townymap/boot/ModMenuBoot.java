package net.townymap.boot;

import com.terraformersmc.modmenu.api.ConfigScreenFactory;
import com.terraformersmc.modmenu.api.ModMenuApi;

/** Mod Menu's settings button: hands over to the build for the running Minecraft. */
public final class ModMenuBoot implements ModMenuApi {
    private final ModMenuApi real;

    public ModMenuBoot() {
        Variants.Variant v = Variants.current();
        String c = v == null ? null : v.entrypoints.get("modmenu");
        real = c == null ? null : Variants.create(c, ModMenuApi.class);
    }

    @Override
    public ConfigScreenFactory<?> getModConfigScreenFactory() {
        return real != null ? real.getModConfigScreenFactory() : ModMenuApi.super.getModConfigScreenFactory();
    }
}
