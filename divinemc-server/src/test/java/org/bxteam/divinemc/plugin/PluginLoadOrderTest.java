package org.bxteam.divinemc.plugin;

import java.util.List;
import java.util.function.BiPredicate;
import org.bukkit.support.environment.VanillaFeature;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Plugins reloaded together come back in an order where each one finds what it uses already loaded, even when it only
 * took classes from it without declaring a dependency (so the server load order can be the wrong way round).
 */
@VanillaFeature
class PluginLoadOrderTest {
    @Test
    void usersComeAfterWhatTheyUse() {
        final BiPredicate<String, String> uses = (user, used) -> user.equals("Linker") && used.equals("Library")
            || user.equals("Addon") && used.equals("Linker");
        assertEquals(List.of("Library", "Linker", "Addon"), PluginOperations.loadOrder(List.of("Linker", "Library", "Addon"), uses));
    }

    @Test
    void aCycleKeepsTheServerOrder() {
        final BiPredicate<String, String> uses = (user, used) -> user.equals("A") && used.equals("B") || user.equals("B") && used.equals("A");
        assertEquals(List.of("C", "A", "B"), PluginOperations.loadOrder(List.of("A", "B", "C"), uses));
    }
}
