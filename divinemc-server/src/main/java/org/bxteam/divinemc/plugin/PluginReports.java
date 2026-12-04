package org.bxteam.divinemc.plugin;

import com.mojang.brigadier.tree.CommandNode;
import com.mojang.brigadier.tree.RootCommandNode;
import io.papermc.paper.command.brigadier.APICommandMeta;
import io.papermc.paper.command.brigadier.CommandSourceStack;
import io.papermc.paper.command.brigadier.bukkit.BukkitCommandNode;
import io.papermc.paper.plugin.configuration.PluginMeta;
import io.papermc.paper.plugin.provider.configuration.PaperPluginMeta;
import java.nio.file.Path;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.TextComponent;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.TextDecoration;
import net.minecraft.server.MinecraftServer;
import net.minecraft.util.Util;
import org.bukkit.Bukkit;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.craftbukkit.command.VanillaCommandWrapper;
import org.bukkit.event.HandlerList;
import org.bukkit.permissions.Permission;
import org.bukkit.permissions.PermissionDefault;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.PluginManager;
import org.bukkit.plugin.RegisteredServiceProvider;
import org.bukkit.scheduler.BukkitTask;
import org.bxteam.divinemc.async.rct.PluginEventGuard;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;

import static net.kyori.adventure.text.Component.text;
import static net.kyori.adventure.text.format.NamedTextColor.DARK_GRAY;
import static net.kyori.adventure.text.format.NamedTextColor.GRAY;
import static net.kyori.adventure.text.format.NamedTextColor.GREEN;
import static net.kyori.adventure.text.format.NamedTextColor.RED;
import static net.kyori.adventure.text.format.NamedTextColor.WHITE;
import static net.kyori.adventure.text.format.NamedTextColor.YELLOW;

/** What /divinemc plugin info and cmdinfo show. */
@NullMarked
public final class PluginReports {
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("dd/MM HH:mm").withZone(ZoneId.systemDefault());

    private PluginReports() {
    }

    public static void info(final CommandSender sender, final String name) {
        final Path folder = Bukkit.getPluginsFolder().toPath();
        final @Nullable Plugin plugin = Bukkit.getPluginManager().getPlugin(name);
        final @Nullable Path source = plugin == null ? null : PluginOperations.source(plugin);
        CompletableFuture.supplyAsync(() -> {
            final List<PluginJars.Jar> jars = new ArrayList<>(PluginJars.scan(folder));
            if (source != null && !folder.toAbsolutePath().normalize().equals(source.toAbsolutePath().normalize().getParent())) {
                jars.add(PluginJars.read(source));
            }
            return jars;
        }, Util.ioPool()).whenCompleteAsync((jars, error) -> {
            if (error != null) {
                sender.sendMessage(text("Could not read the plugins folder: " + PluginOperations.describe(error), RED));
                return;
            }
            final @Nullable Plugin current = Bukkit.getPluginManager().getPlugin(name);
            if (current == null) {
                notLoaded(sender, name, jars);
            } else {
                loaded(sender, current, jars);
            }
        }, MinecraftServer.getServer());
    }

    private static void notLoaded(final CommandSender sender, final String name, final List<PluginJars.Jar> jars) {
        final List<PluginJars.Jar> declaring = PluginJars.declaring(jars, name);
        if (declaring.isEmpty()) {
            sender.sendMessage(text("No loaded plugin and no jar in plugins/ is named " + name + ".", RED));
            return;
        }
        sender.sendMessage(text(name + " is not loaded.", YELLOW));
        for (final PluginJars.Jar jar : declaring) {
            final PluginMeta meta = jar.meta();
            sender.sendMessage(line("Jar", text(jar.fileName() + " declares " + meta.getName() + " " + meta.getVersion()
                + (jar.problem() != null ? ", but " + jar.problem() : jar.paper() ? " (Paper plugin: loaded only at startup)" : ""), WHITE)));
        }
        if (declaring.size() == 1 && declaring.getFirst().problem() == null && !declaring.getFirst().paper()) {
            sender.sendMessage(text("/divinemc plugin load " + declaring.getFirst().meta().getName(), GRAY));
        }
    }

