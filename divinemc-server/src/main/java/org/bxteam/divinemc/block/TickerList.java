package org.bxteam.divinemc.block;

import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import it.unimi.dsi.fastutil.objects.ObjectList;
import java.util.Collection;
import java.util.Comparator;
import java.util.function.Predicate;
import java.util.function.UnaryOperator;
import net.minecraft.world.level.block.entity.TickingBlockEntity;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;

/**
 * The block entity tickers of a level. Counts the changes other than additions at its end (plugins take tickers out and
 * put others back), so what was worked out from the list can be kept until then.
 */
@NullMarked
public final class TickerList extends ObjectArrayList<TickingBlockEntity> {
    private int reorders;

    public int reorders() {
        return this.reorders;
    }

    private void changedAt(final int index) {
        if (index != this.size) {
            this.reorders++;
        }
    }

    @Override
    public void add(final int index, final TickingBlockEntity ticker) {
        this.changedAt(index);
        super.add(index, ticker);
    }

    @Override
    public TickingBlockEntity set(final int index, final TickingBlockEntity ticker) {
        this.reorders++;
        return super.set(index, ticker);
    }

    @Override
    public TickingBlockEntity remove(final int index) {
        this.reorders++;
        return super.remove(index);
    }

    @Override
    public boolean remove(final @Nullable Object ticker) {
        this.reorders++;
        return super.remove(ticker);
    }

    @Override
    public void clear() {
        this.reorders++;
        super.clear();
    }

    @Override
    public void size(final int size) {
        this.reorders++;
        super.size(size);
    }

    @Override
    public void removeElements(final int from, final int to) {
        this.reorders++;
        super.removeElements(from, to);
    }

    @Override
    public void addElements(final int index, final TickingBlockEntity[] tickers, final int offset, final int length) {
        this.changedAt(index);
        super.addElements(index, tickers, offset, length);
    }

    @Override
    public void setElements(final int index, final TickingBlockEntity[] tickers, final int offset, final int length) {
        this.reorders++;
        super.setElements(index, tickers, offset, length);
    }

    @Override
    public boolean addAll(final int index, final Collection<? extends TickingBlockEntity> tickers) {
        this.changedAt(index);
        return super.addAll(index, tickers);
    }

    @Override
    public boolean addAll(final int index, final ObjectList<? extends TickingBlockEntity> tickers) {
        this.changedAt(index);
        return super.addAll(index, tickers);
    }

    @Override
    public boolean removeAll(final Collection<?> tickers) {
        this.reorders++;
        return super.removeAll(tickers);
    }

    @Override
    public boolean retainAll(final Collection<?> tickers) {
        this.reorders++;
        return super.retainAll(tickers);
    }

    @Override
    public boolean removeIf(final Predicate<? super TickingBlockEntity> filter) {
        this.reorders++;
        return super.removeIf(filter);
    }

    @Override
    public void replaceAll(final UnaryOperator<TickingBlockEntity> operator) {
        this.reorders++;
        super.replaceAll(operator);
    }

    @Override
    public void sort(final @Nullable Comparator<? super TickingBlockEntity> comparator) {
        this.reorders++;
        super.sort(comparator);
    }

    @Override
    public void unstableSort(final @Nullable Comparator<? super TickingBlockEntity> comparator) {
        this.reorders++;
        super.unstableSort(comparator);
    }
}
