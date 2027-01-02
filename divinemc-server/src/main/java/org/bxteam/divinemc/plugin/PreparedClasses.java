package org.bxteam.divinemc.plugin;

import com.mojang.logging.LogUtils;
import java.io.IOException;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Enumeration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.zip.ZipFile;
import org.bukkit.Bukkit;
import org.bukkit.plugin.PluginDescriptionFile;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;

/**
 * SkyHand: the classes of a plugin about to be loaded on a running server, converted to the current API off the main thread.
 * <p>
 * The server rewrites every class of a Bukkit plugin when it loads it. While players are online that work, done on the main
 * thread as the plugin enables, was most of the stutter they felt. Here it is done beforehand and only looked up afterwards.
 */
@NullMarked
public final class PreparedClasses {
    private static final Logger LOGGER = LogUtils.getLogger();
    /** Large shaded libraries: the rest is converted when needed, as before. */
    private static final int MAX_CLASSES = 8_000;
    private static final Map<String, Prepared> CLASSES = new ConcurrentHashMap<>();

    private record Prepared(byte[] original, byte[] converted) {
    }

    private PreparedClasses() {
    }

    /** Converts the classes of these jars. Call it off the main thread, and {@link #clear()} once the plugins are loaded. */
    public static void prepare(final List<PluginJars.Jar> jars) {
        for (final PluginJars.Jar jar : jars) {
            if (jar.meta() instanceof PluginDescriptionFile description) {
                try {
                    prepare(jar.path(), description);
                } catch (final IOException | RuntimeException | LinkageError exception) {
                    LOGGER.debug("Could not prepare the classes of {}", jar.fileName(), exception);
                }
            }
        }
    }

    private static void prepare(final Path path, final PluginDescriptionFile description) throws IOException {
        try (JarFile jar = new JarFile(path.toFile(), false, ZipFile.OPEN_READ, JarFile.runtimeVersion())) {
            final Enumeration<JarEntry> entries = jar.entries();
            while (entries.hasMoreElements() && CLASSES.size() < MAX_CLASSES) {
                final JarEntry entry = entries.nextElement();
                final String name = entry.getName();
                if (!name.endsWith(".class") || name.startsWith("META-INF/")) {
                    continue;
                }
                final byte[] original = jar.getInputStream(entry).readAllBytes();
                @SuppressWarnings("deprecation")
                final byte[] converted = Bukkit.getUnsafe().processClass(description, name, original);
                CLASSES.put(key(description, name), new Prepared(original, converted));
            }
        }
    }

    /** The converted class, or {@code null} when it was not prepared or the jar changed since. */
    public static byte @Nullable [] take(final PluginDescriptionFile description, final String path, final byte[] original) {
        if (CLASSES.isEmpty()) {
            return null;
        }
        final Prepared prepared = CLASSES.remove(key(description, path));
        return prepared != null && Arrays.equals(prepared.original, original) ? prepared.converted : null;
    }

    public static void clear() {
        CLASSES.clear();
    }

    private static String key(final PluginDescriptionFile description, final String path) {
        return description.getName() + ':' + description.getAPIVersion() + ':' + path;
    }
}