    private static void loaded(final CommandSender sender, final Plugin plugin, final List<PluginJars.Jar> jars) {
        final PluginManager manager = Bukkit.getPluginManager();
        final PluginMeta meta = plugin.getPluginMeta();
        final boolean paper = meta instanceof PaperPluginMeta;
        final @Nullable String bootstrapper = meta instanceof PaperPluginMeta paperMeta ? paperMeta.getBootstrapper() : null;

        sender.sendMessage(text().append(text(meta.getName() + " " + meta.getVersion(), WHITE, TextDecoration.BOLD))
            .append(text(plugin.isEnabled() ? "  enabled" : "  disabled", plugin.isEnabled() ? GREEN : RED))
            .append(text(" · " + (paper ? "Paper plugin" + (bootstrapper != null ? " with a bootstrapper" : "") : "Bukkit plugin")
                + (meta.getAuthors().isEmpty() ? "" : " · by " + String.join(", ", meta.getAuthors())), GRAY)).build());

        sender.sendMessage(line("Jar", jarState(plugin, jars)));

        final TextComponent.Builder code = text().append(text(meta.getMainClass(), WHITE))
            .append(text(" · api-version " + (meta.getAPIVersion() == null ? "none" : meta.getAPIVersion()), GRAY));
        final @Nullable String guard = PluginEventGuard.describe(plugin);
        if (guard != null) {
            code.append(text(" · plugin guard: " + guard, GRAY));
        }
        sender.sendMessage(line("Main", code.build()));

        if (!meta.getPluginDependencies().isEmpty() || !meta.getPluginSoftDependencies().isEmpty()) {
            final TextComponent.Builder dependencies = text();
            appendDependencies(dependencies, meta.getPluginDependencies(), true);
            if (!meta.getPluginSoftDependencies().isEmpty()) {
                dependencies.append(text((meta.getPluginDependencies().isEmpty() ? "" : " · ") + "soft: ", GRAY));
                appendDependencies(dependencies, meta.getPluginSoftDependencies(), false);
            }
            sender.sendMessage(line("Depends on", dependencies.build()));
        }

        final List<String> users = new ArrayList<>();
        for (final Plugin other : manager.getPlugins()) {
            final @Nullable String use = other == plugin || !other.isEnabled() ? null : PluginOperations.use(other, plugin);
            if (use != null) {
                users.add(other.getName() + " (" + use + ")");
            }
        }
        sender.sendMessage(line("Used by", text(users.isEmpty() ? "nobody" : String.join(", ", users), users.isEmpty() ? GRAY : WHITE)));

        final List<String> labels = PluginCommandTree.labelsOf(plugin);
        sender.sendMessage(line("Commands", text(labels.isEmpty() ? "none" : "/" + String.join(" /", labels), labels.isEmpty() ? GRAY : WHITE)));

        int everyone = 0;
        for (final Permission permission : meta.getPermissions()) {
            if (permission.getDefault() == PermissionDefault.TRUE) {
                everyone++;
            }
        }
        int tasks = 0;
        for (final BukkitTask task : Bukkit.getScheduler().getPendingTasks()) {
            if (task.getOwner() == plugin) {
                tasks++;
            }
        }
        final List<String> services = new ArrayList<>();
        for (final RegisteredServiceProvider<?> provider : Bukkit.getServicesManager().getRegistrations(plugin)) {
            services.add(provider.getService().getSimpleName());
        }
        sender.sendMessage(line("Holds", text(count(meta.getPermissions().size(), "permission") + " (" + everyone + " for everyone) · "
            + count(HandlerList.getRegisteredListeners(plugin).size(), "listener") + " · " + count(tasks, "scheduled task")
            + (services.isEmpty() ? "" : " · services: " + String.join(", ", services)), WHITE)));

        sender.sendMessage(line("Reload", reloadVerdict(plugin, paper)));
    }

