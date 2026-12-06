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
import java.util.Arrays;
import java.util.BitSet;
import java.util.List;
import java.util.function.Consumer;

/**
 * Everything that happens after the world has been read: color reduction, floor split,
 * pegs, meshing and printability check. Pure Java, safe to run on a background thread.
 */
public final class AmsPipeline {

    public static final class Settings {
        public AmsPreset preset = AmsPreset.AMS4;
        public int colors = 4;
        public double mmPerBlock = 2.0;
        /** Player's spools, or null for automatic colors. */
        public List<FilamentLibrary.Filament> filaments = null;
        /** Cut heights (blocks from the bottom of the build). Null = automatic for dollhouse, none otherwise. */
        public int[] cuts = null;
    }

    public static final class Part {
        public String name;
        /** Layers [y0, y1) of the model. */
        public int y0, y1;
        /** One mesh per palette color (null when the color is not used in this part). */
        public MeshBuilder[] meshes;
        public double widthMm, depthMm, heightMm;
        /** Position on the build plate. */
        public double offsetXmm;
    }

    public static final class Result {
        public int[] palette;
        public String[] names;
        public List<Part> parts = new ArrayList<>();
        public int[] cuts = new int[0];
        public int pegCount;
        public List<String> warnings = new ArrayList<>();
        /** "x y z" world positions of blocks that float in the air (would need supports or fall off). */
        public List<String> floating = new ArrayList<>();
        public int floatingGroups;
        /** For each palette color, the main blocks it stands for. */
        public List<List<String>> blocksPerColor = new ArrayList<>();
        public int triangles;
        public double mmPerBlock;
        /** Base plate thickness under the first part (0 = none). */
        public double basePlateMm;
        /** Preset used, for display. */
        public AmsPreset preset;
    }

    private static final int[][] DIRS = {{1, 0, 0}, {-1, 0, 0}, {0, 1, 0}, {0, -1, 0}, {0, 0, 1}, {0, 0, -1}};
    // face ids, same order as DIRS
    private static final int PX = 0, NX = 1, PY = 2, NY = 3, PZ = 4, NZ = 5;

    private final VoxelModel m;
    private final Settings st;
    private final double s; // mm per block
    private int[] partOfY;
    private int[] cellCluster;
    private BitSet pockets;
    private final List<int[]> pegs = new ArrayList<>(); // {x, cutY, z}
    private double pegW, pocketW, pocketDepth, pegHeight, pegSink;

    private AmsPipeline(VoxelModel m, Settings st) {
        this.m = m;
        this.st = st;
        this.s = st.mmPerBlock;
    }

    public static Result run(VoxelModel model, Settings settings, Consumer<Float> progress) {
        return new AmsPipeline(model, settings).execute(progress);
    }

