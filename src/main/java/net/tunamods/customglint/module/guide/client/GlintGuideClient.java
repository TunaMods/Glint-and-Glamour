package net.tunamods.customglint.module.guide.client;

import net.minecraft.client.Minecraft;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.neoforge.client.event.RegisterPictureInPictureRenderersEvent;

public final class GlintGuideClient {
    private GlintGuideClient() {}

    public static void register(IEventBus modEventBus) {
        // The turning block on a block page draws through its own picture-in-picture renderer.
        modEventBus.addListener((RegisterPictureInPictureRenderersEvent event) ->
                event.register(GuideBlockRenderer.State.class, GuideBlockRenderer::new));
    }

    public static void open() {
        Minecraft.getInstance().setScreen(new GlintGuideScreen());
    }
}
