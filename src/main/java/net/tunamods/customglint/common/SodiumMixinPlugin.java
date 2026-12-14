package net.tunamods.customglint.common;

/**
 * Applies custom_glint.sodium.mixins.json only with Sodium installed: those mixins implement Sodium's
 * VertexBufferWriter, which isn't there without it.
 */
public final class SodiumMixinPlugin extends ModGatedMixinPlugin {

    private boolean sodium;

    @Override
    public void onLoad(String mixinPackage) {
        sodium = loaded("sodium");
    }

    @Override
    public boolean shouldApplyMixin(String targetClassName, String mixinClassName) {
        return sodium;
    }
}
