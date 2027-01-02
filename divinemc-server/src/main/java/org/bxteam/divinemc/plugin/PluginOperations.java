package org.bxteam.divinemc.plugin;

import io.papermc.paper.plugin.configuration.PluginMeta;
import io.papermc.paper.plugin.entrypoint.Entrypoint;
import io.papermc.paper.plugin.entrypoint.LaunchEntryPointHandler;
import io.papermc.paper.plugin.manager.PaperPluginManagerImpl;
import io.papermc.paper.plugin.provider.PluginProvider;
import io.papermc.paper.plugin.provider.classloader.ConfiguredPluginClassLoader;
import io.papermc.paper.plugin.provider.classloader.PaperClassLoaderStorage;
import io.papermc.paper.plugin.provider.configuration.PaperPluginMeta;
import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Deque;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiPredicate;
import java.util.logging.Handler;
import java.util.logging.LogRecord;
import net.kyori.adventure.text.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.util.Util;
import org.bukkit.Bukkit;
import org.bukkit.Keyed;
import org.bukkit.NamespacedKey;
import org.bukkit.command.CommandSender;
import org.bukkit.craftbukkit.CraftServer;
import org.bukkit.craftbukkit.util.ApiVersion;
import org.bukkit.entity.Player;
import org.bukkit.event.inventory.InventoryCloseEvent;
import org.bukkit.event.inventory.InventoryType;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryHolder;
import org.bukkit.inventory.InventoryView;
import org.bukkit.inventory.Recipe;
import org.bukkit.permissions.Permission;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.PluginDescriptionFile;
import org.bukkit.plugin.PluginManager;
import org.bukkit.plugin.RegisteredServiceProvider;
import org.bukkit.plugin.java.JavaPlugin;
import org.bxteam.divinemc.async.rct.PluginEventGuard;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import static net.kyori.adventure.text.Component.text;
import static net.kyori.adventure.text.format.NamedTextColor.GRAY;
import static net.kyori.adventure.text.format.NamedTextColor.GREEN;
import static net.kyori.adventure.text.format.NamedTextColor.RED;
import static net.kyori.adventure.text.format.NamedTextColor.YELLOW;

/**
 * Loads, unloads and reloads plugins while the server runs, along the same path as the server start, and refuses what
 * cannot be done cleanly before touching anything.
 *
 * <p>Jars are read off the main thread; the plugins are stopped and started in one main thread task, between ticks.
 * Unloading removes everything the server holds for the plugin (commands, permissions, recipes, class loader, its
 * entry in the plugin list, the dependency graph and /plugins). Loading registers the plugin.yml permissions before
 * enabling, as the server start does, then runs Paper's commands lifecycle event for that plugin, then sends the
 * command tree to the players again. A plugin whose classes other plugins took keeps being used by them in its old
 * version (the JVM never re-resolves a class): those plugins are named, and reloaded along with it on request.</p>
 */
@NullMarked
public final class PluginOperations {
    private static final Logger LOGGER = LoggerFactory.getLogger("DivineMC Plugins");
    private static final AtomicBoolean BUSY = new AtomicBoolean();
    /** When the plugins loaded by a command were loaded; the others came with the server start. */
    private static final Map<String, Long> LOADED_AT = new ConcurrentHashMap<>();

    public enum Action {
        LOAD("load", "Loaded"),
        UNLOAD("unload", "Unloaded"),
        RELOAD("reload", "Reloaded");

        private final String verb;
        private final String done;

        Action(final String verb, final String done) {
            this.verb = verb;
            this.done = done;
        }
    }

    /** Stops an operation before anything was touched, with the reason for the sender. */
    public static final class Refusal extends Exception {
        private final List<Component> lines;

        Refusal(final Component... lines) {
            super(null, null, false, false);
            this.lines = List.of(lines);
        }

        public void send(final CommandSender sender) {
            for (final Component line : this.lines) {
                sender.sendMessage(line);
            }
        }
    }

    private PluginOperations() {
    }

