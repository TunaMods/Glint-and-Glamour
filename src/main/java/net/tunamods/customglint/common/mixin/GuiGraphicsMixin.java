package net.tunamods.customglint.common.mixin;

import net.minecraft.client.gui.GuiGraphics;
import net.tunamods.customglint.common.client.GlowOutlineRenderer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Drains the queued chromatic GUI overlays at the RETURN of {@link GuiGraphics#flush()}, where the icons have just
 * been drawn to the main target and RenderSystem still holds the GUI ortho projection / modelview they drew under.
 * Empty queue = instant no-op, so the many non-item flushes (text, blits) cost nothing. The GUI glow rings drain
 * once per GUI context instead (CustomGlintClientInit).
 *
 * <p>TRIED (1.21.1, 2026-12-04) porting 1.20.1's once-per-GUI-context drain (container foreground, screen post, HUD
 * post, tooltip pre): the ring drew after the slot's item count and over it, and the hotbar rings flickered or stayed
 * gone until an inventory opened. Gnetum draws the HUD into its own cached framebuffer; draining here puts the ring in
 * that framebuffer with its icon, and a RenderGuiEvent.Post drain draws outside it.
 *
 * <p>Ported again the same day with what 1.20.1 had and the first port lacked: GnetumHudCompat takes a glowing icon's
 * HUD element out of Gnetum's cache, and the HUD drain listener takes itself out too (NeoForge's Gnetum caches lambda
 * listeners, Forge's ran them every frame). The ring depth-tests at its icon's z, so the count stays over it in any
 * draw order.
 */
@Mixin(GuiGraphics.class)
public class GuiGraphicsMixin {

    @Inject(method = "flush", at = @At("RETURN"), require = 0, remap = false)
    private void cg_drainChromaticGui(CallbackInfo ci) {
        // Chromatic GUI icons can't draw in-phase under a shader pack; drain their post-Iris overlay here,
        // while the GUI ortho matrices are still live. No-op off-pack / when nothing was captured.
        GlowOutlineRenderer.drainChromaticGui();
    }
}