    private Result execute(Consumer<Float> progress) {
        Result r = new Result();
        r.mmPerBlock = s;
        r.basePlateMm = st.preset.basePlateMm;
        r.preset = st.preset;
        if (m.blockCount() == 0) throw new IllegalArgumentException("The selection contains no printable block.");

        // 1. Floors
        int[] cuts = st.cuts != null ? sanitizeCuts(st.cuts) : (st.preset.dollhouse ? autoCuts() : new int[0]);
        r.cuts = cuts;
        partOfY = new int[m.sy];
        for (int y = 0, p = 0; y < m.sy; y++) {
            while (p < cuts.length && y >= cuts[p]) p++;
            partOfY[y] = p;
        }
        if (st.preset.dollhouse && cuts.length == 0) {
            r.warnings.add("No floor found to split. Add the heights yourself, e.g. /export3mf <name> dollhouse 4 160 5,10");
        }
        progress.accept(0.1f);

        // 2. Colors: weight each block kind by its visible faces
        int kinds = m.kinds.size();
        double[] faces = new double[kinds];
        boolean[] visible = new boolean[m.cells.length];
        for (int y = 0; y < m.sy; y++)
            for (int z = 0; z < m.sz; z++)
                for (int x = 0; x < m.sx; x++) {
                    int i = m.index(x, y, z);
                    int k = m.cells[i];
                    if (k < 0) continue;
                    int exposed = 0;
                    if (!m.kinds.get(k).full) {
                        exposed = 6;
                    } else {
                        for (int[] d : DIRS) if (!solidNeighbour(x + d[0], y + d[1], z + d[2], y)) exposed++;
                    }
                    if (exposed > 0) visible[i] = true;
                    faces[k] += exposed;
                }

        int[] kindColors = new int[kinds];
        double[] weights = new double[kinds];
        for (int k = 0; k < kinds; k++) {
            kindColors[k] = m.kinds.get(k).color;
            weights[k] = Math.sqrt(faces[k]);
        }
        PaletteReducer.Result pal = PaletteReducer.reduce(kindColors, weights, st.colors, st.filaments);
        r.palette = pal.palette;
        r.names = pal.names;
        int nColors = pal.palette.length;

        cellCluster = new int[m.cells.length];
        Arrays.fill(cellCluster, -1);
        for (int i = 0; i < m.cells.length; i++) if (m.cells[i] >= 0) cellCluster[i] = pal.assignment[m.cells[i]];

        // Hidden blocks take the main visible color of their layer: no extra filament swap on that layer
        for (int y = 0; y < m.sy; y++) {
            int[] count = new int[nColors];
            for (int z = 0; z < m.sz; z++)
                for (int x = 0; x < m.sx; x++) {
                    int i = m.index(x, y, z);
                    if (visible[i]) count[cellCluster[i]]++;
                }
            int dominant = -1;
            for (int c = 0; c < nColors; c++) if (count[c] > 0 && (dominant < 0 || count[c] > count[dominant])) dominant = c;
            if (dominant < 0) continue;
            for (int z = 0; z < m.sz; z++)
                for (int x = 0; x < m.sx; x++) {
                    int i = m.index(x, y, z);
                    if (m.cells[i] >= 0 && !visible[i]) cellCluster[i] = dominant;
                }
        }

        // Legend: which blocks ended up in which color
        List<List<int[]>> perColor = new ArrayList<>();
        for (int c = 0; c < nColors; c++) perColor.add(new ArrayList<>());
        for (int k = 0; k < kinds; k++) if (faces[k] > 0) perColor.get(pal.assignment[k]).add(new int[]{k, (int) faces[k]});
        for (int c = 0; c < nColors; c++) {
            List<int[]> list = perColor.get(c);
            list.sort((a, b) -> Integer.compare(b[1], a[1]));
            List<String> ids = new ArrayList<>();
            for (int[] e : list) {
                String id = m.kinds.get(e[0]).blockId;
                if (!ids.contains(id)) ids.add(id);
                if (ids.size() == 4) break;
            }
            r.blocksPerColor.add(ids);
        }
        progress.accept(0.3f);

        // 3. Pegs between floors
        pockets = new BitSet(m.cells.length);
        if (cuts.length > 0) planPegs(cuts, r);
        progress.accept(0.4f);

        // 4. Meshes
        int parts = cuts.length + 1;
        double offset = 0;
        for (int p = 0; p < parts; p++) {
            int y0 = p == 0 ? 0 : cuts[p - 1];
            int y1 = p == cuts.length ? m.sy : cuts[p];
            Part part = meshPart(p, y0, y1, nColors);
            part.name = partName(p, parts);
            part.offsetXmm = offset;
            offset += part.widthMm + 10.0;
            r.parts.add(part);
            for (MeshBuilder mb : part.meshes) if (mb != null) r.triangles += mb.triangleCount();
            progress.accept(0.4f + 0.5f * (p + 1) / parts);
        }

        // 5. Printability
        checkFloating(cuts, r);
        if (s < 1.5) {
            r.warnings.add(String.format(java.util.Locale.ROOT,
                    "1 block = %.2f mm: small details will be thin. A bigger size prints better.", s));
        }
        progress.accept(1f);
        return r;
    }

    // ------------------------------------------------------------------
    // Floors
    // ------------------------------------------------------------------

    /**
     * Finds floor slabs: a layer much fuller than the one under it (a ceiling over walls).
     * Each layer is compared with the outline of the building around that height only,
     * so the garden or terrain included in the selection does not hide the floors.
     */
    private int[] autoCuts() {
        int columns = m.sx * m.sz;
        boolean[][] occupied = new boolean[m.sy][columns];
        int[] layerCount = new int[m.sy];
        for (int y = 0; y < m.sy; y++)
            for (int z = 0; z < m.sz; z++)
                for (int x = 0; x < m.sx; x++)
                    if (m.get(x, y, z) >= 0) {
                        occupied[y][z * m.sx + x] = true;
                        layerCount[y]++;
                    }

        double[] cov = new double[m.sy];
        for (int y = 0; y < m.sy; y++) {
            int footprint = 0;
            for (int col = 0; col < columns; col++) {
                for (int yy = Math.max(1, y - 2); yy <= Math.min(m.sy - 1, y + 2); yy++) {
                    if (occupied[yy][col]) { footprint++; break; }
                }
            }
            cov[y] = footprint == 0 ? 0 : Math.min(1.0, (double) layerCount[y] / footprint);
        }

        List<Integer> cuts = new ArrayList<>();
        int last = 0;
        // y <= sy - 1: a flat roof can become a 1-layer lid
        for (int y = 2; y <= m.sy - 1 && cuts.size() < 4; y++) {
            boolean slab = cov[y] >= 0.75 && cov[y - 1] <= cov[y] - 0.2;
            if (slab && y - last >= 3) {
                cuts.add(y);
                last = y;
            }
        }
        return cuts.stream().mapToInt(Integer::intValue).toArray();
    }

