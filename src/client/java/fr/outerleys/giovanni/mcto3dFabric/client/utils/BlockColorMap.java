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
import net.minecraft.block.Block;
import net.minecraft.block.BlockState;
import net.minecraft.block.Blocks;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.texture.NativeImage;
import net.minecraft.registry.Registries;
import net.minecraft.resource.Resource;
import net.minecraft.util.Identifier;

import java.io.InputStream;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The blocks used to rebuild a colored 3D model in Minecraft, and the search for the closest one.
 *
 * What changed compared to v0.2:
 *  - Each block's color is measured from its real texture (average in linear light), so it matches
 *    what the player sees, resource packs included. The old table was typed by hand.
 *  - About 150 blocks instead of 90: all woods, stones, copper, nether and end blocks...
 *  - Colors are compared in OKLab (perceptual) instead of HSB, which mixed up dark colors.
 *  - Texture noise is measured too: between two blocks of similar color, the smoother one wins,
 *    so surfaces stay clean (concrete before cobblestone) without banning textured blocks.
 *  - Only safe blocks: no falling blocks (sand, gravel, concrete powder), nothing that melts,
 *    spreads, oxidizes (waxed copper only), emits light or is see-through.
 */
public final class BlockColorMap {

    /** A palette block with its measured color. */
    public static final class Entry {
        public final String id;
        public final BlockState state;
        /** Average color, 0xRRGGBB. */
        public final int rgb;
        public final float[] lab;
        /** How patterned the texture is (OKLab standard deviation). Concrete about 0.01, cobblestone about 0.1. */
        public final float noise;

        Entry(String id, BlockState state, int rgb, float noise) {
            this.id = id;
            this.state = state;
            this.rgb = rgb;
            this.lab = ColorMath.toOklab(rgb);
            this.noise = noise;
        }
    }

    /** Smoothness preference: how much a noisy texture costs, compared with a color error. */
    private static final float NOISE_WEIGHT = 0.40f;

    private record Candidate(String id, int fallbackRgb, float fallbackNoise) {}

    private static final List<Candidate> CANDIDATES = new ArrayList<>();
    private static volatile List<Entry> palette = null;
    private static volatile boolean measured = false;
    private static final Map<Integer, Entry> CACHE = new ConcurrentHashMap<>();

