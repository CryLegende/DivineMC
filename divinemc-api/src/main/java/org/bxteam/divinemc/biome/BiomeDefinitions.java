package org.bxteam.divinemc.biome;

import org.bukkit.NamespacedKey;

/**
 * The definitions of the biomes, changed while the server runs.
 *
 * <p>A biome keeps its name, its number and its chunks: only what it is changes. The server uses the new definition at once. A client is
 * given the biomes when it joins and never again, so each player sees the change the next time they join.
 *
 * <p>Nothing is written to the disk: the data pack the biome comes from has to be changed as well, or the old definition is back after a
 * restart.
 */
public final class BiomeDefinitions {
    private BiomeDefinitions() {
    }

    /**
     * Gives a new definition to a biome the server has. Any thread: the definition is read and checked on the calling one, and the server
     * thread takes the result, at once when it is the one calling, before its next tick otherwise.
     *
     * <p>Its climate, colours, sounds, particles and creatures change. What it generates in new chunks ({@code carvers} and
     * {@code features}) has to be written too, but only counts after a restart.
     *
     * @param json the definition, as in the file of a data pack ({@code data/<namespace>/worldgen/biome/<name>.json})
     * @throws IllegalArgumentException if the server has no such biome, or this is not the definition of a biome; nothing has changed
     */
    public static void redefine(final NamespacedKey biome, final String json) {
        BiomeDefinitionsProvider.INSTANCE.redefine(biome, json);
    }
}