    private int[] sanitizeCuts(int[] raw) {
        return Arrays.stream(raw).filter(c -> c > 0 && c < m.sy).distinct().sorted().toArray();
    }

    private static String partName(int p, int parts) {
        if (parts == 1) return "Model";
        if (p == 0) return "Level 1 (bottom)";
        if (p == parts - 1) return "Level " + (p + 1) + " (top)";
        return "Level " + (p + 1);
    }

    private void planPegs(int[] cuts, Result r) {
        double clr = st.preset.pegClearanceMm;
        pegW = Math.min(0.5 * s, 0.7 * s - 2 * clr);
        if (pegW < 1.0) {
            r.warnings.add(String.format(java.util.Locale.ROOT,
                    "1 block = %.2f mm is too small for pegs: floors will just sit on each other. Use at least 3 mm per block.", s));
            return;
        }
        pocketW = pegW + 2 * clr;
        pocketDepth = 0.55 * s;
        pegHeight = pocketDepth - 0.25;
        pegSink = 0.25 * s;

        for (int c : cuts) {
            List<int[]> cand = new ArrayList<>();
            for (int z = 0; z < m.sz; z++)
                for (int x = 0; x < m.sx; x++)
                    if (m.isFull(x, c - 1, z) && m.isFull(x, c, z)) cand.add(new int[]{x, z});
            if (cand.isEmpty()) {
                r.warnings.add("No wall under the floor at height " + c + ": that floor has no pegs.");
                continue;
            }
            // farthest-point sampling, starting from the corner closest to (0, 0): pegs end up spread out
            List<int[]> chosen = new ArrayList<>();
            int[] first = cand.get(0);
            for (int[] p : cand) if (p[0] + p[1] < first[0] + first[1]) first = p;
            chosen.add(first);
            while (chosen.size() < Math.min(st.preset.pegsPerCut, cand.size())) {
                int[] best = null;
                double bestD = -1;
                for (int[] p : cand) {
                    double d = Double.MAX_VALUE;
                    for (int[] q : chosen) d = Math.min(d, Math.hypot(p[0] - q[0], p[1] - q[1]));
                    if (d > bestD) { bestD = d; best = p; }
                }
                if (bestD < 2) break; // too close: not worth another peg
                chosen.add(best);
            }
            for (int[] p : chosen) {
                pegs.add(new int[]{p[0], c, p[1]});
                pockets.set(m.index(p[0], c, p[1]));
            }
            r.pegCount += chosen.size();
        }
    }

    // ------------------------------------------------------------------
    // Meshing
    // ------------------------------------------------------------------

    private boolean solidNeighbour(int x, int y, int z, int fromY) {
        if (!m.inside(x, y, z)) return false;
        if (partOfY != null && partOfY[y] != partOfY[fromY]) return false;
        return m.isFull(x, y, z);
    }

