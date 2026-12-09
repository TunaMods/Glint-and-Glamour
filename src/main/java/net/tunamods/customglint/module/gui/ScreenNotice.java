package net.tunamods.customglint.module.gui;

import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.network.chat.Component;
import net.minecraft.util.Util;

import javax.annotation.Nullable;

/** A confirmation line drawn over an open screen for a couple of seconds. An action bar message would sit behind the GUI. */
final class ScreenNotice {
    private static final long SHOWN_MILLIS = 2500L;

    @Nullable private Component text;
    private long until;

    void show(Component c) {
        text = c;
        until = Util.getMillis() + SHOWN_MILLIS;
    }

    void draw(GuiGraphicsExtractor g, Font font, int cx, int y) {
        if (text == null || Util.getMillis() >= until) return;
        int tw = font.width(text);
        g.fill(cx - tw / 2 - 3, y - 2, cx + tw / 2 + 3, y + 10, 0xE0000000);
        g.text(font, text, cx - tw / 2, y, 0xFFFFFFFF, false);
    }
}