    static {
        String[] dyes = {"white", "orange", "magenta", "light_blue", "yellow", "lime", "pink", "gray",
                "light_gray", "cyan", "purple", "blue", "brown", "green", "red", "black"};
        int[] concrete = {0xCFD5D6, 0xE06100, 0xA9309F, 0x2389C6, 0xF0AF15, 0x5EA918, 0xD5658E, 0x36393D,
                0x7D7D73, 0x157788, 0x641F9C, 0x2C2E8F, 0x603B1F, 0x495B24, 0x8E2020, 0x080A0F};
        int[] wool = {0xE9ECEC, 0xF07613, 0xBD44B3, 0x3AAFD9, 0xF8C527, 0x70B919, 0xED8DAC, 0x3E4447,
                0x8E8E86, 0x158991, 0x792AAC, 0x35399D, 0x724728, 0x546D1B, 0xA02722, 0x141519};
        int[] terracotta = {0xD1B1A1, 0xA15325, 0x95586C, 0x716C89, 0xBA8523, 0x677535, 0xA14D4E, 0x392923,
                0x876B62, 0x575C5C, 0x764556, 0x4A3B5B, 0x4C3223, 0x4C532A, 0x8F3D2E, 0x251610};
        for (int i = 0; i < dyes.length; i++) {
            add(dyes[i] + "_concrete", concrete[i], 0.012f);
            add(dyes[i] + "_wool", wool[i], 0.025f);
            add(dyes[i] + "_terracotta", terracotta[i], 0.020f);
        }
        add("terracotta", 0x985E43, 0.02f);

        // Woods: planks, bark ("wood"), stripped bark
        add("oak_planks", 0xA2824E, 0.04f); add("spruce_planks", 0x725430, 0.04f);
        add("birch_planks", 0xC0AF79, 0.04f); add("jungle_planks", 0xA07350, 0.04f);
        add("acacia_planks", 0xA85A32, 0.04f); add("dark_oak_planks", 0x422B14, 0.04f);
        add("mangrove_planks", 0x753630, 0.04f); add("cherry_planks", 0xE2B2AC, 0.04f);
        add("pale_oak_planks", 0xE3D9D6, 0.03f); add("bamboo_planks", 0xC1AD50, 0.05f);
        add("crimson_planks", 0x653046, 0.04f); add("warped_planks", 0x2B6863, 0.04f);
        add("oak_wood", 0x6D5532, 0.06f); add("spruce_wood", 0x3A2510, 0.05f);
        add("birch_wood", 0xD8D7D2, 0.08f); add("jungle_wood", 0x554319, 0.06f);
        add("acacia_wood", 0x676056, 0.06f); add("dark_oak_wood", 0x3C2E1A, 0.05f);
        add("mangrove_wood", 0x534229, 0.06f); add("cherry_wood", 0x36212C, 0.05f);
        add("pale_oak_wood", 0x574D4B, 0.05f); add("crimson_hyphae", 0x5C191D, 0.07f);
        add("warped_hyphae", 0x3A3A4D, 0.07f);
        add("stripped_oak_wood", 0xB19056, 0.04f); add("stripped_spruce_wood", 0x735934, 0.04f);
        add("stripped_birch_wood", 0xC4B076, 0.04f); add("stripped_jungle_wood", 0xAB8454, 0.04f);
        add("stripped_acacia_wood", 0xAE5C3B, 0.04f); add("stripped_dark_oak_wood", 0x604C31, 0.04f);
        add("stripped_mangrove_wood", 0x77362F, 0.04f); add("stripped_cherry_wood", 0xD79194, 0.04f);
        add("stripped_pale_oak_wood", 0xF5EEEC, 0.03f); add("stripped_crimson_hyphae", 0x89395A, 0.04f);
        add("stripped_warped_hyphae", 0x399693, 0.04f);

        // Stones
        add("stone", 0x7D7D7D, 0.04f); add("smooth_stone", 0x9E9E9E, 0.02f);
        add("stone_bricks", 0x7A797A, 0.05f); add("cobblestone", 0x807F80, 0.10f);
        add("mossy_cobblestone", 0x6E765E, 0.11f); add("mossy_stone_bricks", 0x737969, 0.08f);
        add("andesite", 0x888888, 0.06f); add("polished_andesite", 0x848786, 0.04f);
        add("diorite", 0xBDBCBD, 0.10f); add("polished_diorite", 0xC1C1C3, 0.06f);
        add("granite", 0x956755, 0.07f); add("polished_granite", 0x9A6A59, 0.05f);
        add("cobbled_deepslate", 0x4D4D50, 0.06f); add("polished_deepslate", 0x484849, 0.03f);
        add("deepslate_bricks", 0x464647, 0.04f); add("deepslate_tiles", 0x363637, 0.05f);
        add("tuff", 0x6C6D66, 0.05f); add("polished_tuff", 0x616863, 0.03f);
        add("tuff_bricks", 0x62665F, 0.05f); add("calcite", 0xDFE0DC, 0.03f);
        add("dripstone_block", 0x866B5C, 0.05f); add("blackstone", 0x2A2429, 0.05f);
        add("polished_blackstone", 0x353038, 0.03f); add("polished_blackstone_bricks", 0x302A31, 0.04f);
        add("end_stone", 0xDBDE9E, 0.04f); add("end_stone_bricks", 0xDAE0A2, 0.04f);
        add("purpur_block", 0xA97DA9, 0.04f); add("prismarine", 0x639C97, 0.06f);
        add("prismarine_bricks", 0x63AB9E, 0.04f); add("dark_prismarine", 0x335B4B, 0.04f);
        add("smooth_sandstone", 0xDFD6AA, 0.02f); add("smooth_red_sandstone", 0xB5621F, 0.02f);
        add("quartz_block", 0xEBE5DE, 0.02f); add("smooth_quartz", 0xECE6DF, 0.015f);
        add("bricks", 0x966153, 0.06f); add("mud_bricks", 0x89674F, 0.04f);
        add("packed_mud", 0x8E6A4F, 0.04f); add("nether_bricks", 0x2C151A, 0.04f);
        add("red_nether_bricks", 0x450709, 0.04f); add("netherrack", 0x612626, 0.06f);
        add("soul_soil", 0x4B392E, 0.05f); add("obsidian", 0x0F0A18, 0.03f);
        add("coal_block", 0x100F0F, 0.02f); add("clay", 0xA0A6B3, 0.02f);
        add("coarse_dirt", 0x77553B, 0.07f); add("mud", 0x3C393C, 0.03f);
        add("moss_block", 0x596D2D, 0.04f); add("snow_block", 0xF9FEFE, 0.01f);
        add("packed_ice", 0x8DB4FA, 0.02f); add("blue_ice", 0x74A7FD, 0.02f);

        // Organic and nether colors that dyes do not cover
        add("nether_wart_block", 0x720202, 0.05f); add("warped_wart_block", 0x167779, 0.05f);
        add("brown_mushroom_block", 0x956F51, 0.03f); add("red_mushroom_block", 0xC82E2D, 0.05f);
        add("mushroom_stem", 0xCBC4B9, 0.03f); add("honeycomb_block", 0xE5941D, 0.04f);
        add("sponge", 0xC3C04A, 0.05f); add("amethyst_block", 0x8561BF, 0.06f);
        add("resin_block", 0xD96319, 0.03f); add("resin_bricks", 0xCE651E, 0.04f);

        // Metals and minerals
        add("iron_block", 0xDCDCDC, 0.03f); add("gold_block", 0xF6D03D, 0.04f);
        add("diamond_block", 0x62EDE4, 0.05f); add("emerald_block", 0x2ACB57, 0.05f);
        add("lapis_block", 0x1E438C, 0.05f); add("netherite_block", 0x423D3F, 0.02f);
        add("raw_iron_block", 0xA6876B, 0.05f); add("raw_copper_block", 0x9A694F, 0.05f);
        add("raw_gold_block", 0xDDA92E, 0.05f);
        add("waxed_copper_block", 0xC06B4F, 0.04f); add("waxed_exposed_copper", 0xA17D67, 0.04f);
        add("waxed_weathered_copper", 0x6C996E, 0.04f); add("waxed_oxidized_copper", 0x52A284, 0.04f);
    }

