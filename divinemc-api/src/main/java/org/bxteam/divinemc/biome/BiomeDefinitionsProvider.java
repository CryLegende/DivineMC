package org.bxteam.divinemc.biome;

import org.bukkit.NamespacedKey;
import org.jetbrains.annotations.ApiStatus;

/** The server's side of {@link BiomeDefinitions}. */
@ApiStatus.Internal
public interface BiomeDefinitionsProvider {

    BiomeDefinitionsProvider INSTANCE = load();

    private static BiomeDefinitionsProvider load() {
        try {
            return (BiomeDefinitionsProvider) Class.forName("org.bxteam.divinemc.biome.ServerBiomeDefinitions").getConstructor().newInstance();
        } catch (final ReflectiveOperationException e) {
            throw new IllegalStateException("This server cannot change its biomes while it runs", e);
        }
    }

    void redefine(NamespacedKey biome, String json);
}
