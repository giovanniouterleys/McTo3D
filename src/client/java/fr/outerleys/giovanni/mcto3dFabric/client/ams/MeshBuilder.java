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

import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;

/**
 * A triangle mesh whose vertices are welded on a 1 micrometer grid.
 *
 * Neighbouring faces share the exact same vertices, so the result is watertight
 * (the old STL exporter wrote 12 separate triangles per block, overlapping and full of holes
 * from the slicer's point of view).
 */
public final class MeshBuilder {

    /** Vertex coordinates in micrometers, 3 ints per vertex. */
    private int[] verts = new int[3 * 1024];
    private int vertCount = 0;
    /** Triangles, 3 vertex indices each, counter-clockwise seen from outside. */
    private int[] tris = new int[3 * 2048];
    private int triCount = 0;

    private final Map<Long, Integer> index = new HashMap<>();

    public int vertexCount() { return vertCount; }
    public int triangleCount() { return triCount; }
    public boolean isEmpty() { return triCount == 0; }

    /** x, y, z of vertex i in micrometers. */
    public int vx(int i) { return verts[i * 3]; }
    public int vy(int i) { return verts[i * 3 + 1]; }
    public int vz(int i) { return verts[i * 3 + 2]; }

    public int t(int tri, int corner) { return tris[tri * 3 + corner]; }

    /** Adds a quad (4 points in mm, counter-clockwise seen from outside) as 2 triangles. */
    public void quad(double x0, double y0, double z0, double x1, double y1, double z1,
                     double x2, double y2, double z2, double x3, double y3, double z3) {
        int a = vertex(x0, y0, z0), b = vertex(x1, y1, z1), c = vertex(x2, y2, z2), d = vertex(x3, y3, z3);
        tri(a, b, c);
        tri(a, c, d);
    }

    /** Adds a triangle (3 points in mm, counter-clockwise seen from outside). */
    public void triangle(double x0, double y0, double z0, double x1, double y1, double z1,
                         double x2, double y2, double z2) {
        tri(vertex(x0, y0, z0), vertex(x1, y1, z1), vertex(x2, y2, z2));
    }

    private void tri(int a, int b, int c) {
        if (a == b || b == c || a == c) return; // degenerate after welding
        if (triCount * 3 + 3 > tris.length) tris = Arrays.copyOf(tris, tris.length * 2);
        tris[triCount * 3] = a;
        tris[triCount * 3 + 1] = b;
        tris[triCount * 3 + 2] = c;
        triCount++;
    }

    private int vertex(double xMm, double yMm, double zMm) {
        int x = (int) Math.round(xMm * 1000.0);
        int y = (int) Math.round(yMm * 1000.0);
        int z = (int) Math.round(zMm * 1000.0);
        if (x < 0 || y < 0 || z < 0 || x >= (1 << 21) || y >= (1 << 21) || z >= (1 << 21)) {
            throw new IllegalStateException("Model too large to export (max 2 m per side).");
        }
        long key = ((long) x << 42) | ((long) y << 21) | z;
        Integer existing = index.get(key);
        if (existing != null) return existing;

        if (vertCount * 3 + 3 > verts.length) verts = Arrays.copyOf(verts, verts.length * 2);
        verts[vertCount * 3] = x;
        verts[vertCount * 3 + 1] = y;
        verts[vertCount * 3 + 2] = z;
        index.put(key, vertCount);
        return vertCount++;
    }

    /** Writes micrometers as millimeters with 3 decimals, without String.format (much faster, locale-proof). */
    public static void appendMm(StringBuilder sb, int micrometers) {
        if (micrometers < 0) { sb.append('-'); micrometers = -micrometers; }
        sb.append(micrometers / 1000);
        int frac = micrometers % 1000;
        if (frac != 0) {
            sb.append('.');
            if (frac < 100) sb.append('0');
            if (frac < 10) sb.append('0');
            // drop trailing zeros
            while (frac % 10 == 0) frac /= 10;
            sb.append(frac);
        }
    }
}
