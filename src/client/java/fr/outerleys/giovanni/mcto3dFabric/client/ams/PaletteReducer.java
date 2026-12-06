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
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Reduces the colors of a build to N filaments.
 *
 * Two modes:
 *  - auto: weighted k-means in OKLab. Deterministic (same build = same colors every time).
 *  - my filaments: picks the N spools from the player's list that best cover the build.
 *
 * The caller passes one weight per input color, normally the square root of the number of
 * visible faces: big surfaces matter more, but a small red door still gets a chance to keep its color.
 */
public final class PaletteReducer {

    public static final class Result {
        /** Final colors, 0xRRGGBB. */
        public final int[] palette;
        /** One name per palette color. */
        public final String[] names;
        /** For each input color, the index of its palette color. */
        public final int[] assignment;

        Result(int[] palette, String[] names, int[] assignment) {
            this.palette = palette;
            this.names = names;
            this.assignment = assignment;
        }
    }

    /**
     * Lightness counts less than hue when grouping colors. In plain OKLab a dark brown log is
     * "closer" to a dark red roof than to light brown planks; people see it as brown first.
     * Halving lightness keeps color families together (browns with browns, reds with reds).
     */
    static final float LIGHTNESS_WEIGHT = 0.5f;

    private PaletteReducer() {}

    private static float[] toSpace(int rgb) {
        float[] lab = ColorMath.toOklab(rgb);
        lab[0] *= LIGHTNESS_WEIGHT;
        return lab;
    }

    private static int fromSpace(float[] v) {
        return ColorMath.oklabToRgb(new float[]{v[0] / LIGHTNESS_WEIGHT, v[1], v[2]});
    }

    public static Result reduce(int[] colors, double[] weights, int k, List<FilamentLibrary.Filament> filaments) {
        int n = colors.length;
        if (n == 0) return new Result(new int[0], new String[0], new int[0]);
        k = Math.max(1, k);

        float[][] labs = new float[n][];
        for (int i = 0; i < n; i++) labs[i] = toSpace(colors[i]);

        double[] w = weights.clone();
        double total = 0;
        for (double v : w) total += v;
        if (total <= 0) java.util.Arrays.fill(w, 1.0);

        if (filaments != null && !filaments.isEmpty()) {
            return reduceToFilaments(labs, w, k, filaments);
        }
        return kMeans(colors, labs, w, k);
    }

    // ------------------------------------------------------------------
    // Auto mode: weighted k-means
    // ------------------------------------------------------------------

    private static Result kMeans(int[] colors, float[][] labs, double[] w, int k) {
        int n = labs.length;

        // Few distinct colors: keep them as they are
        Map<Integer, Integer> distinct = new HashMap<>();
        for (int c : colors) distinct.putIfAbsent(c, distinct.size());
        if (distinct.size() <= k) {
            int[] palette = new int[distinct.size()];
            distinct.forEach((c, idx) -> palette[idx] = c);
            int[] assign = new int[n];
            for (int i = 0; i < n; i++) assign[i] = distinct.get(colors[i]);
            return finish(palette, assign, null);
        }

        // Several starts, keep the one with the lowest weighted error.
        // Start 0 is "farthest heavy color" seeding, the others are k-means++ with fixed seeds,
        // so the same build always gives the same colors.
        float[][] bestCenters = null;
        int[] bestAssign = null;
        double bestErr = Double.MAX_VALUE;
        for (int start = 0; start < 12; start++) {
            float[][] centers = start == 0 ? seedFarthest(labs, w, k) : seedPlusPlus(labs, w, k, new java.util.Random(1000L + start));
            int[] assign = lloyd(labs, w, centers);
            double err = 0;
            for (int i = 0; i < n; i++) err += w[i] * ColorMath.dist2(labs[i], centers[assign[i]]);
            if (err < bestErr - 1e-12) {
                bestErr = err;
                bestCenters = centers;
                bestAssign = assign;
            }
        }
        float[][] centers = bestCenters;
        int[] assign = bestAssign;

        int[] palette = new int[k];
        for (int c = 0; c < k; c++) palette[c] = fromSpace(centers[c]);
        return finish(palette, assign, null);
    }

    // ------------------------------------------------------------------
    // "My filaments" mode: greedy best subset of the player's spools
    // ------------------------------------------------------------------

