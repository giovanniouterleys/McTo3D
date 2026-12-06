/*
 * McTo3D
 * Copyright (c) 2026 Giovanni Outerleys
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */

package fr.outerleys.giovanni.mcto3dFabric.client.gui.studio;

import fr.outerleys.giovanni.mcto3dFabric.client.ams.AmsPipeline;
import fr.outerleys.giovanni.mcto3dFabric.client.ams.MeshBuilder;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Draws the exact export (the triangles that go into the .3mf, in their final colors) into a
 * pixel buffer, on a background thread.
 *
 * Since Minecraft 1.21.6 a menu can no longer draw 3D directly, so the preview is rendered by a
 * small software rasterizer (z-buffer, flat shading) and shown as a texture. The game never waits
 * for it: if the player keeps rotating, intermediate frames are simply skipped.
 */
public final class PreviewRenderer {

    /** A finished image: ARGB pixels, row by row. */
    public static final class Frame {
        public final int width, height;
        public final int[] pixels;

        Frame(int width, int height, int[] pixels) {
            this.width = width;
            this.height = height;
            this.pixels = pixels;
        }
    }

    private record Job(int w, int h, float yaw, float pitch, float zoom, float explode) {}

    private static final ExecutorService WORKER = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "McTo3D preview");
        t.setDaemon(true);
        t.setPriority(Thread.MIN_PRIORITY + 1);
        return t;
    });

    // Scene, built once per export result
    private volatile float[] tri = new float[0]; // 9 floats per triangle (3 vertices, mm)
    private volatile int[] triColor = new int[0];
    private volatile int[] triPart = new int[0];
    private volatile float[] partBaseZ = new float[0];
    private volatile float partGap = 0;
    private volatile float cx, cy, cz, radius = 1;

    private final Object lock = new Object();
    private Job pending;
    private Job last;
    private boolean busy;
    private volatile Frame ready;

    public boolean hasScene() {
        return tri.length > 0;
    }

    public int triangleCount() {
        return tri.length / 9;
    }

    /** Loads the parts of an export. Parts are stacked at their real height (the house assembled). */
    public void setResult(AmsPipeline.Result r) {
        int count = 0;
        for (AmsPipeline.Part p : r.parts)
            for (MeshBuilder m : p.meshes) if (m != null) count += m.triangleCount();

        float[] t = new float[count * 9];
        int[] col = new int[count];
        int[] part = new int[count];
        float[] base = new float[r.parts.size()];
        float maxPartHeight = 0;

        int n = 0;
        for (int pi = 0; pi < r.parts.size(); pi++) {
            AmsPipeline.Part p = r.parts.get(pi);
            base[pi] = pi == 0 ? 0f : (float) (r.basePlateMm + p.y0 * r.mmPerBlock);
            maxPartHeight = Math.max(maxPartHeight, (float) p.heightMm);
            for (int c = 0; c < p.meshes.length; c++) {
                MeshBuilder m = p.meshes[c];
                if (m == null) continue;
                int rgb = r.palette[c];
                for (int k = 0; k < m.triangleCount(); k++) {
                    for (int v = 0; v < 3; v++) {
                        int idx = m.t(k, v);
                        t[n * 9 + v * 3] = m.vx(idx) / 1000f;
                        t[n * 9 + v * 3 + 1] = m.vy(idx) / 1000f;
                        t[n * 9 + v * 3 + 2] = m.vz(idx) / 1000f;
                    }
                    col[n] = rgb;
                    part[n] = pi;
                    n++;
                }
            }
        }

        float gap = r.parts.size() > 1 ? maxPartHeight * 0.45f : 0f;

        // Framing: computed with the parts fully separated, so the camera does not jump when exploding
        float minX = Float.MAX_VALUE, minY = Float.MAX_VALUE, minZ = Float.MAX_VALUE;
        float maxX = -Float.MAX_VALUE, maxY = -Float.MAX_VALUE, maxZ = -Float.MAX_VALUE;
        for (int i = 0; i < n; i++) {
            float zOff = base[part[i]] + gap * part[i];
            for (int v = 0; v < 3; v++) {
                float x = t[i * 9 + v * 3], y = t[i * 9 + v * 3 + 1], z = t[i * 9 + v * 3 + 2] + zOff;
                minX = Math.min(minX, x); maxX = Math.max(maxX, x);
                minY = Math.min(minY, y); maxY = Math.max(maxY, y);
                minZ = Math.min(minZ, z); maxZ = Math.max(maxZ, z);
            }
        }
        synchronized (lock) {
            this.tri = t;
            this.triColor = col;
            this.triPart = part;
            this.partBaseZ = base;
            this.partGap = gap;
            this.cx = (minX + maxX) / 2f;
            this.cy = (minY + maxY) / 2f;
            this.cz = (minZ + maxZ) / 2f;
            this.radius = Math.max(1f, (float) Math.sqrt(
                    (maxX - minX) * (maxX - minX) + (maxY - minY) * (maxY - minY) + (maxZ - minZ) * (maxZ - minZ)) / 2f);
            this.last = null; // force a new frame
        }
    }

    public void clear() {
        synchronized (lock) {
            tri = new float[0];
            triColor = new int[0];
            triPart = new int[0];
            last = null;
        }
        ready = null;
    }

    /**
     * Asks for a frame. Cheap to call every frame: nothing happens if the view did not change,
     * and only the latest request is kept while a frame is being drawn.
     */
    public void request(int w, int h, float yaw, float pitch, float zoom, float explode) {
        if (w <= 0 || h <= 0 || !hasScene()) return;
        Job job = new Job(w, h, yaw, pitch, zoom, explode);
        synchronized (lock) {
            if (job.equals(last) || job.equals(pending)) return;
            if (busy) {
                pending = job;
                return;
            }
            busy = true;
            last = job;
        }
        WORKER.execute(() -> runLoop(job));
    }

    /** Returns the newest finished frame once, or null. */
    public Frame poll() {
        Frame f = ready;
        ready = null;
        return f;
    }

    private void runLoop(Job first) {
        Job job = first;
        while (job != null) {
            try {
                ready = draw(job);
            } catch (Throwable t) {
                System.err.println("[McTo3D] Preview error: " + t);
            }
            synchronized (lock) {
                job = pending;
                pending = null;
                if (job == null) busy = false;
                else last = job;
            }
        }
    }

    // ------------------------------------------------------------------
    // Rasterizer
    // ------------------------------------------------------------------

    private Frame draw(Job j) {
        final int W = j.w, H = j.h;
        int[] px = new int[W * H];
        float[] depth = new float[W * H];
        java.util.Arrays.fill(depth, Float.MAX_VALUE);

        float[] t = tri;
        int[] col = triColor;
        int[] part = triPart;
        float[] base = partBaseZ;
        float gap = partGap * j.explode;
        float ccx = cx, ccy = cy, ccz = cz;

        double cyw = Math.cos(j.yaw), syw = Math.sin(j.yaw);
        double cp = Math.cos(j.pitch), sp = Math.sin(j.pitch);
        float scale = (float) (j.zoom * Math.min(W, H) / (radius * 2.15));
        float halfW = W / 2f, halfH = H / 2f;

        // light direction in view space (from the upper left, slightly towards the camera)
        float lx = -0.45f, ld = -0.55f, lu = 0.70f;
        float ll = (float) Math.sqrt(lx * lx + ld * ld + lu * lu);
        lx /= ll; ld /= ll; lu /= ll;

        float[] sx = new float[3], sy = new float[3], sd = new float[3];
        float[] vx = new float[3], vd = new float[3], vu = new float[3];

        int count = t.length / 9;
        for (int i = 0; i < count; i++) {
            float zOff = (part.length > i && base.length > part[i]) ? base[part[i]] + gap * part[i] : 0f;
            for (int v = 0; v < 3; v++) {
                float x = t[i * 9 + v * 3] - ccx;
                float y = t[i * 9 + v * 3 + 1] - ccy;
                float z = t[i * 9 + v * 3 + 2] + zOff - ccz;
                // turn around the vertical axis, then tilt the camera
                float x1 = (float) (x * cyw - y * syw);
                float y1 = (float) (x * syw + y * cyw);
                // tilt: with pitch > 0 the camera looks down at the model from above
                float d = (float) (y1 * cp - z * sp);    // distance from the camera
                float u = (float) (y1 * sp + z * cp);    // up on screen
                vx[v] = x1; vd[v] = d; vu[v] = u;
                sx[v] = halfW + x1 * scale;
                sy[v] = halfH - u * scale;
                sd[v] = d;
            }

            // face normal in view space; the camera looks towards +d
            float ax = vx[1] - vx[0], ad = vd[1] - vd[0], au = vu[1] - vu[0];
            float bx = vx[2] - vx[0], bd = vd[2] - vd[0], bu = vu[2] - vu[0];
            float nx = ad * bu - au * bd;
            float nd = au * bx - ax * bu;
            float nu = ax * bd - ad * bx;
            if (nd >= 0) continue; // facing away
            float nl = (float) Math.sqrt(nx * nx + nd * nd + nu * nu);
            if (nl == 0) continue;
            nx /= nl; nd /= nl; nu /= nl;

            float light = 0.42f + 0.58f * Math.max(0f, nx * lx + nd * ld + nu * lu);
            int rgb = col[i];
            int r = Math.min(255, (int) (((rgb >> 16) & 0xFF) * light));
            int g = Math.min(255, (int) (((rgb >> 8) & 0xFF) * light));
            int b = Math.min(255, (int) ((rgb & 0xFF) * light));
            int argb = 0xFF000000 | (r << 16) | (g << 8) | b;

            fillTriangle(px, depth, W, H, sx, sy, sd, argb);
        }

        // soft outline: darken pixels on depth discontinuities, so blocks and floors read better
        int[] out = px.clone();
        for (int y = 1; y < H - 1; y++) {
            for (int x = 1; x < W - 1; x++) {
                int i = y * W + x;
                if (px[i] == 0) continue;
                float d = depth[i];
                float m = Math.max(Math.max(Math.abs(d - depth[i - 1]), Math.abs(d - depth[i + 1])),
                        Math.max(Math.abs(d - depth[i - W]), Math.abs(d - depth[i + W])));
                if (m * scale > 3.0f) {
                    int c = px[i];
                    out[i] = 0xFF000000 | ((((c >> 16) & 0xFF) * 3 / 5) << 16) | ((((c >> 8) & 0xFF) * 3 / 5) << 8) | ((c & 0xFF) * 3 / 5);
                }
            }
        }
        return new Frame(W, H, out);
    }

    private static void fillTriangle(int[] px, float[] depth, int W, int H, float[] x, float[] y, float[] d, int argb) {
        int minX = Math.max(0, (int) Math.floor(Math.min(x[0], Math.min(x[1], x[2]))));
        int maxX = Math.min(W - 1, (int) Math.ceil(Math.max(x[0], Math.max(x[1], x[2]))));
        int minY = Math.max(0, (int) Math.floor(Math.min(y[0], Math.min(y[1], y[2]))));
        int maxY = Math.min(H - 1, (int) Math.ceil(Math.max(y[0], Math.max(y[1], y[2]))));
        if (minX > maxX || minY > maxY) return;

        float area = (x[1] - x[0]) * (y[2] - y[0]) - (x[2] - x[0]) * (y[1] - y[0]);
        if (Math.abs(area) < 1e-6f) return;
        float inv = 1f / area;

        for (int py = minY; py <= maxY; py++) {
            float fy = py + 0.5f;
            for (int pxl = minX; pxl <= maxX; pxl++) {
                float fx = pxl + 0.5f;
                float w0 = ((x[1] - fx) * (y[2] - fy) - (x[2] - fx) * (y[1] - fy)) * inv;
                float w1 = ((x[2] - fx) * (y[0] - fy) - (x[0] - fx) * (y[2] - fy)) * inv;
                float w2 = 1f - w0 - w1;
                if (w0 < -1e-4f || w1 < -1e-4f || w2 < -1e-4f) continue;
                float z = w0 * d[0] + w1 * d[1] + w2 * d[2];
                int idx = py * W + pxl;
                if (z < depth[idx]) {
                    depth[idx] = z;
                    px[idx] = argb;
                }
            }
        }
    }
}