    public static void run(final CommandSender sender, final Action action, final String target, final boolean dependents, final boolean force) {
        if (!BUSY.compareAndSet(false, true)) {
            sender.sendMessage(text("Another plugin operation is still running.", RED));
            return;
        }
        final Plan plan;
        try {
            plan = Plan.prepare(action, target, dependents, force);
        } catch (final Refusal refusal) {
            BUSY.set(false);
            refusal.send(sender);
            return;
        } catch (final RuntimeException exception) {
            BUSY.set(false);
            throw exception;
        }
        final Path folder = Bukkit.getPluginsFolder().toPath();
        final List<Path> outside = plan.sourcesOutside(folder);
        CompletableFuture.supplyAsync(() -> {
            final List<PluginJars.Jar> jars = new ArrayList<>(PluginJars.scan(folder));
            for (final Path path : outside) {
                jars.add(PluginJars.read(path));
            }
            PreparedClasses.prepare(plan.probableJars(jars));
            return jars;
        }, Util.ioPool()).whenCompleteAsync((jars, error) -> {
            try {
                if (error != null) {
                    sender.sendMessage(text("Could not read the plugins folder: " + describe(error), RED));
                    return;
                }
                plan.execute(sender, jars);
            } catch (final Refusal refusal) {
                refusal.send(sender);
            } catch (final Throwable throwable) {
                LOGGER.error("Plugin {} of {} failed", action.verb, target, throwable);
                sender.sendMessage(text("The " + action.verb + " failed: " + describe(throwable) + " (see the console).", RED));
            } finally {
                PreparedClasses.clear();
                BUSY.set(false);
            }
        }, MinecraftServer.getServer());
    }

    private static final class Plan {
        private final Action action;
        private final String target;
        /** Plugins to unload, those using another one first. */
        private final List<Plugin> unload;
        /** Names to load back in that order (reload). */
        private final List<String> reload;
        private final List<Component> notes = new ArrayList<>();

        private Plan(final Action action, final String target, final List<Plugin> unload, final List<String> reload) {
            this.action = action;
            this.target = target;
            this.unload = unload;
            this.reload = reload;
        }

        static Plan prepare(final Action action, final String target, final boolean dependents, final boolean force) throws Refusal {
            final PluginManager manager = Bukkit.getPluginManager();
            if (action == Action.LOAD) {
                final Plugin loaded = manager.getPlugin(target);
                if (loaded != null) {
                    throw new Refusal(text(loaded.getName() + " is already loaded. Use /divinemc plugin reload " + loaded.getName() + ".", RED));
                }
                return new Plan(action, target, List.of(), List.of());
            }
            final Plugin plugin = manager.getPlugin(target);
            if (plugin == null) {
                throw new Refusal(text("No loaded plugin is named " + target + ".", RED));
            }
            final Set<Plugin> users = users(plugin);
            final List<Plugin> chain = new ArrayList<>();
            chain.add(plugin);
            final Plan plan;
            if (!users.isEmpty() && dependents) {
                chain.addAll(users);
                final List<Plugin> order = loadOrder(serverOrder(chain), PluginOperations::uses);
                final List<Plugin> unloadOrder = new ArrayList<>(order);
                Collections.reverse(unloadOrder);
                plan = new Plan(action, target, unloadOrder, action == Action.RELOAD ? names(order) : List.of());
            } else if (!users.isEmpty() && !force) {
                throw new Refusal(
                    text(plugin.getName() + " was not touched: " + users.size() + (users.size() == 1 ? " plugin uses it" : " plugins use it") + " and would keep its old version: " + String.join(", ", names(users)) + ".", RED),
                    text("Add -d to " + action.verb + " them along with it, or -f to do it anyway.", GRAY));
            } else {
                plan = new Plan(action, target, List.of(plugin), action == Action.RELOAD ? List.of(plugin.getName()) : List.of());
                if (!users.isEmpty()) {
                    plan.notes.add(text("Still on the old version of " + plugin.getName() + " until they are reloaded: " + String.join(", ", names(users)) + ".", YELLOW));
                }
            }
            for (final Plugin member : plan.unload) {
                if (member.getPluginMeta() instanceof PaperPluginMeta paper) {
                    if (action == Action.RELOAD) {
                        throw new Refusal(text(member.getName() + " was not touched: it is a Paper plugin" + (paper.getBootstrapper() != null ? " with a bootstrapper, which ran before the server started" : "") + ", and Paper loads those only at startup. Restart the server.", RED));
                    }
                    if (!force) {
                        throw new Refusal(
                            text(member.getName() + " was not touched: it is a Paper plugin, which Paper loads only at startup; once unloaded it comes back only with a restart.", RED),
                            text("Add -f to unload it anyway.", GRAY));
                    }
                }
            }
            final List<String> services = foreignServices(plan.unload);
            if (!services.isEmpty()) {
                if (!force) {
                    throw new Refusal(
                        text(plugin.getName() + " was not touched: it provides " + String.join(", ", services) + " to other plugins, and those that fetched it keep the old one.", RED),
                        text("Add -f to do it anyway.", GRAY));
                }
                plan.notes.add(text("Plugins that fetched " + String.join(", ", services) + " keep the old one until they are reloaded.", YELLOW));
            }
            return plan;
        }

