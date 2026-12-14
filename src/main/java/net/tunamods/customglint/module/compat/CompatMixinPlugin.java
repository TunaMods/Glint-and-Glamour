package net.tunamods.customglint.module.compat;

import net.minecraftforge.fml.loading.LoadingModList;
import org.objectweb.asm.tree.ClassNode;
import org.spongepowered.asm.mixin.extensibility.IMixinConfigPlugin;
import org.spongepowered.asm.mixin.extensibility.IMixinInfo;

import java.util.List;
import java.util.Set;

/**
 * Drops a compat module's mixins on vanilla classes when its mod is absent. A mixin on the mod's own class is a
 * Pseudo one and never applies without it, but one on a vanilla class (the Mekanism and Artifacts foil-buffer wraps)
 * would be injected for everyone and cost every foil-buffer call. The mod id is the config's package segment:
 * ...module.compat.<modid>.mixin.
 */
public final class CompatMixinPlugin implements IMixinConfigPlugin {

    private static final String COMPAT_PACKAGE = "net.tunamods.customglint.module.compat.";

    private boolean modPresent = true;

    @Override
    public void onLoad(String mixinPackage) {
        if (!mixinPackage.startsWith(COMPAT_PACKAGE)) return;
        String rest = mixinPackage.substring(COMPAT_PACKAGE.length());
        int dot = rest.indexOf('.');
        String modId = dot < 0 ? rest : rest.substring(0, dot);
        modPresent = LoadingModList.get().getModFileById(modId) != null;
    }

    @Override
    public boolean shouldApplyMixin(String targetClassName, String mixinClassName) {
        // A mixin on the mod's own class needs no gate, and leaving it alone keeps this plugin from ever
        // being the reason one of those fails to apply.
        return modPresent || !targetClassName.startsWith("net.minecraft.");
    }

    @Override public String getRefMapperConfig() { return null; }
    @Override public void acceptTargets(Set<String> myTargets, Set<String> otherTargets) {}
    @Override public List<String> getMixins() { return null; }
    @Override public void preApply(String targetClassName, ClassNode targetClass, String mixinClassName, IMixinInfo mixinInfo) {}
    @Override public void postApply(String targetClassName, ClassNode targetClass, String mixinClassName, IMixinInfo mixinInfo) {}
}
