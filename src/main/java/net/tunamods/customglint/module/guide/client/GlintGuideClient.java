package net.tunamods.customglint.module.guide.client;

import net.minecraft.client.Minecraft;
import net.minecraft.commands.Commands;
import net.minecraft.network.chat.ClickEvent;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.Style;
import net.minecraftforge.client.event.RegisterClientCommandsEvent;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.event.TickEvent;
import net.tunamods.customglint.module.ModConfigPaths;

import javax.annotation.Nullable;
import java.io.IOException;
import java.nio.file.Path;

public final class GlintGuideClient {
    private GlintGuideClient() {}

    private static final Path EXPORT_DIR = ModConfigPaths.CONFIG_DIR.resolve("guide-export");

    @Nullable private static GlintGuideScreen.PictureExport running;

    public static void register() {
        MinecraftForge.EVENT_BUS.addListener(GlintGuideClient::onRegisterCommands);
        MinecraftForge.EVENT_BUS.addListener(GlintGuideClient::onRenderTick);
    }

    public static void open() {
        Minecraft.getInstance().setScreen(new GlintGuideScreen());
    }

    private static void onRegisterCommands(RegisterClientCommandsEvent event) {
        event.getDispatcher().register(Commands.literal("glintguide")
                .then(Commands.literal("export").executes(ctx -> { export(); return 1; })));
    }

    // Next loop turn, outside the command, so nothing the chat screen is doing is drawn into the pictures.
    private static void export() {
        Minecraft mc = Minecraft.getInstance();
        mc.tell(() -> {
            if (running != null) {
                say("An export is already running.");
                return;
            }
            try {
                running = GlintGuideScreen.PictureExport.start(EXPORT_DIR);
                say("Recording " + running.pages() + " pages, the longest GIF " + running.seconds()
                        + " seconds. Glints in the world stand still until it is done.");
            } catch (IOException e) {
                say("Export failed: " + e.getMessage());
            }
        });
    }

    // At the end of a rendered frame, once per frame: the chromatic slicks a step asks for are baked at the start of
    // the next one, at the moment the step left the glint clock on.
    private static void onRenderTick(TickEvent.RenderTickEvent event) {
        if (event.phase != TickEvent.Phase.END || running == null) return;
        GlintGuideScreen.PictureExport export = running;
        try {
            if (!export.step()) return;
            Minecraft.getInstance().gui.getChat().addMessage(Component.literal("[glint guide] "
                    + export.pages() + " GIFs and PNGs written to ")
                    .append(Component.literal(EXPORT_DIR.toString()).setStyle(Style.EMPTY
                            .withUnderlined(true)
                            .withClickEvent(new ClickEvent(ClickEvent.Action.OPEN_FILE, EXPORT_DIR.toString())))));
            finish();
        } catch (IOException | RuntimeException e) {
            say("Export failed: " + e);
            finish();
        }
    }

    private static void finish() {
        if (running != null) running.close();
        running = null;
    }

    private static void say(String text) {
        Minecraft.getInstance().gui.getChat().addMessage(Component.literal("[glint guide] " + text));
    }
}
