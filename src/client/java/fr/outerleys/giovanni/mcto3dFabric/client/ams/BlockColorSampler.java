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

import net.minecraft.block.BlockState;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.texture.NativeImage;
import net.minecraft.registry.Registries;
import net.minecraft.resource.Resource;
import net.minecraft.util.Identifier;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.World;

import java.io.InputStream;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Finds the color a block really has on screen.
 *
 * The old exporter used the map color (a palette of about 60 colors meant for maps).
 * Here we average the block's actual texture (ignoring transparent pixels, in linear light)
 * and apply the biome tint (grass, leaves, vines...). Must be called on the client thread.
 */
public final class BlockColorSampler {

    /** Blocks whose particle texture is not the face people see (grass shows dirt as particle). */
    private static final Set<String> TOP_TEXTURE_BLOCKS = Set.of(
            "grass_block", "mycelium", "podzol", "dirt_path", "crimson_nylium", "warped_nylium",
            "farmland", "snow_block", "sandstone", "red_sandstone", "smooth_sandstone", "smooth_red_sandstone"
    );

    /** Average untinted color per texture id, or -1 if the texture could not be read. */
    private final Map<Identifier, Integer> textureCache = new HashMap<>();

    /** Untinted color per block state. */
    private final Map<BlockState, Integer> baseCache = new HashMap<>();
    /** Whether a block state is tinted by the biome (grass, leaves...). Unknown until first sampled. */
    private final Map<BlockState, Boolean> tintedCache = new HashMap<>();

    /** Returns 0xRRGGBB. */
    public int sample(BlockState state, World world, BlockPos pos) {
        Integer base = baseCache.get(state);
        if (base == null) {
            base = untintedColor(state, world, pos);
            baseCache.put(state, base);
        }

        Boolean tinted = tintedCache.get(state);
        if (tinted != null && !tinted) return base;

        int tint = -1;
        try {
            tint = MinecraftClient.getInstance().getBlockColors().getColor(state, world, pos, 0);
        } catch (Exception ignored) {
        }
        tintedCache.put(state, tint != -1);
        if (tint == -1) return base;

        // the game multiplies texture and tint in sRGB space
        return ColorMath.rgb(
                ColorMath.r(base) * ColorMath.r(tint) / 255,
                ColorMath.g(base) * ColorMath.g(tint) / 255,
                ColorMath.b(base) * ColorMath.b(tint) / 255);
    }

    private int untintedColor(BlockState state, World world, BlockPos pos) {
        int base = -1;
        Identifier blockId = Registries.BLOCK.getId(state.getBlock());

        if (TOP_TEXTURE_BLOCKS.contains(blockId.getPath())) {
            base = averageTexture(Identifier.of(blockId.getNamespace(), "block/" + blockId.getPath() + "_top"));
        }
        if (base == -1) {
            try {
                var model = MinecraftClient.getInstance().getBlockRenderManager().getModel(state);
                var sprite = model.particleSprite();
                if (sprite != null) base = averageTexture(sprite.getContents().getId());
            } catch (Exception ignored) {
                // some modded blocks have no model: fall back to the map color below
            }
        }
        if (base == -1) {
            base = state.getMapColor(world, pos).color;
        }
        return base & 0xFFFFFF;
    }

    /** Alpha-weighted average of a block texture in linear light (first animation frame only). */
    private int averageTexture(Identifier spriteId) {
        Integer cached = textureCache.get(spriteId);
        if (cached != null) return cached;

        int result = -1;
        Identifier file = Identifier.of(spriteId.getNamespace(), "textures/" + spriteId.getPath() + ".png");
        try {
            Optional<Resource> resource = MinecraftClient.getInstance().getResourceManager().getResource(file);
            if (resource.isPresent()) {
                try (InputStream in = resource.get().getInputStream(); NativeImage img = NativeImage.read(in)) {
                    int w = img.getWidth();
                    int h = Math.min(img.getHeight(), w); // animated textures stack frames vertically
                    double sr = 0, sg = 0, sb = 0, sa = 0;
                    for (int y = 0; y < h; y++) {
                        for (int x = 0; x < w; x++) {
                            int argb = img.getColorArgb(x, y);
                            int a = (argb >>> 24) & 0xFF;
                            if (a < 16) continue;
                            double wa = a / 255.0;
                            sr += ColorMath.toLinear(ColorMath.r(argb)) * wa;
                            sg += ColorMath.toLinear(ColorMath.g(argb)) * wa;
                            sb += ColorMath.toLinear(ColorMath.b(argb)) * wa;
                            sa += wa;
                        }
                    }
                    if (sa > 0) {
                        result = ColorMath.rgb(ColorMath.toSrgb8(sr / sa), ColorMath.toSrgb8(sg / sa), ColorMath.toSrgb8(sb / sa));
                    }
                }
            }
        } catch (Exception e) {
            System.err.println("[McTo3D] Could not read texture " + file + ": " + e);
        }
        textureCache.put(spriteId, result);
        return result;
    }
}
