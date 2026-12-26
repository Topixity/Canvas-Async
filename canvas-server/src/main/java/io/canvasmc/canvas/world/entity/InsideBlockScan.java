package io.canvasmc.canvas.world.entity;

import io.canvasmc.canvas.world.block.BlockTags;
import net.minecraft.core.BlockPos;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.InsideBlockEffectApplier;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockBehaviour;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.phys.AABB;

/**
 * Cheap test for whether any block near an entity can react to the entity being inside of it.
 */
public final class InsideBlockScan {

    private static final int MAX_BLOCKS = 64;
    // The exact traversal shrinks the box by 1.0E-5, but clamps its steps to block borders calculated as float,
    // which can move them out of the original box by up to 6.0E-6.
    private static final double MARGIN = 2.0E-5;
    // integers are not exact as float above this, the exact traversal then visits blocks outside of the box
    private static final int MAX_COORDINATE = 1 << 24;

    private static final ClassValue<Boolean> BLOCK_REACTS = overrides(
        BlockBehaviour.class, "entityInside",
        BlockState.class, Level.class, BlockPos.class, Entity.class, InsideBlockEffectApplier.class, boolean.class
    );
    private static final ClassValue<Boolean> ENTITY_REACTS = overrides(Entity.class, "onInsideBlock", BlockState.class);

    private InsideBlockScan() {
    }

    /**
     * Whether an entity inside this block can have any effect, apart from {@link Entity}{@code #onInsideBlock}.
     */
    public static boolean isInert(final BlockState state) {
        return state.getFluidState().isEmpty() && !BLOCK_REACTS.get(state.getBlock().getClass());
    }

    /**
     * Whether the entity itself wants to know which blocks it is inside of.
     */
    public static boolean tracksBlocks(final Entity entity) {
        return ENTITY_REACTS.get(entity.getClass());
    }

    /**
     * Returns true only if all blocks in the hull of both boxes are inert. Unloaded chunks count as air, like in the exact traversal.
     */
    public static boolean allInert(final Level level, final AABB from, final AABB to) {
        final int minX = Mth.floor(Math.min(from.minX, to.minX) - MARGIN);
        final int minY = Mth.floor(Math.min(from.minY, to.minY) - MARGIN);
        final int minZ = Mth.floor(Math.min(from.minZ, to.minZ) - MARGIN);
        final int maxX = Mth.floor(Math.max(from.maxX, to.maxX) + MARGIN);
        final int maxY = Mth.floor(Math.max(from.maxY, to.maxY) + MARGIN);
        final int maxZ = Mth.floor(Math.max(from.maxZ, to.maxZ) + MARGIN);
        if (minX <= -MAX_COORDINATE || minZ <= -MAX_COORDINATE || maxX >= MAX_COORDINATE || maxZ >= MAX_COORDINATE) {
            return false;
        }
        final double sizeX = (double) maxX - minX + 1.0;
        final double sizeY = (double) maxY - minY + 1.0;
        final double sizeZ = (double) maxZ - minZ + 1.0;
        if (sizeX * sizeY * sizeZ > MAX_BLOCKS) { // as doubles, the box of a teleport overflows a long
            return false;
        }

        LevelChunk chunk = null;
        int chunkX = 0;
        int chunkZ = 0;
        boolean hasChunk = false;
        for (int x = minX; x <= maxX; x++) {
            for (int z = minZ; z <= maxZ; z++) {
                if (!hasChunk || chunkX != x >> 4 || chunkZ != z >> 4) {
                    hasChunk = true;
                    chunkX = x >> 4;
                    chunkZ = z >> 4;
                    chunk = level.getChunkIfLoaded(chunkX, chunkZ);
                }
                if (chunk == null) {
                    continue;
                }
                for (int y = minY; y <= maxY; y++) {
                    if ((chunk.getBlockStateFinal(x, y, z).tagFlag & BlockTags.INERT_INSIDE) == 0) {
                        return false;
                    }
                }
            }
        }
        return true;
    }

    private static ClassValue<Boolean> overrides(final Class<?> base, final String method, final Class<?>... parameters) {
        try {
            base.getDeclaredMethod(method, parameters);
        } catch (final NoSuchMethodException ex) {
            throw new ExceptionInInitializerError(ex);
        }
        return new ClassValue<>() {
            @Override
            protected Boolean computeValue(final Class<?> type) {
                for (Class<?> current = type; current != null && current != base; current = current.getSuperclass()) {
                    try {
                        current.getDeclaredMethod(method, parameters);
                        return Boolean.TRUE;
                    } catch (final NoSuchMethodException ignored) {
                        // look at the parent
                    }
                }
                return Boolean.FALSE;
            }
        };
    }
}