    private static Component jarState(final Plugin plugin, final List<PluginJars.Jar> jars) {
        final @Nullable Path source = PluginOperations.source(plugin);
        final long loadedAt = PluginOperations.loadedAt(plugin);
        final String loaded = PluginOperations.loadedByCommand(plugin) ? "loaded " + TIME.format(Instant.ofEpochMilli(loadedAt)) + " by a command" : "loaded at startup";
        final TextComponent.Builder state = text().append(text(source == null ? "unknown" : source.getFileName().toString(), WHITE)).append(text(", " + loaded, GRAY));
        final List<PluginJars.Jar> declaring = PluginJars.declaring(jars, plugin.getName());
        if (declaring.size() > 1) {
            final List<String> files = new ArrayList<>();
            for (final PluginJars.Jar jar : declaring) {
                files.add(jar.fileName());
            }
            return state.append(text(" · " + declaring.size() + " jars declare it: " + String.join(", ", files) + ": keep one", RED)).build();
        }
        if (declaring.isEmpty()) {
            return state.append(text(" · no jar in plugins/ declares it anymore", RED)).build();
        }
        final PluginJars.Jar onDisk = declaring.getFirst();
        final String version = onDisk.meta().getVersion();
        final boolean sameFile = source != null && onDisk.path().toAbsolutePath().normalize().equals(source.toAbsolutePath().normalize());
        if (onDisk.problem() != null) {
            return state.append(text(" · on disk " + onDisk.fileName() + " " + onDisk.problem(), RED)).build();
        }
        if (!sameFile || !version.equals(plugin.getPluginMeta().getVersion()) || onDisk.modified() > loadedAt) {
            return state.append(text(" · on disk: " + (sameFile ? "" : onDisk.fileName() + " ") + version + ", changed " + TIME.format(Instant.ofEpochMilli(onDisk.modified())) + ": a reload loads it", YELLOW)).build();
        }
        return state.append(text(" · unchanged on disk", GRAY)).build();
    }

    private static Component reloadVerdict(final Plugin plugin, final boolean paper) {
        if (paper) {
            return text("only with a restart (Paper loads Paper plugins at startup)", RED);
        }
        final Set<Plugin> users = PluginOperations.users(plugin);
        final List<Plugin> chain = new ArrayList<>(users);
        chain.add(plugin);
        final List<String> services = PluginOperations.foreignServices(chain);
        if (!users.isEmpty()) {
            final List<String> names = new ArrayList<>();
            for (final Plugin user : users) {
                names.add(user.getName());
            }
            return text("with -d, which reloads the " + users.size() + " plugin" + (users.size() == 1 ? "" : "s") + " using it too (" + String.join(", ", names) + ")"
                + (services.isEmpty() ? "" : "; and -f: it provides " + String.join(", ", services)), YELLOW);
        }
        if (!services.isEmpty()) {
            return text("with -f: it provides " + String.join(", ", services) + " to other plugins, which keep the old one", YELLOW);
        }
        return text("ready", GREEN);
    }

    private static void appendDependencies(final TextComponent.Builder builder, final List<String> names, final boolean required) {
        boolean first = true;
        for (final String name : names) {
            if (!first) {
                builder.append(text(", ", GRAY));
            }
            first = false;
            final @Nullable Plugin dependency = Bukkit.getPluginManager().getPlugin(name);
            final NamedTextColor color = dependency == null ? (required ? RED : DARK_GRAY) : dependency.isEnabled() ? GREEN : YELLOW;
            builder.append(text(name, color));
        }
    }

