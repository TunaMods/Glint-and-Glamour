package net.tunamods.customglint.common;

import org.objectweb.asm.tree.ClassNode;
import org.spongepowered.asm.mixin.extensibility.IMixinConfigPlugin;
import org.spongepowered.asm.mixin.extensibility.IMixinInfo;

import java.util.List;
import java.util.Set;

/**
 * Applies custom_glint.sodium.mixins.json only with Sodium installed: those mixins implement Sodium's
 * VertexBufferWriter, which isn't there without it.
 */
public final class SodiumMixinPlugin implements IMixinConfigPlugin {

    private static final String WRITER = "net/caffeinemc/mods/sodium/api/vertex/buffer/VertexBufferWriter.class";

    private boolean sodium;

    @Override
    public void onLoad(String mixinPackage) {
        sodium = SodiumMixinPlugin.class.getClassLoader().getResource(WRITER) != null;
    }

    @Override
    public boolean shouldApplyMixin(String targetClassName, String mixinClassName) {
        return sodium;
    }

    @Override public String getRefMapperConfig() { return null; }
    @Override public void acceptTargets(Set<String> myTargets, Set<String> otherTargets) {}
    @Override public List<String> getMixins() { return null; }
    @Override public void preApply(String targetClassName, ClassNode targetClass, String mixinClassName, IMixinInfo mixinInfo) {}
    @Override public void postApply(String targetClassName, ClassNode targetClass, String mixinClassName, IMixinInfo mixinInfo) {}
}
