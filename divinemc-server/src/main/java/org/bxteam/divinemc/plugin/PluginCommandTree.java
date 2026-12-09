package org.bxteam.divinemc.plugin;

import com.mojang.brigadier.tree.CommandNode;
import com.mojang.brigadier.tree.LiteralCommandNode;
import com.mojang.brigadier.tree.RootCommandNode;
import io.papermc.paper.command.brigadier.APICommandMeta;
import io.papermc.paper.command.brigadier.CommandSourceStack;
import io.papermc.paper.command.brigadier.PaperBrigadier;
import io.papermc.paper.command.brigadier.PaperCommands;
import io.papermc.paper.command.brigadier.ShadowBrigNode;
import io.papermc.paper.command.brigadier.bukkit.BukkitBrigForwardingMap;
import io.papermc.paper.command.brigadier.bukkit.BukkitCommandNode;
import io.papermc.paper.plugin.lifecycle.event.LifecycleEventRunner;
import io.papermc.paper.plugin.lifecycle.event.registrar.RegistrarEventImpl;
import io.papermc.paper.plugin.lifecycle.event.registrar.ReloadableRegistrarEvent;
import io.papermc.paper.plugin.lifecycle.event.types.LifecycleEventType;
import io.papermc.paper.plugin.lifecycle.event.types.LifecycleEvents;
import io.papermc.paper.plugin.provider.classloader.ConfiguredPluginClassLoader;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import net.minecraft.server.MinecraftServer;
import org.bukkit.Bukkit;
import org.bukkit.command.Command;
import org.bukkit.command.CommandMap;
import org.bukkit.command.PluginIdentifiableCommand;
import org.bukkit.craftbukkit.CraftServer;
import org.bukkit.craftbukkit.help.SimpleHelpMap;
import org.bukkit.plugin.Plugin;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;

/**
 * The root commands of the server as plugins registered them: Bukkit commands (plugin.yml, command map) and Brigadier
 * commands (Paper's lifecycle API) live side by side in one dispatcher.
 */
@NullMarked
public final class PluginCommandTree {
    private PluginCommandTree() {
    }

    /** The dispatcher root seen through Paper's API: Bukkit command nodes and API nodes still carry their owner. */
    public static RootCommandNode<CommandSourceStack> root() {
        return PaperCommands.INSTANCE.getDispatcherInternal().getRoot();
    }

    /** The plugin answering this root command, or {@code null} when the server itself does (Minecraft, Paper...). */
    public static @Nullable String owner(final CommandNode<CommandSourceStack> node) {
        if (node instanceof BukkitCommandNode bukkit) {
            return owner(bukkit.getBukkitCommand());
        }
        final APICommandMeta meta = node.apiCommandMeta;
        if (meta != null) {
            return meta.pluginMeta() == null ? null : meta.pluginMeta().getName();
        }
        final CommandNode<?> handle = handle(node);
        @Nullable String owner = codeOwner(handle);
        if (owner == null) {
            for (final CommandNode<?> child : handle.getChildren()) {
                owner = codeOwner(child);
                if (owner != null) {
                    break;
                }
            }
        }
        return owner;
    }

    public static @Nullable String owner(final Command command) {
        if (command instanceof PluginIdentifiableCommand identifiable) {
            try {
                return identifiable.getPlugin().getName();
            } catch (final RuntimeException ignored) {
                // a broken command: fall back to its class
            }
        }
        return pluginOf(command.getClass());
    }

    /** The plugin whose class loader defined this class (lambdas included), or {@code null} for a server class. */
    public static @Nullable String pluginOf(final Class<?> type) {
        for (ClassLoader loader = type.getClassLoader(); loader != null; loader = loader.getParent()) {
            if (loader instanceof ConfiguredPluginClassLoader plugin) {
                return plugin.getConfiguration().getName();
            }
        }
        return null;
    }

    public static CommandNode<?> handle(final CommandNode<CommandSourceStack> node) {
        return node instanceof ShadowBrigNode shadow ? shadow.getHandle() : node;
    }

    /** Whether two root nodes run the same command (a label and its aliases). */
    public static boolean sameCommand(final CommandNode<CommandSourceStack> a, final CommandNode<CommandSourceStack> b) {
        if (a instanceof BukkitCommandNode bukkitA) {
            return b instanceof BukkitCommandNode bukkitB && bukkitA.getBukkitCommand() == bukkitB.getBukkitCommand();
        }
        if (b instanceof BukkitCommandNode) {
            return false;
        }
        final CommandNode<?> handleA = handle(a);
        final CommandNode<?> handleB = handle(b);
        if (handleA == handleB || handleA.getRedirect() == handleB || handleB.getRedirect() == handleA) {
            return true;
        }
        if (handleA.getCommand() != null) {
            return handleA.getCommand() == handleB.getCommand();
        }
        final Collection<? extends CommandNode<?>> childrenA = handleA.getChildren();
        return !childrenA.isEmpty() && childrenA.iterator().next() == handleB.getChild(childrenA.iterator().next().getName());
    }

