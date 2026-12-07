package net.tunamods.customglint.module;

import com.mojang.logging.LogUtils;
import net.neoforged.fml.loading.FMLPaths;
import org.slf4j.Logger;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * Every path the server (shared blueprints, {@code /glint export}) and the client GUI (import lists,
 * {@code GlintGuiConfig}) use resolves through here, so the two can never drift apart: if they pointed at
 * different folders the import lists would silently go empty. Server-safe.
 */
public final class ModConfigPaths {
    private ModConfigPaths() {}

    private static final Logger LOGGER = LogUtils.getLogger();

    // The game's config folder, not the working directory's: a launcher or server script can start the game
    // from another folder.
    public static final Path CONFIG_DIR = FMLPaths.CONFIGDIR.get().resolve("glint-and-glamour").toAbsolutePath();
    public static final Path TRIMS_DIR = CONFIG_DIR.resolve("trims");
    // Pre-1.7.0 installs kept everything here.
    private static final Path LEGACY_DIR = FMLPaths.CONFIGDIR.get().resolve("customglint").toAbsolutePath();

    public static Path trimFile(String name) {
        return TRIMS_DIR.resolve(name + ".json");
    }

    // The inverse of trimFile. Only the extension goes: a name may hold ".json" itself.
    public static String trimName(Path file) {
        String fileName = file.getFileName().toString();
        return fileName.endsWith(".json") ? fileName.substring(0, fileName.length() - ".json".length()) : fileName;
    }

    public static Path guiProperties() {
        return CONFIG_DIR.resolve("gui.properties");
    }

    /**
     * One-time rename of the old {@code config/customglint/} folder to {@code config/glint-and-glamour/}.
     * No-op once migrated (or on a fresh install). Runs on both physical sides during common setup, before
     * anything reads the folder. Best-effort: if the move fails (locked file, cross-device), the new folder
     * is created empty by whichever caller needs it and the old files are left untouched.
     */
    public static void migrateLegacy() {
        try {
            if (Files.isDirectory(LEGACY_DIR) && !Files.exists(CONFIG_DIR)) {
                Files.createDirectories(CONFIG_DIR.getParent());
                Files.move(LEGACY_DIR, CONFIG_DIR);
                LOGGER.info("Migrated config folder {} -> {}", LEGACY_DIR, CONFIG_DIR);
            }
        } catch (IOException e) {
            LOGGER.warn("Could not migrate {} to {}: {}", LEGACY_DIR, CONFIG_DIR, e.toString());
        }
    }
}
