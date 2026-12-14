package net.tunamods.customglint.module;

import com.mojang.logging.LogUtils;
import org.slf4j.Logger;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

/**
 * Every on-disk path the mod uses. Server and client both resolve through here, so they can't point at different
 * folders (the import lists would go empty). The folder carries the display name; the mod id stays customglint
 * everywhere else. Server-safe.
 */
public final class ModConfigPaths {
    private ModConfigPaths() {}

    private static final Logger LOGGER = LogUtils.getLogger();

    public static final Path CONFIG_DIR = Paths.get("config", "glint-and-glamour").toAbsolutePath();
    public static final Path TRIMS_DIR = CONFIG_DIR.resolve("trims");
    // the pre-1.7.0 folder
    private static final Path LEGACY_DIR = Paths.get("config", "customglint").toAbsolutePath();

    public static Path trimFile(String name) {
        return TRIMS_DIR.resolve(name + ".json");
    }

    public static Path guiProperties() {
        return CONFIG_DIR.resolve("gui.properties");
    }

    // Runs on both sides in common setup, before anything reads the folder. If the move fails (a locked file,
    // another drive) the old files stay where they are and the new folder is made empty when first needed.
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
