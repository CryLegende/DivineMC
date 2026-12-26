package org.bxteam.divinemc.biome;

import com.google.gson.JsonElement;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;
import com.mojang.serialization.JsonOps;
import net.minecraft.core.Holder;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.level.biome.Biome;
import org.bukkit.NamespacedKey;
import org.bukkit.craftbukkit.util.CraftNamespacedKey;
import org.jspecify.annotations.NullMarked;

/** SkyHand: the live side of {@link BiomeDefinitions}. The biome object of the registry stays the same, since everything holds on to it. */
@NullMarked
public final class ServerBiomeDefinitions implements BiomeDefinitionsProvider {

    @Override
    public void redefine(final NamespacedKey biome, final String json) {
        final MinecraftServer server = MinecraftServer.getServer();
        final RegistryAccess registries = server.registryAccess();
        final Holder.Reference<Biome> known = registries.lookupOrThrow(Registries.BIOME)
            .get(ResourceKey.create(Registries.BIOME, CraftNamespacedKey.toMinecraft(biome)))
            .orElseThrow(() -> new IllegalArgumentException("Unknown biome " + biome));
        final JsonElement definition;
        try {
            definition = JsonParser.parseString(json);
        } catch (final JsonParseException e) {
            throw new IllegalArgumentException("Not JSON: " + e.getMessage(), e);
        }
        final Biome redefined = Biome.DIRECT_CODEC.parse(registries.createSerializationContext(JsonOps.INSTANCE), definition)
            .getOrThrow(problem -> new IllegalArgumentException("Not a biome: " + problem));
        if (server.isSameThread()) {
            known.value().skyhand$redefine(redefined);
        } else {
            server.execute(() -> known.value().skyhand$redefine(redefined));
        }
    }
}