    private static void add(String id, int rgb, float noise) {
        CANDIDATES.add(new Candidate(id, rgb, noise));
    }

    private BlockColorMap() {}

    // ------------------------------------------------------------------
    // Building the palette
    // ------------------------------------------------------------------

    /**
     * Measures the palette from the textures. Call it on the game thread before a background import
     * (it is quick: about 150 small textures, read once).
     */
    public static void ensureBuilt() {
        if (palette != null && measured) return;
        MinecraftClient client = MinecraftClient.getInstance();
        if (client == null || !client.isOnThread()) {
            if (palette == null) palette = build(false);
            return;
        }
        palette = build(true);
        CACHE.clear();
        DITHER_CACHE.clear();
    }

    /** Forces a new measurement, e.g. after the player changed resource packs. */
    public static void rebuild() {
        measured = false;
        ensureBuilt();
    }

    public static List<Entry> palette() {
        if (palette == null) ensureBuilt();
        return palette;
    }

    public static boolean isMeasured() {
        return measured;
    }

    private static List<Entry> build(boolean readTextures) {
        Map<String, Block> byId = new HashMap<>();
        for (Block block : Registries.BLOCK) {
            Identifier id = Registries.BLOCK.getId(block);
            if ("minecraft".equals(id.getNamespace())) byId.put(id.getPath(), block);
        }

        List<Entry> out = new ArrayList<>();
        int measuredCount = 0;
        for (Candidate c : CANDIDATES) {
            Block block = byId.get(c.id());
            if (block == null || block == Blocks.AIR) continue; // not in this Minecraft version
            BlockState state = block.getDefaultState();
            int rgb = c.fallbackRgb();
            float noise = c.fallbackNoise();
            if (readTextures) {
                float[] stats = measure(state);
                if (stats != null) {
                    rgb = (int) stats[0];
                    noise = stats[1];
                    measuredCount++;
                }
            }
            out.add(new Entry(c.id(), state, rgb, noise));
        }
        if (readTextures) {
            measured = measuredCount > out.size() / 2;
            System.out.println("[McTo3D] Block palette: " + out.size() + " blocks, " + measuredCount + " measured from textures.");
        }
        return out;
    }