    private static @Nullable String codeOwner(final CommandNode<?> node) {
        final com.mojang.brigadier.Command<?> command = node.getCommand();
        final @Nullable String owner = command == null ? null : pluginOf(command.getClass());
        return owner != null ? owner : pluginOf(node.getRequirement().getClass());
    }

    /** Removes the root commands this plugin answers and returns their labels. */
    public static List<String> remove(final Plugin plugin) {
        final RootCommandNode<CommandSourceStack> root = root();
        final List<String> labels = new ArrayList<>();
        final List<Command> bukkitCommands = new ArrayList<>();
        for (final CommandNode<CommandSourceStack> child : new ArrayList<>(root.getChildren())) {
            if (plugin.getName().equalsIgnoreCase(owner(child))) {
                labels.add(child.getName());
                if (child instanceof BukkitCommandNode bukkit) {
                    bukkitCommands.add(bukkit.getBukkitCommand());
                }
            }
        }
        for (final String label : labels) {
            root.removeCommand(label);
        }
        final CommandMap commandMap = Bukkit.getCommandMap();
        for (final Command command : bukkitCommands) {
            command.unregister(commandMap);
        }
        return labels;
    }

    /**
     * Hands each freed plain label back to a command another plugin or Minecraft still has as {@code namespace:label},
     * as the server would have done at startup without the unloaded plugin. Returns "label (owner)" for each one.
     */
    public static List<String> restore(final Collection<String> freed) {
        final RootCommandNode<CommandSourceStack> root = root();
        final List<String> restored = new ArrayList<>();
        for (final String label : freed) {
            if (label.indexOf(':') >= 0 || root.getChild(label) != null) {
                continue;
            }
            final String suffix = ":" + label;
            for (final CommandNode<CommandSourceStack> child : new ArrayList<>(root.getChildren())) {
                final String name = child.getName();
                if (name.endsWith(suffix) && name.indexOf(':') == name.length() - suffix.length() && give(root, label, child)) {
                    restored.add("/" + label + " (" + name.substring(0, name.indexOf(':')) + ")");
                    break;
                }
            }
        }
        return restored;
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static boolean give(final RootCommandNode<CommandSourceStack> root, final String label, final CommandNode<CommandSourceStack> node) {
        if (node instanceof BukkitCommandNode bukkit) {
            BukkitBrigForwardingMap.INSTANCE.put(label, bukkit.getBukkitCommand());
            return true;
        }
        if (node instanceof ShadowBrigNode shadow) {
            if (shadow.getHandle() instanceof LiteralCommandNode<?> literal) {
                MinecraftServer.getServer().getCommands().upstreamDispatcher.getRoot().addChild(PaperBrigadier.copyLiteral(label, (LiteralCommandNode) literal));
                return true;
            }
            return false;
        }
        if (node instanceof LiteralCommandNode<?> literal) {
            final LiteralCommandNode<CommandSourceStack> copy = PaperBrigadier.copyLiteral(label, (LiteralCommandNode<CommandSourceStack>) literal);
            copy.apiCommandMeta = literal.apiCommandMeta;
            root.addChild(copy);
            return true;
        }
        return false;
    }

    /** The labels (without namespace) this plugin answers now. */
    public static List<String> labelsOf(final Plugin plugin) {
        final List<String> labels = new ArrayList<>();
        for (final CommandNode<CommandSourceStack> child : root().getChildren()) {
            if (child.getName().indexOf(':') < 0 && plugin.getName().equalsIgnoreCase(owner(child))) {
                labels.add(child.getName());
            }
        }
        labels.sort(null);
        return labels;
    }

    /**
     * Runs Paper's commands lifecycle event for this plugin alone. Paper fires it at startup and on /minecraft:reload,
     * so a plugin registering Brigadier commands from it would otherwise have none until then.
     */
    @SuppressWarnings({"unchecked", "rawtypes"})
    public static void fireCommandsEvent(final Plugin plugin) {
        PaperCommands.INSTANCE.setValid();
        LifecycleEventRunner.INSTANCE.callEvent((LifecycleEventType) LifecycleEvents.COMMANDS,
            new RegistrarEventImpl.ReloadableImpl<>(PaperCommands.INSTANCE, Plugin.class, ReloadableRegistrarEvent.Cause.INITIAL),
            owner -> owner == plugin);
    }

    /** Rebuilds /help and sends every player the command tree again. */
    public static void refresh() {
        final CraftServer server = (CraftServer) Bukkit.getServer();
        final SimpleHelpMap help = (SimpleHelpMap) server.getHelpMap();
        help.clear();
        help.initializeGeneralTopics();
        help.initializeCommands();
        server.syncCommands();
    }
}
