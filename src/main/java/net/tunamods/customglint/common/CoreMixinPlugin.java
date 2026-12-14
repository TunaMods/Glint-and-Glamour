package net.tunamods.customglint.common;

import net.minecraftforge.fml.loading.LoadingModList;
import org.objectweb.asm.tree.ClassNode;
import org.spongepowered.asm.mixin.extensibility.IMixinConfigPlugin;
import org.spongepowered.asm.mixin.extensibility.IMixinInfo;

import java.util.List;
import java.util.Set;

/**
 * Drops VertexBufferMixin when Embeddium (or Rubidium, whose id it also declares) is installed: it already sets
 * _drawWithShader's samplers without the per-draw names, through a ModifyConstant on the same loop bound, and only
 * one of the two can replace it.
 */
public final class CoreMixinPlugin implements IMixinConfigPlugin {

    private boolean samplersSetElsewhere;

    @Override
    public void onLoad(String mixinPackage) {
        LoadingModList mods = LoadingModList.get();
        samplersSetElsewhere = mods != null
                && (mods.getModFileById("embeddium") != null || mods.getModFileById("rubidium") != null);
    }

    @Override
    public boolean shouldApplyMixin(String targetClassName, String mixinClassName) {
        return !(samplersSetElsewhere && mixinClassName.endsWith(".VertexBufferMixin"));
    }

    @Override public String getRefMapperConfig() { return null; }
    @Override public void acceptTargets(Set<String> myTargets, Set<String> otherTargets) {}
    @Override public List<String> getMixins() { return null; }
    @Override public void preApply(String targetClassName, ClassNode targetClass, String mixinClassName, IMixinInfo mixinInfo) {}
    @Override public void postApply(String targetClassName, ClassNode targetClass, String mixinClassName, IMixinInfo mixinInfo) {}
}
