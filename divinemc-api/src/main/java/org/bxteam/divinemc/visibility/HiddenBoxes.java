package org.bxteam.divinemc.visibility;

import org.bukkit.entity.Entity;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;
import org.jspecify.annotations.Nullable;

/**
 * What walls hide from a player, for the things only his client knows of: the models, texts and scenery a plugin sends him in packets.
 *
 * <p>The server already keeps from a player the entities that solid blocks hide from him ({@code network.raytrace-entity-culling} in
 * divinemc.yml). It cannot do it for what a plugin draws without telling it. The plugin gives here the boxes of what it draws for a
 * player, and is told which ones he cannot see: it can stop drawing them, and what they do in the meantime need not be sent.
 *
 * <p>The boxes are looked at with the entities, away from the tick, every {@code check-interval-ms}. A box is hidden once no part of it
 * can be seen from the player's eyes, from where a third person camera may be, nor from the places he can have reached by the time what he
 * is sent arrives: the higher his ping and his speed, the earlier a box is shown before he turns the corner. A box is never said hidden
 * without proof, and one that was seen stays so for {@code visibility-timeout-ms}.
 *
 * <p>All of it can be called from any thread. What was given is forgotten when the player leaves or the plugin is disabled.
 */
public interface HiddenBoxes {

    /**
     * The boxes this plugin watches for this player: always the same object as long as he stays connected.
     *
     * @return null when the server does not look through walls (the setting is off): everything is to be drawn
     */
    static @Nullable HiddenBoxes of(final Plugin plugin, final Player player) {
        return HiddenBoxesProvider.INSTANCE.of(plugin, player);
    }

    /**
     * Starts watching a box in the player's world, or watches it anew somewhere else. It is seen until it is proven hidden.
     *
     * @param id a number of the plugin's choosing: the entity id of what the box holds, for example
     */
    void watch(int id, double minX, double minY, double minZ, double maxX, double maxY, double maxZ);

    /**
     * Starts watching a box that moves with an entity: a companion on a shoulder, what a player wears or carries. It is looked for where the
     * entity is, without being told, and stays hidden or seen as it moves until it is looked for again.
     *
     * @param id   a number of the plugin's choosing
     * @param minX from the place of the entity (its feet), like the others; the box does not turn with it
     */
    void follow(int id, Entity entity, double minX, double minY, double minZ, double maxX, double maxY, double maxZ);

    /**
     * Puts a box somewhere else, or gives it another size: from the place of the entity it moves with, for one that does. It stays hidden or
     * seen until it is looked for there. Nothing happens if it is not watched.
     */
    void move(int id, double minX, double minY, double minZ, double maxX, double maxY, double maxZ);

    /** Stops watching a box. Nothing happens if it was not watched. */
    void forget(int id);

    /** Stops watching every box, and drops what {@link #takeChanged} had to say: to be called when the player changes world. */
    void forgetAll();

    /** Whether walls hide this box from the player. False for a box that is not watched. */
    boolean isHidden(int id);

    /**
     * The boxes that became hidden or visible since this was last asked, each once: {@link #isHidden} says which. Empty when none did, which
     * costs next to nothing: it can be asked every tick.
     */
    int[] takeChanged();
}