        List<Path> sourcesOutside(final Path folder) {
            final List<Path> outside = new ArrayList<>();
            for (final Plugin plugin : this.unload) {
                final @Nullable Path source = source(plugin);
                if (source != null && !folder.toAbsolutePath().normalize().equals(source.toAbsolutePath().normalize().getParent())) {
                    outside.add(source);
                }
            }
            return outside;
        }

        /** The jars this plan will load, as far as their names tell. Only used to prepare their classes: execute() decides. */
        private List<PluginJars.Jar> probableJars(final List<PluginJars.Jar> jars) {
            if (this.action == Action.UNLOAD) {
                return List.of();
            }
            return jars.stream().filter(jar -> jar.meta() != null && (this.action == Action.LOAD
                ? jar.fileName().equalsIgnoreCase(this.target) || jar.fileName().equalsIgnoreCase(this.target + ".jar") || jar.meta().getName().equalsIgnoreCase(this.target)
                : containsIgnoreCase(this.reload, jar.meta().getName()))).toList();
        }

        void execute(final CommandSender sender, final List<PluginJars.Jar> jars) throws Refusal {
            final PluginManager manager = Bukkit.getPluginManager();
            for (final Plugin plugin : this.unload) {
                if (manager.getPlugin(plugin.getName()) != plugin) {
                    throw new Refusal(text(plugin.getName() + " changed in the meantime; nothing was touched. Try again.", RED));
                }
            }
            final List<PluginJars.Jar> toLoad = new ArrayList<>();
            if (this.action == Action.LOAD) {
                toLoad.add(this.jarToLoad(jars));
            } else {
                for (final String name : this.reload) {
                    toLoad.add(jarDeclaring(jars, name, this.unload));
                }
            }
            checkDependencies(toLoad, this.unload);

            final long start = System.nanoTime();
            final Set<String> leaving = new HashSet<>();
            for (final Plugin plugin : this.unload) {
                leaving.add(plugin.getName());
            }
            final int closed = closeMenus(leaving);
            final List<String> freed = new ArrayList<>();
            int recipes = 0;
            final List<String> unloaded = new ArrayList<>();
            for (final Plugin plugin : this.unload) {
                unloaded.add(plugin.getName() + " " + plugin.getPluginMeta().getVersion());
                final Unloaded result = unloadPlugin(plugin);
                freed.addAll(result.labels);
                recipes += result.recipes;
            }
            final List<String> restored = this.action == Action.UNLOAD ? PluginCommandTree.restore(freed) : List.of();
            final List<Loaded> loaded = new ArrayList<>();
            for (final PluginJars.Jar jar : toLoad) {
                loaded.add(loadPlugin(jar));
            }
            PluginCommandTree.refresh();
            final long millis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
            this.report(sender, unloaded, loaded, restored, closed, recipes, millis);
        }

        private PluginJars.Jar jarToLoad(final List<PluginJars.Jar> jars) throws Refusal {
            final String file = this.target.toLowerCase(Locale.ROOT).endsWith(".jar") ? this.target : this.target + ".jar";
            PluginJars.Jar chosen = null;
            for (final PluginJars.Jar jar : jars) {
                if (jar.fileName().equalsIgnoreCase(file)) {
                    chosen = jar;
                    break;
                }
            }
            if (chosen == null) {
                final List<PluginJars.Jar> declaring = PluginJars.declaring(jars, this.target);
                if (declaring.isEmpty()) {
                    throw new Refusal(text("No jar in plugins/ is named " + file + " or declares a plugin named " + this.target + ".", RED));
                }
                if (declaring.size() > 1) {
                    throw duplicates(this.target, declaring);
                }
                chosen = declaring.getFirst();
            }
            checkJar(chosen, null);
            final String name = chosen.meta().getName();
            final Plugin loaded = Bukkit.getPluginManager().getPlugin(name);
            if (loaded != null) {
                throw new Refusal(text(chosen.fileName() + " holds " + name + ", which is already loaded. Use /divinemc plugin reload " + loaded.getName() + ".", RED));
            }
            final List<PluginJars.Jar> declaring = PluginJars.declaring(jars, name);
            if (declaring.size() > 1) {
                throw duplicates(name, declaring);
            }
            return chosen;
        }

