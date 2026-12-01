package net.tunamods.customglint.module.guide.client;

import net.minecraft.client.Minecraft;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.neoforge.client.event.RegisterPictureInPictureRenderersEvent;

public final class GlintGuideClient {
    private GlintGuideClient() {}

    public static void register(IEventBus modEventBus) {
        modEventBus.addListener((RegisterPictureInPictureRenderersEvent event) ->
                event.register(GuideTurningItemRenderer.State.class, GuideTurningItemRenderer::new));
    }

    public static void open() {
        Minecraft.getInstance().gui.setScreen(new GlintGuideScreen());
    }
}