    /** {rgb, noise} of the block's texture, or null. */
    private static float[] measure(BlockState state) {
        try {
            var sprite = MinecraftClient.getInstance().getBlockRenderManager().getModel(state).particleSprite();
            if (sprite == null) return null;
            Identifier sid = sprite.getContents().getId();
            Identifier file = Identifier.of(sid.getNamespace(), "textures/" + sid.getPath() + ".png");
            Optional<Resource> res = MinecraftClient.getInstance().getResourceManager().getResource(file);
            if (res.isEmpty()) return null;

            try (InputStream in = res.get().getInputStream(); NativeImage img = NativeImage.read(in)) {
                int w = img.getWidth();
                int h = Math.min(img.getHeight(), w); // first frame of animated textures
                List<float[]> labs = new ArrayList<>(w * h);
                double sr = 0, sg = 0, sb = 0;
                int n = 0;
                for (int y = 0; y < h; y++) {
                    for (int x = 0; x < w; x++) {
                        int argb = img.getColorArgb(x, y);
                        if (((argb >>> 24) & 0xFF) < 128) continue;
                        float lr = ColorMath.toLinear(ColorMath.r(argb));
                        float lg = ColorMath.toLinear(ColorMath.g(argb));
                        float lb = ColorMath.toLinear(ColorMath.b(argb));
                        sr += lr; sg += lg; sb += lb;
                        labs.add(ColorMath.linearToOklab(lr, lg, lb));
                        n++;
                    }
                }
                if (n == 0) return null;
                int rgb = ColorMath.rgb(ColorMath.toSrgb8(sr / n), ColorMath.toSrgb8(sg / n), ColorMath.toSrgb8(sb / n));
                float[] mean = ColorMath.toOklab(rgb);
                double var = 0;
                for (float[] l : labs) var += ColorMath.dist2(l, mean);
                return new float[]{rgb, (float) Math.sqrt(var / n)};
            }
        } catch (Exception e) {
            return null;
        }
    }

    // ------------------------------------------------------------------
    // Searching
    // ------------------------------------------------------------------

    /** Compatibility with the old API. */
    public static BlockState getClosestBlock(int r, int g, int b) {
        return nearest(ColorMath.rgb(r, g, b)).state;
    }

    /** Closest palette block for a color 0xRRGGBB (cached). */
    public static Entry nearest(int rgb) {
        // 6 bits per channel: at most 2/255 of error, and a small cache
        int key = ((rgb >> 18) & 0x3F) << 12 | ((rgb >> 10) & 0x3F) << 6 | ((rgb >> 2) & 0x3F);
        Entry cached = CACHE.get(key);
        if (cached != null) return cached;
        Entry e = nearestLab(ColorMath.toOklab(rgb));
        CACHE.put(key, e);
        return e;
    }