        private void report(final CommandSender sender, final List<String> unloaded, final List<Loaded> loaded, final List<String> restored, final int closed, final int recipes, final long millis) {
            final List<Loaded> failed = new ArrayList<>();
            for (final Loaded result : loaded) {
                if (result.problem != null) {
                    failed.add(result);
                }
            }
            final String what;
            if (this.action == Action.UNLOAD) {
                what = String.join(", ", unloaded);
            } else if (this.action == Action.LOAD) {
                what = loaded.getFirst().name + " " + loaded.getFirst().version + " from " + loaded.getFirst().file;
            } else {
                final StringBuilder builder = new StringBuilder();
                for (final Loaded result : loaded) {
                    if (!builder.isEmpty()) {
                        builder.append(", ");
                    }
                    final String before = versionIn(unloaded, result.name);
                    builder.append(result.name).append(' ').append(before != null && !before.equals(result.version) ? before + " → " + result.version : result.version);
                }
                what = builder.toString();
            }
            final String timing = " (" + millis + " ms on the main thread)";
            if (this.action == Action.LOAD && !failed.isEmpty()) {
                sender.sendMessage(text("Could not load " + what + timing + ".", RED));
            } else if (!failed.isEmpty()) {
                sender.sendMessage(text(this.action.done + " " + what + timing + ", but not everything came back:", YELLOW));
            } else {
                sender.sendMessage(text(this.action.done + " " + what + timing + ".", GREEN));
            }
            for (final Loaded result : loaded) {
                if (result.problem != null) {
                    sender.sendMessage(text(result.name + " " + result.problem, RED));
                } else {
                    sender.sendMessage(text(result.name + " answers " + (result.commands.isEmpty() ? "no command" : "/" + String.join(" /", result.commands)) + " and registered " + result.permissions + " permission" + (result.permissions == 1 ? "" : "s") + ".", GRAY));
                }
                for (final String warning : result.warnings) {
                    sender.sendMessage(text(warning, YELLOW));
                }
            }
            if (!restored.isEmpty()) {
                sender.sendMessage(text("Back to their other owner: " + String.join(", ", restored) + ".", GRAY));
            }
            if (closed > 0) {
                sender.sendMessage(text("Closed the open menu of " + closed + " player" + (closed == 1 ? "" : "s") + ".", GRAY));
            }
            if (recipes > 0 && this.action == Action.UNLOAD) {
                sender.sendMessage(text("Removed " + recipes + " recipe" + (recipes == 1 ? "" : "s") + ".", GRAY));
            }
            for (final Component note : this.notes) {
                sender.sendMessage(note);
            }
            final boolean notLoaded = this.action == Action.LOAD && !failed.isEmpty();
            LOGGER.info("{} {} {}{}{}", sender.getName(), notLoaded ? "could not load" : this.action.done.toLowerCase(Locale.ROOT), what, timing,
                failed.isEmpty() || notLoaded ? "" : "; did not come back: " + String.join(", ", names(failed)));
        }
    }

    private record Unloaded(List<String> labels, int recipes) {
    }

    private record Loaded(String name, String version, String file, @Nullable String problem, List<String> commands, int permissions, List<String> warnings) {
    }

    private static @Nullable String versionIn(final List<String> unloaded, final String name) {
        for (final String entry : unloaded) {
            if (entry.startsWith(name + " ")) {
                return entry.substring(name.length() + 1);
            }
        }
        return null;
    }

