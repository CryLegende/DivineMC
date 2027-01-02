package org.bxteam.divinemc.util;

import io.netty.buffer.Unpooled;
import io.papermc.paper.util.sanitizer.ItemObfuscationSession;
import java.util.Collections;
import java.util.List;
import net.minecraft.core.component.DataComponents;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.chat.Component;
import net.minecraft.server.network.Filterable;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.component.WrittenBookContent;
import org.bukkit.support.RegistryHelper;
import org.bukkit.support.environment.VanillaFeature;
import org.jspecify.annotations.NullMarked;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

@VanillaFeature
@NullMarked
class BookPagesHiddenTest {
    private static ItemStack book() {
        final ItemStack stack = new ItemStack(Items.WRITTEN_BOOK);
        final List<Filterable<Component>> pages = Collections.nCopies(100, Filterable.passThrough(Component.literal("a".repeat(1000))));
        stack.set(DataComponents.WRITTEN_BOOK_CONTENT, new WrittenBookContent(Filterable.passThrough("Title"), "Author", 1, pages, true));
        return stack;
    }

    private static ItemStack sent(final ItemStack stack, final int[] size) {
        final RegistryFriendlyByteBuf buf = new RegistryFriendlyByteBuf(Unpooled.buffer(), RegistryHelper.registryAccess());
        ItemStack.OPTIONAL_STREAM_CODEC.encode(buf, stack);
        size[0] = buf.readableBytes();
        return ItemStack.OPTIONAL_STREAM_CODEC.decode(buf);
    }

    @Test
    void theOwnerReadsThePagesTheOthersOnlyGetTheCover() {
        final int[] size = new int[1];
        assertEquals(100, sent(book(), size).get(DataComponents.WRITTEN_BOOK_CONTENT).pages().size());
        assertTrue(size[0] > 100_000);
        final ItemStack shown;
        try (ItemObfuscationSession ignored = ItemObfuscationSession.start(ItemObfuscationSession.ObfuscationLevel.OVERSIZED)) {
            shown = sent(book(), size);
        }
        assertTrue(size[0] < 200, "sent " + size[0] + " bytes");
        final WrittenBookContent cover = shown.get(DataComponents.WRITTEN_BOOK_CONTENT);
        assertEquals("Title", cover.title().raw());
        assertEquals("Author", cover.author());
        assertTrue(cover.pages().isEmpty());
        assertEquals(100, sent(book(), size).get(DataComponents.WRITTEN_BOOK_CONTENT).pages().size(), "the cached encoding is not shared");
    }
}
