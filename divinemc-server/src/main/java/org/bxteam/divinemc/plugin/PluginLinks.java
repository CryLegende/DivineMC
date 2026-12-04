package org.bxteam.divinemc.plugin;

import io.papermc.paper.plugin.provider.classloader.ConfiguredPluginClassLoader;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import org.jspecify.annotations.NullMarked;

/**
 * Which plugins took classes from which other plugin through the shared plugin class lookup. The JVM keeps a class a
 * plugin resolved for as long as that plugin is loaded: a plugin that took classes from another one keeps using the
 * old ones after that other plugin is reloaded, until it is reloaded too.
 */
@NullMarked
public final class PluginLinks {
    /** Plugin name, to the names of the plugins that took classes from it. */
    private static final ConcurrentHashMap<String, Set<String>> USERS = new ConcurrentHashMap<>();

    private PluginLinks() {
    }

    /** Records that {@code requester} took {@code found} from {@code provider}'s plugin, and returns it. */
    public static Class<?> linked(final ConfiguredPluginClassLoader requester, final ConfiguredPluginClassLoader provider, final Class<?> found) {
        if (requester != provider) {
            final String user = requester.getConfiguration().getName();
            final String used = provider.getConfiguration().getName();
            final Set<String> users = USERS.get(used);
            if (users == null || !users.contains(user)) {
                USERS.computeIfAbsent(used, name -> ConcurrentHashMap.newKeySet()).add(user);
            }
        }
        return found;
    }

    public static Set<String> usersOf(final String plugin) {
        final Set<String> users = USERS.get(plugin);
        return users == null ? Set.of() : Set.copyOf(users);
    }

    /** Forgets an unloaded plugin, both as a user and as a provider. */
    public static void forget(final String plugin) {
        USERS.remove(plugin);
        for (final Set<String> users : USERS.values()) {
            users.remove(plugin);
        }
    }
}
