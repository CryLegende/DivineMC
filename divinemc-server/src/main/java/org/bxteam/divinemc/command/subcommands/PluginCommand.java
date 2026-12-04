package org.bxteam.divinemc.command.subcommands;

import io.papermc.paper.command.CommandUtil;
import io.papermc.paper.command.brigadier.CommandSourceStack;
import io.papermc.paper.plugin.entrypoint.Entrypoint;
import io.papermc.paper.plugin.entrypoint.LaunchEntryPointHandler;
import io.papermc.paper.plugin.provider.PluginProvider;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import com.mojang.brigadier.tree.CommandNode;
import net.minecraft.server.MinecraftServer;
import org.bukkit.Bukkit;
import org.bukkit.command.CommandSender;
import org.bukkit.permissions.PermissionDefault;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.java.JavaPlugin;
import org.bxteam.divinemc.command.DivineCommand;
import org.bxteam.divinemc.command.DivineSubCommandPermission;
import org.bxteam.divinemc.plugin.PluginCommandTree;
import org.bxteam.divinemc.plugin.PluginJars;
import org.bxteam.divinemc.plugin.PluginOperations;
import org.bxteam.divinemc.plugin.PluginReports;
import org.jspecify.annotations.NullMarked;

import static net.kyori.adventure.text.Component.text;
import static net.kyori.adventure.text.format.NamedTextColor.GRAY;
import static net.kyori.adventure.text.format.NamedTextColor.RED;

/** /divinemc plugin: load, unload and reload plugins without a restart, and tell who owns what. */
@NullMarked
public final class PluginCommand extends DivineSubCommandPermission {
    public static final String LITERAL_ARGUMENT = "plugin";
    public static final String PERM = DivineCommand.BASE_PERM + "." + LITERAL_ARGUMENT;
    private static final List<String> ACTIONS = List.of("load", "unload", "reload", "info", "cmdinfo");
    private static final List<String> OPTIONS = List.of("-d", "-f");

    public PluginCommand() {
        super(PERM, PermissionDefault.OP);
    }

    @Override
    public boolean execute(final CommandSender sender, final String subCommand, final String[] args) {
        if (args.length < 2) {
            usage(sender);
            return true;
        }
        final String action = args[0].toLowerCase(Locale.ROOT);
        final String target = args[1];
        boolean dependents = false;
        boolean force = false;
        for (int index = 2; index < args.length; index++) {
            switch (args[index].toLowerCase(Locale.ROOT)) {
                case "-d", "--dependents" -> dependents = true;
                case "-f", "--force" -> force = true;
                default -> {
                    sender.sendMessage(text("Unknown option " + args[index] + ".", RED));
                    usage(sender);
                    return true;
                }
            }
        }
        final boolean withDependents = dependents;
        final boolean forced = force;
        if (Bukkit.isPrimaryThread()) {
            run(sender, action, target, withDependents, forced);
        } else {
            MinecraftServer.getServer().execute(() -> run(sender, action, target, withDependents, forced));
        }
        return true;
    }

    private static void run(final CommandSender sender, final String action, final String target, final boolean dependents, final boolean force) {
        switch (action) {
            case "load" -> PluginOperations.run(sender, PluginOperations.Action.LOAD, target, false, false);
            case "unload" -> PluginOperations.run(sender, PluginOperations.Action.UNLOAD, target, dependents, force);
            case "reload" -> PluginOperations.run(sender, PluginOperations.Action.RELOAD, target, dependents, force);
            case "info" -> PluginReports.info(sender, target);
            case "cmdinfo" -> PluginReports.commandInfo(sender, target);
            default -> usage(sender);
        }
    }

    private static void usage(final CommandSender sender) {
        sender.sendMessage(text("/divinemc plugin load <jar or plugin>", GRAY));
        sender.sendMessage(text("/divinemc plugin unload <plugin> [-d] [-f]", GRAY));
        sender.sendMessage(text("/divinemc plugin reload <plugin> [-d] [-f]", GRAY));
        sender.sendMessage(text("/divinemc plugin info <plugin>", GRAY));
        sender.sendMessage(text("/divinemc plugin cmdinfo <command>", GRAY));
        sender.sendMessage(text("-d also unloads or reloads the plugins that use it, -f goes ahead even though some plugins will keep its old version.", GRAY));
    }

    @Override
    public List<String> tabComplete(final CommandSender sender, final String subCommand, final String[] args) {
        if (args.length <= 1) {
            return CommandUtil.getListMatchingLast(sender, args, ACTIONS);
        }
        final String action = args[0].toLowerCase(Locale.ROOT);
        if (args.length == 2) {
            return switch (action) {
                case "unload", "reload", "info" -> CommandUtil.getListMatchingLast(sender, args, loadedPlugins());
                case "load" -> CommandUtil.getListMatchingLast(sender, args, jarsNotLoaded());
                case "cmdinfo" -> CommandUtil.getListMatchingLast(sender, args, rootLabels(args[1].indexOf(':') >= 0));
                default -> List.of();
            };
        }
        return action.equals("unload") || action.equals("reload") ? CommandUtil.getListMatchingLast(sender, args, OPTIONS) : List.of();
    }

    private static List<String> loadedPlugins() {
        final List<String> names = new ArrayList<>();
        for (final Plugin plugin : Bukkit.getPluginManager().getPlugins()) {
            names.add(plugin.getName());
        }
        return names;
    }

    private static List<String> jarsNotLoaded() {
        final Set<String> loaded = new HashSet<>();
        for (final PluginProvider<JavaPlugin> provider : LaunchEntryPointHandler.INSTANCE.get(Entrypoint.PLUGIN).getRegisteredProviders()) {
            loaded.add(provider.getSource().getFileName().toString());
        }
        final List<String> names = new ArrayList<>();
        for (final Path jar : PluginJars.jarFiles(Bukkit.getPluginsFolder().toPath())) {
            final String file = jar.getFileName().toString();
            if (!loaded.contains(file)) {
                names.add(file.substring(0, file.length() - ".jar".length()));
            }
        }
        return names;
    }

    private static List<String> rootLabels(final boolean namespaced) {
        final List<String> labels = new ArrayList<>();
        for (final CommandNode<CommandSourceStack> child : PluginCommandTree.root().getChildren()) {
            if (namespaced || child.getName().indexOf(':') < 0) {
                labels.add(child.getName());
            }
        }
        return labels;
    }
}