    private Part meshPart(int p, int y0, int y1, int nColors) {
        Part part = new Part();
        part.y0 = y0;
        part.y1 = y1;
        part.meshes = new MeshBuilder[nColors];
        double lift = (p == 0) ? st.preset.basePlateMm : 0.0;
        double minFeature = st.preset.minFeatureMm / s; // in blocks

        for (int y = y0; y < y1; y++)
            for (int z = 0; z < m.sz; z++)
                for (int x = 0; x < m.sx; x++) {
                    int i = m.index(x, y, z);
                    int k = m.cells[i];
                    if (k < 0) continue;
                    int cl = cellCluster[i];
                    MeshBuilder mb = mesh(part, cl);
                    VoxelModel.Kind kind = m.kinds.get(k);

                    if (kind.full) {
                        for (int f = 0; f < 6; f++) {
                            int nx = x + DIRS[f][0], ny = y + DIRS[f][1], nz = z + DIRS[f][2];
                            boolean hidden = solidNeighbour(nx, ny, nz, y) && cellCluster[m.index(nx, ny, nz)] == cl;
                            if (hidden) continue;
                            if (f == NY && pockets.get(i)) {
                                pocketFace(mb, x, y, z, y0, lift);
                            } else {
                                face(mb, f, x, y, z, x + 1, y + 1, z + 1, y0, lift, false);
                            }
                        }
                    } else {
                        double[] b = kind.boxes;
                        for (int j = 0; j + 5 < b.length; j += 6) {
                            double[] e = thicken(b[j], b[j + 3], minFeature);
                            double[] f2 = thicken(b[j + 1], b[j + 4], minFeature);
                            double[] g = thicken(b[j + 2], b[j + 5], minFeature);
                            box(mb, x + e[0], y + f2[0], z + g[0], x + e[1], y + f2[1], z + g[1], y0, lift, false);
                        }
                    }
                }

        // pegs stick out of the top of this part, into the pockets of the part above
        for (int[] peg : pegs) {
            if (peg[1] != y1) continue;
            int x = peg[0], z = peg[2], y = peg[1] - 1;
            double half = pegW / 2.0 / s;
            double cx = x + 0.5, cz = z + 0.5;
            MeshBuilder mb = mesh(part, cellCluster[m.index(x, y, z)]);
            box(mb, cx - half, y1 - pegSink / s, cz - half, cx + half, y1 + pegHeight / s, cz + half, y0, lift, false);
        }

        // base plate under the bottom part
        if (lift > 0) {
            int minX = m.sx, maxX = -1, minZ = m.sz, maxZ = -1;
            int[] count = new int[nColors];
            for (int y = y0; y < y1; y++)
                for (int z = 0; z < m.sz; z++)
                    for (int x = 0; x < m.sx; x++) {
                        int i = m.index(x, y, z);
                        if (m.cells[i] < 0) continue;
                        minX = Math.min(minX, x); maxX = Math.max(maxX, x);
                        minZ = Math.min(minZ, z); maxZ = Math.max(maxZ, z);
                        if (y == y0) count[cellCluster[i]]++;
                    }
            int base = 0;
            for (int c = 1; c < nColors; c++) if (count[c] > count[base]) base = c;
            if (maxX >= 0) box(mesh(part, base), minX, y0 - lift / s, minZ, maxX + 1, y0, maxZ + 1, y0, lift, false);
        }

        part.widthMm = m.sx * s;
        part.depthMm = m.sz * s;
        part.heightMm = (y1 - y0) * s + lift + (pegs.isEmpty() ? 0 : pegHeight);
        return part;
    }

    private static MeshBuilder mesh(Part part, int cluster) {
        if (part.meshes[cluster] == null) part.meshes[cluster] = new MeshBuilder();
        return part.meshes[cluster];
    }

    /** Makes a box at least {@code min} blocks thick along one axis, keeping it centered. */
    private static double[] thicken(double a, double b, double min) {
        if (b - a >= min) return new double[]{a, b};
        double c = (a + b) / 2.0;
        return new double[]{c - min / 2.0, c + min / 2.0};
    }

    private void box(MeshBuilder mb, double x0, double y0, double z0, double x1, double y1, double z1,
                     int partY0, double lift, boolean reversed) {
        for (int f = 0; f < 6; f++) face(mb, f, x0, y0, z0, x1, y1, z1, partY0, lift, reversed);
    }

    /**
     * Emits one face of the box [x0,x1]x[y0,y1]x[z0,z1] (Minecraft block units), counter-clockwise
     * seen from outside (or from inside when reversed, for cavities).
     */
    private void face(MeshBuilder mb, int f, double x0, double y0, double z0, double x1, double y1, double z1,
                      int partY0, double lift, boolean reversed) {
        double[][] q = switch (f) {
            case PX -> new double[][]{{x1, y0, z0}, {x1, y1, z0}, {x1, y1, z1}, {x1, y0, z1}};
            case NX -> new double[][]{{x0, y0, z0}, {x0, y0, z1}, {x0, y1, z1}, {x0, y1, z0}};
            case PY -> new double[][]{{x0, y1, z0}, {x0, y1, z1}, {x1, y1, z1}, {x1, y1, z0}};
            case NY -> new double[][]{{x0, y0, z0}, {x1, y0, z0}, {x1, y0, z1}, {x0, y0, z1}};
            case PZ -> new double[][]{{x0, y0, z1}, {x1, y0, z1}, {x1, y1, z1}, {x0, y1, z1}};
            default -> new double[][]{{x0, y0, z0}, {x0, y1, z0}, {x1, y1, z0}, {x1, y0, z0}};
        };
        if (reversed) {
            double[] t = q[1]; q[1] = q[3]; q[3] = t;
        }
        double[] a = mm(q[0], partY0, lift), b = mm(q[1], partY0, lift), c = mm(q[2], partY0, lift), d = mm(q[3], partY0, lift);
        mb.quad(a[0], a[1], a[2], b[0], b[1], b[2], c[0], c[1], c[2], d[0], d[1], d[2]);
    }