    private static Result reduceToFilaments(float[][] labs, double[] w, int k, List<FilamentLibrary.Filament> filaments) {
        int n = labs.length;
        List<Integer> spoolColors = new ArrayList<>();
        List<String> spoolNames = new ArrayList<>();
        for (FilamentLibrary.Filament f : filaments) {
            try {
                spoolColors.add(ColorMath.parseHex(f.hex));
                spoolNames.add(f.name == null || f.name.isBlank() ? f.hex : f.name);
            } catch (Exception e) {
                System.err.println("[McTo3D] Ignoring filament with bad color: " + f.hex);
            }
        }
        int m = spoolColors.size();
        if (m == 0) throw new IllegalStateException("No valid filament in " + FilamentLibrary.file());

        float[][] spoolLab = new float[m][];
        for (int j = 0; j < m; j++) spoolLab[j] = toSpace(spoolColors.get(j));

        double[] bestD = new double[n];
        java.util.Arrays.fill(bestD, Double.MAX_VALUE);
        List<Integer> chosen = new ArrayList<>();
        boolean[] used = new boolean[m];

        for (int step = 0; step < Math.min(k, m); step++) {
            int bestSpool = -1;
            double bestCost = Double.MAX_VALUE;
            for (int j = 0; j < m; j++) {
                if (used[j]) continue;
                double cost = 0;
                for (int i = 0; i < n; i++) {
                    cost += w[i] * Math.min(bestD[i], ColorMath.dist2(labs[i], spoolLab[j]));
                }
                if (cost < bestCost) { bestCost = cost; bestSpool = j; }
            }
            if (bestSpool < 0) break;
            used[bestSpool] = true;
            chosen.add(bestSpool);
            for (int i = 0; i < n; i++) bestD[i] = Math.min(bestD[i], ColorMath.dist2(labs[i], spoolLab[bestSpool]));
        }

        // Local search: swap a chosen spool for an unused one while it lowers the error
        boolean improved = true;
        double current = subsetCost(labs, w, spoolLab, chosen);
        while (improved) {
            improved = false;
            for (int slot = 0; slot < chosen.size(); slot++) {
                for (int j = 0; j < m; j++) {
                    if (chosen.contains(j)) continue;
                    int old = chosen.get(slot);
                    chosen.set(slot, j);
                    double cost = subsetCost(labs, w, spoolLab, chosen);
                    if (cost < current - 1e-12) {
                        current = cost;
                        improved = true;
                    } else {
                        chosen.set(slot, old);
                    }
                }
            }
        }

        float[][] centers = new float[chosen.size()][];
        int[] palette = new int[chosen.size()];
        String[] names = new String[chosen.size()];
        for (int c = 0; c < chosen.size(); c++) {
            centers[c] = spoolLab[chosen.get(c)];
            palette[c] = spoolColors.get(chosen.get(c));
            names[c] = spoolNames.get(chosen.get(c));
        }
        int[] assign = new int[n];
        for (int i = 0; i < n; i++) assign[i] = nearest(labs[i], centers);
        return finish(palette, assign, names);
    }

    private static double subsetCost(float[][] labs, double[] w, float[][] spoolLab, List<Integer> chosen) {
        double cost = 0;
        for (int i = 0; i < labs.length; i++) {
            double best = Double.MAX_VALUE;
            for (int j : chosen) best = Math.min(best, ColorMath.dist2(labs[i], spoolLab[j]));
            cost += w[i] * best;
        }
        return cost;
    }

    // ------------------------------------------------------------------

    /** Drops unused colors, sorts light to dark (stable order between exports) and names them. */
    private static Result finish(int[] palette, int[] assign, String[] givenNames) {
        int k = palette.length;
        boolean[] usedC = new boolean[k];
        for (int a : assign) usedC[a] = true;

        List<Integer> order = new ArrayList<>();
        for (int c = 0; c < k; c++) if (usedC[c]) order.add(c);
        order.sort((a, b) -> Float.compare(ColorMath.toOklab(palette[b])[0], ColorMath.toOklab(palette[a])[0]));

        int[] remap = new int[k];
        int[] newPalette = new int[order.size()];
        String[] names = new String[order.size()];
        Map<String, Integer> nameCount = new HashMap<>();
        for (int i = 0; i < order.size(); i++) {
            int c = order.get(i);
            remap[c] = i;
            newPalette[i] = palette[c];
            String base = givenNames != null ? givenNames[c] : ColorMath.name(palette[c]);
            int count = nameCount.merge(base, 1, Integer::sum);
            names[i] = count == 1 ? base : base + " " + count;
        }
        int[] newAssign = new int[assign.length];
        for (int i = 0; i < assign.length; i++) newAssign[i] = remap[assign[i]];
        return new Result(newPalette, names, newAssign);
    }

