package net.tunamods.customglint.module.guide.client;

import net.minecraft.client.Minecraft;

public final class GlintGuideClient {
    private GlintGuideClient() {}

    public static void open() {
        Minecraft.getInstance().gui.setScreen(new GlintGuideScreen());
    }
}