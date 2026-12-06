/*
 * McTo3D
 * Copyright (c) 2026 Giovanni Outerleys
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */

package fr.outerleys.giovanni.mcto3dFabric.client.ams;

import fr.outerleys.giovanni.mcto3dFabric.selection.Cuboid;
import net.minecraft.block.AbstractPlantPartBlock;
import net.minecraft.block.BlockState;
import net.minecraft.block.PlantBlock;
import net.minecraft.block.VineBlock;
import net.minecraft.registry.Registries;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.shape.VoxelShape;
import net.minecraft.world.World;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Reads the selection from the world into a {@link VoxelModel}.
 * Must run on the client thread (reading the world from another thread can crash the game).
 */
public final class VoxelCapture {

    /** About 180 x 180 x 180 blocks. Bigger selections take too much memory for a single export. */
    public static final long MAX_CELLS = 6_000_000L;

    private record ShapeInfo(boolean skip, boolean full, double[] boxes) {}

    private VoxelCapture() {}

    public static VoxelModel capture(World world, Cuboid sel, AmsPreset preset, BlockColorSampler sampler) {
        int sx = sel.getMaxX() - sel.getMinX() + 1;
        int sy = sel.getMaxY() - sel.getMinY() + 1;
        int sz = sel.getMaxZ() - sel.getMinZ() + 1;
        long volume = (long) sx * sy * sz;
        if (volume > MAX_CELLS) {
            throw new IllegalArgumentException("Selection too big (" + sx + "x" + sy + "x" + sz
                    + " blocks). Maximum is about 180x180x180.");
        }

        VoxelModel.Builder builder = new VoxelModel.Builder(sx, sy, sz, sel.getMinX(), sel.getMinY(), sel.getMinZ());
        Map<BlockState, ShapeInfo> shapes = new HashMap<>();
        Map<BlockState, Map<Integer, Integer>> kindIndex = new HashMap<>();
        BlockPos.Mutable pos = new BlockPos.Mutable();

        for (int y = 0; y < sy; y++) {
            for (int z = 0; z < sz; z++) {
                for (int x = 0; x < sx; x++) {
                    pos.set(sel.getMinX() + x, sel.getMinY() + y, sel.getMinZ() + z);
                    BlockState state = world.getBlockState(pos);
                    if (state.isAir()) continue;

                    ShapeInfo info = shapes.get(state);
                    if (info == null) {
                        info = shapeOf(state, world, pos, preset);
                        shapes.put(state, info);
                    }
                    if (info.skip()) continue;

                    int color = sampler.sample(state, world, pos);
                    Map<Integer, Integer> byColor = kindIndex.computeIfAbsent(state, s -> new HashMap<>());
                    Integer kind = byColor.get(color);
                    if (kind == null) {
                        String id = Registries.BLOCK.getId(state.getBlock()).getPath();
                        kind = builder.addKind(new VoxelModel.Kind(id, color, info.full(), info.boxes()));
                        byColor.put(color, kind);
                    }
                    builder.set(x, y, z, kind);
                }
            }
        }
        return builder.build().trimmed();
    }

    private static ShapeInfo shapeOf(BlockState state, World world, BlockPos pos, AmsPreset preset) {
        var block = state.getBlock();

        // Grass, flowers, crops, vines: they print as shapeless blobs, so they are left out
        if (block instanceof PlantBlock || block instanceof AbstractPlantPartBlock || block instanceof VineBlock) {
            return new ShapeInfo(true, false, null);
        }

        VoxelShape outline = state.getOutlineShape(world, pos);
        if (outline.isEmpty()) return new ShapeInfo(true, false, null); // water, lava, light blocks...

        // Torches, buttons, rails, signs: no collision. Kept only by presets that want details.
        if (!preset.includeDecor && state.getCollisionShape(world, pos).isEmpty()) {
            return new ShapeInfo(true, false, null);
        }

        List<double[]> boxes = new ArrayList<>();
        outline.forEachBox((minX, minY, minZ, maxX, maxY, maxZ) -> boxes.add(new double[]{
                clamp01(minX), clamp01(minY), clamp01(minZ), clamp01(maxX), clamp01(maxY), clamp01(maxZ)}));

        if (boxes.size() == 1 && isUnitCube(boxes.get(0))) {
            return new ShapeInfo(false, true, null);
        }

        double[] flat = new double[boxes.size() * 6];
        int n = 0;
        for (double[] b : boxes) {
            if (b[3] - b[0] <= 1e-6 || b[4] - b[1] <= 1e-6 || b[5] - b[2] <= 1e-6) continue;
            System.arraycopy(b, 0, flat, n * 6, 6);
            n++;
        }
        if (n == 0) return new ShapeInfo(true, false, null);
        return new ShapeInfo(false, false, java.util.Arrays.copyOf(flat, n * 6));
    }

    private static boolean isUnitCube(double[] b) {
        double e = 1e-4;
        return b[0] < e && b[1] < e && b[2] < e && b[3] > 1 - e && b[4] > 1 - e && b[5] > 1 - e;
    }

    private static double clamp01(double v) {
        return Math.max(0.0, Math.min(1.0, v));
    }
}
