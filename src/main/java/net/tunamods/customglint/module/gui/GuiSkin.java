package net.tunamods.customglint.module.gui;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.renderer.RenderPipelines;
import net.minecraft.resources.Identifier;
import net.tunamods.customglint.common.CustomGlint;

import java.util.Locale;

/** What the Glint Table's and the wand editor's skins share: the background PNG, the bevel palette and the button colors. */
abstract class GuiSkin {

    final String name;
    final Identifier bgTexture;

    int guiFace, guiLight, guiShadow, guiBorder;
    int btnHover, btnDisabled;
    int labelHdr, costOk, costBad;

    // The background is assets/customglint/textures/gui/<texturePrefix><name in lower case>.png
    GuiSkin(String name, String texturePrefix) {
        this.name = name;
        this.bgTexture = CustomGlint.res("textures/gui/" + texturePrefix + name.toLowerCase(Locale.ROOT) + ".png");
    }

    void windowPanel(GuiGraphicsExtractor g, int x, int y, int w, int h) {
        g.blit(RenderPipelines.GUI_TEXTURED, bgTexture, x, y, 0f, 0f, w, h, w, h);
    }

    void raised(GuiGraphicsExtractor g, int x, int y, int w, int h, int face) {
        g.fill(x, y, x + w, y + h, guiBorder);
        g.fill(x + 1, y + 1, x + w - 1, y + h - 1, face);
        g.fill(x + 1, y + 1, x + w - 1, y + 2, guiLight);
        g.fill(x + 1, y + 1, x + 2, y + h - 1, guiLight);
        g.fill(x + 1, y + h - 2, x + w - 1, y + h - 1, guiShadow);
        g.fill(x + w - 2, y + 1, x + w - 1, y + h - 1, guiShadow);
    }

    // Warm every skin's background PNG so cycling skins in-menu doesn't trigger a first-time cold load
    // (disk read + PNG decode + GPU upload) mid-interaction. Idempotent, getTexture caches after the
    // first load, so this only does work the first time the screen is opened in a session.
    static void preloadTextures(GuiSkin[] all) {
        for (GuiSkin s : all) Minecraft.getInstance().getTextureManager().getTexture(s.bgTexture);
    }

    static int indexOf(GuiSkin[] all, GuiSkin skin) {
        for (int i = 0; i < all.length; i++) if (all[i] == skin) return i;
        return 0;
    }
}
