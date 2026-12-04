package org.bxteam.divinemc.plugin;

import io.papermc.paper.plugin.configuration.PluginMeta;
import io.papermc.paper.plugin.provider.configuration.PaperPluginMeta;
import io.papermc.paper.plugin.provider.type.PluginFileType;
import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.jar.JarFile;
import java.util.zip.ZipFile;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;

/** Plugin jars as they are on disk, read off the main thread. */
@NullMarked
public final class PluginJars {
    private PluginJars() {
    }

    /** A plugin jar: its description, or why it cannot be loaded. */
    public record Jar(Path path, @Nullable PluginMeta meta, @Nullable String problem, long modified) {
        public boolean paper() {
            return this.meta instanceof PaperPluginMeta;
        }

        public @Nullable String bootstrapper() {
            return this.meta instanceof PaperPluginMeta paper ? paper.getBootstrapper() : null;
        }

        public String fileName() {
            return this.path.getFileName().toString();
        }
    }

    public static Jar read(final Path path) {
        long modified = 0L;
        try {
            modified = Files.getLastModifiedTime(path).toMillis();
        } catch (final IOException ignored) {
            // read below reports the real problem
        }
        try (JarFile jar = new JarFile(path.toFile(), true, ZipFile.OPEN_READ, JarFile.runtimeVersion())) {
            final PluginFileType<?, ?> type = PluginFileType.guessType(jar);
            if (type == null) {
                return new Jar(path, null, "has no plugin.yml or paper-plugin.yml", modified);
            }
            final PluginMeta meta = type.getConfig(jar);
            if (jar.getJarEntry(meta.getMainClass().replace('.', '/') + ".class") == null) {
                return new Jar(path, meta, "does not contain its main class " + meta.getMainClass(), modified);
            }
            return new Jar(path, meta, null, modified);
        } catch (final Exception exception) {
            return new Jar(path, null, "cannot be read (" + PluginOperations.describe(exception) + ")", modified);
        }
    }

    /** Every jar of the folder, by file name. */
    public static List<Jar> scan(final Path folder) {
        final List<Path> files = jarFiles(folder);
        final List<Jar> jars = new ArrayList<>(files.size());
        for (final Path file : files) {
            jars.add(read(file));
        }
        return jars;
    }

    public static List<Path> jarFiles(final Path folder) {
        final List<Path> files = new ArrayList<>();
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(folder, "*.jar")) {
            for (final Path file : stream) {
                if (Files.isRegularFile(file)) {
                    files.add(file);
                }
            }
        } catch (final IOException ignored) {
            return List.of();
        }
        files.sort(Comparator.comparing(file -> file.getFileName().toString()));
        return files;
    }

    /** The readable jars declaring this plugin name (names compare like the plugin manager: case aside). */
    public static List<Jar> declaring(final List<Jar> jars, final String name) {
        final List<Jar> found = new ArrayList<>(1);
        for (final Jar jar : jars) {
            if (jar.meta() != null && jar.meta().getName().equalsIgnoreCase(name)) {
                found.add(jar);
            }
        }
        return found;
    }
}
