package io.canvasmc.canvas.world.entity;

import io.canvasmc.canvas.world.block.BlockTags;
import net.minecraft.advancements.triggers.EnterBlockTrigger;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.InsideBlockEffectApplier;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockBehaviour;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.material.WaterFluid;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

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
    // ServerPlayer only triggers a criterion, see allInert
    private static final ClassValue<Boolean> ENTITY_REACTS = overridesExcept(Entity.class, ServerPlayer.class, "onInsideBlock", BlockState.class);
    private static final ClassValue<Boolean> OWN_BOUNDING_BOX = overrides(Entity.class, "makeBoundingBox", Vec3.class);
    private static final ClassValue<Boolean> OWN_FLUID_BOX = overrides(Entity.class, "getFluidInteractionBox");
    // Player changes positive values only
    private static final ClassValue<Boolean> OWN_FIRE_TICKS = overridesExcept(Entity.class, Player.class, "setRemainingFireTicks", int.class);
    private static final ClassValue<Boolean> OWN_CLEAR_FIRE = overrides(Entity.class, "clearFire");
    private static final ClassValue<Boolean> OWN_GET_FIRE_TICKS = overrides(Entity.class, "getRemainingFireTicks");

    private InsideBlockScan() {
    }

    /**
     * Whether an entity inside this block can have any effect, apart from {@link Entity}{@code #onInsideBlock}.
     */
    public static boolean isInert(final BlockState state) {
        return state.getFluidState().isEmpty() && !BLOCK_REACTS.get(state.getBlock().getClass());
    }

    /**
     * Whether the only effect of being inside this block is the one of water, which is {@link Entity#clearFire()}.
     */
    public static boolean isInertOrWater(final BlockState state) {
        final Class<?> fluid = state.getFluidState().getType().getClass();
        return !BLOCK_REACTS.get(state.getBlock().getClass())
            && (state.getFluidState().isEmpty() || fluid == WaterFluid.Source.class || fluid == WaterFluid.Flowing.class);
    }

    /**
     * Whether the bounding box at a position only depends on the dimensions.
     */
    public static boolean hasPlainBoundingBox(final Class<?> entity) {
        return !OWN_BOUNDING_BOX.get(entity);
    }

    /**
     * Whether the box for fluids is the bounding box, only a bit smaller, as long as the entity does not ride anything.
     */
    public static boolean hasPlainFluidBox(final Class<?> entity) {
        return !OWN_FLUID_BOX.get(entity);
    }

    /**
     * Whether {@link Entity#clearFire()} does nothing for this class as long as the entity does not burn.
     */
    public static boolean hasPlainFireTicks(final Class<?> entity) {
        return !OWN_FIRE_TICKS.get(entity) && !OWN_CLEAR_FIRE.get(entity) && !OWN_GET_FIRE_TICKS.get(entity);
    }

    /**
     * Whether the entity itself wants to know which blocks it is inside of, apart from the criterion trigger of players.
     */
    public static boolean tracksBlocks(final Class<?> entity) {
        return ENTITY_REACTS.get(entity);
    }

    /**
     * Returns true only if all blocks in the hull of both boxes have the given flag of {@link BlockTags}. Unloaded chunks count as air, like in the exact traversal.
     * For players there also must not be a block which completes a criterion.
     */
    public static boolean allInert(final Entity entity, final AABB from, final AABB to, final int inertFlag) {
        return allInert(
            entity,
            Math.min(from.minX, to.minX), Math.min(from.minY, to.minY), Math.min(from.minZ, to.minZ),
            Math.max(from.maxX, to.maxX), Math.max(from.maxY, to.maxY), Math.max(from.maxZ, to.maxZ),
            inertFlag
        );
    }

    /**
     * Same for an entity with a plain bounding box, without creating the boxes.
     */
    public static boolean allInert(final Entity entity, final Vec3 from, final Vec3 to, final float width, final float height, final int inertFlag) {
        final float halfWidth = width / 2.0F; // like EntityDimensions#makeBoundingBox
        return allInert(
            entity,
            Math.min(from.x - halfWidth, to.x - halfWidth), Math.min(from.y, to.y), Math.min(from.z - halfWidth, to.z - halfWidth),
            Math.max(from.x + halfWidth, to.x + halfWidth), Math.max(from.y + height, to.y + height), Math.max(from.z + halfWidth, to.z + halfWidth),
            inertFlag
        );
    }

    private static boolean allInert(
        final Entity entity,
        final double hullMinX, final double hullMinY, final double hullMinZ,
        final double hullMaxX, final double hullMaxY, final double hullMaxZ,
        final int inertFlag
    ) {
        final int minX = Mth.floor(hullMinX - MARGIN);
        final int minY = Mth.floor(hullMinY - MARGIN);
        final int minZ = Mth.floor(hullMinZ - MARGIN);
        final int maxX = Mth.floor(hullMaxX + MARGIN);
        final int maxY = Mth.floor(hullMaxY + MARGIN);
        final int maxZ = Mth.floor(hullMaxZ + MARGIN);
        if (minX <= -MAX_COORDINATE || minZ <= -MAX_COORDINATE || maxX >= MAX_COORDINATE || maxZ >= MAX_COORDINATE) {
            return false;
        }
        final double sizeX = (double) maxX - minX + 1.0;
        final double sizeY = (double) maxY - minY + 1.0;
        final double sizeZ = (double) maxZ - minZ + 1.0;
        if (sizeX * sizeY * sizeZ > MAX_BLOCKS) { // as doubles, the box of a teleport overflows a long
            return false;
        }

        final ServerPlayer player = entity instanceof ServerPlayer ? (ServerPlayer) entity : null;
        BlockState lastState = null;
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
                    chunk = entity.canvas$getChunkIfLoaded(chunkX, chunkZ);
                }
                if (chunk == null) {
                    continue;
                }
                for (int y = minY; y <= maxY; y++) {
                    final BlockState state = chunk.getBlockStateFinal(x, y, z);
                    if ((state.tagFlag & inertFlag) == 0) {
                        return false;
                    }
                    // the exact traversal does not call onInsideBlock for air
                    if (player != null && state != lastState && !state.isAir()) {
                        if (EnterBlockTrigger.canvas$canMatch(player, state)) {
                            return false;
                        }
                        lastState = state;
                    }
                }
            }
        }
        return true;
    }

    private static ClassValue<Boolean> overrides(final Class<?> base, final String method, final Class<?>... parameters) {
        return overridesExcept(base, null, method, parameters);
    }

    private static ClassValue<Boolean> overridesExcept(final Class<?> base, final Class<?> allowed, final String method, final Class<?>... parameters) {
        try {
            base.getDeclaredMethod(method, parameters);
        } catch (final NoSuchMethodException ex) {
            throw new ExceptionInInitializerError(ex);
        }
        return new ClassValue<>() {
            @Override
            protected Boolean computeValue(final Class<?> type) {
                for (Class<?> current = type; current != null && current != base; current = current.getSuperclass()) {
                    if (current == allowed) {
                        continue;
                    }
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
