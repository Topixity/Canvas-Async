package io.canvasmc.canvas.threadedregions.world.tracking;

import ca.spottedleaf.moonrise.common.PlatformHooks;
import ca.spottedleaf.moonrise.common.list.ReferenceList;
import java.util.Arrays;
import net.minecraft.server.level.ServerPlayer;
import org.bukkit.craftbukkit.entity.CraftPlayer;
import org.jspecify.annotations.NullMarked;

/**
 * What changed about the players of a region since the last look, for the entity tracker.
 * <p>
 * Whether a player sees an entity depends on the distance of the two and on a few things that change rarely. Instead of asking
 * for every pair in every tick, every player is looked at once per tick:
 * <ul>
 *     <li>the largest movement of all players is added to an odometer. An entity which knows how far it and any player have to
 *     move before the next pair can change only has to compare that with the odometer</li>
 *     <li>players which moved very far or changed in another way are listed, every entity looks at them separately</li>
 * </ul>
 * Only used by the thread that ticks the region. {@link #markStale()} can be called by any thread, see there.
 */
@NullMarked
public final class RegionViewers {

    /**
     * Evaluates every pair in addition and logs an error if a result differs.
     */
    public static final boolean VERIFY = Boolean.getBoolean("canvas.verify.tracker");

    /**
     * Movements longer than this per tick (blocks) are not added to the odometer.
     */
    private static final double FAR_MOVEMENT = 1.0;
    private static final ServerPlayer[] NO_PLAYERS = new ServerPlayer[0];

    private final ReferenceList<ServerPlayer> players = new ReferenceList<>(NO_PLAYERS);

    private ServerPlayer[] changed = NO_PLAYERS;
    private int changedCount;
    private long sequence;
    private long epoch;
    private double odometer;
    private boolean vertical;
    private boolean stale = true;

    public void addPlayer(final ServerPlayer player) {
        this.players.add(player);
        player.canvas$viewerState.owner = this;
        player.canvas$viewerState.player = player;
        this.stale = true;
    }

    public void removePlayer(final ServerPlayer player) {
        this.players.remove(player);
        final ViewerState state = player.canvas$viewerState;
        if (state.region == this) {
            state.region = null;
        }
        if (state.owner == this) {
            state.owner = null;
            state.player = null;
        }
        // do not keep players which left
        for (int i = 0; i < this.changedCount; ++i) {
            if (this.changed[i] == player) {
                this.changed[i] = this.changed[--this.changedCount];
                this.changed[this.changedCount] = null;
                break;
            }
        }
    }

    /**
     * Something about a player changed since the last sample. Has to be called for changes which happen while entities are
     * tracked (events), everything else is found by the next tick anyway. That is why a plain field is enough.
     */
    void markStale() {
        this.stale = true;
    }

    public boolean isStale() {
        return this.stale;
    }

    /**
     * Increases by one with every sample. Entities have to look at {@link #getChanged(int)} of every sample.
     */
    public long getSequence() {
        return this.sequence;
    }

    /**
     * Changes when all pairs have to be evaluated.
     */
    public long getEpoch() {
        return this.epoch;
    }

    /**
     * No player which is not in {@link #getChanged(int)} has moved further between two samples than the difference of this value.
     */
    public double getOdometer() {
        return this.odometer;
    }

    public int getChangedCount() {
        return this.changedCount;
    }

    public ServerPlayer getChanged(final int index) {
        return this.changed[index];
    }

    private void invalidate() {
        Arrays.fill(this.changed, 0, this.changedCount, null);
        this.changedCount = 0;
        ++this.epoch;
    }

