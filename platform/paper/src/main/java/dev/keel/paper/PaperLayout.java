package dev.keel.paper;

import dev.keel.netty.chunk.ChunkCache;

import java.util.Locale;

/** Version-derived terrain layout and API metadata for a Paper target. */
public final class PaperLayout {
    private PaperLayout() {
    }

    public static ChunkCache.Format formatFor(String minecraft) {
        int[] parts = versionParts(minecraft);
        if (parts[0] > 26 || (parts[0] == 26 && parts[1] >= 4)) return ChunkCache.Format.BLOCK_BIOMES;
        if (parts[0] == 26) return ChunkCache.Format.COMPACT;
        if (parts[0] == 1 && parts[1] == 21 && parts[2] >= 5) return ChunkCache.Format.FIXED_PALETTES;
        return ChunkCache.Format.NBT;
    }

    static ChunkCache.Format parseTerrain(String configured, String minecraft) {
        if (configured != null) {
            try {
                return ChunkCache.Format.valueOf(configured.toUpperCase(Locale.ROOT));
            } catch (IllegalArgumentException ignored) {
                // Fall through to the version-derived layout.
            }
        }
        return formatFor(minecraft);
    }

    static int[] versionParts(String version) {
        String[] pieces = version == null ? new String[0] : version.split("[.-]");
        int[] parts = new int[3];
        for (int i = 0; i < Math.min(parts.length, pieces.length); i++) {
            try {
                parts[i] = Integer.parseInt(pieces[i]);
            } catch (NumberFormatException ignored) {
                parts[i] = 0;
            }
        }
        return parts;
    }
}