    private static Unloaded unloadPlugin(final Plugin plugin) {
        final PluginManager manager = Bukkit.getPluginManager();
        if (plugin.isEnabled()) {
            manager.disablePlugin(plugin);
        }
        if (plugin.getClass().getClassLoader() instanceof ConfiguredPluginClassLoader loader) {
            try {
                loader.close();
            } catch (final IOException exception) {
                LOGGER.warn("Could not close the class loader of {}", plugin.getName(), exception);
            }
            PaperClassLoaderStorage.instance().unregisterClassloader(loader);
        }
        final List<String> labels = PluginCommandTree.remove(plugin);
        removePermissions(plugin);
        final int recipes = removeRecipes(plugin);
        PaperPluginManagerImpl.getInstance().unloadPlugin(plugin);
        removeProvider(plugin);
        PluginEventGuard.forget(plugin);
        PluginLinks.forget(plugin.getName());
        LOADED_AT.remove(plugin.getName());
        return new Unloaded(labels, recipes);
    }

    private static Loaded loadPlugin(final PluginJars.Jar jar) {
        final PluginMeta meta = jar.meta();
        final String name = meta == null ? jar.fileName() : meta.getName();
        final String version = meta == null ? "?" : meta.getVersion();
        final PluginManager manager = Bukkit.getPluginManager();
        final List<String> warnings = new ArrayList<>();
        final Plugin plugin;
        final ErrorCatcher catcher = new ErrorCatcher();
        try {
            plugin = manager.loadPlugin(jar.path().toFile());
        } catch (final Throwable throwable) {
            LOGGER.error("Could not load {}", jar.fileName(), throwable);
            return new Loaded(name, version, jar.fileName(), "could not be loaded: " + describe(throwable) + ".", List.of(), 0, warnings);
        }
        if (plugin == null) {
            return new Loaded(name, version, jar.fileName(), "could not be loaded: Paper did not accept " + jar.fileName() + " (see the console).", List.of(), 0, warnings);
        }
        LOADED_AT.put(plugin.getName(), System.currentTimeMillis());
        final int permissions = registerPermissions(plugin, warnings);
        Bukkit.getLogger().addHandler(catcher);
        try {
            manager.enablePlugin(plugin);
        } finally {
            Bukkit.getLogger().removeHandler(catcher);
        }
        if (!plugin.isEnabled()) {
            return new Loaded(plugin.getName(), version, jar.fileName(), "did not enable" + (catcher.first != null ? ": " + describe(catcher.first) : "") + " (see the console). It stays loaded but disabled.", List.of(), permissions, warnings);
        }
        try {
            PluginCommandTree.fireCommandsEvent(plugin);
        } catch (final RuntimeException exception) {
            LOGGER.error("Commands lifecycle event of {} failed", plugin.getName(), exception);
            warnings.add("The Brigadier commands of " + plugin.getName() + " failed to register (" + describe(exception) + ").");
        }
        return new Loaded(plugin.getName(), plugin.getPluginMeta().getVersion(), jar.fileName(), null, PluginCommandTree.labelsOf(plugin), permissions, warnings);
    }

    /** Remembers the first error the server logs while a plugin enables (Paper logs it and disables the plugin). */
    private static final class ErrorCatcher extends Handler {
        private @Nullable Throwable first;

        @Override
        public void publish(final LogRecord record) {
            if (this.first == null && record.getThrown() != null) {
                this.first = record.getThrown();
            }
        }

        @Override
        public void flush() {
        }

        @Override
        public void close() {
        }
    }

    /** What the server start does before enabling a plugin: register the permissions of its plugin.yml. */
    private static int registerPermissions(final Plugin plugin, final List<String> warnings) {
        final PluginManager manager = Bukkit.getPluginManager();
        final List<Permission> toAdd = new ArrayList<>();
        for (final Permission permission : plugin.getPluginMeta().getPermissions()) {
            if (manager.getPermission(permission.getName()) == null) {
                toAdd.add(permission);
            } else {
                warnings.add("Permission " + permission.getName() + " of " + plugin.getName() + " was already registered by another plugin, which keeps its default.");
            }
        }
        if (!toAdd.isEmpty()) {
            PaperPluginManagerImpl.getInstance().addPermissions(toAdd);
        }
        return toAdd.size();
    }

    private static void removePermissions(final Plugin plugin) {
        final PluginManager manager = Bukkit.getPluginManager();
        final Set<String> declaredElsewhere = new HashSet<>();
        for (final Plugin other : manager.getPlugins()) {
            if (other != plugin) {
                for (final Permission permission : other.getPluginMeta().getPermissions()) {
                    declaredElsewhere.add(permission.getName());
                }
            }
        }
        for (final Permission declared : plugin.getPluginMeta().getPermissions()) {
            final Permission registered = manager.getPermission(declared.getName());
            if (registered != null && (registered == declared || !declaredElsewhere.contains(declared.getName()))) {
                manager.removePermission(registered);
            }
        }
    }