    public static void commandInfo(final CommandSender sender, final String input) {
        final String label = (input.startsWith("/") ? input.substring(1) : input).toLowerCase(Locale.ROOT);
        final RootCommandNode<CommandSourceStack> root = PluginCommandTree.root();
        final @Nullable CommandNode<CommandSourceStack> node = root.getChild(label);
        if (node == null) {
            final List<String> close = new ArrayList<>();
            for (final CommandNode<CommandSourceStack> child : root.getChildren()) {
                if (close.size() < 8 && child.getName().indexOf(':') < 0 && child.getName().startsWith(label.substring(0, Math.min(3, label.length())))) {
                    close.add("/" + child.getName());
                }
            }
            sender.sendMessage(text("No command /" + label + "." + (close.isEmpty() ? "" : " Close: " + String.join(" ", close)), RED));
            return;
        }
        final @Nullable String owner = PluginCommandTree.owner(node);
        final @Nullable Plugin plugin = owner == null ? null : Bukkit.getPluginManager().getPlugin(owner);
        final String who = plugin != null ? plugin.getName() + " " + plugin.getPluginMeta().getVersion() : owner != null ? owner + " (not loaded anymore)" : serverPart(node);
        final @Nullable Command bukkit = node instanceof BukkitCommandNode bukkitNode ? bukkitNode.getBukkitCommand() : null;
        final String kind = bukkit != null ? "Bukkit command" : node.apiCommandMeta != null ? "Brigadier command" : "Minecraft command";
        sender.sendMessage(text().append(text("/" + label, WHITE, TextDecoration.BOLD)).append(text(" → ", GRAY)).append(text(who, plugin != null ? GREEN : WHITE))
            .append(text(" · " + kind, GRAY)).build());

        final List<String> labels = new ArrayList<>();
        final List<String> hidden = new ArrayList<>();
        final String plain = label.substring(label.indexOf(':') + 1);
        for (final CommandNode<CommandSourceStack> child : root.getChildren()) {
            final String name = child.getName();
            if (PluginCommandTree.sameCommand(node, child)) {
                labels.add(name);
            } else if (name.equals(plain) || name.endsWith(":" + plain) && name.indexOf(':') == name.length() - plain.length() - 1) {
                final @Nullable String other = PluginCommandTree.owner(child);
                hidden.add("/" + name + " (" + (other != null ? other : serverPart(child)) + ")");
            }
        }
        labels.sort((a, b) -> a.indexOf(':') < 0 == b.indexOf(':') < 0 ? a.compareTo(b) : a.indexOf(':') < 0 ? -1 : 1);
        sender.sendMessage(line("Labels", text("/" + String.join(" /", labels), WHITE)));

        final @Nullable APICommandMeta meta = node.apiCommandMeta;
        final @Nullable String description = bukkit != null ? bukkit.getDescription() : meta != null ? meta.description() : null;
        if (description != null && !description.isBlank()) {
            sender.sendMessage(line("Description", text(description, WHITE)));
        }
        if (bukkit != null && !bukkit.getUsage().isBlank() && !bukkit.getUsage().equals("/" + bukkit.getName())) {
            sender.sendMessage(line("Usage", text(bukkit.getUsage().replace("<command>", label), WHITE)));
        }
        if (bukkit != null) {
            final @Nullable String permission = bukkit.getPermission();
            sender.sendMessage(line("Permission", permission == null || permission.isBlank() ? text("none checked by the server (the plugin may check its own)", GRAY) : permissions(permission)));
        }
        if (!hidden.isEmpty()) {
            sender.sendMessage(line("Also", text(String.join(", ", hidden) + ", hidden by this one", YELLOW)));
        }
    }

    private static Component permissions(final String permissions) {
        final TextComponent.Builder builder = text();
        boolean first = true;
        for (final String name : permissions.split(";")) {
            if (!first) {
                builder.append(text(" or ", GRAY));
            }
            first = false;
            final @Nullable Permission permission = Bukkit.getPluginManager().getPermission(name);
            final String byDefault = permission == null ? "not declared: operators only, unless granted" : switch (permission.getDefault()) {
                case TRUE -> "everyone";
                case FALSE -> "nobody, unless granted";
                case OP -> "operators, unless granted";
                case NOT_OP -> "everyone but operators";
            };
            builder.append(text(name, WHITE)).append(text(" (default: " + byDefault + ")", GRAY));
        }
        return builder.build();
    }

    private static String serverPart(final CommandNode<CommandSourceStack> node) {
        if (node instanceof BukkitCommandNode bukkit) {
            final Command command = bukkit.getBukkitCommand();
            if (command instanceof VanillaCommandWrapper) {
                return "Minecraft";
            }
            final String type = command.getClass().getName();
            if (type.startsWith("org.bxteam.divinemc.")) {
                return "DivineMC";
            }
            if (type.startsWith("org.purpurmc.")) {
                return "Purpur";
            }
            if (type.startsWith("io.papermc.") || type.startsWith("com.destroystokyo.") || type.startsWith("ca.spottedleaf.")) {
                return "Paper";
            }
            if (type.startsWith("me.lucko.spark.")) {
                return "spark (bundled)";
            }
            if (type.startsWith("org.spigotmc.")) {
                return "Spigot";
            }
            return "Bukkit";
        }
        return node.apiCommandMeta != null ? "Paper" : "Minecraft";
    }

    private static String count(final int count, final String noun) {
        return count + " " + noun + (count == 1 ? "" : "s");
    }

    private static Component line(final String label, final Component value) {
        return text().append(text(" " + label + ": ", GRAY)).append(value).build();
    }
}
