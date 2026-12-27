package io.canvasmc.canvas.world.entity;

import ca.spottedleaf.moonrise.common.list.ReferenceList;
import ca.spottedleaf.moonrise.common.misc.NearbyPlayers;
import ca.spottedleaf.moonrise.patches.chunk_tick_iteration.ChunkTickConstants;
import com.mojang.logging.LogUtils;
import io.papermc.paper.threadedregions.RegionizedWorldData;
import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;
import java.util.Arrays;
import java.util.List;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.util.Mth;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;

/**
 * Positions of the players of a region while natural spawning runs, grouped by chunk, so that the nearest player of a spawn
 * attempt is found without touching every player.
 * <p>
 * Players do not move and do not change their game mode during natural spawning, except in the listener of an event. The
 * positions are read again after every event with listeners, see {@code CollectingNeighborUpdater#canvas$getWireVersion}.
 */
public final class SpawnPlayers {

    private static final Logger LOGGER = LogUtils.getClassLogger();
    private static final boolean VERIFY = Boolean.getBoolean("canvas.verify.spawnplayers");
    private static final int MIN_PLAYERS = 12; // below that there is nothing to gain
    private static final int GROUP_VALUES = 6;

    private boolean active;
    private boolean built;
    private boolean usable;
    private long version;

    private final Long2IntOpenHashMap groupByChunk = new Long2IntOpenHashMap();
    private int groups;
    private int[] groupOfPlayer = new int[0];
    private int[] groupEnd = new int[0];
    private double[] groupBounds = new double[0]; // min x, y, z, max x, y, z
    private double[] groupDistances = new double[0];
    private double[] unsorted = new double[0];
    private double[] positions = new double[0]; // x, y, z sorted by group

    public SpawnPlayers() {
        this.groupByChunk.defaultReturnValue(-1);
    }

    public void begin() {
        this.active = true;
        this.built = false;
    }

    public void end() {
        this.active = false;
    }

    /**
     * Same as {@link NearestPlayerLookup#distanceSqrForSpawning}
     */
    public double distanceSqr(
        final ServerLevel level, final RegionizedWorldData worldData, final @Nullable ReferenceList<ServerPlayer> nearby,
        final double x, final double y, final double z, final double goodEnoughSqr
    ) {
        if (!this.active) {
            return NearestPlayerLookup.distanceSqrForSpawning(level, nearby, x, y, z, goodEnoughSqr);
        }
        final long version = worldData.neighborUpdater.canvas$getWireVersion();
        if (!this.built || version != this.version) {
            this.version = version;
            this.built = true;
            this.usable = this.build(level, worldData);
        }
        if (!this.usable) {
            return NearestPlayerLookup.distanceSqrForSpawning(level, nearby, x, y, z, goodEnoughSqr);
        }
        final double ret = this.find(x, y, z, goodEnoughSqr);
        if (VERIFY) {
            final double expected = NearestPlayerLookup.distanceSqrForSpawning(level, nearby, x, y, z, goodEnoughSqr);
            // the player differs if several are close enough
            if (ret != expected && !(ret >= 0.0 && ret <= goodEnoughSqr && expected >= 0.0 && expected <= goodEnoughSqr)) {
                LOGGER.error("VERIFY spawnplayers: distance at {} {} {} is {}, expected {}", x, y, z, ret, expected);
            }
        }
        return ret;
    }

    private double find(final double x, final double y, final double z, final double goodEnoughSqr) {
        final int groups = this.groups;
        if (groups == 0) {
            return -1.0;
        }
        // Lower bound of the distances in every group. The rounding of subtractions, multiplications and sums is monotonic, so with
        // the same order of operations as in Entity#distanceToSqr this is never larger than the calculated distance of a player.
        final double[] bounds = this.groupBounds;
        final double[] distances = this.groupDistances;
        int nearest = 0;
        for (int i = 0, k = 0; i < groups; ++i, k += GROUP_VALUES) {
            final double dx = distanceToRange(x, bounds[k], bounds[k + 3]);
            final double dy = distanceToRange(y, bounds[k + 1], bounds[k + 4]);
            final double dz = distanceToRange(z, bounds[k + 2], bounds[k + 5]);
            final double distance = dx * dx + dy * dy + dz * dz;
            distances[i] = distance;
            if (distance < distances[nearest]) {
                nearest = i;
            }
        }

        double best = this.findInGroup(nearest, x, y, z, Double.POSITIVE_INFINITY);
        for (int i = 0; i < groups; ++i) {
            if (best <= goodEnoughSqr) {
                break;
            }
            if (i != nearest && distances[i] < best) {
                best = this.findInGroup(i, x, y, z, best);
            }
        }
        return best;
    }

