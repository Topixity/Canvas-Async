package io.canvasmc.canvas.world.inventory;

import net.minecraft.core.NonNullList;
import net.minecraft.world.Container;
import net.minecraft.world.entity.EntityEquipment;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.inventory.RemoteSlot;
import net.minecraft.world.inventory.ResultContainer;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.inventory.TransientCraftingContainer;
import net.minecraft.world.item.ItemStack;
import org.jspecify.annotations.Nullable;

/**
 * Remembers a pass over all slots of a menu in which nothing had to be sent. What the client has equals the last known items for as
 * long as neither of both is changed, so the next passes only need to compare the current items with the last known ones, and
 * only those which can have changed: empty slots cannot change without a write to the list behind them.
 */
public final class CleanSlots {
    /**
     * Counts the changes of what the client is known to have, shared by the remote slots of a player.
     */
    public static final class RemoteChanges {
        private int count;

        public void increment() {
            this.count++;
        }
    }

    // plugins can use their own slots
    private static final ClassValue<Boolean> READS_CONTAINER = new ClassValue<>() {
        @Override
        protected Boolean computeValue(final Class<?> type) {
            try {
                return type.getMethod("getItem").getDeclaringClass() == Slot.class
                    && type.getMethod("getContainerSlot").getDeclaringClass() == Slot.class;
            } catch (final NoSuchMethodException | LinkageError unresolvable) {
                return false;
            }
        }
    };

    private final NonNullList<Slot> slotList;
    private final NonNullList<ItemStack> lastList;
    private final NonNullList<RemoteSlot> remoteList;
    private final RemoteChanges remoteChanges;
    private int remoteChangeCount;
    // the menu's own lists, followed by the lists the slots read from
    private NonNullList<?>[] lists = new NonNullList<?>[0];
    private int[] listChanges = new int[0];
    private @Nullable EntityEquipment equipment;
    private int equipmentChanges;

    // non-empty slots, compared by content
    private final ItemStack[] current;
    private final ItemStack[] last;
    private int compared;
    // slots whose source is unknown
    private final Slot[] asked;
    private final ItemStack[] askedLast;
    private int askedCount;

    private CleanSlots(
        final NonNullList<Slot> slotList, final NonNullList<ItemStack> lastList, final NonNullList<RemoteSlot> remoteList,
        final RemoteChanges remoteChanges
    ) {
        this.slotList = slotList;
        this.lastList = lastList;
        this.remoteList = remoteList;
        this.remoteChanges = remoteChanges;
        final int size = slotList.size();
        this.current = new ItemStack[size];
        this.last = new ItemStack[size];
        this.asked = new Slot[size];
        this.askedLast = new ItemStack[size];
    }

    /**
     * To be called after a pass in which the current item of every slot equalled both the last known item and the remote one.
     *
     * @param previous the result of the last call, reused if possible
     */
    public static @Nullable CleanSlots remember(
        final @Nullable CleanSlots previous, final NonNullList<Slot> slotList, final NonNullList<ItemStack> lastList,
        final NonNullList<RemoteSlot> remoteList
    ) {
        final int size = slotList.size();
        if (size == 0 || lastList.size() != size || remoteList.size() != size) {
            return null;
        }
        final RemoteChanges remoteChanges = remoteList.getFirst() instanceof final RemoteSlot.Synchronized remote ? remote.canvas$changes : null;
        if (remoteChanges == null) {
            return null; // changes would go unnoticed
        }
        CleanSlots ret = previous;
        if (ret == null || ret.slotList != slotList || ret.lastList != lastList || ret.remoteList != remoteList
            || ret.remoteChanges != remoteChanges || ret.current.length != size) {
            ret = new CleanSlots(slotList, lastList, remoteList, remoteChanges);
        }
        return ret.fill(size) ? ret : null;
    }

