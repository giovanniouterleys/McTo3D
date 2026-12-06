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

import com.mojang.brigadier.arguments.FloatArgumentType;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.context.CommandContext;
import fr.outerleys.giovanni.mcto3dFabric.Mcto3dFabric;
import fr.outerleys.giovanni.mcto3dFabric.client.gui.ExportOverlay;
import fr.outerleys.giovanni.mcto3dFabric.client.utils.CommandLogger;
import fr.outerleys.giovanni.mcto3dFabric.selection.Cuboid;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandManager;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback;
import net.fabricmc.fabric.api.client.command.v2.FabricClientCommandSource;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.network.ClientPlayerEntity;
import net.minecraft.text.MutableText;
import net.minecraft.text.Text;
import net.minecraft.text.TextColor;
import net.minecraft.util.Formatting;

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CompletableFuture;

/**
 * /export3mf - colored export ready for an AMS (or any multi-color printer).
 *
 *   /export3mf <name>                                   preset ams4
 *   /export3mf <name> <preset>                          ams4, ams8, ams16, figurine, dollhouse, mono
 *   /export3mf <name> <preset> <colors>                 1 to 16 filaments
 *   /export3mf <name> <preset> <colors> <size_mm>       largest side in mm (0 = use /setscale)
 *   /export3mf <name> <preset> <colors> <size_mm> <cuts>   floor heights, e.g. 5,10 (or auto / none)
 *   /export3mf presets
 *   /export3mf filaments [on|off]
 */
public final class AmsCommand {

    private static volatile boolean running = false;

    private AmsCommand() {}

    /** Call once from onInitializeClient(). */
    public static void register() {
        ClientCommandRegistrationCallback.EVENT.register((dispatcher, registryAccess) ->
                dispatcher.register(ClientCommandManager.literal("export3mf")
                        .then(ClientCommandManager.literal("presets").executes(AmsCommand::listPresets))
                        .then(ClientCommandManager.literal("filaments")
                                .executes(c -> filaments(c, null))
                                .then(ClientCommandManager.literal("on").executes(c -> filaments(c, true)))
                                .then(ClientCommandManager.literal("off").executes(c -> filaments(c, false))))
                        .then(ClientCommandManager.argument("name", StringArgumentType.word())
                                .executes(c -> export(c, false, false, false, false))
                                .then(ClientCommandManager.argument("preset", StringArgumentType.word())
                                        .suggests((c, builder) -> {
                                            for (AmsPreset p : AmsPreset.values()) builder.suggest(p.id);
                                            return builder.buildFuture();
                                        })
                                        .executes(c -> export(c, true, false, false, false))
                                        .then(ClientCommandManager.argument("colors", IntegerArgumentType.integer(1, 16))
                                                .executes(c -> export(c, true, true, false, false))
                                                .then(ClientCommandManager.argument("size_mm", FloatArgumentType.floatArg(0f, 2000f))
                                                        .executes(c -> export(c, true, true, true, false))
                                                        .then(ClientCommandManager.argument("cuts", StringArgumentType.greedyString())
                                                                .suggests((c, builder) -> {
                                                                    builder.suggest("auto");
                                                                    builder.suggest("none");
                                                                    return builder.buildFuture();
                                                                })
                                                                .executes(c -> export(c, true, true, true, true)))))))));
    }

    // ------------------------------------------------------------------

    private static int listPresets(CommandContext<FabricClientCommandSource> c) {
        c.getSource().sendFeedback(Text.literal("§6McTo3D presets:"));
        for (AmsPreset p : AmsPreset.values()) {
            c.getSource().sendFeedback(Text.literal("§e" + p.id + " §7- " + p.description));
        }
        c.getSource().sendFeedback(Text.literal("§7Example: /export3mf my_house dollhouse 4 160"));
        return 1;
    }

