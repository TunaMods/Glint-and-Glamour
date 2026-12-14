package net.tunamods.customglint.common.client;

import net.minecraft.server.packs.resources.ResourceManager;
import net.minecraft.server.packs.resources.ResourceManagerReloadListener;
import net.neoforged.bus.api.EventPriority;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.neoforge.client.event.ContainerScreenEvent;
import net.neoforged.neoforge.client.event.RegisterClientReloadListenersEvent;
import net.neoforged.neoforge.client.event.RenderFrameEvent;
import net.neoforged.neoforge.client.event.RenderGuiEvent;
import net.neoforged.neoforge.client.event.RenderLevelStageEvent;
import net.neoforged.neoforge.client.event.RenderTooltipEvent;
import net.neoforged.neoforge.client.event.ScreenEvent;
import net.neoforged.neoforge.common.NeoForge;
import net.tunamods.customglint.common.CustomGlintApiMod;

/**
 * Client-only initialization for {@code customglint_api}. Reached from
 * {@link CustomGlintApiMod} behind a {@code FMLEnvironment.dist == Dist.CLIENT} guard, so the JVM
 * never resolves {@link CustomGlintRenderer} or any client-only event class on a dedicated server.
 */
public final class CustomGlintClientInit {
    private CustomGlintClientInit() {}

    public static void run(IEventBus modEventBus) {
        modEventBus.addListener(CustomGlintClientInit::onRegisterClientReloadListeners);
        modEventBus.addListener(GlowOutlineRenderer::registerShaders);
        modEventBus.addListener(CustomGlintRenderer::registerShaders);
        GlintProfilerClient.init();

        // Release the glow-outline offscreen targets + silhouette RT caches on resource reload, so
        // they aren't pinned for the whole session.
        CustomGlintRenderer.additionalReloadCleanup.add(GlowOutlineRenderer::release);

        // Reset the glow-outline per-frame capture queue + id counter. RenderFrameEvent.Pre fires once per
        // rendered frame regardless of shader pack or batched-render plumbing, which is what we need.
        NeoForge.EVENT_BUS.addListener((RenderFrameEvent.Pre event) -> {
            GlintGpuTimer.poll();
            CustomGlintRenderer.beginGlintFrame();
            GlowOutlineRenderer.beginFrame();
            EntityGlintRender.beginFrame();
        });

        // JEI (and other overlays) draw their ingredient-list icons in ScreenEvent.Render.Post, AFTER the
        // container screen's own batched-glint drains (AbstractContainerScreenMixin, before its tooltip). Those
        // overlay icons route their glint into the same batched source but nothing drained it there, so it drew
        // a frame late at the wrong depth, so the icons looked blank. Drain once more at LOWEST priority, after
        // JEI's own Render.Post handler has drawn (and depth-committed) its icons; a no-op when the batch is
        // empty (every non-overlay screen already drained it).
        NeoForge.EVENT_BUS.addListener(EventPriority.LOWEST, (ScreenEvent.Render.Post event) -> {
            CustomGlintRenderer.drainGuiGlint();
            GlowOutlineRenderer.drainGui();
        });

        // GUI glow rings drain once per GUI context. drainGui is a no-op on an empty queue, so the hooks never
        // double-drain:
        //   - container foreground runs before the screen's tooltips and dragged item, keeping the ring under them
        //   - screen post (above, after JEI's overlay) covers other screens and a dragged glowing item
        //   - the HUD post covers the hotbar
        //   - tooltip pre covers screens like JEI's recipe view, whose screen-post drain runs after their tooltip
        NeoForge.EVENT_BUS.addListener((ContainerScreenEvent.Render.Foreground event) ->
                GlowOutlineRenderer.drainGui());
        // LOWEST, after the other HUD listeners. Gnetum on NeoForge caches a lambda listener like this one as a HUD
        // element and runs it only on its own pass, so the hotbar's rings drained into its cached framebuffer every
        // few frames and were dropped in between; with icons queued it takes itself out of the cache.
        NeoForge.EVENT_BUS.addListener(EventPriority.LOWEST, (RenderGuiEvent.Post event) -> {
            if (GlowOutlineRenderer.hasGuiJobs()) GnetumHudCompat.disableHudCachingForCurrentElement();
            GlowOutlineRenderer.drainGui();
        });
        NeoForge.EVENT_BUS.addListener((RenderTooltipEvent.Pre event) ->
                GlowOutlineRenderer.drainGui());

        // Drain world-space item glow outlines after weather, where the live world projection /
        // modelview still match what the items were drawn with (the camera modelview hasn't been
        // popped yet) and the opaque scene depth is committed for the occlusion test.
        //
        // Under an Iris/Oculus shader pack the pack's own scene composite runs AFTER this stage and would
        // overwrite a ring drawn here, so only ACCUMULATE the mask now and defer the composite to
        // LevelRenderer.renderLevel TAIL (LevelRendererMixin → compositeWorld), after the pack composites
        // to the main target. Off-pack, do the whole drain immediately as before.
        NeoForge.EVENT_BUS.addListener((RenderLevelStageEvent event) -> {
            if (event.getStage() == RenderLevelStageEvent.Stage.AFTER_WEATHER) {
                if (CustomGlintRenderer.isShaderPackActive()) {
                    GlowOutlineRenderer.accumulateWorld();
                    // Chromatic can't draw in-phase under a pack; render the slick into its own target now
                    // (matrices live, scene depth committed) and defer the blit to renderLevel TAIL.
                    GlowOutlineRenderer.accumulateChromaticWorld();
                } else {
                    GlowOutlineRenderer.drainWorld();
                }
            }
        });
    }

    private static void onRegisterClientReloadListeners(RegisterClientReloadListenersEvent event) {
        event.registerReloadListener((ResourceManagerReloadListener) (ResourceManager manager) ->
                CustomGlintRenderer.clearTextures());
    }
}