    private boolean fill(final int size) {
        NonNullList<?>[] lists = {this.slotList, this.lastList, this.remoteList};
        this.equipment = null;
        int compared = 0;
        int askedCount = 0;
        for (int i = 0; i < size; i++) {
            final RemoteSlot remote = this.remoteList.get(i);
            if (remote.getClass() != RemoteSlot.Synchronized.class || ((RemoteSlot.Synchronized)remote).canvas$changes != this.remoteChanges) {
                return false;
            }
            final Slot slot = this.slotList.get(i);
            final Container container = slot.container;
            final int index = slot.getContainerSlot();
            NonNullList<?> source = null;
            boolean known = false;
            if (READS_CONTAINER.get(slot.getClass())) {
                if (container.getClass() == Inventory.class) {
                    final Inventory inventory = (Inventory)container;
                    if (index >= 0 && index < inventory.getNonEquipmentItems().size()) {
                        source = inventory.getNonEquipmentItems();
                    } else if (inventory.equipment.canvas$countsChanges() && (this.equipment == null || this.equipment == inventory.equipment)) {
                        // the main hand has no index of its own
                        this.equipment = inventory.equipment;
                        known = true;
                    }
                } else if (container.getClass() == TransientCraftingContainer.class) {
                    source = ((TransientCraftingContainer)container).getContents() instanceof final NonNullList<ItemStack> items ? items : null;
                } else if (container.getClass() == ResultContainer.class) {
                    source = ((ResultContainer)container).getContents() instanceof final NonNullList<ItemStack> items ? items : null;
                }
            }
            final ItemStack last = this.lastList.get(i);
            if (source == null && !known) {
                this.asked[askedCount] = slot;
                this.askedLast[askedCount++] = last;
                continue;
            }
            if (source != null && !contains(lists, source)) {
                lists = java.util.Arrays.copyOf(lists, lists.length + 1);
                lists[lists.length - 1] = source;
            }
            final ItemStack current = slot.getItem();
            if (current != ItemStack.EMPTY || last != ItemStack.EMPTY) {
                this.current[compared] = current;
                this.last[compared++] = last;
            }
        }
        // no references to old items
        java.util.Arrays.fill(this.current, compared, size, null);
        java.util.Arrays.fill(this.last, compared, size, null);
        java.util.Arrays.fill(this.asked, askedCount, size, null);
        java.util.Arrays.fill(this.askedLast, askedCount, size, null);
        this.compared = compared;
        this.askedCount = askedCount;
        this.lists = lists;
        this.listChanges = new int[lists.length];
        for (int i = 0; i < lists.length; i++) {
            if (lists[i].getClass() != NonNullList.class) {
                return false;
            }
            this.listChanges[i] = lists[i].canvas$changes;
        }
        this.equipmentChanges = this.equipment == null ? 0 : this.equipment.canvas$getChanges();
        this.remoteChangeCount = this.remoteChanges.count;
        return true;
    }

    private static boolean contains(final NonNullList<?>[] lists, final NonNullList<?> list) {
        for (final NonNullList<?> other : lists) {
            if (other == list) {
                return true;
            }
        }
        return false;
    }

    /**
     * @return true if the current item of every slot still equals the last known item and the remote one, false if that is not known
     */
    public boolean isUnchanged(final NonNullList<Slot> slotList, final NonNullList<ItemStack> lastList, final NonNullList<RemoteSlot> remoteList) {
        if (this.remoteChanges.count != this.remoteChangeCount || this.slotList != slotList || this.lastList != lastList || this.remoteList != remoteList
            || this.equipment != null && this.equipment.canvas$getChanges() != this.equipmentChanges) {
            return false;
        }
        final NonNullList<?>[] lists = this.lists;
        final int[] listChanges = this.listChanges;
        for (int i = 0; i < lists.length; i++) {
            if (lists[i].canvas$changes != listChanges[i]) {
                return false;
            }
        }
        for (int i = 0, len = this.compared; i < len; i++) {
            if (!ItemStack.matches(this.last[i], this.current[i])) {
                return false;
            }
        }
        for (int i = 0, len = this.askedCount; i < len; i++) {
            if (!ItemStack.matches(this.askedLast[i], this.asked[i].getItem())) {
                return false;
            }
        }
        return true;
    }
}
