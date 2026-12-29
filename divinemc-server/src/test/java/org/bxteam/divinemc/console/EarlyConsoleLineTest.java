package org.bxteam.divinemc.console;

import io.papermc.paper.console.BrigadierConsoleParser;
import java.util.List;
import net.minecraft.server.dedicated.DedicatedServer;
import org.bukkit.support.environment.VanillaFeature;
import org.jline.reader.ParsedLine;
import org.jline.reader.Parser;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/** SkyHand: a line typed in the console before the worlds are loaded is one word, and asks nothing of a server that cannot answer yet. */
@VanillaFeature
class EarlyConsoleLineTest {
    @Test
    void oneWordUntilTheWorldsAreLoaded() {
        final DedicatedServer server = mock(DedicatedServer.class, Mockito.RETURNS_DEFAULTS); // overworld() is null, as during the start
        final BrigadierConsoleParser parser = new BrigadierConsoleParser(server);
        for (final Parser.ParseContext context : Parser.ParseContext.values()) {
            final ParsedLine line = parser.parse("plugin list", 4, context);
            assertEquals("plugin list", line.line());
            assertEquals("plugin list", line.word());
            assertEquals(List.of("plugin list"), line.words());
            assertEquals(4, line.cursor());
            assertEquals(4, line.wordCursor());
        }
        assertEquals("", parser.parse("", 0, Parser.ParseContext.ACCEPT_LINE).word());
        verify(server, never()).createCommandSourceStack();
    }
}
