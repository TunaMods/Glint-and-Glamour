package net.tunamods.customglint.module.gui;

import com.mojang.blaze3d.platform.InputConstants;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.gui.components.events.GuiEventListener;
import net.minecraft.client.gui.narration.NarratedElementType;
import net.minecraft.client.gui.narration.NarrationElementOutput;
import net.minecraft.client.input.MouseButtonEvent;
import net.minecraft.client.input.MouseButtonInfo;
import net.minecraft.client.sounds.SoundManager;
import net.minecraft.network.chat.Component;
import net.tunamods.customglint.common.client.GlintClientConfig;

import javax.annotation.Nullable;
import java.util.ArrayList;
import java.util.List;
import java.util.function.IntConsumer;
import java.util.function.IntSupplier;
import java.util.function.Supplier;

/**
 * The skinned button of the Glint Table and the wand editor. The skin, label, text colour and base face are pulled
 * live each frame from suppliers, so a button shows changing state without being recreated. Left-click only unless
 * {@code rightToo}; onPress gets the mouse button.
 */
final class BevelButton extends AbstractWidget {
    private final Supplier<? extends GuiSkin> skin;
    private final Supplier<String> label;
    private final IntSupplier textColor;
    private final IntSupplier faceColor;
    private final int textDy;
    private final IntConsumer onPress;
    private final boolean rightToo;
    @Nullable private Supplier<List<Component>> tooltip;

    BevelButton(Supplier<? extends GuiSkin> skin, int x, int y, int w, int h, int textDy, boolean rightToo,
                Supplier<String> label, IntSupplier textColor, IntSupplier faceColor, IntConsumer onPress) {
        super(x, y, w, h, Component.empty());
        this.skin = skin;
        this.label = label;
        this.textColor = textColor;
        this.faceColor = faceColor;
        this.textDy = textDy;
        this.onPress = onPress;
        this.rightToo = rightToo;
    }

    BevelButton tip(@Nullable Supplier<List<Component>> lines) {
        this.tooltip = lines;
        return this;
    }

    static List<Component> tipLines(String... keys) {
        List<Component> lines = new ArrayList<>(keys.length);
        for (String k : keys) lines.add(Component.translatable(k));
        return lines;
    }

    // The tooltip of the visible button under the mouse, or null.
    @Nullable
    static List<Component> hoveredTip(List<? extends GuiEventListener> children, int mx, int my) {
        for (GuiEventListener child : children) {
            if (!(child instanceof BevelButton b) || b.tooltip == null || !b.visible) continue;
            if (mx < b.getX() || mx >= b.getX() + b.getWidth() || my < b.getY() || my >= b.getY() + b.getHeight()) continue;
            List<Component> lines = b.tooltip.get();
            if (!lines.isEmpty()) return lines;
        }
        return null;
    }

    @Override
    protected void extractWidgetRenderState(GuiGraphicsExtractor g, int mx, int my, float a) {
        GuiSkin s = skin.get();
        s.raised(g, getX(), getY(), getWidth(), getHeight(), active && isHovered() ? s.btnHover : faceColor.getAsInt());
        Font font = Minecraft.getInstance().font;
        String text = label.get();
        g.text(font, text, getX() + (getWidth() - font.width(text)) / 2, getY() + textDy, textColor.getAsInt(), false);
    }

    @Override
    protected boolean isValidClickButton(MouseButtonInfo info) {
        return info.button() == InputConstants.MOUSE_BUTTON_LEFT || (rightToo && info.button() == InputConstants.MOUSE_BUTTON_RIGHT);
    }

    @Override
    public void onClick(MouseButtonEvent event, boolean doubleClick) {
        onPress.accept(event.button());
    }

    @Override
    public void playDownSound(SoundManager soundManager) {
        if (GlintClientConfig.glintTableSound()) super.playDownSound(soundManager);
    }

    @Override
    protected void updateWidgetNarration(NarrationElementOutput out) {
        out.add(NarratedElementType.TITLE, Component.literal(label.get()));
    }
}
