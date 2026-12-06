package net.tunamods.customglint.module.blueprint;

import net.minecraft.Util;
import net.minecraft.server.level.ServerPlayer;
import net.neoforged.neoforge.network.PacketDistributor;
import net.tunamods.customglint.module.ModConfigPaths;
import net.tunamods.customglint.module.network.GlintServerBlueprintsSyncPacket;
import org.jetbrains.annotations.Nullable;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.attribute.FileTime;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.WeakHashMap;

/**
 * The shared blueprint trims in the server's {@code config/glint-and-glamour/trims/*.json}. A dedicated server
 * syncs them to clients; in single-player the integrated server reads the folder the client reads. All I/O is
 * best-effort: a locked or unreadable file is skipped.
 */
public final class ServerBlueprints {
    private ServerBlueprints() {}

    // so an un-gated save can't fill the disk with files
    public static final int MAX_BLUEPRINTS = 1024;
    // One cap on disk and on the wire. A real trim is a few KB.
    public static final int MAX_BLUEPRINT_BYTES = 64 * 1024;

    public static Path dir() {
        return ModConfigPaths.TRIMS_DIR;
    }

    // The folder as last read. Every Glint Table open and every wand request asks for the whole pool, and
    // reading it meant up to 1024 files off the disk on the server thread each time. It is read again when
    // this class changes it, when the folder itself changes (a file added, removed or replaced), and once
    // a minute regardless, for a file edited in place by hand.
    private static final long CACHE_MAX_AGE_MILLIS = 60_000L;
    private static Map<String, String> cached;
    private static long cachedAt;
    private static FileTime cachedFolderTime;

    // name to raw JSON, sorted by name. Never null, and not to be modified.
    public static synchronized Map<String, String> readAll() {
        Path dir = dir();
        FileTime folderTime = folderTime(dir);
        long now = System.currentTimeMillis();
        if (cached != null && now - cachedAt < CACHE_MAX_AGE_MILLIS && Objects.equals(folderTime, cachedFolderTime)) {
            return cached;
        }
        cached = Collections.unmodifiableMap(readFolder(dir));
        cachedAt = now;
        cachedFolderTime = folderTime;
        return cached;
    }

    private static synchronized void invalidate() {
        cached = null;
    }

    private static FileTime folderTime(Path dir) {
        try {
            return Files.exists(dir) ? Files.getLastModifiedTime(dir) : null;
        } catch (Exception e) {
            return null;
        }
    }

    private static Map<String, String> readFolder(Path dir) {
        Map<String, String> out = new LinkedHashMap<>();
        if (!Files.exists(dir)) return out;
        try (var stream = Files.list(dir)) {
            stream.filter(p -> p.toString().endsWith(".json"))
                  .sorted()
                  .forEach(p -> {
                      // Files dropped in by hand skip the save cap, and every one goes into one sync packet.
                      if (out.size() >= MAX_BLUEPRINTS) return;
                      try {
                          // Past what the sync packet will carry, one oversized file dropped in by hand
                          // would fail the encode and break the Import list for everyone.
                          if (Files.size(p) > MAX_BLUEPRINT_BYTES) return;
                          out.put(p.getFileName().toString().replace(".json", ""), Files.readString(p));
                      } catch (Exception ignored) {
                      }
                  });
        } catch (Exception ignored) {
            // No dir / unreadable: return whatever we have.
        }
        return out;
    }

    public static int count() {
        return readAll().size();
    }

    // When each player last asked for the pool. Weak keys, so a player who left is not kept.
    private static final Map<ServerPlayer, Long> LAST_REQUEST = new WeakHashMap<>();
    private static final long REQUEST_INTERVAL_MILLIS = 1_000L;

    // Server thread only.
    public static boolean mayRequest(ServerPlayer sp) {
        long now = System.currentTimeMillis();
        Long last = LAST_REQUEST.get(sp);
        if (last != null && now - last < REQUEST_INTERVAL_MILLIS) return false;
        LAST_REQUEST.put(sp, now);
        return true;
    }

    // Bare file names only, so a crafted packet can't escape the trims folder.
    public static boolean safeName(String name) {
        return name != null && !name.isEmpty()
                && !name.contains("/") && !name.contains("\\") && !name.contains("..");
    }

    // The name it was saved under (base, base_2, ...), or null when the write failed.
    @Nullable
    public static String saveUnique(String baseName, String json) {
        String base = sanitize(baseName);
        try {
            Path dir = dir();
            Files.createDirectories(dir);
            Path file = dir.resolve(base + ".json");
            for (int n = 2; Files.exists(file); n++) file = dir.resolve(base + "_" + n + ".json");
            Files.writeString(file, json);
            invalidate();
            return file.getFileName().toString().replace(".json", "");
        } catch (Exception e) {
            return null;
        }
    }

    // Replaces a file of that name (/glint export). False for a name that isn't a bare file name, or a failed write.
    public static boolean saveNamed(String name, String json) {
        if (!safeName(name)) return false;
        try {
            Path dir = dir();
            Files.createDirectories(dir);
            Files.writeString(dir.resolve(name + ".json"), json);
            invalidate();
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    public static void delete(String name) {
        if (!safeName(name)) return;
        try {
            Path dir = dir();
            Path file = dir.resolve(name + ".json").normalize();
            if (file.startsWith(dir) && Files.deleteIfExists(file)) invalidate();
        } catch (Exception ignored) {
            // Locked/unremovable: a later re-sync simply keeps showing it.
        }
    }

    /**
     * Sends the pool, read off the server thread. {@link #readAll} opens and reads the full contents
     * of every trim file, and the first read in a world hits a cold file cache, a server-thread stall felt on
     * the client as a lag spike (gone on later reads once the cache is warm). Use this on paths that fire
     * from player action, such as opening the table or the wand's Import list. The reply goes back on the
     * server thread, and is dropped if the player left while the read was in flight.
     */
    public static void syncToOffThread(ServerPlayer sp) {
        Util.ioPool().execute(() -> {
            Map<String, String> all = readAll();
            sp.server.execute(() -> {
                if (!sp.hasDisconnected()) {
                    PacketDistributor.sendToPlayer(sp, new GlintServerBlueprintsSyncPacket(all));
                }
            });
        });
    }

    private static String sanitize(String s) {
        if (s == null) return "trim";
        String cleaned = s.trim().toLowerCase(Locale.ROOT)
                .replaceAll("[^a-z0-9_-]+", "_").replaceAll("^_+|_+$", "");
        return cleaned.isEmpty() ? "trim" : cleaned;
    }
}
