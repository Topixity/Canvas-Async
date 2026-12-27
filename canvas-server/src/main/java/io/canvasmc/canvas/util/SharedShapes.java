package io.canvasmc.canvas.util;

import ca.spottedleaf.moonrise.patches.collisions.shape.CachedShapeData;
import java.util.Arrays;
import java.util.concurrent.ConcurrentHashMap;
import net.minecraft.world.phys.shapes.ArrayVoxelShape;
import net.minecraft.world.phys.shapes.BitSetDiscreteVoxelShape;
import net.minecraft.world.phys.shapes.Shapes;
import net.minecraft.world.phys.shapes.VoxelShape;

/**
 * Shared instances of equal voxel shapes. Vanilla block states have about 160 000 cached face shapes, but only
 * about 550 different ones. Shapes are immutable apart from their caches, which depend only on the shape.
 */
public final class SharedShapes {

    private static final ConcurrentHashMap<Key, VoxelShape> SHAPES = new ConcurrentHashMap<>();

    private SharedShapes() {
    }

    /**
     * Returns an equal shape, or the shape itself. Entries are never removed, so this is only for block states.
     */
    public static VoxelShape share(final VoxelShape shape) {
        // the shared empty and full shapes are compared by identity
        if (shape.isEmpty() || shape == Shapes.block()) {
            return shape;
        }
        // other types can behave differently
        if (shape.getClass() != ArrayVoxelShape.class || shape.shape.getClass() != BitSetDiscreteVoxelShape.class) {
            return shape;
        }
        final VoxelShape existing = SHAPES.putIfAbsent(new Key(shape), shape);
        return existing != null ? existing : shape;
    }

    private static final class Key {

        private final VoxelShape shape;
        private final int hash;

        private Key(final VoxelShape shape) {
            this.shape = shape;
            int hash = Arrays.hashCode(shape.moonrise$getCachedVoxelData().voxelSet());
            hash = 31 * hash + Arrays.hashCode(shape.moonrise$rootCoordinatesX());
            hash = 31 * hash + Arrays.hashCode(shape.moonrise$rootCoordinatesY());
            hash = 31 * hash + Arrays.hashCode(shape.moonrise$rootCoordinatesZ());
            this.hash = hash;
        }

        @Override
        public int hashCode() {
            return this.hash;
        }

        @Override
        public boolean equals(final Object other) {
            return other instanceof Key key && this.hash == key.hash && sameShape(this.shape, key.shape);
        }
    }

    private static boolean sameShape(final VoxelShape a, final VoxelShape b) {
        final CachedShapeData dataA = a.moonrise$getCachedVoxelData();
        final CachedShapeData dataB = b.moonrise$getCachedVoxelData();
        return dataA.sizeX() == dataB.sizeX() && dataA.sizeY() == dataB.sizeY() && dataA.sizeZ() == dataB.sizeZ()
            && dataA.minFullX() == dataB.minFullX() && dataA.minFullY() == dataB.minFullY() && dataA.minFullZ() == dataB.minFullZ()
            && dataA.maxFullX() == dataB.maxFullX() && dataA.maxFullY() == dataB.maxFullY() && dataA.maxFullZ() == dataB.maxFullZ()
            && Arrays.equals(dataA.voxelSet(), dataB.voxelSet())
            && same(a.moonrise$offsetX(), b.moonrise$offsetX())
            && same(a.moonrise$offsetY(), b.moonrise$offsetY())
            && same(a.moonrise$offsetZ(), b.moonrise$offsetZ())
            && Arrays.equals(a.moonrise$rootCoordinatesX(), b.moonrise$rootCoordinatesX())
            && Arrays.equals(a.moonrise$rootCoordinatesY(), b.moonrise$rootCoordinatesY())
            && Arrays.equals(a.moonrise$rootCoordinatesZ(), b.moonrise$rootCoordinatesZ());
    }

    private static boolean same(final double a, final double b) {
        return Double.doubleToLongBits(a) == Double.doubleToLongBits(b);
    }
}
