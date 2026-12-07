package net.tunamods.customglint.module.gui;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.gui.narration.NarratedElementType;
import net.minecraft.client.gui.narration.NarrationElementOutput;
import net.minecraft.client.sounds.SoundManager;
import net.minecraft.network.chat.Component;
import net.tunamods.customglint.common.CustomGlint;
import net.tunamods.customglint.module.client.GlintGuiConfig;

import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.function.Function;
import java.util.function.IntConsumer;
import java.util.function.IntSupplier;
import java.util.function.Supplier;
import net.minecraft.client.gui.GuiGraphics;

final class GlintGuiWidgets {
    private GlintGuiWidgets() {}

    static float stepUp(float v) {
        float nv = v < 1.0f ? v + 0.10f : v + 0.5f;
        return Math.min(CustomGlint.STEP_MAX, Math.round(nv * 100f) / 100f);
    }

    static float stepDown(float v) {
        float nv = v <= 1.0f ? v - 0.10f : v - 0.5f;
        return Math.max(CustomGlint.STEP_MIN, Math.round(nv * 100f) / 100f);
    }

    // A hex box's "RRGGBB" as 0xRRGGBB, or -1 until it holds six hex digits. Integer.parseInt alone takes a sign,
    // so "-12345" read as a negative colour.
    static int parseHex6(String s) {
        if (s.length() != 6) return -1;
        int rgb = 0;
        for (int i = 0; i < 6; i++) {
            int digit = Character.digit(s.charAt(i), 16);
            if (digit < 0) return -1;
            rgb = rgb << 4 | digit;
        }
        return rgb;
    }

    static Supplier<String> fixed(String key) {
        String s = Component.translatable(key).getString();
        return () -> s;
    }

    // Rebuilt only when its state changes, so a button doesn't re-translate every frame.
    static <K> Supplier<String> follow(Supplier<K> state, Function<K, String> text) {
        return new Supplier<>() {
            private boolean built;
            private K last;
            private String value;

            @Override
            public String get() {
                K k = state.get();
                if (!built || !Objects.equals(k, last)) {
                    last = k;
                    value = text.apply(k);
                    built = true;
                }
                return value;
            }
        };
    }

    static String fmtVal(float v) {
        return v == Math.rint(v) ? String.valueOf((int) v) : String.format(Locale.ROOT, "%.2f", v).replaceAll("0+$", "");
    }

    // A one-line message centred on cx, raised to z so item icons don't cover it.
    static void drawMessage(GuiGraphics g, Font font, Component msg, int cx, int ty, int z) {
        int tw = font.width(msg);
        g.pose().pushPose();
        g.pose().translate(0, 0, z);
        g.fill(cx - tw / 2 - 3, ty - 2, cx + tw / 2 + 3, ty + 10, 0xE0000000);
        g.drawString(font, msg, cx - tw / 2, ty, 0xFFFFFFFF, false);
        g.pose().popPose();
    }

    /** The push button both screens use: its label, text color and face color are read every frame, so a
     *  button can follow the state it controls; a press hands over the mouse button, for the ones where a
     *  right-click steps backwards. Each screen subclasses it for the one thing that differs, how its skin
     *  draws the face. */
    abstract static class BevelButton extends AbstractWidget {
        protected final Supplier<String> label;
        protected final IntSupplier textColor;
        protected final IntSupplier faceColor;
        protected final int textDy;
        private final IntConsumer onPress;
        private final boolean rightToo;
        Supplier<List<Component>> tooltip; // hover tooltip lines, or null for none

        BevelButton(int x, int y, int w, int h, int textDy, boolean rightToo,
                    Supplier<String> label, IntSupplier textColor, IntSupplier faceColor, IntConsumer onPress) {
            super(x, y, w, h, Component.empty());
            this.label = label; this.textColor = textColor; this.faceColor = faceColor;
            this.textDy = textDy; this.onPress = onPress; this.rightToo = rightToo;
        }

        @Override
        public boolean mouseClicked(double mxd, double myd, int button) {
            if (!active || !visible) return false;
            if (button != 0 && !(rightToo && button == 1)) return false;
            if (!isMouseOver(mxd, myd)) return false;
            playDownSound(Minecraft.getInstance().getSoundManager());
            onPress.accept(button);
            return true;
        }

        @Override
        public void playDownSound(SoundManager soundManager) {
            if (GlintGuiConfig.sound()) super.playDownSound(soundManager);
        }

        @Override
        protected void updateWidgetNarration(NarrationElementOutput out) {
            out.add(NarratedElementType.TITLE, Component.literal(label.get()));
        }
    }

    // 7x8, from the top-left. The font has no trash glyph.
    static void drawTrashIcon(GuiGraphics g, int x, int y, int color) {
        g.fill(x + 2, y, x + 5, y + 1, color);          // handle nub
        g.fill(x, y + 1, x + 7, y + 2, color);          // lid
        g.fill(x + 1, y + 3, x + 6, y + 8, color);      // can body
        int slot = 0xEE111111;                          // stripes cut back to the panel colour
        g.fill(x + 2, y + 4, x + 3, y + 7, slot);
        g.fill(x + 4, y + 4, x + 5, y + 7, slot);
    }
}