    /** Removes the recipes in the plugin's namespace: the new version adds them again, which fails on a duplicate. */
    private static int removeRecipes(final Plugin plugin) {
        final String namespace = plugin.getName().toLowerCase(Locale.ROOT);
        final List<NamespacedKey> keys = new ArrayList<>();
        final Iterator<Recipe> recipes = Bukkit.recipeIterator();
        while (recipes.hasNext()) {
            if (recipes.next() instanceof Keyed keyed && keyed.getKey().getNamespace().equals(namespace)) {
                keys.add(keyed.getKey());
            }
        }
        if (!keys.isEmpty()) {
            Bukkit.removeRecipes(keys);
        }
        return keys.size();
    }

    /** Takes the plugin's provider out of the list /plugins reads, which would otherwise show it twice after a reload. */
    private static void removeProvider(final Plugin plugin) {
        try {
            final Iterator<PluginProvider<JavaPlugin>> providers = LaunchEntryPointHandler.INSTANCE.get(Entrypoint.PLUGIN).getRegisteredProviders().iterator();
            while (providers.hasNext()) {
                final PluginProvider<JavaPlugin> provider = providers.next();
                if (provider.getMeta() == plugin.getPluginMeta()) {
                    providers.remove();
                    return;
                }
            }
        } catch (final RuntimeException exception) {
            LOGGER.warn("Could not remove {} from the plugin list of /plugins", plugin.getName(), exception);
        }
    }

    /** The jar the plugin was loaded from. */
    public static @Nullable Path source(final Plugin plugin) {
        for (final PluginProvider<JavaPlugin> provider : LaunchEntryPointHandler.INSTANCE.get(Entrypoint.PLUGIN).getRegisteredProviders()) {
            if (provider.getMeta() == plugin.getPluginMeta()) {
                return provider.getSource();
            }
        }
        return null;
    }

    /** When the plugin was loaded: by a command, or the server start. */
    public static long loadedAt(final Plugin plugin) {
        final Long at = LOADED_AT.get(plugin.getName());
        return at != null ? at : ManagementFactory.getRuntimeMXBean().getStartTime();
    }

    public static boolean loadedByCommand(final Plugin plugin) {
        return LOADED_AT.containsKey(plugin.getName());
    }

    /**
     * Closes the menus players have open in these plugins, and menus that belong to no one (made by a plugin with
     * {@code Bukkit.createInventory(null, ...)}): once the plugin's listeners are gone nothing would stop a player
     * from taking its items out.
     */
    private static int closeMenus(final Set<String> plugins) {
        int closed = 0;
        for (final Player player : Bukkit.getOnlinePlayers()) {
            final InventoryView view = player.getOpenInventory();
            final Inventory top = view.getTopInventory();
            if (top.getType() == InventoryType.CRAFTING || top.getType() == InventoryType.CREATIVE) {
                continue;
            }
            final InventoryHolder holder = top.getHolder(false);
            if (holder == null || plugins.contains(PluginCommandTree.pluginOf(holder.getClass())) || plugins.contains(PluginCommandTree.pluginOf(view.getClass()))) {
                player.closeInventory(InventoryCloseEvent.Reason.PLUGIN);
                closed++;
            }
        }
        return closed;
    }

    /**
     * The enabled plugins that use this one, directly or through another: those that depend on it, or that took classes
     * from it (they keep the version they took).
     */
    public static Set<Plugin> users(final Plugin root) {
        final Set<Plugin> users = new LinkedHashSet<>();
        final Deque<Plugin> queue = new ArrayDeque<>();
        queue.add(root);
        final Plugin[] plugins = Bukkit.getPluginManager().getPlugins();
        while (!queue.isEmpty()) {
            final Plugin used = queue.poll();
            for (final Plugin plugin : plugins) {
                if (plugin != root && plugin.isEnabled() && !users.contains(plugin) && uses(plugin, used)) {
                    users.add(plugin);
                    queue.add(plugin);
                }
            }
        }
        return users;
    }

