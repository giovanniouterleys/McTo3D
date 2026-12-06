/*
 * McTo3D
 * Copyright (c) 2026 Giovanni Outerleys
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */

package fr.outerleys.giovanni.mcto3dFabric.client.utils;

import fr.outerleys.giovanni.mcto3dFabric.client.ams.ColorMath;
import net.minecraft.block.BlockState;
import net.minecraft.util.math.BlockPos;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Turns a textured OBJ (from Trellis or from a file) into Minecraft blocks.
 *
 * v0.5 rewrite, step by step:
 *  1. Size: the model is scaled so that its largest side is exactly {@code size} blocks,
 *     standing on the ground (bottom at y = 0) and centered. No more guessing a "scale" that
 *     depends on the file's units.
 *  2. Shape: exact surface voxelization. A block is filled when the triangle really crosses it
 *     (separating axis test), so thin parts survive and the shell has no holes. The old method
 *     tested a distance to the plane and made surfaces thick and blurry.
 *  3. Color: each block gets the AVERAGE color of the texture over the part of the surface inside it
 *     (dense sampling, bilinear filtering, linear light). The old method read one single pixel,
 *     from whichever triangle came last, which gave noisy colors.
 *  4. Clean-up: an edge-preserving smoothing removes texture noise without blurring real color
 *     borders, then isolated odd blocks are merged with their neighbours when it costs almost no accuracy.
 *  5. Blocks: closest block from a palette measured on the real textures ({@link BlockColorMap}).
 *
 * Safe to run on a background thread once {@link BlockColorMap#ensureBuilt()} was called on the game thread.
 */
public class Voxelizer {

    /** Largest model accepted, in blocks. */
    public static final int MAX_SIZE = 384;

    /** Short summary of the last import, for chat messages. */
    public static volatile String lastReport = "";

    /**
     * Ordered dithering: mixes two blocks in a regular pattern when no single block has the right
     * color (like map art). More faithful colors from a distance; turn off for flat, poster-like colors.
     */
    public static volatile boolean dithering = true;

    /** 4x4 Bayer matrix, the classic ordered-dithering thresholds. */
    private static final int[][] BAYER = {{0, 8, 2, 10}, {12, 4, 14, 6}, {3, 11, 1, 9}, {15, 7, 13, 5}};

    private static final class Material {
        int[] tex;        // ARGB pixels, or null
        int texW, texH;
        int kd = 0xFFFFFF;
    }

    private static final class Acc {
        double r, g, b, w;
    }

    // Model data
    private final List<float[]> pos = new ArrayList<>();
    private final List<float[]> vcol = new ArrayList<>(); // linear RGB per vertex, or null entries
    private final List<float[]> uvs = new ArrayList<>();
    private int[] tri = new int[7 * 4096]; // v0 v1 v2 t0 t1 t2 material
    private int triCount = 0;
    private final List<Material> materials = new ArrayList<>();
    private boolean anyVertexColor = false;

    public static Map<BlockPos, BlockState> loadAndVoxelize(File objFile, float size) {
        try {
            return new Voxelizer().run(objFile, size);
        } catch (Exception e) {
            System.err.println("[McTo3D] Voxelization failed for " + objFile.getName() + ": " + e);
            e.printStackTrace();
            lastReport = "error: " + e.getMessage();
            return new HashMap<>();
        }
    }

    // ------------------------------------------------------------------
    // 0. Reading the OBJ
    // ------------------------------------------------------------------

    private void parse(File objFile) throws Exception {
        Material defaultMaterial = new Material();
        loadTexture(defaultMaterial, findSiblingTexture(objFile));
        materials.add(defaultMaterial);
        Map<String, Integer> byName = new HashMap<>();
        int current = 0;
        int lineNumber = 0, skipped = 0;
        String firstError = null;

        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(new FileInputStream(objFile), StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                lineNumber++;
                line = line.trim();
                if (line.isEmpty() || line.charAt(0) == '#') continue;
                String[] p = line.split("\\s+");
                try {
                    switch (p[0]) {
                        case "v" -> {
                            pos.add(new float[]{num(p[1]), num(p[2]), num(p[3])});
                            if (p.length >= 7) {
                                float r = num(p[4]), g = num(p[5]), b = num(p[6]);
                                if (r > 1f || g > 1f || b > 1f) { r /= 255f; g /= 255f; b /= 255f; }
                                vcol.add(new float[]{ColorMath.toLinear(clamp255(r)), ColorMath.toLinear(clamp255(g)), ColorMath.toLinear(clamp255(b))});
                                anyVertexColor = true;
                            } else {
                                vcol.add(null);
                            }
                        }
                        case "vt" -> uvs.add(new float[]{num(p[1]), p.length > 2 ? num(p[2]) : 0f});
                        case "mtllib" -> {
                            String name = line.substring(line.indexOf(' ') + 1).trim();
                            loadMtl(new File(objFile.getAbsoluteFile().getParentFile(), name), byName, defaultMaterial);
                        }
                        case "usemtl" -> current = byName.getOrDefault(p.length > 1 ? p[1] : "", 0);
                        case "f" -> {
                            int n = p.length - 1;
                            if (n < 3) break;
                            int[] v = new int[n], t = new int[n];
                            for (int i = 0; i < n; i++) {
                                String[] parts = p[i + 1].split("/");
                                v[i] = resolve(Integer.parseInt(parts[0]), pos.size());
                                t[i] = parts.length > 1 && !parts[1].isEmpty() ? resolve(Integer.parseInt(parts[1]), uvs.size()) : -1;
                            }
                            for (int k = 1; k + 1 < n; k++) addTriangle(v[0], v[k], v[k + 1], t[0], t[k], t[k + 1], current);
                        }
                        default -> { }
                    }
                } catch (Exception e) {
                    skipped++;
                    if (firstError == null) firstError = "line " + lineNumber + ": " + e;
                }
            }
        }
        if (skipped > 0) System.err.println("[McTo3D] " + skipped + " bad line(s) in " + objFile.getName() + " (" + firstError + ")");
    }

    private void addTriangle(int a, int b, int c, int ta, int tb, int tc, int mat) {
        if (triCount * 7 + 7 > tri.length) tri = Arrays.copyOf(tri, tri.length * 2);
        int o = triCount * 7;
        tri[o] = a; tri[o + 1] = b; tri[o + 2] = c;
        tri[o + 3] = ta; tri[o + 4] = tb; tri[o + 5] = tc;
        tri[o + 6] = mat;
        triCount++;
    }

    private void loadMtl(File mtl, Map<String, Integer> byName, Material defaultMaterial) {
        if (!mtl.exists()) return;
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(new FileInputStream(mtl), StandardCharsets.UTF_8))) {
            Material cur = null;
            String line;
            while ((line = reader.readLine()) != null) {
                line = line.trim();
                if (line.isEmpty() || line.startsWith("#")) continue;
                String[] p = line.split("\\s+");
                try {
                    switch (p[0]) {
                        case "newmtl" -> {
                            cur = new Material();
                            cur.tex = defaultMaterial.tex; // the texture written by GlbConverter, unless map_Kd says otherwise
                            cur.texW = defaultMaterial.texW;
                            cur.texH = defaultMaterial.texH;
                            materials.add(cur);
                            byName.put(p.length > 1 ? p[1] : "", materials.size() - 1);
                        }
                        case "Kd" -> {
                            if (cur != null && p.length >= 4) {
                                cur.kd = ColorMath.rgb(clamp255(num(p[1])), clamp255(num(p[2])), clamp255(num(p[3])));
                            }
                        }
                        case "map_Kd" -> {
                            if (cur != null) loadTexture(cur, new File(mtl.getAbsoluteFile().getParentFile(), p[p.length - 1]));
                        }
                        default -> { }
                    }
                } catch (Exception ignored) {
                }
            }
        } catch (Exception e) {
            System.err.println("[McTo3D] Could not read " + mtl.getName() + ": " + e);
        }
    }

    private static void loadTexture(Material m, File file) {
        if (file == null || !file.exists()) return;
        try {
            BufferedImage img = ImageIO.read(file);
            if (img == null) return;
            m.texW = img.getWidth();
            m.texH = img.getHeight();
            m.tex = img.getRGB(0, 0, m.texW, m.texH, null, 0, m.texW);
        } catch (Exception e) {
            System.err.println("[McTo3D] Could not read texture " + file.getName() + ": " + e);
        }
    }

    private static File findSiblingTexture(File objFile) {
        String name = objFile.getName();
        int dot = name.lastIndexOf('.');
        String base = dot > 0 ? name.substring(0, dot) : name;
        for (String ext : new String[]{".png", ".jpg", ".jpeg"}) {
            File f = new File(objFile.getAbsoluteFile().getParentFile(), base + ext);
            if (f.exists()) return f;
        }
        return null;
    }

    // ------------------------------------------------------------------
    // Main
    // ------------------------------------------------------------------

    private Map<BlockPos, BlockState> run(File objFile, float sizeRequest) throws Exception {
        long start = System.currentTimeMillis();
        parse(objFile);
        if (pos.isEmpty() || triCount == 0) {
            lastReport = "no triangles in " + objFile.getName();
            return new HashMap<>();
        }
        int size = Math.max(2, Math.min(MAX_SIZE, Math.round(sizeRequest)));

        // 1. Normalize: largest side = size blocks, bottom on the ground, centered
        float minX = Float.MAX_VALUE, minY = Float.MAX_VALUE, minZ = Float.MAX_VALUE;
        float maxX = -Float.MAX_VALUE, maxY = -Float.MAX_VALUE, maxZ = -Float.MAX_VALUE;
        for (float[] v : pos) {
            minX = Math.min(minX, v[0]); maxX = Math.max(maxX, v[0]);
            minY = Math.min(minY, v[1]); maxY = Math.max(maxY, v[1]);
            minZ = Math.min(minZ, v[2]); maxZ = Math.max(maxZ, v[2]);
        }
        float extent = Math.max(maxX - minX, Math.max(maxY - minY, maxZ - minZ));
        if (extent <= 0) {
            lastReport = "flat or empty model";
            return new HashMap<>();
        }
        // tiny margins so that faces never sit exactly on a block border (which would double them)
        double s = (size - 0.01) / extent;
        double offX = 0.005 - Math.floor((maxX - minX) * s / 2.0);
        double offZ = 0.005 - Math.floor((maxZ - minZ) * s / 2.0);
        int n = pos.size();
        double[] vx = new double[n], vy = new double[n], vz = new double[n];
        for (int i = 0; i < n; i++) {
            float[] v = pos.get(i);
            vx[i] = (v[0] - minX) * s + offX;
            vy[i] = (v[1] - minY) * s + 0.005;
            vz[i] = (v[2] - minZ) * s + offZ;
        }

        // 2 + 3. Voxels touched by the surface, with their average color
        Map<Long, Acc> voxels = new HashMap<>();
        double[] a = new double[3], b = new double[3], c = new double[3];
        float[] col = new float[3];
        for (int t = 0; t < triCount; t++) {
            int o = t * 7;
            int i0 = tri[o], i1 = tri[o + 1], i2 = tri[o + 2];
            a[0] = vx[i0]; a[1] = vy[i0]; a[2] = vz[i0];
            b[0] = vx[i1]; b[1] = vy[i1]; b[2] = vz[i1];
            c[0] = vx[i2]; c[1] = vy[i2]; c[2] = vz[i2];
            voxelizeTriangle(a, b, c, voxels);
            sampleTriangle(t, a, b, c, voxels, col);
        }
        if (voxels.isEmpty()) {
            lastReport = "nothing to voxelize";
            return new HashMap<>();
        }

        // index the voxels
        int count = voxels.size();
        long[] keys = new long[count];
        float[][] lab = new float[count][];
        boolean[] hasColor = new boolean[count];
        Map<Long, Integer> idx = new HashMap<>(count * 2);
        int k = 0;
        for (Map.Entry<Long, Acc> e : voxels.entrySet()) {
            keys[k] = e.getKey();
            Acc acc = e.getValue();
            if (acc.w > 0) {
                lab[k] = ColorMath.linearToOklab(acc.r / acc.w, acc.g / acc.w, acc.b / acc.w);
                hasColor[k] = true;
            }
            idx.put(keys[k], k);
            k++;
        }
        fillMissingColors(keys, lab, hasColor, idx);

        // 4. Edge-preserving smoothing
        lab = bilateral(keys, lab, idx);

        // 5. Blocks (with ordered dithering where a single block is too far from the color)
        BlockColorMap.Entry[] block = new BlockColorMap.Entry[count];
        boolean[] dithered = new boolean[count];
        int ditherCount = 0;
        for (int i = 0; i < count; i++) {
            BlockColorMap.DitherPair pair = dithering ? BlockColorMap.ditherPair(lab[i]) : null;
            if (pair != null) {
                int x = unpackX(keys[i]), y = unpackY(keys[i]), z = unpackZ(keys[i]);
                // the pattern shifts with the height so that it looks even on every face
                float threshold = (BAYER[(x + 2 * y) & 3][(z + 3 * y) & 3] + 0.5f) / 16f;
                block[i] = threshold < pair.t ? pair.b : pair.a;
                dithered[i] = true;
                ditherCount++;
            } else {
                block[i] = BlockColorMap.nearestLab(lab[i]);
            }
        }
        int merged = despeckle(keys, lab, block, dithered, idx);

        Map<BlockPos, BlockState> result = new HashMap<>(count * 2);
        Map<String, Integer> used = new HashMap<>();
        int sx0 = Integer.MAX_VALUE, sx1 = Integer.MIN_VALUE, sy1 = 0, sz0 = Integer.MAX_VALUE, sz1 = Integer.MIN_VALUE;
        for (int i = 0; i < count; i++) {
            int x = unpackX(keys[i]), y = unpackY(keys[i]), z = unpackZ(keys[i]);
            result.put(new BlockPos(x, y, z), block[i].state);
            used.merge(block[i].id, 1, Integer::sum);
            sx0 = Math.min(sx0, x); sx1 = Math.max(sx1, x); sy1 = Math.max(sy1, y);
            sz0 = Math.min(sz0, z); sz1 = Math.max(sz1, z);
        }
        lastReport = String.format(Locale.ROOT, "%d blocks, %d block types, %dx%dx%d, %d%% dithered, %d ms%s",
                count, used.size(), sx1 - sx0 + 1, sy1 + 1, sz1 - sz0 + 1, ditherCount * 100 / count,
                System.currentTimeMillis() - start, BlockColorMap.isMeasured() ? "" : " (palette not measured)");
        System.out.println("[McTo3D] Voxelized " + objFile.getName() + ": " + lastReport + ", " + merged + " specks merged");
        return result;
    }

    // ------------------------------------------------------------------
    // Shape: exact triangle / block overlap
    // ------------------------------------------------------------------

    private static void voxelizeTriangle(double[] a, double[] b, double[] c, Map<Long, Acc> voxels) {
        int x0 = (int) Math.floor(Math.min(a[0], Math.min(b[0], c[0])));
        int x1 = (int) Math.floor(Math.max(a[0], Math.max(b[0], c[0])));
        int y0 = (int) Math.floor(Math.min(a[1], Math.min(b[1], c[1])));
        int y1 = (int) Math.floor(Math.max(a[1], Math.max(b[1], c[1])));
        int z0 = (int) Math.floor(Math.min(a[2], Math.min(b[2], c[2])));
        int z1 = (int) Math.floor(Math.max(a[2], Math.max(b[2], c[2])));

        if (x0 == x1 && y0 == y1 && z0 == z1) { // the whole triangle is inside one block
            voxels.computeIfAbsent(pack(x0, y0, z0), kk -> new Acc());
            return;
        }

        // Separating axes: 3 block normals (the bounding box), the triangle normal, 9 edge cross products.
        // Their projections of the triangle do not depend on the block, so they are computed once.
        double[] e0 = sub(b, a), e1 = sub(c, b), e2 = sub(a, c);
        double[][] axes = new double[10][];
        int na = 0;
        double[] normal = cross(e0, sub(c, a));
        if (len2(normal) > 1e-18) axes[na++] = normal;
        double[][] edges = {e0, e1, e2};
        for (double[] e : edges) {
            double[][] cand = {{0, -e[2], e[1]}, {e[2], 0, -e[0]}, {-e[1], e[0], 0}};
            for (double[] ax : cand) if (len2(ax) > 1e-18) axes[na++] = ax;
        }
        double[] minP = new double[na], maxP = new double[na], rad = new double[na];
        for (int i = 0; i < na; i++) {
            double[] ax = axes[i];
            double pa = dot(ax, a), pb = dot(ax, b), pc = dot(ax, c);
            minP[i] = Math.min(pa, Math.min(pb, pc));
            maxP[i] = Math.max(pa, Math.max(pb, pc));
            rad[i] = 0.5 * (Math.abs(ax[0]) + Math.abs(ax[1]) + Math.abs(ax[2]));
        }

        for (int x = x0; x <= x1; x++)
            for (int y = y0; y <= y1; y++)
                for (int z = z0; z <= z1; z++) {
                    double cx = x + 0.5, cy = y + 0.5, cz = z + 0.5;
                    boolean overlap = true;
                    for (int i = 0; i < na; i++) {
                        double[] ax = axes[i];
                        double pc = ax[0] * cx + ax[1] * cy + ax[2] * cz;
                        if (minP[i] - pc > rad[i] || maxP[i] - pc < -rad[i]) { overlap = false; break; }
                    }
                    if (overlap) voxels.computeIfAbsent(pack(x, y, z), kk -> new Acc());
                }
    }

    // ------------------------------------------------------------------
    // Color: dense sampling of the surface
    // ------------------------------------------------------------------

    private void sampleTriangle(int t, double[] a, double[] b, double[] c, Map<Long, Acc> voxels, float[] col) {
        int o = t * 7;
        Material mat = materials.get(Math.max(0, Math.min(materials.size() - 1, tri[o + 6])));
        int ta = tri[o + 3], tb = tri[o + 4], tc = tri[o + 5];
        boolean textured = mat.tex != null && ta >= 0 && tb >= 0 && tc >= 0;
        float[] ca = anyVertexColor ? vcol.get(tri[o]) : null;
        float[] cb = anyVertexColor ? vcol.get(tri[o + 1]) : null;
        float[] cc = anyVertexColor ? vcol.get(tri[o + 2]) : null;
        boolean vertexColored = !textured && ca != null && cb != null && cc != null;

        float[] uvA = textured ? uvs.get(ta) : null, uvB = textured ? uvs.get(tb) : null, uvC = textured ? uvs.get(tc) : null;
        float flatR = 0, flatG = 0, flatB = 0;
        if (!textured && !vertexColored) {
            flatR = ColorMath.toLinear(ColorMath.r(mat.kd));
            flatG = ColorMath.toLinear(ColorMath.g(mat.kd));
            flatB = ColorMath.toLinear(ColorMath.b(mat.kd));
        }

        // about one sample every 0.35 block, at least one per triangle
        double maxEdge = Math.sqrt(Math.max(len2(sub(b, a)), Math.max(len2(sub(c, b)), len2(sub(a, c)))));
        int steps = Math.max(1, Math.min(1500, (int) Math.ceil(maxEdge / 0.35)));
        double inv = 1.0 / steps;

        for (int i = 0; i < steps; i++) {
            for (int j = 0; j < steps - i; j++) {
                // two sample points per grid cell (the cell's two small triangles), except on the diagonal
                for (int half = 0; half < 2; half++) {
                    double u, v;
                    if (half == 0) { u = (i + 1.0 / 3) * inv; v = (j + 1.0 / 3) * inv; }
                    else {
                        if (i + j + 1 >= steps) break;
                        u = (i + 2.0 / 3) * inv; v = (j + 2.0 / 3) * inv;
                    }
                    double w = 1.0 - u - v;
                    double px = w * a[0] + u * b[0] + v * c[0];
                    double py = w * a[1] + u * b[1] + v * c[1];
                    double pz = w * a[2] + u * b[2] + v * c[2];

                    if (textured) {
                        float tu = (float) (w * uvA[0] + u * uvB[0] + v * uvC[0]);
                        float tv = (float) (w * uvA[1] + u * uvB[1] + v * uvC[1]);
                        if (!sampleTexture(mat, tu, tv, col)) continue; // transparent pixel
                    } else if (vertexColored) {
                        col[0] = (float) (w * ca[0] + u * cb[0] + v * cc[0]);
                        col[1] = (float) (w * ca[1] + u * cb[1] + v * cc[1]);
                        col[2] = (float) (w * ca[2] + u * cb[2] + v * cc[2]);
                    } else {
                        col[0] = flatR; col[1] = flatG; col[2] = flatB;
                    }

                    long key = pack((int) Math.floor(px), (int) Math.floor(py), (int) Math.floor(pz));
                    Acc acc = voxels.computeIfAbsent(key, kk -> new Acc());
                    acc.r += col[0];
                    acc.g += col[1];
                    acc.b += col[2];
                    acc.w += 1;
                }
            }
        }
    }

    /** Bilinear texture lookup in linear light. Returns false for transparent pixels. */
    private static boolean sampleTexture(Material m, float u, float v, float[] out) {
        float fu = u - (float) Math.floor(u);
        float fv = v - (float) Math.floor(v);
        float x = fu * m.texW - 0.5f;
        float y = (1f - fv) * m.texH - 0.5f; // image rows go from top to bottom
        int x0 = (int) Math.floor(x), y0 = (int) Math.floor(y);
        float dx = x - x0, dy = y - y0;
        float r = 0, g = 0, b = 0, wsum = 0;
        for (int j = 0; j < 2; j++) {
            for (int i = 0; i < 2; i++) {
                int px = Math.floorMod(x0 + i, m.texW);
                int py = Math.max(0, Math.min(m.texH - 1, y0 + j));
                int argb = m.tex[py * m.texW + px];
                if (((argb >>> 24) & 0xFF) < 128) continue;
                float w = (i == 0 ? 1 - dx : dx) * (j == 0 ? 1 - dy : dy);
                r += w * ColorMath.toLinear(ColorMath.r(argb));
                g += w * ColorMath.toLinear(ColorMath.g(argb));
                b += w * ColorMath.toLinear(ColorMath.b(argb));
                wsum += w;
            }
        }
        if (wsum < 0.25f) return false;
        out[0] = r / wsum;
        out[1] = g / wsum;
        out[2] = b / wsum;
        return true;
    }

    // ------------------------------------------------------------------
    // Clean-up
    // ------------------------------------------------------------------

    /** Blocks touched by the surface but not by any sample take the color of their colored neighbours. */
    private static void fillMissingColors(long[] keys, float[][] lab, boolean[] has, Map<Long, Integer> idx) {
        for (int pass = 0; pass < 6; pass++) {
            boolean missing = false;
            float[][] next = lab.clone();
            boolean[] nextHas = has.clone();
            for (int i = 0; i < keys.length; i++) {
                if (has[i]) continue;
                missing = true;
                int x = unpackX(keys[i]), y = unpackY(keys[i]), z = unpackZ(keys[i]);
                float l = 0, aa = 0, bb = 0;
                int n = 0;
                for (int dx = -1; dx <= 1; dx++)
                    for (int dy = -1; dy <= 1; dy++)
                        for (int dz = -1; dz <= 1; dz++) {
                            Integer j = idx.get(pack(x + dx, y + dy, z + dz));
                            if (j == null || !has[j]) continue;
                            l += lab[j][0]; aa += lab[j][1]; bb += lab[j][2];
                            n++;
                        }
                if (n > 0) {
                    next[i] = new float[]{l / n, aa / n, bb / n};
                    nextHas[i] = true;
                }
            }
            System.arraycopy(next, 0, lab, 0, lab.length);
            System.arraycopy(nextHas, 0, has, 0, has.length);
            if (!missing) break;
        }
        for (int i = 0; i < lab.length; i++) if (lab[i] == null) lab[i] = ColorMath.toOklab(0xFFFFFF);
    }

    /**
     * Edge-preserving smoothing (bilateral filter on the surface): neighbours with a similar color
     * are averaged, neighbours with a very different color (a real border) are ignored.
     */
    private static float[][] bilateral(long[] keys, float[][] lab, Map<Long, Integer> idx) {
        final double sigma2 = 0.045 * 0.045;
        float[][] out = new float[lab.length][];
        for (int i = 0; i < keys.length; i++) {
            int x = unpackX(keys[i]), y = unpackY(keys[i]), z = unpackZ(keys[i]);
            float[] c = lab[i];
            double sl = c[0], sa = c[1], sb = c[2], sw = 1.0;
            for (int dx = -1; dx <= 1; dx++)
                for (int dy = -1; dy <= 1; dy++)
                    for (int dz = -1; dz <= 1; dz++) {
                        if (dx == 0 && dy == 0 && dz == 0) continue;
                        Integer j = idx.get(pack(x + dx, y + dy, z + dz));
                        if (j == null) continue;
                        int manhattan = Math.abs(dx) + Math.abs(dy) + Math.abs(dz);
                        double spatial = manhattan == 1 ? 0.6 : manhattan == 2 ? 0.35 : 0.2;
                        double w = spatial * Math.exp(-ColorMath.dist2(c, lab[j]) / sigma2);
                        sl += lab[j][0] * w; sa += lab[j][1] * w; sb += lab[j][2] * w;
                        sw += w;
                    }
            out[i] = new float[]{(float) (sl / sw), (float) (sa / sw), (float) (sb / sw)};
        }
        return out;
    }

    /**
     * A block that matches none of its neighbours takes the most common neighbouring block,
     * but only if that block is almost as accurate for its color. Returns how many changed.
     */
    private static int despeckle(long[] keys, float[][] lab, BlockColorMap.Entry[] block, boolean[] dithered, Map<Long, Integer> idx) {
        BlockColorMap.Entry[] snapshot = block.clone();
        int changed = 0;
        Map<BlockColorMap.Entry, Integer> counts = new HashMap<>();
        for (int i = 0; i < keys.length; i++) {
            if (dithered[i]) continue; // patterns are isolated on purpose
            int x = unpackX(keys[i]), y = unpackY(keys[i]), z = unpackZ(keys[i]);
            counts.clear();
            boolean sameFound = false;
            int neighbours = 0;
            for (int dx = -1; dx <= 1 && !sameFound; dx++)
                for (int dy = -1; dy <= 1 && !sameFound; dy++)
                    for (int dz = -1; dz <= 1; dz++) {
                        if (dx == 0 && dy == 0 && dz == 0) continue;
                        Integer j = idx.get(pack(x + dx, y + dy, z + dz));
                        if (j == null) continue;
                        neighbours++;
                        if (snapshot[j] == snapshot[i]) { sameFound = true; break; }
                        counts.merge(snapshot[j], 1, Integer::sum);
                    }
            if (sameFound || neighbours < 3) continue;

            BlockColorMap.Entry best = null;
            int bestCount = 0;
            for (Map.Entry<BlockColorMap.Entry, Integer> e : counts.entrySet()) {
                if (e.getValue() > bestCount) { bestCount = e.getValue(); best = e.getKey(); }
            }
            if (best == null || bestCount * 2 < neighbours) continue;
            double own = BlockColorMap.distance(lab[i], snapshot[i].lab);
            double alt = BlockColorMap.distance(lab[i], best.lab);
            if (alt <= own + 0.03) {
                block[i] = best;
                changed++;
            }
        }
        return changed;
    }

    // ------------------------------------------------------------------
    // Helpers
    // ------------------------------------------------------------------

    private static final int OFFSET = 1 << 20;

    private static long pack(int x, int y, int z) {
        return ((long) (x + OFFSET) << 42) | ((long) (y + OFFSET) << 21) | (z + OFFSET);
    }

    private static int unpackX(long k) { return (int) ((k >>> 42) & 0x1FFFFF) - OFFSET; }
    private static int unpackY(long k) { return (int) ((k >>> 21) & 0x1FFFFF) - OFFSET; }
    private static int unpackZ(long k) { return (int) (k & 0x1FFFFF) - OFFSET; }

    private static float num(String s) {
        return Float.parseFloat(s.replace(',', '.'));
    }

    private static int clamp255(float v01) {
        return Math.max(0, Math.min(255, Math.round(v01 * 255f)));
    }

    private static int resolve(int objIndex, int size) {
        int i = objIndex > 0 ? objIndex - 1 : size + objIndex;
        if (i < 0 || i >= size) throw new IndexOutOfBoundsException("index " + objIndex);
        return i;
    }

    private static double[] sub(double[] p, double[] q) { return new double[]{p[0] - q[0], p[1] - q[1], p[2] - q[2]}; }
    private static double[] cross(double[] p, double[] q) {
        return new double[]{p[1] * q[2] - p[2] * q[1], p[2] * q[0] - p[0] * q[2], p[0] * q[1] - p[1] * q[0]};
    }
    private static double dot(double[] p, double[] q) { return p[0] * q[0] + p[1] * q[1] + p[2] * q[2]; }
    private static double len2(double[] p) { return dot(p, p); }
}