    /** Closest palette block for an OKLab color (not cached). */
    public static Entry nearestLab(float[] lab) {
        Entry best = null;
        double bestScore = Double.MAX_VALUE;
        for (Entry e : palette()) {
            double score = distance(lab, e.lab) + NOISE_WEIGHT * e.noise;
            if (score < bestScore) {
                bestScore = score;
                best = e;
            }
        }
        return best;
    }

    /**
     * Color difference used to pick blocks: HyAB in OKLab (lightness difference + 1.5 x color difference).
     * Plain Euclidean distance works for close colors, but between blocks the gaps are large, and then
     * it happily swaps a hue for a better lightness (a mid blue became a purple-blue wool).
     * Giving more weight to the hue keeps "blue" blue and "gray" gray.
     */
    public static double distance(float[] p, float[] q) {
        double da = p[1] - q[1], db = p[2] - q[2];
        return Math.abs(p[0] - q[0]) + 1.5 * Math.sqrt(da * da + db * db);
    }

    /** Two blocks to alternate, and the share of the second one. */
    public static final class DitherPair {
        public final Entry a, b;
        public final float t;

        DitherPair(Entry a, Entry b, float t) {
            this.a = a;
            this.b = b;
            this.t = t;
        }
    }

    private static final DitherPair NO_DITHER = new DitherPair(null, null, 0f);
    private static final Map<Integer, DitherPair> DITHER_CACHE = new ConcurrentHashMap<>();

    /**
     * When no block has the right color (Minecraft has no mid blue, no orange-brown...), two blocks
     * mixed in a regular pattern look like the color in between, as in map art.
     * Returns null when a single block is already good enough: flat areas stay clean.
     */
    public static DitherPair ditherPair(float[] lab) {
        int rgb = ColorMath.oklabToRgb(lab);
        int key = ((rgb >> 18) & 0x3F) << 12 | ((rgb >> 10) & 0x3F) << 6 | ((rgb >> 2) & 0x3F);
        DitherPair cached = DITHER_CACHE.get(key);
        if (cached == null) {
            cached = computeDitherPair(lab);
            DITHER_CACHE.put(key, cached == null ? NO_DITHER : cached);
        }
        return cached == NO_DITHER ? null : cached;
    }

    private static DitherPair computeDitherPair(float[] lab) {
        Entry a = nearestLab(lab);
        double single = distance(lab, a.lab);
        if (single < 0.06) return null; // close enough: no pattern, flat areas stay clean

        Entry bestB = null;
        double bestErr = Double.MAX_VALUE;
        float bestT = 0f;
        for (Entry b : palette()) {
            if (b == a) continue;
            float[] d = {b.lab[0] - a.lab[0], b.lab[1] - a.lab[1], b.lab[2] - a.lab[2]};
            double len2 = d[0] * d[0] + d[1] * d[1] + d[2] * d[2];
            if (len2 < 1e-6 || len2 > 0.25 * 0.25) continue; // mixing very different colors looks noisy
            double t = ((lab[0] - a.lab[0]) * d[0] + (lab[1] - a.lab[1]) * d[1] + (lab[2] - a.lab[2]) * d[2]) / len2;
            if (t < 0.2 || t > 0.8) continue;
            float[] mix = {(float) (a.lab[0] + t * d[0]), (float) (a.lab[1] + t * d[1]), (float) (a.lab[2] + t * d[2])};
            double err = distance(lab, mix) + NOISE_WEIGHT * ((1 - t) * a.noise + t * b.noise);
            if (err < bestErr) {
                bestErr = err;
                bestB = b;
                bestT = (float) t;
            }
        }
        if (bestB == null) return null;
        double singleScore = single + NOISE_WEIGHT * a.noise;
        return bestErr < singleScore - 0.035 ? new DitherPair(a, bestB, bestT) : null;
    }

    /** The measured color of a palette block, or -1 if it is not in the palette. */
    public static int colorOf(BlockState state) {
        for (Entry e : palette()) if (e.state == state) return e.rgb;
        return -1;
    }
}
