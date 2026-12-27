package io.canvasmc.canvas.world.entity;

import ca.spottedleaf.moonrise.common.list.ReferenceList;
import ca.spottedleaf.moonrise.common.misc.NearbyPlayers;
import ca.spottedleaf.moonrise.common.misc.NearbyPlayers.NearbyMapType;
import ca.spottedleaf.moonrise.patches.chunk_tick_iteration.ChunkTickConstants;
import java.util.function.Predicate;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.Entity;
import org.jspecify.annotations.Nullable;

/**
 * Nearest player queries through the nearby player maps, so that their cost depends on the players around the position
 * and not on the amount of players in the region.
 * <p>
 * A player missing from the map of a chunk is more than {@code radius} whole chunks away from it on one axis, which makes
 * {@code radius * 16} blocks the distance up to which the map alone gives the exact answer.
 */
public final class NearestPlayerLookup {

    private static final int SMALL_RADIUS_BLOCKS = 2 << 4; // see NearbyPlayers#tickPlayer
    private static final int LARGE_RADIUS_BLOCKS = ChunkTickConstants.PLAYER_SPAWN_TRACK_RANGE << 4;
    private static final double LARGE_RADIUS_BLOCKS_SQR = (double)LARGE_RADIUS_BLOCKS * (double)LARGE_RADIUS_BLOCKS;

    private NearestPlayerLookup() {
    }

    /**
     * @param range exclusive maximum distance, or a negative value for no limit
     */
    public static @Nullable ServerPlayer find(
        final ServerLevel level, final double x, final double y, final double z, final double range, final @Nullable Predicate<? super Entity> predicate
    ) {
        final boolean small = range >= 0.0 && range <= SMALL_RADIUS_BLOCKS;
        final ReferenceList<ServerPlayer> nearby = level.moonrise$getNearbyPlayers().getPlayersByBlock(
            Mth.floor(x), Mth.floor(z), small ? NearbyMapType.GENERAL_REALLY_REALLY_SMALL : NearbyMapType.SPAWN_RANGE
        );

        final double maxDistance = range < 0.0 ? Double.POSITIVE_INFINITY : range * range;
        double best = maxDistance;
        ServerPlayer result = null;
        if (nearby != null) {
            final ServerPlayer[] players = nearby.getRawDataUnchecked();
            for (int i = 0, len = nearby.size(); i < len; ++i) {
                final ServerPlayer player = players[i];
                final double distance = player.distanceToSqr(x, y, z);
                if (distance < best && (predicate == null || predicate.test(player))) {
                    best = distance;
                    result = player;
                }
            }
        }

        if (small || (range >= 0.0 && range <= LARGE_RADIUS_BLOCKS) || (result != null && best <= LARGE_RADIUS_BLOCKS_SQR)) {
            return result;
        }

        // nobody close enough to rule out the players that are not in the map
        best = maxDistance;
        result = null;
        for (final ServerPlayer player : level.getLocalPlayers()) {
            final double distance = player.distanceToSqr(x, y, z);
            if (distance < best && (predicate == null || predicate.test(player))) {
                best = distance;
                result = player;
            }
        }

        return result;
    }

    /**
     * Squared distance of the nearest player that is not a spectator, or -1 when there is none. Stops at the first player
     * within {@code goodEnoughSqr}, the returned value is then only known to be less than or equal to that.
     *
     * @param nearby {@link NearbyMapType#SPAWN_RANGE} players of the chunk that contains the position
     */
    public static double distanceSqrForSpawning(
        final ServerLevel level, final @Nullable ReferenceList<ServerPlayer> nearby, final double x, final double y, final double z, final double goodEnoughSqr
    ) {
        double best = -1.0;
        if (nearby != null) {
            final ServerPlayer[] players = nearby.getRawDataUnchecked();
            for (int i = 0, len = nearby.size(); i < len; ++i) {
                final ServerPlayer player = players[i];
                final double distance = player.distanceToSqr(x, y, z);
                if ((best == -1.0 || distance < best) && !player.isSpectator()) {
                    best = distance;
                    if (distance <= goodEnoughSqr) {
                        return best;
                    }
                }
            }
        }

        if (best != -1.0 && best <= LARGE_RADIUS_BLOCKS_SQR) {
            return best;
        }

        best = -1.0;
        for (final ServerPlayer player : level.getLocalPlayers()) {
            final double distance = player.distanceToSqr(x, y, z);
            if ((best == -1.0 || distance < best) && !player.isSpectator()) {
                best = distance;
                if (distance <= goodEnoughSqr) {
                    return best;
                }
            }
        }

        return best;
    }
}