    private static int filaments(CommandContext<FabricClientCommandSource> c, Boolean enable) {
        FilamentLibrary.Data data = FilamentLibrary.load();
        if (enable != null) {
            data.useMyFilaments = enable;
            FilamentLibrary.save(data);
        }
        if (data.useMyFilaments) {
            c.getSource().sendFeedback(Text.literal("§aUsing your filaments: the export picks the best spools from your list."));
        } else {
            c.getSource().sendFeedback(Text.literal("§eAutomatic colors. §7Type /export3mf filaments on to use your own spools."));
        }
        MutableText line = Text.literal("§7Your list (" + data.filaments.size() + "): ");
        for (FilamentLibrary.Filament f : data.filaments) {
            try {
                int rgb = ColorMath.parseHex(f.hex);
                line.append(Text.literal("■").styled(style -> style.withColor(TextColor.fromRgb(rgb))));
            } catch (Exception ignored) {
            }
        }
        c.getSource().sendFeedback(line);
        c.getSource().sendFeedback(Text.literal("§7Edit: config/" + FilamentLibrary.file().getFileName()));
        return 1;
    }

    private static int export(CommandContext<FabricClientCommandSource> c,
                              boolean hasPreset, boolean hasColors, boolean hasSize, boolean hasCuts) {
        ClientPlayerEntity player = c.getSource().getPlayer();
        String name = StringArgumentType.getString(c, "name");

        if (running) {
            c.getSource().sendError(Text.literal("§cAn export is already running, please wait."));
            return 0;
        }
        if (!Mcto3dFabric.MANAGER.hasSelection(player.getUuid())) {
            c.getSource().sendError(Text.literal("§cNo selection! Use the Golden Hoe or /pos1 /pos2."));
            return 0;
        }

        AmsPreset preset = AmsPreset.AMS4;
        if (hasPreset) {
            preset = AmsPreset.byId(StringArgumentType.getString(c, "preset"));
            if (preset == null) {
                c.getSource().sendError(Text.literal("§cUnknown preset. Type /export3mf presets"));
                return 0;
            }
        }
        int colors = hasColors ? IntegerArgumentType.getInteger(c, "colors") : preset.colors;
        Float sizeMm = hasSize ? FloatArgumentType.getFloat(c, "size_mm") : null;

        int[] cuts = null;
        if (hasCuts) {
            String raw = StringArgumentType.getString(c, "cuts").trim().toLowerCase(Locale.ROOT);
            if (raw.equals("none") || raw.equals("0")) {
                cuts = new int[0];
            } else if (!raw.equals("auto")) {
                try {
                    String[] tokens = raw.split("[,; ]+");
                    cuts = new int[tokens.length];
                    for (int i = 0; i < tokens.length; i++) cuts[i] = Integer.parseInt(tokens[i]);
                } catch (NumberFormatException e) {
                    c.getSource().sendError(Text.literal("§cCuts must look like 5,10 (block heights from the bottom), auto or none."));
                    return 0;
                }
            }
        }

        CommandLogger.log(player.getName().getString(), "/export3mf " + name + " " + preset.id + " " + colors
                + (sizeMm != null ? " " + sizeMm : "") + (hasCuts ? " " + StringArgumentType.getString(c, "cuts") : ""));

        // 1. Read the world NOW, on the game thread
        Cuboid selection = Mcto3dFabric.MANAGER.getSelection(player.getUuid());
        VoxelModel model;
        try {
            model = VoxelCapture.capture(player.getEntityWorld(), selection, preset, new BlockColorSampler());
        } catch (IllegalArgumentException e) {
            c.getSource().sendError(Text.literal("§c" + e.getMessage()));
            return 0;
        }
        if (model.blockCount() == 0) {
            c.getSource().sendError(Text.literal("§cNothing printable in the selection."));
            return 0;
        }

        int maxDim = Math.max(model.sx, Math.max(model.sy, model.sz));
        double mmPerBlock;
        if (sizeMm != null && sizeMm == 0f) mmPerBlock = Mcto3dFabric.MANAGER.getScale(player.getUuid());
        else mmPerBlock = (sizeMm != null ? sizeMm : preset.targetMaxMm) / maxDim;

        AmsPipeline.Settings settings = new AmsPipeline.Settings();
        settings.preset = preset;
        settings.colors = colors;
        settings.mmPerBlock = mmPerBlock;
        settings.cuts = cuts;
        FilamentLibrary.Data lib = FilamentLibrary.load();
        if (lib.useMyFilaments) settings.filaments = lib.filaments;

        c.getSource().sendFeedback(Text.literal(String.format(Locale.ROOT,
                "§e%s export: %d blocks, %d colors, 1 block = %.2f mm...", preset.id, model.blockCount(), colors, mmPerBlock)));

        // 2. Everything else in the background
        running = true;
        ExportOverlay.isVisible = true;
        ExportOverlay.progress = 0f;
        ExportOverlay.startTime = System.currentTimeMillis();
        MinecraftClient client = MinecraftClient.getInstance();

        CompletableFuture.runAsync(() -> {
            try {
                long start = System.currentTimeMillis();
                AmsPipeline.Result result = AmsPipeline.run(model, settings, p -> ExportOverlay.progress = p * 0.85f);

                File dir = new File(new File(FabricLoader.getInstance().getGameDir().toFile(), "exports"), name);
                dir.mkdirs();
                ThreeMfWriter.write(new File(dir, name + ".3mf"), name, result);
                ExportOverlay.progress = 0.93f;
                ThreeMfWriter.writeObj(new File(dir, name + "_colors.obj"), result);
                ThreeMfWriter.writeLegend(new File(dir, name + "_legend.txt"), name, result);
                long ms = System.currentTimeMillis() - start;

                client.execute(() -> {
                    ExportOverlay.isVisible = false;
                    running = false;
                    report(player, name, result, ms);
                });
            } catch (Throwable e) {
                e.printStackTrace();
                String msg = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
                client.execute(() -> {
                    ExportOverlay.isVisible = false;
                    running = false;
                    player.sendMessage(Text.literal("§cExport failed: " + msg), false);
                });
            }
        });
        return 1;
    }

