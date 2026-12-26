package io.canvasmc.canvas.world.block;

import io.canvasmc.canvas.world.entity.InsideBlockScan;
import java.lang.reflect.Method;
import net.minecraft.core.BlockPos;
import net.minecraft.tags.FluidTags;
import net.minecraft.world.level.EmptyBlockGetter;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.CauldronBlock;
import net.minecraft.world.level.block.LayeredCauldronBlock;
import net.minecraft.world.level.block.LiquidBlock;
import net.minecraft.world.level.block.state.BlockBehaviour;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.FlowingFluid;

public final class BlockTags {
    public static final int RANDOMLY_TICKING = 0x01; // TODO - should we use this ever
    public static final int WATER = 0x02;
    public static final int LAVA = 0x04;
    public static final int CAN_HOLD_ANY_FLUID = 0x08;
    public static final int INTERACTS_WITH_PRECIPITATION = 0x10;
    public static final int INERT_INSIDE = 0x100; // no fluid and no reaction to entities inside of it
    public static final int INERT_OR_WATER_INSIDE = 0x200; // can only extinguish entities inside of it

    // the block never emits any redstone signal, neither of the signal getters has to be called
    public static final int NO_SIGNAL = 0x20;
    // the redstone conductor predicate does not depend on the position, the result is stored in REDSTONE_CONDUCTOR
    public static final int CONSTANT_REDSTONE_CONDUCTOR = 0x40;
    public static final int REDSTONE_CONDUCTOR = 0x80;

    // the signal of the block and its redstone conductor predicate only depend on the block state
    public static final int STATE_ONLY_SIGNAL = 0x400;

    // these getters were checked, other classes (block entities, unknown subclasses) do not get the flag
    private static final java.util.Set<Class<?>> STATE_ONLY_SIGNAL_CLASSES = java.util.Set.of(
        net.minecraft.world.level.block.RedstoneWireBlock.class,
        net.minecraft.world.level.block.RedstoneTorchBlock.class,
        net.minecraft.world.level.block.RedstoneWallTorchBlock.class,
        net.minecraft.world.level.block.RepeaterBlock.class,
        net.minecraft.world.level.block.ObserverBlock.class,
        net.minecraft.world.level.block.LeverBlock.class,
        net.minecraft.world.level.block.ButtonBlock.class,
        net.minecraft.world.level.block.PressurePlateBlock.class,
        net.minecraft.world.level.block.WeightedPressurePlateBlock.class,
        net.minecraft.world.level.block.DetectorRailBlock.class,
        net.minecraft.world.level.block.PoweredBlock.class,
        net.minecraft.world.level.block.TargetBlock.class
    );

    private static final ClassValue<Boolean> OVERRIDES_SIGNAL = new ClassValue<>() {
        @Override
        protected Boolean computeValue(final Class<?> type) {
            for (Class<?> curr = type; curr != null && curr != BlockBehaviour.class; curr = curr.getSuperclass()) {
                for (final Method method : curr.getDeclaredMethods()) {
                    switch (method.getName()) {
                        case "getSignal", "ownSignal", "getDirectSignal" -> {
                            return Boolean.TRUE;
                        }
                    }
                }
            }
            return Boolean.FALSE;
        }
    };

    public static final int FLUID = WATER | LAVA;

    public static int init(final BlockState state) {
        int i = 0;
        i |= state.getFluidState().is(FluidTags.WATER) ? WATER : 0;
        i |= state.getFluidState().is(FluidTags.LAVA) ? LAVA : 0;
        i |= FlowingFluid.canHoldAnyFluid(state) ? CAN_HOLD_ANY_FLUID : 0;
        i |= state.isRandomlyTicking() ? RANDOMLY_TICKING : 0;
        i |= interactsWithPrecipitation(state.getBlock()) ? INTERACTS_WITH_PRECIPITATION : 0;
        i |= !OVERRIDES_SIGNAL.get(state.getBlock().getClass()) ? NO_SIGNAL : 0;
        if (state.moonrise$hasCache()) {
            // blocks without a dynamic shape: the predicate is one of never, always, or the cached full block shape
            i |= CONSTANT_REDSTONE_CONDUCTOR;
            i |= state.isRedstoneConductor(EmptyBlockGetter.INSTANCE, BlockPos.ZERO) ? REDSTONE_CONDUCTOR : 0;
        }
        if ((i & CONSTANT_REDSTONE_CONDUCTOR) != 0 && ((i & NO_SIGNAL) != 0 || STATE_ONLY_SIGNAL_CLASSES.contains(state.getBlock().getClass()))) {
            i |= STATE_ONLY_SIGNAL;
        }
        i |= InsideBlockScan.isInert(state) ? INERT_INSIDE : 0;
        i |= InsideBlockScan.isInertOrWater(state) ? INERT_OR_WATER_INSIDE : 0;
        return i;
    }

    private static boolean interactsWithPrecipitation(final Block block) {
        return block instanceof CauldronBlock ||
            block instanceof LayeredCauldronBlock ||
            block instanceof LiquidBlock;
    }
}
