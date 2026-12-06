package net.tunamods.customglint.module.client;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Properties;

import javax.annotation.Nullable;

import net.tunamods.customglint.module.ModConfigPaths;

/**
 * The Glint GUI preferences (skins, click sound) in {@code gui.properties}. A plain properties file rather than a
 * {@code ModConfigSpec} so it needs no mod-container registration wiring; these are cosmetic, client-local toggles
 * that never sync.
 */
public final class GlintGuiConfig {
    private static final Path FILE = ModConfigPaths.guiProperties();

    @Nullable private static Properties props;
    private static boolean dirty;

    private GlintGuiConfig() {}

    private static synchronized Properties props() {
        if (props == null) {
            props = new Properties();
            try (InputStream in = Files.newInputStream(FILE)) {
                props.load(in);
            } catch (IOException ignored) {
                // First run / file absent: defaults apply.
            }
        }
        return props;
    }

    private static int getInt(String key, int def) {
        try {
            return Integer.parseInt(props().getProperty(key, Integer.toString(def)));
        } catch (NumberFormatException e) {
            return def;
        }
    }

    private static synchronized void set(String key, String value) {
        props().setProperty(key, value);
        dirty = true;
    }

    public static int wandSkin()            { return getInt("wandSkin", 0); }
    public static void setWandSkin(int i)    { set("wandSkin", Integer.toString(i)); }

    // Kept as a number as well as in the properties: the placed table's model asks on every getQuads, from the
    // chunk meshing threads, and a property lookup plus a parse per call (against a map another thread may be
    // writing) is no way to answer that.
    private static final int UNREAD = Integer.MIN_VALUE;
    private static volatile int tableSkin = UNREAD;

    public static int tableSkin() {
        int skin = tableSkin;
        if (skin == UNREAD) tableSkin = skin = getInt("tableSkin", 0);
        return skin;
    }

    public static void setTableSkin(int i) {
        tableSkin = i;
        set("tableSkin", Integer.toString(i));
    }

    public static boolean sound()           { return Boolean.parseBoolean(props().getProperty("sound", "true")); }
    public static void setSound(boolean on)  { set("sound", Boolean.toString(on)); }

    // Call when a Glint menu closes.
    public static synchronized void flush() {
        if (!dirty) return;
        try {
            Files.createDirectories(FILE.getParent());
            try (OutputStream out = Files.newOutputStream(FILE)) {
                props().store(out, "Custom Glints client GUI preferences");
            }
            dirty = false;
        } catch (IOException ignored) {
            // Non-fatal: a failed persist just means the choice doesn't survive this restart.
        }
    }
}