    /**
     * @param vertical whether the vertical distance matters
     */
    public void sample(final boolean vertical) {
        this.stale = false;
        final long sequence = ++this.sequence;
        Arrays.fill(this.changed, 0, this.changedCount, null);
        this.changedCount = 0;
        if (this.vertical != vertical) {
            this.vertical = vertical;
            ++this.epoch;
        }

        final PlatformHooks hooks = PlatformHooks.get();
        final ServerPlayer[] players = this.players.getRawDataUnchecked();
        final int length = this.players.size();
        final int maxChanged = 8 + (length >> 4);
        double farthest = 0.0;
        double farthestOfAll = 0.0;
        int changedCount = 0;
        int farCount = 0;

        for (int i = 0; i < length; ++i) {
            final ServerPlayer player = players[i];
            final ViewerState state = player.canvas$viewerState;
            final double x = player.getX();
            final double y = player.getY();
            final double z = player.getZ();
            final double dx = x - state.x;
            final double dz = z - state.z;
            double moved = Math.sqrt(dx * dx + dz * dz);
            if (vertical) {
                moved = Math.max(moved, Math.abs(y - state.y));
            }
            state.x = x;
            state.y = y;
            state.z = z;

            final boolean known = state.region == this && state.sequence == sequence - 1L;
            state.region = this;
            state.sequence = sequence;
            // no short circuit, this has to store the new state
            state.movedFar = false;
            if (state.update(player, hooks.getSendViewDistance(player)) | !known | !(moved <= Double.MAX_VALUE)) {
                ++changedCount;
            } else if (moved > FAR_MOVEMENT) {
                state.movedFar = true;
                farthestOfAll = Math.max(farthestOfAll, moved);
                ++farCount;
            } else {
                farthest = Math.max(farthest, moved);
                continue;
            }
            if (!state.movedFar || changedCount + farCount <= maxChanged) {
                this.addChanged(player);
            }
        }

        if (changedCount > maxChanged) {
            // looking at all of them separately is not cheaper than evaluating everything
            this.invalidate();
        } else if (changedCount + farCount > maxChanged) {
            // everybody is fast, for example because the server is slow
            int kept = 0;
            for (int i = 0; i < this.changedCount; ++i) {
                final ServerPlayer player = this.changed[i];
                if (!player.canvas$viewerState.movedFar) {
                    this.changed[kept++] = player;
                }
            }
            Arrays.fill(this.changed, kept, this.changedCount, null);
            this.changedCount = kept;
            farthest = Math.max(farthest, farthestOfAll);
        }
        // rounded up, the sum has to be an upper bound
        this.odometer += farthest * 1.000001;
    }

    private void addChanged(final ServerPlayer player) {
        if (this.changedCount == this.changed.length) {
            this.changed = Arrays.copyOf(this.changed, Math.max(8, this.changedCount << 1));
        }
        this.changed[this.changedCount++] = player;
    }

    /**
     * The state of a player at the last sample. This may be kept longer than the player.
     */
    public static final class ViewerState {
        private @org.jspecify.annotations.Nullable RegionViewers owner;
        private @org.jspecify.annotations.Nullable ServerPlayer player;
        private volatile @org.jspecify.annotations.Nullable RegionViewers region;
        private long sequence;
        private double x;
        private double y;
        private double z;
        private int sendDistance;
        private boolean spectator;
        private boolean movedFar;
        private volatile boolean changed;
        private @org.jspecify.annotations.Nullable Object loader;
        private @org.jspecify.annotations.Nullable Object connection;
        private @org.jspecify.annotations.Nullable Object bukkitEntity;
        private int visibility;
        private int hidden;

        private boolean update(final ServerPlayer player, final int sendDistance) {
            final boolean spectator = player.isSpectator();
            final Object loader = player.moonrise$getChunkLoader();
            final Object connection = player.connection;
            final CraftPlayer bukkitEntity = player.getBukkitEntity();
            final int visibility = bukkitEntity.canvas$getVisibilityVersion();
            final int hidden = bukkitEntity.canvas$getInvertedVisibilityCount();
            final boolean marked = this.changed;
            if (marked) {
                this.changed = false;
            }
            final boolean ret = marked
                || sendDistance != this.sendDistance
                || spectator != this.spectator
                || loader != this.loader
                || connection != this.connection
                || bukkitEntity != this.bukkitEntity
                || visibility != this.visibility
                || hidden != this.hidden
                || bukkitEntity.getClass() != CraftPlayer.class; // may override what decides about the visibility
            this.sendDistance = sendDistance;
            this.spectator = spectator;
            this.loader = loader;
            this.connection = connection;
            this.bukkitEntity = bukkitEntity;
            this.visibility = visibility;
            this.hidden = hidden;
            return ret;
        }

        /**
         * The player moved. The next sample measures how far.
         */
        public void markMoved() {
            final RegionViewers region = this.region;
            if (region != null) {
                region.markStale();
            }
        }

        /**
         * All pairs with this player have to be evaluated.
         */
        public void markChanged() {
            this.changed = true;
            this.markMoved();
        }

        public boolean isCurrent(final RegionViewers region) {
            return this.region == region && this.sequence == region.sequence;
        }

        /**
         * @return the player, or null if it was not part of the last sample of the region
         */
        public @org.jspecify.annotations.Nullable ServerPlayer getPlayer(final RegionViewers region) {
            return this.isCurrent(region) ? this.player : null;
        }
    }
}
