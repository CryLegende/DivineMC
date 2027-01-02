package org.bxteam.divinemc.util;

import com.mojang.authlib.GameProfileRepository;
import java.nio.file.Path;
import java.util.UUID;
import net.minecraft.server.players.CachedUserNameToIdResolver;
import net.minecraft.server.players.NameAndId;
import org.bukkit.support.environment.VanillaFeature;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.Mockito.mock;

/** SkyHand: a player who was renamed is found under his new name, with the id he always had. */
@VanillaFeature
class KnownNamesTest {
    private static final UUID ALICE = NameAndId.createOffline("Alice").id();

    @TempDir
    Path folder;
    private CachedUserNameToIdResolver cache;

    @BeforeEach
    void open() {
        this.cache = new CachedUserNameToIdResolver(mock(GameProfileRepository.class), this.folder.resolve("usercache.json").toFile());
    }

    private UUID found(final String name) {
        return KnownNames.offline(this.cache, name).id();
    }

    @Test
    void aNameNeverSeenGivesItsOwnId() {
        assertEquals(ALICE, this.found("Alice"));
        assertNull(KnownNames.current(this.cache, ALICE));
    }

    @Test
    void aRenamedPlayerKeepsHisId() {
        this.cache.add(new NameAndId(ALICE, "Alice"));
        this.cache.add(new NameAndId(ALICE, "Alicia"));
        assertEquals(ALICE, this.found("Alicia"));
        assertEquals(ALICE, this.found("alicia"), "typed without its capital letter");
        assertEquals(ALICE, this.found("Alice"), "his former name, as long as nobody else came under it");
        assertEquals("Alicia", KnownNames.current(this.cache, ALICE));
    }

    @Test
    void whoeverTakesAFormerNameIsSomeoneElse() {
        final UUID other = UUID.nameUUIDFromBytes("OfflinePlayer:Alice#1".getBytes());
        this.cache.add(new NameAndId(ALICE, "Alicia"));
        this.cache.add(new NameAndId(other, "Alice"));
        assertEquals(other, this.found("Alice"));
        assertEquals(ALICE, this.found("Alicia"));
        assertEquals("Alice", KnownNames.current(this.cache, other));
    }

    @Test
    void aBedrockPlayerIsFoundByHisName() {
        final UUID bedrock = new UUID(0, 0x9000000000000L);
        this.cache.add(new NameAndId(bedrock, ".Bob"));
        assertEquals(bedrock, this.found(".Bob"));
    }

    @Test
    void anOfficialIdLeftInTheCacheIsIgnored() {
        this.cache.add(new NameAndId(UUID.fromString("069a79f4-44e9-4726-a5be-fca90e38aaf5"), "Notch"));
        assertEquals(NameAndId.createOffline("Notch").id(), this.found("Notch"));
    }
}