    /** Why {@code user} uses {@code used}: "depend", "classes", or null. */
    public static @Nullable String use(final Plugin user, final Plugin used) {
        final PluginMeta usedMeta = used.getPluginMeta();
        for (final String dependency : user.getPluginMeta().getPluginDependencies()) {
            if (dependency.equalsIgnoreCase(usedMeta.getName()) || containsIgnoreCase(usedMeta.getProvidedPlugins(), dependency)) {
                return "depend";
            }
        }
        return PluginLinks.usersOf(usedMeta.getName()).contains(user.getPluginMeta().getName()) ? "classes" : null;
    }

    private static boolean uses(final Plugin user, final Plugin used) {
        return use(user, used) != null;
    }

    /**
     * Orders plugins so that each one comes after the plugins it uses; {@code plugins} is in server load order, which
     * breaks ties and is kept for a cycle.
     */
    public static <T> List<T> loadOrder(final List<T> plugins, final BiPredicate<T, T> uses) {
        final int size = plugins.size();
        final int[] waiting = new int[size];
        for (int user = 0; user < size; user++) {
            for (int used = 0; used < size; used++) {
                if (user != used && uses.test(plugins.get(user), plugins.get(used))) {
                    waiting[user]++;
                }
            }
        }
        final List<T> order = new ArrayList<>(size);
        final boolean[] placed = new boolean[size];
        boolean progress = true;
        while (order.size() < size && progress) {
            progress = false;
            for (int index = 0; index < size; index++) {
                if (!placed[index] && waiting[index] == 0) {
                    placed[index] = true;
                    order.add(plugins.get(index));
                    for (int user = 0; user < size; user++) {
                        if (user != index && uses.test(plugins.get(user), plugins.get(index))) {
                            waiting[user]--;
                        }
                    }
                    progress = true;
                    break;
                }
            }
        }
        for (int index = 0; index < size; index++) {
            if (!placed[index]) {
                order.add(plugins.get(index));
            }
        }
        return order;
    }

    private static List<Plugin> serverOrder(final Collection<Plugin> plugins) {
        final List<Plugin> order = new ArrayList<>(plugins.size());
        for (final Plugin plugin : Bukkit.getPluginManager().getPlugins()) {
            if (plugins.contains(plugin)) {
                order.add(plugin);
            }
        }
        return order;
    }

    /** Services these plugins provide under a type of another plugin (Vault's Economy...): who fetched them is unknown. */
    public static List<String> foreignServices(final Collection<Plugin> plugins) {
        final Set<String> names = new HashSet<>();
        for (final Plugin plugin : plugins) {
            names.add(plugin.getName().toLowerCase(Locale.ROOT));
        }
        final Set<String> services = new LinkedHashSet<>();
        for (final Plugin plugin : plugins) {
            for (final RegisteredServiceProvider<?> provider : Bukkit.getServicesManager().getRegistrations(plugin)) {
                final @Nullable String owner = PluginCommandTree.pluginOf(provider.getService());
                if (owner == null || !names.contains(owner.toLowerCase(Locale.ROOT))) {
                    services.add(provider.getService().getSimpleName() + (owner != null ? " (" + owner + ")" : ""));
                }
            }
        }
        return new ArrayList<>(services);
    }

    private static PluginJars.Jar jarDeclaring(final List<PluginJars.Jar> jars, final String name, final List<Plugin> leaving) throws Refusal {
        final List<PluginJars.Jar> declaring = PluginJars.declaring(jars, name);
        if (declaring.isEmpty()) {
            @Nullable Path source = null;
            for (final Plugin plugin : leaving) {
                if (plugin.getName().equals(name)) {
                    source = source(plugin);
                }
            }
            final PluginJars.@Nullable Jar broken = source == null ? null : find(jars, source);
            if (broken != null && broken.problem() != null) {
                throw new Refusal(text(name + " was not touched: " + broken.fileName() + " " + broken.problem() + ".", RED));
            }
            throw new Refusal(text(name + " was not touched: no jar in plugins/ declares it anymore" + (source != null ? " (it was loaded from " + source.getFileName() + ")" : "") + ".", RED));
        }
        if (declaring.size() > 1) {
            throw duplicates(name, declaring);
        }
        final PluginJars.Jar jar = declaring.getFirst();
        checkJar(jar, name);
        return jar;
    }

