package net.townymap.boot;

import java.util.List;
import java.util.Set;

import org.objectweb.asm.tree.ClassNode;
import org.spongepowered.asm.mixin.extensibility.IMixinConfigPlugin;
import org.spongepowered.asm.mixin.extensibility.IMixinInfo;

/**
 * Every build's mixin config names this plugin. A config's mixins apply only when it belongs to the build for the
 * running Minecraft; for the other builds every target is turned down, so Mixin never even looks up their targets.
 */
public final class MixinGate implements IMixinConfigPlugin {
    private boolean on;

    @Override
    public void onLoad(String mixinPackage) {
        Variants.Variant v = Variants.current();
        String pkg = mixinPackage.endsWith(".") ? mixinPackage : mixinPackage + ".";
        on = v != null && pkg.startsWith(v.pkg + ".") && Variants.problems(v).isEmpty();
    }

    @Override
    public String getRefMapperConfig() {
        return null;
    }

    @Override
    public boolean shouldApplyMixin(String targetClassName, String mixinClassName) {
        return on;
    }

    @Override
    public void acceptTargets(Set<String> myTargets, Set<String> otherTargets) {
    }

    @Override
    public List<String> getMixins() {
        return null;
    }

    @Override
    public void preApply(String targetClassName, ClassNode targetClass, String mixinClassName, IMixinInfo mixinInfo) {
    }

    @Override
    public void postApply(String targetClassName, ClassNode targetClass, String mixinClassName, IMixinInfo mixinInfo) {
    }
}
