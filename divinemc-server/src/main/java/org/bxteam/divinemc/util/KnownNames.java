package org.bxteam.divinemc.util;

import java.util.UUID;
import net.minecraft.server.players.NameAndId;
import net.minecraft.server.players.UserNameToIdResolver;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;

/**
 * SkyHand: what the user cache knows of a player who is away, on a network in offline mode. His id is usually the one his name gives, but not
 * always: a player who was renamed kept the one of his first name, and a Bedrock player has the one of his Xbox account.
 */
@NullMarked
public final class KnownNames {
    private KnownNames() {
    }

    /** The player last seen under this name, whatever its case, or the one the name gives when it was never seen. */
    public static NameAndId offline(final UserNameToIdResolver cache, final String name) {
        final @Nullable NameAndId known = cache.getIfCached(name);
        // version 4: an official id, left from the time the server was in online mode
        return known == null || known.id().version() == 4 ? NameAndId.createOffline(name) : known;
    }

    /** The name this player goes by today, or null when the cache does not know him. */
    public static @Nullable String current(final UserNameToIdResolver cache, final UUID id) {
        return cache.get(id).map(NameAndId::name).filter(name -> !name.isEmpty()).orElse(null);
    }
}
