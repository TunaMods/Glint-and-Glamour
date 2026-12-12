package net.tunamods.customglint.common.mixin;

import net.minecraft.client.renderer.item.ItemModelResolver;
import net.minecraft.client.renderer.item.ItemStackRenderState;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.world.entity.ItemOwner;
import net.minecraft.world.item.ItemDisplayContext;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;
import net.tunamods.customglint.common.CustomGlint;
import net.tunamods.customglint.common.client.CgGlintHolder;
import net.tunamods.customglint.common.client.CustomGlintRenderer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.Arrays;

/**
 * Attaches the top item's glint {@link CustomGlint.Data} to its {@link ItemStackRenderState} when the
 * render state is (re)built. {@code updateForTopItem} clears then repopulates the reused render state,
 * so setting the glint at RETURN (null when the item has none) also resets stale state from the
 * previous item drawn through the same scratch object.
 */
@Mixin(ItemModelResolver.class)
public class ItemModelResolverMixin {

    @Inject(method = "updateForTopItem", at = @At("RETURN"), require = 0)
    private void cg_attachGlint(ItemStackRenderState output, ItemStack item, ItemDisplayContext displayContext,
            Level level, ItemOwner owner, int seed, CallbackInfo ci) {
        // One component read instead of read()/isGlowing()×N/getGlowColors()×N on the same stack, this
        // runs for every item render-state rebuild (mirrors EquipmentLayerRendererMixin's single readState).
        CustomGlint.GlintState state = CustomGlint.readStateForRender(item);
        CustomGlint.Data glint = state.data();
        boolean glowing = state.glowing();
        int[] glowColors = state.glowColors(); // never null; consumers null/empty-check either way
        CgGlintHolder holder = (CgGlintHolder) (Object) output;
        holder.customglint$setGlint(glint);
        CustomGlint.Data trimGlint = CustomGlint.readTrim(item);
        holder.customglint$setTrimGlint(trimGlint);
        holder.customglint$setTrimSprite(trimGlint != null && displayContext == ItemDisplayContext.GUI
                ? cg_trimSprite(output) : null);
        // Glow rides the carrier independently of the glint: a Glow-Trimmed item with no glint still
        // outlines. The deferred item draw reads these back off the ItemSubmit node to queue the ring.
        holder.customglint$setGlowing(glowing);
        holder.customglint$setGlowColors(glowColors);
        holder.customglint$setGlowSpeed(state.glowSpeed());
        holder.customglint$setGlowInterp(state.glowInterp());

        // A glinted GUI icon no wrapper claimed for the live flat overlay: a modded model type such as a
        // Sophisticated Backpack (flat items are claimed by CuboidItemModelWrapperMixin, shield and trident by
        // SpecialModelWrapperMixin). It takes the overlay too: the base icon bakes once and the glint scrolls
        // over it. It used to be marked animated instead, which re-baked the whole icon into the atlas every
        // frame to move a glint baked into it: 90 backpack icons cost 6.4 ms a frame that way against 0.9 ms
        // plain (suite 131214), a clear, the model's passes and 2340 vertices each. A model that marked itself
        // animated (an enchanted one, whose foil our glint replaces in the bake) is left to re-bake as it asked.
        if (glint != null && displayContext == ItemDisplayContext.GUI && !holder.customglint$isGuiGlintOverlay()
                && !output.isAnimated()) {
            holder.customglint$setGuiGlintOverlay(true);
        }

        // The GUI renders items into an atlas cached by getModelIdentity() (see GuiItemAtlas), the
        // glint is NOT part of vanilla's identity, so two items of the same base type + foil state
        // share one cached slot. Without this, giving a glinted item freezes the editor preview on
        // that config. Fold the glint config into the identity so each distinct look gets its own slot.
        if (glint != null || glowing) {
            // The state itself, a value-equal record: the String built from it every rebuild cost a few hundred
            // characters per glinted item per frame for the same equality.
            output.appendModelIdentityElement(state);
        }
    }

    private static TextureAtlasSprite cg_trimSprite(ItemStackRenderState output) {
        for (int i = 0; i < output.activeLayerCount; i++) {
            TextureAtlasSprite sprite = CustomGlintRenderer.itemTrimSprite(output.layers[i].quads);
            if (sprite != null) return sprite;
        }
        return null;
    }
}
