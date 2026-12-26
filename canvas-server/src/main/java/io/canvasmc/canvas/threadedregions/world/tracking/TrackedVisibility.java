package io.canvasmc.canvas.threadedregions.world.tracking;

import java.util.UUID;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;

/**
 * The last evaluation of all pairs of a tracked entity, and how far the entity and the players can move until one of them may change.
 *
 * @see RegionViewers
 */
@NullMarked
public final class TrackedVisibility {

    /**
     * Pairs which are at most this far (blocks) from changing are evaluated in every tick, so that they do not force the
     * evaluation of all other pairs.
     */
    private static final double CLOSE = 4.0;
    private static final int MAX_CLOSE = 32;

    private static final ClassValue<Boolean> KNOWN_BROADCAST = new ClassValue<>() {
        @Override
        protected Boolean computeValue(final Class<?> type) {
            try {
                final Class<?> declaring = type.getMethod("broadcastToPlayer", ServerPlayer.class).getDeclaringClass();
                return declaring == Entity.class || declaring == ServerPlayer.class;
            } catch (final NoSuchMethodException ex) {
                return Boolean.FALSE;
            }
        }
    };

    private static final int CAN_BE_SEEN = 1;
    private static final int VISIBLE_BY_DEFAULT = 2;
    private static final int SPECTATOR = 4;
    private static final int OWN_CAMERA = 8;

    // validity
    private @Nullable RegionViewers region;
    private @Nullable Object chunk;
    private long chunkVersion;
    private long epoch;
    private long sequence;
    private long seenVersion;
    private @Nullable UUID uuid;
    private int flags;
    private int range;
    private double rangeY;

    private double x;
    private double y;
    private double z;
    /**
     * the value of the odometer plus the own distance to the position above up to which nothing changes
     */
    private double limit;

    // sorted by slack
    private ServerPlayer @Nullable [] close;
    private double @Nullable [] closeSlack;
    private int closeCount;
    private int closeSeen;

    /**
     * Whether the entity decides about its visibility in a known way.
     */
    public static boolean isKnown(final Entity entity) {
        return KNOWN_BROADCAST.get(entity.getClass());
    }

    /**
     * Everything the visibility depends on that belongs to the entity alone, besides its position and ranges.
     */
    public static int flags(final Entity entity, final boolean canBeSeen) {
        int flags = canBeSeen ? CAN_BE_SEEN : 0;
        if (entity.getBukkitEntity().isVisibleByDefault()) {
            flags |= VISIBLE_BY_DEFAULT;
        }
        if (entity instanceof ServerPlayer player) {
            if (player.isSpectator()) {
                flags |= SPECTATOR;
            }
            if (player.getCamera() == player) {
                flags |= OWN_CAMERA;
            }
        }
        return flags;
    }

    public void invalidate() {
        this.region = null;
        this.chunk = null;
        this.closeSeen = 0;
        if (this.close != null) {
            java.util.Arrays.fill(this.close, null);
            this.closeCount = 0;
        }
    }

    /**
     * Whether nothing but movements, {@link RegionViewers#getChanged(int)} and changes of the chunk after {@link #getChunkVersion()}
     * can have changed the visibility since the last evaluation.
     */
    public boolean isValid(final RegionViewers region, final Object chunk, final long seenVersion,
                           final UUID uuid, final int flags, final int range, final double rangeY) {
        return this.region == region
            && this.chunk == chunk
            && this.epoch == region.getEpoch()
            && region.getSequence() - this.sequence <= 1L
            && this.seenVersion == seenVersion
            && this.uuid == uuid
            && this.flags == flags
            && this.range == range
            && this.rangeY == rangeY;
    }

    private double movedTo(final double x, final double y, final double z) {
        final double dx = x - this.x;
        final double dz = z - this.z;
        final double horizontal = Math.sqrt(dx * dx + dz * dz);
        return this.rangeY == -1 ? horizontal : Math.max(horizontal, Math.abs(y - this.y));
    }

    /**
     * Whether no pair besides the {@link #getClose(int) close} ones can have changed by movements. False if a position is not a number.
     */
    public boolean isWithinLimit(final RegionViewers region, final double x, final double y, final double z) {
        return this.movedTo(x, y, z) * 1.000001 + region.getOdometer() < this.limit;
    }

    /**
     * To be called when all changes of the current sample and of the chunk were looked at.
     */
    public void checked(final RegionViewers region, final long chunkVersion) {
        this.sequence = region.getSequence();
        this.chunkVersion = chunkVersion;
    }

    public long getChunkVersion() {
        return this.chunkVersion;
    }

    public int getCloseCount() {
        return this.closeCount;
    }

    public ServerPlayer getClose(final int index) {
        return this.close[index];
    }

    public boolean isCloseSeen(final int index) {
        return (this.closeSeen & (1 << index)) != 0;
    }

    /**
     * Starts an evaluation of all pairs.
     */
    public void begin() {
        this.invalidate();
        this.limit = Double.POSITIVE_INFINITY;
    }

    /**
     * @param slack how far the entity and the player have to move until the distance says something else
     */
    public void add(final ServerPlayer player, final boolean seen, final double slack) {
        if (slack >= CLOSE) {
            if (slack < this.limit) {
                this.limit = slack;
            }
            return;
        }
        this.addClose(player, seen, slack);
    }

    private void addClose(final ServerPlayer player, final boolean seen, final double slack) {
        if (this.close == null) {
            this.close = new ServerPlayer[MAX_CLOSE];
            this.closeSlack = new double[MAX_CLOSE];
        }
        int count = this.closeCount;
        if (count == MAX_CLOSE) {
            final double last = this.closeSlack[MAX_CLOSE - 1];
            if (!(slack < last)) {
                this.limit = Math.min(this.limit, slack);
                return;
            }
            this.limit = Math.min(this.limit, last);
            --count;
        }
        int index = count;
        while (index > 0 && !(slack >= this.closeSlack[index - 1])) {
            this.closeSlack[index] = this.closeSlack[index - 1];
            this.close[index] = this.close[index - 1];
            --index;
        }
        this.closeSlack[index] = slack;
        this.close[index] = player;
        this.closeCount = count + 1;
        // make room for the bit of the new element
        final int below = (1 << index) - 1;
        this.closeSeen = (this.closeSeen & below) | ((this.closeSeen & ~below) << 1) | (seen ? 1 << index : 0);
    }

    /**
     * Ends an evaluation of all pairs. The state of the entity has to be the same for all of them.
     */
    public void finish(final RegionViewers region, final Object chunk, final long chunkVersion, final long seenVersion,
                       final UUID uuid, final int flags, final int range, final double rangeY,
                       final double x, final double y, final double z) {
        this.region = region;
        this.chunk = chunk;
        this.chunkVersion = chunkVersion;
        this.epoch = region.getEpoch();
        this.sequence = region.getSequence();
        this.seenVersion = seenVersion;
        this.uuid = uuid;
        this.flags = flags;
        this.range = range;
        this.rangeY = rangeY;
        this.x = x;
        this.y = y;
        this.z = z;
        this.limit = toLimit(region, this.limit);
    }

    // The margin is far larger than the rounding errors of the distances.
    private static double toLimit(final RegionViewers region, final double slack) {
        return slack * 0.99999 - 1.0E-3 + region.getOdometer();
    }

    /**
     * A single pair was evaluated later than all others.
     */
    public void lower(final RegionViewers region, final double slack, final double x, final double y, final double z) {
        this.limit = Math.min(this.limit, toLimit(region, slack) - this.movedTo(x, y, z) * 1.000002);
    }
}
