package dev.keel.paper;

import java.lang.reflect.Method;
import java.util.concurrent.ConcurrentHashMap;

/** Packet introspection without compile-time NMS references. */
final class PaperPackets {
    private static final Class<?> PACKET = find("net.minecraft.network.protocol.Packet");
    private static final ConcurrentHashMap<Class<?>, Boolean> PACKET_TYPES = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<Class<?>, String> NAMES = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<Class<?>, LightAccess> LIGHT = new ConcurrentHashMap<>();

    private PaperPackets() {
    }

    private static Class<?> find(String name) {
        try {
            return Class.forName(name);
        } catch (ClassNotFoundException unavailable) {
            return null;
        }
    }

    static boolean isPacket(Object message) {
        if (message == null) return false;
        Class<?> type = message.getClass();
        Boolean known = PACKET_TYPES.get(type);
        if (known == null) {
            known = PACKET != null ? PACKET.isInstance(message) : type.getName().startsWith("net.minecraft.network.protocol.");
            PACKET_TYPES.put(type, known);
        }
        return known;
    }

    /** The packet type path, matching the mod platform's metric and play-compression keys. */
    static String name(Object packet) {
        Class<?> type = packet.getClass();
        String cached = NAMES.get(type);
        if (cached != null) return cached;
        String name = resolveName(packet, type);
        NAMES.put(type, name);
        return name;
    }

    private static String resolveName(Object packet, Class<?> type) {
        try {
            Method typeMethod = type.getMethod("type");
            Object packetType = typeMethod.invoke(packet);
            Method idMethod = packetType.getClass().getMethod("id");
            Object id = idMethod.invoke(packetType);
            Method pathMethod = id.getClass().getMethod("getPath");
            String path = String.valueOf(pathMethod.invoke(id));
            try {
                Method namespaceMethod = id.getClass().getMethod("getNamespace");
                String namespace = String.valueOf(namespaceMethod.invoke(id));
                return "minecraft".equals(namespace) ? path : namespace + ":" + path;
            } catch (ReflectiveOperationException older) {
                return path;
            }
        } catch (ReflectiveOperationException unavailable) {
            return type.getSimpleName();
        }
    }

    static boolean isChunk(Object packet) {
        return packet.getClass().getSimpleName().equals("ClientboundLevelChunkWithLightPacket")
                || "level_chunk_with_light".equals(name(packet));
    }

    /** Returns {@code [skyLayers, blockLayers]} for a chunk-with-light packet. */
    static int[] lightCounts(Object packet) {
        LightAccess access = LIGHT.computeIfAbsent(packet.getClass(), PaperPackets::lightAccess);
        if (access == null) return new int[]{0, 0};
        try {
            Object light = access.light.invoke(packet);
            if (light == null) return new int[]{0, 0};
            return new int[]{size(access.sky.invoke(light)), size(access.block.invoke(light))};
        } catch (ReflectiveOperationException unavailable) {
            return new int[]{0, 0};
        }
    }

    static boolean isCompressionPacket(Object packet) {
        String name = packet.getClass().getSimpleName();
        if (name.equals("ClientboundLoginCompressionPacket") || name.equals("ClientboundSetupCompressionPacket")) {
            return true;
        }
        String path = name(packet);
        return "login_compression".equals(path) || "setup_compression".equals(path);
    }

    private static int size(Object list) {
        if (list instanceof java.util.Collection<?>) return ((java.util.Collection<?>) list).size();
        return 0;
    }

    private static LightAccess lightAccess(Class<?> packetType) {
        try {
            Method light = optional(packetType, "getLightData", "lightData");
            if (light == null) return null;
            Class<?> lightType = light.getReturnType();
            Method sky = optional(lightType, "getSkyUpdates", "skyUpdates");
            Method block = optional(lightType, "getBlockUpdates", "blockUpdates");
            if (sky == null || block == null) return null;
            return new LightAccess(light, sky, block);
        } catch (RuntimeException unavailable) {
            return null;
        }
    }

    private static Method optional(Class<?> type, String... names) {
        for (String name : names) {
            try {
                Method method = type.getMethod(name);
                method.setAccessible(true);
                return method;
            } catch (ReflectiveOperationException ignored) {
                // Try the other mapping spelling.
            }
        }
        return null;
    }

    private static final class LightAccess {
        final Method light;
        final Method sky;
        final Method block;

        LightAccess(Method light, Method sky, Method block) {
            this.light = light;
            this.sky = sky;
            this.block = block;
        }
    }
}
