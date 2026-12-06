package net.tunamods.customglint.module.client;

import net.minecraft.Util;
import net.minecraft.client.Minecraft;
import net.tunamods.customglint.module.ModConfigPaths;
import net.tunamods.customglint.module.blueprint.TrimJson;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * This client's own saved trims ({@code config/glint-and-glamour/trims/*.json}), each name with its name color, for
 * the Import lists of the wand editor and the Glint Table. The folder is read off the render thread: reading every
 * file for its name color stalled the frame the picker opened on. A list shows the last scan and rebuilds when
 * {@link #version()} moves.
 */
public final class PersonalTrims {
    private PersonalTrims() {}

    // name to name color (TrimJson.NO_NAME_COLOR when unset), sorted by name. Replaced whole, on the render thread.
    private static Map<String, Integer> trims = Map.of();
    private static int version;
    private static boolean scanning, again;

    public static Map<String, Integer> get() {
        return trims;
    }

    public static int version() {
        return version;
    }

    /** Read the folder again. A call during a scan queues one more, so a change made meanwhile isn't missed. */
    public static void rescan() {
        if (scanning) {
            again = true;
            return;
        }
        scanning = true;
        Util.ioPool().execute(() -> {
            Map<String, Integer> found = read();
            Minecraft.getInstance().execute(() -> {
                trims = found;
                version++;
                scanning = false;
                if (again) {
                    again = false;
                    rescan();
                }
            });
        });
    }

    /** Drop a trim whose file was just deleted, without waiting on a rescan. */
    public static void forget(String name) {
        if (!trims.containsKey(name)) return;
        Map<String, Integer> next = new LinkedHashMap<>(trims);
        next.remove(name);
        trims = Collections.unmodifiableMap(next);
        version++;
    }

    private static Map<String, Integer> read() {
        Map<String, Integer> out = new LinkedHashMap<>();
        Path dir = ModConfigPaths.TRIMS_DIR;
        if (!Files.exists(dir)) return Map.of();
        try (var stream = Files.list(dir)) {
            stream.filter(p -> p.toString().endsWith(".json"))
                  .sorted()
                  .forEach(p -> out.put(p.getFileName().toString().replace(".json", ""), TrimJson.nameRgbOf(p)));
        } catch (Exception ignored) {
            // Unreadable folder: whatever was listed before the failure.
        }
        return Collections.unmodifiableMap(out);
    }
}