    private static void report(ClientPlayerEntity player, String name, AmsPipeline.Result r, long ms) {
        player.sendMessage(Text.literal("§aExport done in " + ms + " ms: §fexports/" + name + "/" + name + ".3mf"), false);

        for (int i = 0; i < r.palette.length; i++) {
            int rgb = r.palette[i];
            List<String> blocks = r.blocksPerColor.get(i);
            MutableText line = Text.literal(" " + (i + 1) + ". ").formatted(Formatting.GRAY)
                    .append(Text.literal("■■ ").styled(style -> style.withColor(TextColor.fromRgb(rgb))))
                    .append(Text.literal(r.names[i] + " " + ColorMath.hex(rgb)).formatted(Formatting.WHITE));
            if (!blocks.isEmpty()) {
                line.append(Text.literal("  " + String.join(", ", blocks)).formatted(Formatting.DARK_GRAY));
            }
            player.sendMessage(line, false);
        }

        List<String> sizes = new ArrayList<>();
        for (AmsPipeline.Part part : r.parts) {
            sizes.add(String.format(Locale.ROOT, "%s %.0fx%.0fx%.0f mm", part.name, part.widthMm, part.depthMm, part.heightMm));
        }
        player.sendMessage(Text.literal("§7" + String.join(" | ", sizes)), false);

        if (r.parts.size() > 1) {
            StringBuilder cuts = new StringBuilder();
            for (int cut : r.cuts) cuts.append(cuts.length() > 0 ? "," : "").append(cut);
            player.sendMessage(Text.literal("§b" + r.parts.size() + " floors, " + r.pegCount + " pegs. §7Cuts at "
                    + cuts + " (change with the last argument, e.g. 4,9)."), false);
        }
        for (String w : r.warnings) player.sendMessage(Text.literal("§6⚠ " + w), false);
        if (r.floatingGroups > 0) {
            player.sendMessage(Text.literal("§6⚠ " + r.floatingGroups + " floating group(s) of blocks will need supports, e.g. at "
                    + String.join(" / ", r.floating)), false);
        }
        player.sendMessage(Text.literal("§7Open the .3mf in Bambu Studio / OrcaSlicer / PrusaSlicer: each color is already a separate part."), false);
    }
}