    private static double distanceToRange(final double value, final double min, final double max) {
        return value < min ? min - value : value > max ? value - max : 0.0;
    }

    private double findInGroup(final int group, final double x, final double y, final double z, double best) {
        final double[] positions = this.positions;
        for (int k = group == 0 ? 0 : this.groupEnd[group - 1], end = this.groupEnd[group]; k < end; k += 3) {
            final double dx = positions[k] - x;
            final double dy = positions[k + 1] - y;
            final double dz = positions[k + 2] - z;
            final double distance = dx * dx + dy * dy + dz * dz;
            if (distance < best) {
                best = distance;
            }
        }
        return best;
    }

    /**
     * The nearby player lists are only used for the players in range of the chunk, the others are too far away to matter. This gives
     * the same result for all players of the region as long as the lists fit to the positions, which is checked here.
     */
    private boolean build(final ServerLevel level, final RegionizedWorldData worldData) {
        final List<ServerPlayer> players = worldData.getLocalPlayers();
        final int size = players.size();
        final NearbyPlayers nearbyPlayers = level.moonrise$getNearbyPlayers();
        if (size < MIN_PLAYERS || nearbyPlayers.canvas$getPlayerCount() != size) {
            return false;
        }
        if (this.groupOfPlayer.length < size) {
            final int length = size + (size >> 1);
            this.groupOfPlayer = new int[length];
            this.groupEnd = new int[length];
            this.groupBounds = new double[length * GROUP_VALUES];
            this.groupDistances = new double[length];
            this.unsorted = new double[length * 3];
            this.positions = new double[length * 3];
        }

        final double[] unsorted = this.unsorted;
        final double[] bounds = this.groupBounds;
        final int[] groupEnd = this.groupEnd;
        this.groupByChunk.clear();
        int groups = 0;
        int count = 0;
        for (int i = 0; i < size; ++i) {
            final ServerPlayer player = players.get(i);
            final double x = player.getX();
            final double y = player.getY();
            final double z = player.getZ();
            final int chunkX = Mth.floor(x) >> 4;
            final int chunkZ = Mth.floor(z) >> 4;
            if (player.getClass() != ServerPlayer.class || !Double.isFinite(x + y + z)
                || !nearbyPlayers.canvas$isTrackedAt(player, NearbyPlayers.NearbyMapType.SPAWN_RANGE, chunkX, chunkZ, ChunkTickConstants.PLAYER_SPAWN_TRACK_RANGE)) {
                return false;
            }
            if (player.isSpectator()) {
                continue;
            }
            final long chunk = ca.spottedleaf.moonrise.common.util.CoordinateUtils.getChunkKey(chunkX, chunkZ);
            int group = this.groupByChunk.get(chunk);
            if (group == -1) {
                this.groupByChunk.put(chunk, group = groups++);
                groupEnd[group] = 0;
                Arrays.fill(bounds, group * GROUP_VALUES, group * GROUP_VALUES + 3, Double.POSITIVE_INFINITY);
                Arrays.fill(bounds, group * GROUP_VALUES + 3, group * GROUP_VALUES + 6, Double.NEGATIVE_INFINITY);
            }
            final int k = group * GROUP_VALUES;
            bounds[k] = Math.min(bounds[k], x);
            bounds[k + 1] = Math.min(bounds[k + 1], y);
            bounds[k + 2] = Math.min(bounds[k + 2], z);
            bounds[k + 3] = Math.max(bounds[k + 3], x);
            bounds[k + 4] = Math.max(bounds[k + 4], y);
            bounds[k + 5] = Math.max(bounds[k + 5], z);
            groupEnd[group] += 3;
            this.groupOfPlayer[count] = group;
            unsorted[count * 3] = x;
            unsorted[count * 3 + 1] = y;
            unsorted[count * 3 + 2] = z;
            ++count;
        }

        for (int i = 1; i < groups; ++i) {
            groupEnd[i] += groupEnd[i - 1];
        }
        // from the end to the start of every group, afterwards groupEnd is the start
        for (int i = 0; i < count; ++i) {
            System.arraycopy(unsorted, i * 3, this.positions, groupEnd[this.groupOfPlayer[i]] -= 3, 3);
        }
        for (int i = 0; i < groups - 1; ++i) {
            groupEnd[i] = groupEnd[i + 1];
        }
        if (groups != 0) {
            groupEnd[groups - 1] = count * 3;
        }
        this.groups = groups;
        return true;
    }
}