    private static PluginJars.@Nullable Jar find(final List<PluginJars.Jar> jars, final Path path) {
        for (final PluginJars.Jar jar : jars) {
            if (jar.path().toAbsolutePath().normalize().equals(path.toAbsolutePath().normalize())) {
                return jar;
            }
        }
        return null;
    }

    private static Refusal duplicates(final String name, final List<PluginJars.Jar> declaring) {
        final List<String> files = new ArrayList<>();
        for (final PluginJars.Jar jar : declaring) {
            files.add(jar.fileName());
        }
        return new Refusal(text("Nothing was touched: " + declaring.size() + " jars declare " + name + " (" + String.join(", ", files) + "). Keep only one in plugins/; at a restart the server would pick one of them.", RED));
    }

    private static void checkJar(final PluginJars.Jar jar, final @Nullable String expected) throws Refusal {
        final PluginMeta meta = jar.meta();
        final String subject = expected != null ? expected + " was not touched: " : "";
        if (jar.problem() != null || meta == null) {
            throw new Refusal(text(subject + jar.fileName() + " " + jar.problem() + ".", RED));
        }
        if (jar.paper()) {
            throw new Refusal(text(subject + jar.fileName() + " is a Paper plugin" + (jar.bootstrapper() != null ? " with a bootstrapper" : "") + ", and Paper loads those only at startup. Restart the server.", RED));
        }
        if (meta instanceof PluginDescriptionFile description) {
            final ApiVersion version = ApiVersion.getOrCreateVersion(description.getAPIVersion());
            if (version.isNewerThan(ApiVersion.CURRENT)) {
                throw new Refusal(text(subject + jar.fileName() + " needs a newer server (api-version " + description.getAPIVersion() + ").", RED));
            }
            if (version.isOlderThan(((CraftServer) Bukkit.getServer()).minimumAPI)) {
                throw new Refusal(text(subject + jar.fileName() + " has api-version " + description.getAPIVersion() + ", below misc.minimum-api of paper-global.yml.", RED));
            }
        }
    }

    private static void checkDependencies(final List<PluginJars.Jar> toLoad, final List<Plugin> leaving) throws Refusal {
        final Set<String> available = new HashSet<>();
        for (final Plugin plugin : Bukkit.getPluginManager().getPlugins()) {
            if (plugin.isEnabled() && !leaving.contains(plugin)) {
                addNames(available, plugin.getPluginMeta());
            }
        }
        for (final PluginJars.Jar jar : toLoad) {
            final PluginMeta meta = jar.meta();
            if (meta == null) {
                continue;
            }
            final List<String> missing = new ArrayList<>();
            for (final String dependency : meta.getPluginDependencies()) {
                if (!available.contains(dependency.toLowerCase(Locale.ROOT))) {
                    missing.add(dependency);
                }
            }
            if (!missing.isEmpty()) {
                throw new Refusal(text("Nothing was touched: " + meta.getName() + " needs " + String.join(", ", missing) + ", which " + (missing.size() == 1 ? "is" : "are") + " not loaded.", RED));
            }
            addNames(available, meta);
        }
    }

    private static void addNames(final Set<String> names, final PluginMeta meta) {
        names.add(meta.getName().toLowerCase(Locale.ROOT));
        for (final String provided : meta.getProvidedPlugins()) {
            names.add(provided.toLowerCase(Locale.ROOT));
        }
    }

    private static boolean containsIgnoreCase(final List<String> values, final String value) {
        for (final String candidate : values) {
            if (candidate.equalsIgnoreCase(value)) {
                return true;
            }
        }
        return false;
    }

    private static List<String> names(final Collection<?> plugins) {
        final List<String> names = new ArrayList<>(plugins.size());
        for (final Object plugin : plugins) {
            names.add(plugin instanceof Plugin bukkit ? bukkit.getName() : plugin instanceof Loaded loaded ? loaded.name : String.valueOf(plugin));
        }
        return names;
    }

    /** The innermost cause, as "Type: message". */
    public static String describe(final Throwable throwable) {
        Throwable cause = throwable;
        while (cause.getCause() != null && cause.getCause() != cause) {
            cause = cause.getCause();
        }
        final String message = cause.getMessage();
        return cause.getClass().getSimpleName() + (message == null || message.isBlank() ? "" : ": " + message);
    }

}
