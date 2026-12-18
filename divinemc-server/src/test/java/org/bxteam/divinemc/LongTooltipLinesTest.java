package org.bxteam.divinemc;

import com.google.common.hash.HashCode;
import com.mojang.serialization.DynamicOps;
import io.netty.buffer.Unpooled;
import it.unimi.dsi.fastutil.objects.ReferenceLinkedOpenHashSet;
import java.util.List;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.component.DataComponentPatch;
import net.minecraft.core.component.DataComponents;
import net.minecraft.nbt.NbtOps;
import net.minecraft.nbt.Tag;
import net.minecraft.network.HashedPatchMap;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.ComponentSerialization;
import net.minecraft.network.chat.HoverEvent;
import net.minecraft.util.HashOps;
import net.minecraft.world.item.ItemStackTemplate;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.component.ItemLore;
import net.minecraft.world.item.component.TooltipDisplay;
import org.bukkit.support.RegistryHelper;
import org.bukkit.support.environment.VanillaFeature;
import org.bxteam.divinemc.util.LongTooltipLines;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Items with a name or a lore reach 26.4 clients with split_lines false, and the server must still recognise them
 * when the client sends them back (creative inventory) or hashes them (inventory clicks).
 */
@VanillaFeature
class LongTooltipLinesTest {
    private final RegistryAccess registries = RegistryHelper.registryAccess();

    private static DataComponentPatch loreItem() {
        return DataComponentPatch.builder()
            .set(DataComponents.LORE, new ItemLore(List.of(Component.literal("A lore line far wider than the 170 pixels a 26.4 client keeps on one line"))))
            .build();
    }

    private static TooltipDisplay display(final DataComponentPatch patch) {
        return (TooltipDisplay) patch.map.get(DataComponents.TOOLTIP_DISPLAY);
    }

    private RegistryFriendlyByteBuf buffer() {
        return new RegistryFriendlyByteBuf(Unpooled.buffer(), this.registries);
    }

    private DataComponentPatch roundTrip(final DataComponentPatch patch) {
        final RegistryFriendlyByteBuf buffer = this.buffer();
        DataComponentPatch.STREAM_CODEC.encode(buffer, patch);
        return DataComponentPatch.STREAM_CODEC.decode(buffer);
    }

    @Test
    void itemShownToClientKeepsItsLines() {
        assertFalse(display(LongTooltipLines.toClient(loreItem())).splitLines());

        final RegistryFriendlyByteBuf buffer = this.buffer();
        DataComponentPatch.STREAM_CODEC.encode(buffer, loreItem());
        assertEquals(2, buffer.readVarInt(), "lore and the added tooltip_display");
        assertEquals(0, buffer.readVarInt());
    }

    @Test
    void creativeItemComesBackAsTheServerSentIt() {
        final DataComponentPatch item = loreItem();
        assertEquals(item, this.roundTrip(item));

        final DataComponentPatch hidden = DataComponentPatch.builder()
            .set(DataComponents.LORE, new ItemLore(List.of(Component.literal("lore"))))
            .set(DataComponents.TOOLTIP_DISPLAY, new TooltipDisplay(true, false, new ReferenceLinkedOpenHashSet<>(List.of(DataComponents.ENCHANTMENTS))))
            .build();
        assertFalse(display(LongTooltipLines.toClient(hidden)).splitLines());
        assertEquals(hidden, this.roundTrip(hidden));
    }

    @Test
    void clientHashOfTheShownItemMatchesTheServerItem() {
        final DynamicOps<HashCode> hashOps = this.registries.createSerializationContext(HashOps.CRC32C_INSTANCE);
        final HashedPatchMap.HashGenerator hasher = component -> component.encodeValue(hashOps).getOrThrow().asInt();
        final DataComponentPatch item = loreItem();
        assertTrue(HashedPatchMap.create(LongTooltipLines.toClient(item), hasher).matches(item, hasher));
        assertFalse(HashedPatchMap.create(item, hasher).matches(item, hasher), "the client is shown split_lines false, never the bare item");
    }

    @Test
    void plainItemIsUntouched() {
        final DataComponentPatch plain = DataComponentPatch.builder().set(DataComponents.MAX_STACK_SIZE, 16).build();
        assertEquals(plain, LongTooltipLines.toClient(plain));
        assertEquals(plain, this.roundTrip(plain));
    }

    @Test
    void chatHoverKeepsItsLinesButSavedTextDoesNot() {
        final Component text = Component.literal("item").withStyle(style -> style.withHoverEvent(
            new HoverEvent.ShowItem(new ItemStackTemplate(Items.DIAMOND_SWORD.builtInRegistryHolder(), 1, loreItem()))));

        final RegistryFriendlyByteBuf buffer = this.buffer();
        ComponentSerialization.STREAM_CODEC.encode(buffer, text);
        final Component received = ComponentSerialization.STREAM_CODEC.decode(buffer);
        assertFalse(display(((HoverEvent.ShowItem) received.getStyle().getHoverEvent()).item().components()).splitLines());

        final Tag saved = ComponentSerialization.CODEC.encodeStart(this.registries.createSerializationContext(NbtOps.INSTANCE), text).getOrThrow();
        final Component loaded = ComponentSerialization.CODEC.parse(this.registries.createSerializationContext(NbtOps.INSTANCE), saved).getOrThrow();
        assertNull(display(((HoverEvent.ShowItem) loaded.getStyle().getHoverEvent()).item().components()));
    }
}