    /** Bottom face of a block with a square pocket in it, for the peg of the floor below. */
    private void pocketFace(MeshBuilder mb, int x, int y, int z, int partY0, double lift) {
        double h = pocketW / 2.0 / s;
        double a0 = x + 0.5 - h, a1 = x + 0.5 + h, c0 = z + 0.5 - h, c1 = z + 0.5 + h;
        double[][] outer = {{x, y, z}, {x + 1, y, z}, {x + 1, y, z + 1}, {x, y, z + 1}};
        double[][] inner = {{a0, y, c0}, {a1, y, c0}, {a1, y, c1}, {a0, y, c1}};
        for (int i = 0; i < 4; i++) {
            int j = (i + 1) % 4;
            double[] o0 = mm(outer[i], partY0, lift), o1 = mm(outer[j], partY0, lift);
            double[] i0 = mm(inner[i], partY0, lift), i1 = mm(inner[j], partY0, lift);
            mb.triangle(o0[0], o0[1], o0[2], o1[0], o1[1], o1[2], i1[0], i1[1], i1[2]);
            mb.triangle(o0[0], o0[1], o0[2], i1[0], i1[1], i1[2], i0[0], i0[1], i0[2]);
        }
        double top = y + pocketDepth / s;
        for (int f : new int[]{PX, NX, PZ, NZ, PY}) face(mb, f, a0, y, c0, a1, top, c1, partY0, lift, true);
    }

    /**
     * Minecraft block units to print millimeters. Minecraft is Y-up, printers are Z-up:
     * (x, y, z) -> (x, size_z - z, y). This is a rotation (no mirror), so the model is not flipped.
     */
    private double[] mm(double[] p, int partY0, double lift) {
        return new double[]{p[0] * s, (m.sz - p[2]) * s, (p[1] - partY0) * s + lift};
    }

    // ------------------------------------------------------------------
    // Printability
    // ------------------------------------------------------------------

    /** Groups of blocks that touch neither the bottom of their part nor the rest of the model. */
    private void checkFloating(int[] cuts, Result r) {
        BitSet seen = new BitSet(m.cells.length);
        int[] queue = new int[m.cells.length];
        for (int y = 0; y < m.sy; y++)
            for (int z = 0; z < m.sz; z++)
                for (int x = 0; x < m.sx; x++) {
                    int start = m.index(x, y, z);
                    if (m.cells[start] < 0 || seen.get(start)) continue;

                    int part = partOfY[y];
                    int bottom = part == 0 ? 0 : cuts[part - 1];
                    int head = 0, tail = 0;
                    queue[tail++] = start;
                    seen.set(start);
                    boolean grounded = false;
                    int lowX = x, lowY = y, lowZ = z;

                    while (head < tail) {
                        int i = queue[head++];
                        int cx = i % m.sx, cz = (i / m.sx) % m.sz, cy = i / (m.sx * m.sz);
                        if (cy == bottom) grounded = true;
                        if (cy < lowY) { lowX = cx; lowY = cy; lowZ = cz; }
                        for (int[] d : DIRS) {
                            int nx = cx + d[0], ny = cy + d[1], nz = cz + d[2];
                            if (!m.inside(nx, ny, nz) || partOfY[ny] != part) continue;
                            int n = m.index(nx, ny, nz);
                            if (m.cells[n] < 0 || seen.get(n)) continue;
                            seen.set(n);
                            queue[tail++] = n;
                        }
                    }
                    if (!grounded) {
                        r.floatingGroups++;
                        if (r.floating.size() < 5) {
                            r.floating.add((m.originX + lowX) + " " + (m.originY + lowY) + " " + (m.originZ + lowZ));
                        }
                    }
                }
    }
}
