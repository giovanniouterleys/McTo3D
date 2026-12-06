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

import java.util.ArrayList;
import java.util.List;

/**
 * A copy of the selected blocks, taken on the client thread, so that all the heavy work
 * (colors, meshing, writing) can then run in the background without touching the world.
 *
 * Coordinates are Minecraft ones relative to the selection corner: x east, y up, z south.
 */
public final class VoxelModel {

    /** One kind of block in the build (a block state with its sampled color). */
    public static final class Kind {
        public final String blockId;
        /** 0xRRGGBB, tint included. */
        public final int color;
        /** Full 1x1x1 cube: meshed as part of the voxel grid. */
        public final boolean full;
        /** For partial blocks (slabs, stairs, fences...): boxes in block units, 6 values each. */
        public final double[] boxes;

        public Kind(String blockId, int color, boolean full, double[] boxes) {
            this.blockId = blockId;
            this.color = color;
            this.full = full;
            this.boxes = boxes;
        }
    }

    public final int sx, sy, sz;
    /** World position of cell (0,0,0), used in chat messages. */
    public final int originX, originY, originZ;
    /** Index into {@link #kinds}, or -1 for air. */
    public final int[] cells;
    public final List<Kind> kinds;

    public VoxelModel(int sx, int sy, int sz, int originX, int originY, int originZ, int[] cells, List<Kind> kinds) {
        this.sx = sx;
        this.sy = sy;
        this.sz = sz;
        this.originX = originX;
        this.originY = originY;
        this.originZ = originZ;
        this.cells = cells;
        this.kinds = kinds;
    }

    public int index(int x, int y, int z) {
        return (y * sz + z) * sx + x;
    }

    public boolean inside(int x, int y, int z) {
        return x >= 0 && y >= 0 && z >= 0 && x < sx && y < sy && z < sz;
    }

    public int get(int x, int y, int z) {
        return inside(x, y, z) ? cells[index(x, y, z)] : -1;
    }

    public boolean isFull(int x, int y, int z) {
        int k = get(x, y, z);
        return k >= 0 && kinds.get(k).full;
    }

    public int blockCount() {
        int n = 0;
        for (int c : cells) if (c >= 0) n++;
        return n;
    }

    /** Same model cropped to the blocks actually present (empty margins removed). */
    public VoxelModel trimmed() {
        int minX = sx, minY = sy, minZ = sz, maxX = -1, maxY = -1, maxZ = -1;
        for (int y = 0; y < sy; y++)
            for (int z = 0; z < sz; z++)
                for (int x = 0; x < sx; x++)
                    if (cells[index(x, y, z)] >= 0) {
                        minX = Math.min(minX, x); maxX = Math.max(maxX, x);
                        minY = Math.min(minY, y); maxY = Math.max(maxY, y);
                        minZ = Math.min(minZ, z); maxZ = Math.max(maxZ, z);
                    }
        if (maxX < 0) return new VoxelModel(0, 0, 0, originX, originY, originZ, new int[0], kinds);
        if (minX == 0 && minY == 0 && minZ == 0 && maxX == sx - 1 && maxY == sy - 1 && maxZ == sz - 1) return this;

        int nx = maxX - minX + 1, ny = maxY - minY + 1, nz = maxZ - minZ + 1;
        int[] out = new int[nx * ny * nz];
        for (int y = 0; y < ny; y++)
            for (int z = 0; z < nz; z++)
                for (int x = 0; x < nx; x++)
                    out[(y * nz + z) * nx + x] = cells[index(x + minX, y + minY, z + minZ)];
        return new VoxelModel(nx, ny, nz, originX + minX, originY + minY, originZ + minZ, out, kinds);
    }

    /** Small builder used by the capture code and by tests. */
    public static final class Builder {
        private final int sx, sy, sz, ox, oy, oz;
        private final int[] cells;
        private final List<Kind> kinds = new ArrayList<>();

        public Builder(int sx, int sy, int sz, int ox, int oy, int oz) {
            this.sx = sx; this.sy = sy; this.sz = sz;
            this.ox = ox; this.oy = oy; this.oz = oz;
            this.cells = new int[sx * sy * sz];
            java.util.Arrays.fill(cells, -1);
        }

        public int addKind(Kind kind) {
            kinds.add(kind);
            return kinds.size() - 1;
        }

        public void set(int x, int y, int z, int kind) {
            cells[(y * sz + z) * sx + x] = kind;
        }

        public VoxelModel build() {
            return new VoxelModel(sx, sy, sz, ox, oy, oz, cells, kinds);
        }
    }
}
