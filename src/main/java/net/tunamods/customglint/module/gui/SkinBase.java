package net.tunamods.customglint.module.gui;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.resources.ResourceLocation;
import net.tunamods.customglint.common.CustomGlint;

import java.util.Locale;

/** A skin is a background PNG plus the colours the screen draws over it, so one layout reads on a light or dark theme. */
abstract class SkinBase {

    final String name;

    // Frame / bevel palette copied into the screen when a skin is applied.
    int guiFace, guiLight, guiShadow, guiBorder;

    /** Background texture: the window frame and recesses. */
    ResourceLocation bgTexture;

    SkinBase(String name) {
        this.name = name;
    }

    static void assignTextures(SkinBase[] all, String prefix) {
        for (SkinBase s : all) {
            s.bgTexture = CustomGlint.res("textures/gui/" + prefix + s.name.toLowerCase(Locale.ROOT) + ".png");
        }
    }

    // So cycling skins in a menu doesn't cold-load one mid-click. getTexture caches, so only the session's first
    // open does any work.
    static void preloadTextures(SkinBase[] all) {
        for (SkinBase s : all) Minecraft.getInstance().getTextureManager().getTexture(s.bgTexture);
    }

    static <S extends SkinBase> S byIndex(S[] all, int i) {
        return all[Math.floorMod(i, all.length)];
    }

    static int indexOf(SkinBase[] all, SkinBase s) {
        for (int i = 0; i < all.length; i++) if (all[i] == s) return i;
        return 0;
    }

    static <S extends SkinBase> S step(S[] all, S current, int dir) {
        return byIndex(all, indexOf(all, current) + dir);
    }

    // The PNG is authored at the panel size.
    void windowPanel(GuiGraphics g, int x, int y, int w, int h) {
        g.blit(bgTexture, x, y, 0f, 0f, w, h, w, h);
    }

    /** A raised button / small panel with the given face color. */
    void raised(GuiGraphics g, int x, int y, int w, int h, int face) {
        g.fill(x, y, x + w, y + h, guiBorder);
        g.fill(x + 1, y + 1, x + w - 1, y + h - 1, face);
        g.fill(x + 1, y + 1, x + w - 1, y + 2, guiLight);
        g.fill(x + 1, y + 1, x + 2, y + h - 1, guiLight);
        g.fill(x + 1, y + h - 2, x + w - 1, y + h - 1, guiShadow);
        g.fill(x + w - 2, y + 1, x + w - 1, y + h - 1, guiShadow);
    }
}