    private static float[][] seedFarthest(float[][] labs, double[] w, int k) {
        int n = labs.length;
        float[][] centers = new float[k][];
        double[] minD = new double[n];
        centers[0] = labs[argMax(w)].clone();
        for (int i = 0; i < n; i++) minD[i] = ColorMath.dist2(labs[i], centers[0]);
        for (int c = 1; c < k; c++) {
            int best = 0;
            double bestScore = -1;
            for (int i = 0; i < n; i++) {
                double score = w[i] * minD[i];
                if (score > bestScore) { bestScore = score; best = i; }
            }
            centers[c] = labs[best].clone();
            for (int i = 0; i < n; i++) minD[i] = Math.min(minD[i], ColorMath.dist2(labs[i], centers[c]));
        }
        return centers;
    }

    private static float[][] seedPlusPlus(float[][] labs, double[] w, int k, java.util.Random rnd) {
        int n = labs.length;
        float[][] centers = new float[k][];
        double[] minD = new double[n];
        centers[0] = labs[pick(w, null, rnd)].clone();
        for (int i = 0; i < n; i++) minD[i] = ColorMath.dist2(labs[i], centers[0]);
        for (int c = 1; c < k; c++) {
            centers[c] = labs[pick(w, minD, rnd)].clone();
            for (int i = 0; i < n; i++) minD[i] = Math.min(minD[i], ColorMath.dist2(labs[i], centers[c]));
        }
        return centers;
    }

    /** Random index with probability proportional to w[i] (times d[i] if given). */
    private static int pick(double[] w, double[] d, java.util.Random rnd) {
        double total = 0;
        for (int i = 0; i < w.length; i++) total += w[i] * (d == null ? 1 : d[i]);
        if (total <= 0) return rnd.nextInt(w.length);
        double r = rnd.nextDouble() * total;
        for (int i = 0; i < w.length; i++) {
            r -= w[i] * (d == null ? 1 : d[i]);
            if (r <= 0) return i;
        }
        return w.length - 1;
    }

    /** Lloyd iterations; updates centers in place and returns the assignment. */
    private static int[] lloyd(float[][] labs, double[] w, float[][] centers) {
        int n = labs.length, k = centers.length;
        int[] assign = new int[n];
        java.util.Arrays.fill(assign, -1);
        for (int iter = 0; iter < 60; iter++) {
            boolean changed = false;
            for (int i = 0; i < n; i++) {
                int best = nearest(labs[i], centers);
                if (best != assign[i]) { assign[i] = best; changed = true; }
            }
            if (!changed && iter > 0) break;

            double[][] sum = new double[k][3];
            double[] sw = new double[k];
            for (int i = 0; i < n; i++) {
                int c = assign[i];
                sum[c][0] += labs[i][0] * w[i];
                sum[c][1] += labs[i][1] * w[i];
                sum[c][2] += labs[i][2] * w[i];
                sw[c] += w[i];
            }
            for (int c = 0; c < k; c++) {
                if (sw[c] > 0) {
                    centers[c] = new float[]{(float) (sum[c][0] / sw[c]), (float) (sum[c][1] / sw[c]), (float) (sum[c][2] / sw[c])};
                } else {
                    // empty cluster: move it to the worst-represented heavy color
                    int worst = 0;
                    double worstScore = -1;
                    for (int i = 0; i < n; i++) {
                        double sc = w[i] * ColorMath.dist2(labs[i], centers[assign[i]]);
                        if (sc > worstScore) { worstScore = sc; worst = i; }
                    }
                    centers[c] = labs[worst].clone();
                    changed = true;
                }
            }
        }
        return assign;
    }

    private static int nearest(float[] lab, float[][] centers) {
        int best = 0;
        double bestD = Double.MAX_VALUE;
        for (int c = 0; c < centers.length; c++) {
            double d = ColorMath.dist2(lab, centers[c]);
            if (d < bestD) { bestD = d; best = c; }
        }
        return best;
    }

    private static int argMax(double[] v) {
        int best = 0;
        for (int i = 1; i < v.length; i++) if (v[i] > v[best]) best = i;
        return best;
    }
}
