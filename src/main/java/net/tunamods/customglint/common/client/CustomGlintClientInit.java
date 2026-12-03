package net.tunamods.customglint.common.client;

import net.minecraft.server.packs.resources.ResourceManager;
import net.minecraft.server.packs.resources.ResourceManagerReloadListener;
import net.minecraftforge.client.event.ContainerScreenEvent;
import net.minecraftforge.client.event.RegisterClientReloadListenersEvent;
import net.minecraftforge.client.event.RenderGuiEvent;
import net.minecraftforge.client.event.RenderLevelStageEvent;
import net.minecraftforge.client.event.RenderTooltipEvent;
import net.minecraftforge.client.event.ScreenEvent;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.event.TickEvent;
import net.minecraftforge.eventbus.api.EventPriority;
import net.minecraftforge.fml.ModList;
import net.minecraftforge.fml.javafmlmod.FMLJavaModLoadingContext;
import net.tunamods.customglint.common.CustomGlintApiMod;

/** Reached through DistExecutor, so a dedicated server never loads it. */
public final class CustomGlintClientInit {
    private CustomGlintClientInit() {}

    public static void run() {
        FMLJavaModLoadingContext.get().getModEventBus().addListener(CustomGlintClientInit::onRegisterClientReloadListeners);
        FMLJavaModLoadingContext.get().getModEventBus().addListener(GlowOutlineRenderer::registerShaders);
        FMLJavaModLoadingContext.get().getModEventBus().addListener(CustomGlintRenderer::registerShaders);

        CustomGlintRenderer.additionalReloadCleanup.add(GlowOutlineRenderer::release);

        GlintProfilerClient.init();
        CustomGlintRenderer.registerGauges();
        GlowOutlineRenderer.registerGauges();
        ChromaticTextureBaker.registerGauges();

        // RenderTickEvent.START fires once per rendered frame, whatever the shader pack or batching.
        MinecraftForge.EVENT_BUS.addListener((TickEvent.RenderTickEvent event) -> {
            if (event.phase == TickEvent.Phase.START) {
                CustomGlintRenderer.pendingFrameStencilClear = true;
                CustomGlintRenderer.resetStencilSlots();
                CustomGlintRenderer.beginGlintFrame();
                CustomGlintRenderer.setRenderingWorld(false);
                GlowOutlineRenderer.beginFrame();
                EntityGlintRender.beginFrame();
                // Re-bake each chromatic slick drawn last frame at the current time. Has to be here rather than
                // lazily at first use: the bake binds our own chromatic program, and Iris colour-masks a
                // non-ExtendedShader to nothing once the level pass owns the phase. This runs before that.
                ChromaticTextureBaker.bakeFrame();
            }
        });

        // Off a pack the world ring drains here, where the world matrices and scene depth still match the items.
        // Under a pack it drains at renderLevel RETURN (LevelRendererMixin), where the live projection is already
        // GUI ortho, so the projection is snapshotted here every frame.
        MinecraftForge.EVENT_BUS.addListener((RenderLevelStageEvent event) -> {
            if (event.getStage() == RenderLevelStageEvent.Stage.AFTER_WEATHER) {
                GlowOutlineRenderer.snapshotWorldProjection();
                if (!CustomGlintRenderer.isShaderPackActive()) {
                    GlowOutlineRenderer.drainWorld();
                }
            }
        });

        // GUI rings drain once per GUI context. drainGui is a no-op on an empty queue, so the hooks never double-drain:
        //   - container foreground runs before the screen's tooltips and dragged item, keeping the ring under them
        //   - screen post covers other screens (the wand preview) and a dragged glowing item
        //   - the HUD post below covers the hotbar
        //   - tooltip pre covers screens like JEI's recipe view, whose screen-post drain runs after their tooltip
        MinecraftForge.EVENT_BUS.addListener((ContainerScreenEvent.Render.Foreground event) ->
                GlowOutlineRenderer.drainGui());
        MinecraftForge.EVENT_BUS.addListener((ScreenEvent.Render.Post event) ->
                GlowOutlineRenderer.drainGui());
        // LOWEST, after EnhancedVisuals' own RenderGuiEvent.Post: its PostChain rewrites the main target, and an
        // offscreen target bound before it turns the screen black.
        boolean enhancedVisuals = ModList.get().isLoaded("enhancedvisuals");
        MinecraftForge.EVENT_BUS.addListener(EventPriority.LOWEST,
                (RenderGuiEvent.Post event) -> {
                    GlowOutlineRenderer.drainGui();
                    if (enhancedVisuals) GlowOutlineRenderer.forceMainAlphaOpaque();
                });
        MinecraftForge.EVENT_BUS.addListener((RenderTooltipEvent.Pre event) ->
                GlowOutlineRenderer.drainGui());
    }

    private static void onRegisterClientReloadListeners(RegisterClientReloadListenersEvent event) {
        // Anonymous class, not a lambda: the interface method is m_6213_ at runtime, and a lambda's generated class
        // implements the named one, which throws AbstractMethodError.
        event.registerReloadListener(new ResourceManagerReloadListener() {
            @Override
            public void onResourceManagerReload(ResourceManager manager) {
                CustomGlintRenderer.clearTextures();
            }
        });
    }
}
