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

import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientLifecycleEvents;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.block.BlockState;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.network.ClientPlayerEntity;
import net.minecraft.text.Text;
import net.minecraft.util.math.BlockPos;

import java.io.File;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

/**
 * Imports (file or AI) without freezing the game: the heavy voxelization runs in the background,
 * only the final hologram is set on the game thread.
 */
public final class ImportService {

    /** NVIDIA's Trellis API refuses prompts longer than this. */
    public static final int MAX_PROMPT = 77;

    private static volatile boolean busy = false;

    private ImportService() {}

    /** Call once from onInitializeClient(): measures the block palette when the game has loaded its textures. */
    public static void register() {
        ClientLifecycleEvents.CLIENT_STARTED.register(client -> BlockColorMap.rebuild());
    }

    public static boolean isBusy() {
        return busy;
    }

    /** /import3d <file> <size>: size = largest side of the model, in blocks. */
    public static void importFile(ClientPlayerEntity player, File file, float size) {
        if (!file.exists()) {
            player.sendMessage(Text.literal("§cFile not found: imports/" + file.getName()), false);
            return;
        }
        if (busy) {
            player.sendMessage(Text.literal("§cAn import is already running, please wait."), false);
            return;
        }
        BlockColorMap.ensureBuilt(); // game thread: reads the block textures once
        busy = true;
        player.sendMessage(Text.literal("§eVoxelizing " + file.getName() + " (" + Math.round(size) + " blocks)..."), false);

        CompletableFuture.supplyAsync(() -> Voxelizer.loadAndVoxelize(file, size))
                .whenComplete((voxels, error) -> MinecraftClient.getInstance().execute(() -> {
                    busy = false;
                    apply(player, voxels, error);
                }));
    }

    /** /import3d ai <size> <prompt> */
    public static void importAi(ClientPlayerEntity player, String rawPrompt, float size) {
        String prompt = rawPrompt.trim().replaceAll("\\s+", " ");
        if (prompt.isEmpty()) {
            player.sendMessage(Text.literal("§cDescribe what to generate."), false);
            return;
        }
        if (prompt.length() > MAX_PROMPT) {
            prompt = prompt.substring(0, MAX_PROMPT).trim();
            player.sendMessage(Text.literal("§eNVIDIA accepts " + MAX_PROMPT + " characters at most, the prompt was shortened to: §f" + prompt), false);
        }
        if (busy) {
            player.sendMessage(Text.literal("§cAn import is already running, please wait."), false);
            return;
        }
        BlockColorMap.ensureBuilt();
        busy = true;
        final String finalPrompt = prompt;
        player.sendMessage(Text.literal("§dGenerating AI model: " + finalPrompt + "... (about 30 to 60 s)"), false);

        TrellisClient.generate3DModel(finalPrompt)
                .thenApply(base64 -> {
                    if (base64 == null || base64.trim().length() < 50) {
                        throw new IllegalArgumentException("The API returned no model. The prompt was probably blocked by the safety filter.");
                    }
                    File dir = new File(FabricLoader.getInstance().getGameDir().toFile(), "imports");
                    dir.mkdirs();
                    String safe = finalPrompt.replaceAll("[^a-zA-Z0-9]", "_");
                    if (safe.length() > 24) safe = safe.substring(0, 24);
                    File obj = new File(dir, "ai_" + safe + ".obj");
                    try {
                        GlbConverter.convertGlbToObj(base64, obj);
                    } catch (Exception e) {
                        throw new RuntimeException(e.getMessage() != null ? e.getMessage() : "could not read the 3D file", e);
                    }
                    MinecraftClient.getInstance().execute(() ->
                            player.sendMessage(Text.literal("§aModel received (saved as imports/" + obj.getName() + "). Voxelizing..."), false));
                    return Voxelizer.loadAndVoxelize(obj, size);
                })
                .whenComplete((voxels, error) -> MinecraftClient.getInstance().execute(() -> {
                    busy = false;
                    apply(player, voxels, error);
                }));
    }

    private static void apply(ClientPlayerEntity player, Map<BlockPos, BlockState> voxels, Throwable error) {
        if (error != null) {
            Throwable cause = error.getCause() != null ? error.getCause() : error;
            if (cause.getCause() != null && cause instanceof RuntimeException && cause.getMessage() == null) cause = cause.getCause();
            String msg = cause.getMessage() != null ? cause.getMessage() : cause.getClass().getSimpleName();
            player.sendMessage(Text.literal("§cImport failed: " + msg), false);
            if (msg.contains("401") || msg.contains("403")) {
                player.sendMessage(Text.literal("§7Check your API key: Studio (key M) > Settings, or /mcto3d apikey <key>"), false);
            }
            CommandLogger.log(player.getName().getString(), "import error: " + msg);
            return;
        }
        if (voxels == null || voxels.isEmpty()) {
            player.sendMessage(Text.literal("§cNo blocks generated: " + Voxelizer.lastReport), false);
            return;
        }
        ImportManager.currentVoxels = voxels;
        ImportManager.isActive = true;
        ImportManager.rotationSteps = 0;
        ImportManager.distance = 5.0;
        player.sendMessage(Text.literal("§aModel ready: §f" + Voxelizer.lastReport), false);
        player.sendMessage(Text.literal("§7Arrows: rotate/move. Enter or /place3d to place, /print3d to build block by block."), false);
    }
}
