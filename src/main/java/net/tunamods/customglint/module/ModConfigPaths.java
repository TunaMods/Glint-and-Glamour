package net.tunamods.customglint.module;

import com.mojang.logging.LogUtils;
import net.neoforged.fml.loading.FMLPaths;
import org.slf4j.Logger;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * Every path the server (shared blueprints, {@code /glint export}) and the client GUI (import lists) use resolves
 * through here, so the two can never drift apart: if they pointed at different folders the import lists would
 * silently go empty. Server-safe.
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

    // A failed move (locked file, cross-device) leaves the old files where they are, and the new folder starts empty.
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
