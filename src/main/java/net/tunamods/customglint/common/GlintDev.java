package net.tunamods.customglint.common;

import net.minecraftforge.fml.loading.FMLEnvironment;

/**
 * Whether the developer tools (/glintprofile, /glintguide) are registered at all: in a dev run, or in a built game
 * started with -Dcustomglint.dev=true in its Java arguments. Players never get them.
 */
public final class GlintDev {
    private GlintDev() {}

    public static boolean toolsEnabled() {
        return !FMLEnvironment.production || Boolean.getBoolean("customglint.dev");
    }
}
