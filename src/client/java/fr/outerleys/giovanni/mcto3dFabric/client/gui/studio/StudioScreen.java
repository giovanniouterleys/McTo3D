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

import fr.outerleys.giovanni.mcto3dFabric.Mcto3dFabric;
import fr.outerleys.giovanni.mcto3dFabric.client.ams.AmsPipeline;
import fr.outerleys.giovanni.mcto3dFabric.client.ams.AmsPreset;
import fr.outerleys.giovanni.mcto3dFabric.client.ams.BlockColorSampler;
import fr.outerleys.giovanni.mcto3dFabric.client.ams.ColorMath;
import fr.outerleys.giovanni.mcto3dFabric.client.ams.FilamentLibrary;
import fr.outerleys.giovanni.mcto3dFabric.client.ams.ThreeMfWriter;
import fr.outerleys.giovanni.mcto3dFabric.client.ams.VoxelCapture;
import fr.outerleys.giovanni.mcto3dFabric.client.ams.VoxelModel;
import fr.outerleys.giovanni.mcto3dFabric.client.event.KeyInputHandler;
import fr.outerleys.giovanni.mcto3dFabric.client.utils.CommandLogger;
import fr.outerleys.giovanni.mcto3dFabric.client.utils.ImportManager;
import fr.outerleys.giovanni.mcto3dFabric.client.utils.ImportService;
import fr.outerleys.giovanni.mcto3dFabric.client.utils.Voxelizer;
import fr.outerleys.giovanni.mcto3dFabric.client.utils.ModConfig;
import fr.outerleys.giovanni.mcto3dFabric.client.utils.PrinterManager;
import fr.outerleys.giovanni.mcto3dFabric.selection.Cuboid;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandManager;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keybinding.v1.KeyBindingHelper;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.gl.RenderPipelines;
import net.minecraft.client.gui.DrawContext;
import net.minecraft.client.gui.screen.Screen;
import net.minecraft.client.gui.tooltip.Tooltip;
import net.minecraft.client.gui.widget.ButtonWidget;
import net.minecraft.client.gui.widget.TextFieldWidget;
import net.minecraft.client.network.ClientPlayerEntity;
import net.minecraft.client.option.KeyBinding;
import net.minecraft.client.texture.NativeImage;
import net.minecraft.client.texture.NativeImageBackedTexture;
import net.minecraft.client.util.InputUtil;
import net.minecraft.text.OrderedText;
import net.minecraft.text.Text;
import net.minecraft.util.Identifier;
import net.minecraft.util.Util;
import net.minecraft.util.math.BlockPos;
import org.lwjgl.glfw.GLFW;

import java.io.File;
import java.net.URI;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

/**
 * McTo3D Studio: every tool of the mod in one menu (key M, or /mcto3d).
 *
 *  Export    - presets, colors, size, floors, and a live 3D preview of the exact .3mf
 *  Import    - .obj files from the imports folder, or AI generation
 *  Print     - place or "print" the hologram block by block
 *  Selection - set the zone without commands
 *  Settings  - API key, filaments, default scale, links
 */
public class StudioScreen extends Screen {

    public enum Tab { EXPORT, IMPORT, PRINT, SELECTION, SETTINGS }

    private static final Identifier LOGO = Identifier.of("mcto3d", "textures/gui/logo.png");
    private static final Identifier PREVIEW_ID = Identifier.of("mcto3d", "studio_preview");
    private static final String GITHUB_URL = "https://github.com/giovanniouterleys/McTo3D";

    private static final int PANEL = 0xEE111317;
    private static final int PANEL_LIGHT = 0xFF1B1E24;
    private static final int BORDER = 0xFF343A44;
    private static final int ACCENT = 0xFF5FBF4A;
    private static final int TEXT = 0xFFFFFFFF;
    private static final int TEXT_DIM = 0xFF98A2B0;

    public static KeyBinding openKey;

    private final StudioState s = StudioState.get();

    // layout
    private int px, py, pw, ph;
    private int contentY, colX, colW;
    private int infoX, infoY, infoW, infoH;
    private static final int ROW = 21;

    // preview
    private NativeImageBackedTexture previewTexture;
    private int texW, texH;
    private boolean dragging, wasMouseDown;
    private int lastMx, lastMy;
    private long lastNanos;

    // widgets updated every frame
    private final List<ButtonWidget> busySensitive = new ArrayList<>();
    private ButtonWidget autoRotateButton, explodeButton;
    private List<String> importFiles = new ArrayList<>();
    private TextFieldWidget apiKeyField;

    public StudioScreen() {
        super(tr("title", "McTo3D Studio"));
    }

    // ------------------------------------------------------------------
    // Registration: key M and /mcto3d
    // ------------------------------------------------------------------

    /** Call once from onInitializeClient(). */
    public static void register() {
        openKey = KeyBindingHelper.registerKeyBinding(new KeyBinding(
                "key.mcto3d.studio", InputUtil.Type.KEYSYM, GLFW.GLFW_KEY_M, KeyInputHandler.MCTO3D_CATEGORY));

        ClientTickEvents.END_CLIENT_TICK.register(client -> {
            while (openKey.wasPressed()) {
                if (client.currentScreen == null && client.player != null) client.setScreen(new StudioScreen());
            }
        });

        ClientCommandRegistrationCallback.EVENT.register((dispatcher, registryAccess) ->
                dispatcher.register(ClientCommandManager.literal("mcto3d")
                        .executes(c -> { openLater(); return 1; })
                        .then(ClientCommandManager.literal("gui").executes(c -> { openLater(); return 1; }))));
    }

    /** From a command: the chat closes right after, so open on the next tick. */
    public static void openLater() {
        MinecraftClient client = MinecraftClient.getInstance();
        client.send(() -> client.setScreen(new StudioScreen()));
    }

    static Text tr(String key, String fallback, Object... args) {
        return Text.translatableWithFallback("mcto3d.studio." + key, fallback, args);
    }

    @Override
    public boolean shouldPause() {
        return false; // block-by-block printing keeps going while the menu is open
    }

    // ------------------------------------------------------------------
    // Layout
    // ------------------------------------------------------------------

    @Override
    protected void init() {
        busySensitive.clear();
        autoRotateButton = null;
        explodeButton = null;
        apiKeyField = null;

        px = 6;
        py = 6;
        pw = width - 12;
        ph = height - 12;

        Tab[] tabs = Tab.values();
        int tabY = py + 32;
        int tabW = (pw - 12) / tabs.length;
        for (int i = 0; i < tabs.length; i++) {
            Tab t = tabs[i];
            ButtonWidget b = addDrawableChild(ButtonWidget.builder(tabName(t), btn -> {
                s.tab = t;
                clearAndInit();
            }).dimensions(px + 6 + i * tabW, tabY, tabW - 2, 18).build());
            b.active = s.tab != t;
        }

        contentY = tabY + 26;
        colX = px + 8;
        colW = Math.max(140, Math.min(200, (int) (pw * 0.42)));
        infoX = colX + colW + 10;
        infoY = contentY;
        infoW = px + pw - 8 - infoX;
        infoH = py + ph - 8 - infoY;

        switch (s.tab) {
            case EXPORT -> initExport();
            case IMPORT -> initImport();
            case PRINT -> initPrint();
            case SELECTION -> initSelection();
            case SETTINGS -> initSettings();
        }
    }

    private int row(int i) {
        return contentY + i * ROW;
    }

    private static Text tabName(Tab t) {
        return switch (t) {
            case EXPORT -> tr("tab.export", "Export");
            case IMPORT -> tr("tab.import", "Import");
            case PRINT -> tr("tab.print", "Print");
            case SELECTION -> tr("tab.selection", "Selection");
            case SETTINGS -> tr("tab.settings", "Settings");
        };
    }

    private ButtonWidget button(Text label, int x, int y, int w, ButtonWidget.PressAction action) {
        return addDrawableChild(ButtonWidget.builder(label, action).dimensions(x, y, w, 18).build());
    }

    // ------------------------------------------------------------------
    // Export tab
    // ------------------------------------------------------------------

    private void initExport() {
        TextFieldWidget name = new TextFieldWidget(textRenderer, colX, row(0), colW, 18, tr("export.name", "Name"));
        name.setMaxLength(48);
        name.setText(s.exportName);
        name.setPlaceholder(tr("export.name_hint", "File name"));
        name.setChangedListener(v -> s.exportName = v);
        addDrawableChild(name);

        ButtonWidget preset = addDrawableChild(ButtonWidget.builder(presetLabel(), b -> {
                    AmsPreset[] all = AmsPreset.values();
                    s.preset = all[(s.preset.ordinal() + 1) % all.length];
                    s.colors = s.preset.colors;
                    s.sizeMm = (int) s.preset.targetMaxMm;
                    clearAndInit();
                }).dimensions(colX, row(1), colW, 18)
                .tooltip(Tooltip.of(presetDescription(s.preset))).build());
        busySensitive.add(preset);

        addDrawableChild(new StudioSlider(colX, row(2), colW, 18, 1, 16, 1, s.colors,
                v -> tr("export.colors", "Colors: %s", (int) v), v -> s.colors = (int) v));

        addDrawableChild(new StudioSlider(colX, row(3), colW, 18, 0, 300, 5, s.sizeMm,
                v -> v < 1
                        ? tr("export.size_scale", "Size: /setscale (%s mm/block)", fmt(currentScale()))
                        : tr("export.size", "Size: %s mm (largest side)", (int) v),
                v -> s.sizeMm = (int) v));

        TextFieldWidget cuts = new TextFieldWidget(textRenderer, colX, row(4), colW, 18, tr("export.cuts", "Floors"));
        cuts.setMaxLength(40);
        cuts.setText(s.cuts);
        cuts.setPlaceholder(tr("export.cuts_hint", "Floors: auto (or 5,10 / none)"));
        cuts.setChangedListener(v -> s.cuts = v);
        addDrawableChild(cuts);

        addDrawableChild(ButtonWidget.builder(filamentsLabel(), b -> {
            FilamentLibrary.Data d = FilamentLibrary.load();
            d.useMyFilaments = !d.useMyFilaments;
            FilamentLibrary.save(d);
            b.setMessage(filamentsLabel());
        }).dimensions(colX, row(5), colW, 18).tooltip(Tooltip.of(tr("export.filaments_tip",
                "ON: picks the best spools from config/mcto3d_filaments.json. OFF: automatic colors."))).build());

        int half = (colW - 4) / 2;
        busySensitive.add(button(tr("export.preview", "Preview 3D"), colX, row(6), half, b -> compute(false)));
        busySensitive.add(button(tr("export.export", "Export .3mf"), colX + half + 4, row(6), colW - half - 4, b -> compute(true)));

        if (s.lastExportDir != null) {
            button(tr("export.open", "Open export folder"), colX, row(7), colW, b -> openFile(s.lastExportDir));
        }

        // preview controls, under the preview
        int by = infoY + infoH - 18;
        int n = 5, gap = 3;
        int bw = (infoW - gap * (n - 1)) / n;
        autoRotateButton = button(autoRotateLabel(), infoX, by, bw, b -> s.autoRotate = !s.autoRotate);
        explodeButton = button(explodeLabel(), infoX + (bw + gap), by, bw, b -> s.exploded = !s.exploded);
        button(Text.literal("-"), infoX + 2 * (bw + gap), by, bw, b -> s.zoom = Math.max(0.4f, s.zoom / 1.2f));
        button(Text.literal("+"), infoX + 3 * (bw + gap), by, bw, b -> s.zoom = Math.min(5f, s.zoom * 1.2f));
        button(tr("preview.reset", "Reset"), infoX + 4 * (bw + gap), infoY + infoH - 18, infoW - 4 * (bw + gap), b -> {
            s.yaw = -0.75f;
            s.pitch = 0.55f;
            s.zoom = 1f;
        });
    }

    private Text presetLabel() {
        return tr("export.preset", "Preset: %s", presetName(s.preset));
    }

    private static Text presetName(AmsPreset p) {
        return switch (p) {
            case AMS4 -> tr("preset.ams4", "AMS 4 colors");
            case AMS8 -> tr("preset.ams8", "AMS 8 colors");
            case AMS16 -> tr("preset.ams16", "AMS 16 colors");
            case FIGURINE -> tr("preset.figurine", "Figurine");
            case DOLLHOUSE -> tr("preset.dollhouse", "Dollhouse (opens)");
            case MONO -> tr("preset.mono", "Single color");
        };
    }

    private static Text presetDescription(AmsPreset p) {
        return switch (p) {
            case AMS4 -> tr("preset.ams4.desc", "4 colors, 150 mm. One AMS / AMS lite.");
            case AMS8 -> tr("preset.ams8.desc", "8 colors, 150 mm. Two AMS units.");
            case AMS16 -> tr("preset.ams16.desc", "16 colors, 150 mm. Four AMS units.");
            case FIGURINE -> tr("preset.figurine.desc", "4 colors, 60 mm, with a 2 mm base. Desk toy or gift.");
            case DOLLHOUSE -> tr("preset.dollhouse.desc", "4 colors, 160 mm. Floors lift off with pegs to see inside.");
            case MONO -> tr("preset.mono.desc", "1 color, 150 mm. Any printer, no AMS.");
        };
    }

    private Text filamentsLabel() {
        return FilamentLibrary.load().useMyFilaments
                ? tr("export.filaments_on", "My filaments: ON")
                : tr("export.filaments_off", "My filaments: OFF (auto)");
    }

    private Text autoRotateLabel() {
        return s.autoRotate ? tr("preview.spin_on", "Spin: on") : tr("preview.spin_off", "Spin: off");
    }

    private Text explodeLabel() {
        return s.exploded ? tr("preview.assemble", "Assemble") : tr("preview.explode", "Open up");
    }

    private float currentScale() {
        ClientPlayerEntity p = client != null ? client.player : null;
        return p == null ? 10f : Mcto3dFabric.MANAGER.getScale(p.getUuid());
    }

    /** Reads the selection, then computes (and optionally writes) the export in the background. */
    private void compute(boolean write) {
        ClientPlayerEntity player = client.player;
        if (player == null || s.busy) return;
        UUID id = player.getUuid();
        if (!Mcto3dFabric.MANAGER.hasSelection(id)) {
            s.setStatus(tr("err.no_selection", "No selection: use the golden hoe or the Selection tab."), StudioState.ERROR);
            return;
        }
        int[] cuts;
        try {
            cuts = parseCuts(s.cuts);
        } catch (NumberFormatException e) {
            s.setStatus(tr("err.cuts", "Floors must look like 5,10 (heights from the bottom), auto or none."), StudioState.ERROR);
            return;
        }

        VoxelModel model;
        try {
            Cuboid sel = Mcto3dFabric.MANAGER.getSelection(id);
            model = VoxelCapture.capture(player.getEntityWorld(), sel, s.preset, new BlockColorSampler());
        } catch (IllegalArgumentException e) {
            s.setStatus(Text.literal(e.getMessage()), StudioState.ERROR);
            return;
        }
        if (model.blockCount() == 0) {
            s.setStatus(tr("err.empty", "Nothing printable in the selection."), StudioState.ERROR);
            return;
        }

        int maxDim = Math.max(model.sx, Math.max(model.sy, model.sz));
        AmsPipeline.Settings settings = new AmsPipeline.Settings();
        settings.preset = s.preset;
        settings.colors = s.colors;
        settings.mmPerBlock = s.sizeMm < 1 ? currentScale() : s.sizeMm / (double) maxDim;
        settings.cuts = cuts;
        FilamentLibrary.Data lib = FilamentLibrary.load();
        if (lib.useMyFilaments) settings.filaments = lib.filaments;

        String name = sanitize(s.exportName);
        CommandLogger.log(player.getName().getString(), "[Studio] " + (write ? "export " : "preview ") + name
                + " " + s.preset.id + " " + s.colors + " " + s.sizeMm + " " + s.cuts);

        s.busy = true;
        s.progress = 0f;
        s.setStatus(write ? tr("export.working", "Exporting %s blocks...", model.blockCount())
                : tr("export.previewing", "Computing preview of %s blocks...", model.blockCount()), StudioState.INFO);

        MinecraftClient mc = client;
        long start = System.currentTimeMillis();
        CompletableFuture.runAsync(() -> {
            try {
                AmsPipeline.Result r = AmsPipeline.run(model, settings, p -> s.progress = write ? p * 0.85f : p);
                File dir = null;
                if (write) {
                    dir = new File(new File(FabricLoader.getInstance().getGameDir().toFile(), "exports"), name);
                    dir.mkdirs();
                    ThreeMfWriter.write(new File(dir, name + ".3mf"), name, r);
                    s.progress = 0.93f;
                    ThreeMfWriter.writeObj(new File(dir, name + "_colors.obj"), r);
                    ThreeMfWriter.writeLegend(new File(dir, name + "_legend.txt"), name, r);
                }
                s.preview.setResult(r);
                File finalDir = dir;
                long ms = System.currentTimeMillis() - start;
                mc.execute(() -> {
                    s.result = r;
                    s.busy = false;
                    s.progress = 1f;
                    if (finalDir != null) {
                        s.lastExportDir = finalDir;
                        s.setStatus(tr("export.done", "Saved exports/%s/%s.3mf in %s ms", name, name, ms), StudioState.OK);
                        if (mc.currentScreen instanceof StudioScreen screen) screen.clearAndInit();
                    } else {
                        s.setStatus(tr("export.preview_done", "Preview ready (%s ms). Drag it to turn it.", ms), StudioState.OK);
                    }
                });
            } catch (Throwable e) {
                e.printStackTrace();
                String msg = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
                mc.execute(() -> {
                    s.busy = false;
                    s.setStatus(tr("err.failed", "Export failed: %s", msg), StudioState.ERROR);
                });
            }
        });
    }

    static int[] parseCuts(String raw) {
        String t = raw == null ? "" : raw.trim().toLowerCase(Locale.ROOT);
        if (t.isEmpty() || t.equals("auto")) return null;
        if (t.equals("none") || t.equals("0") || t.equals("aucun") || t.equals("non")) return new int[0];
        String[] tokens = t.split("[,; ]+");
        int[] out = new int[tokens.length];
        for (int i = 0; i < tokens.length; i++) out[i] = Integer.parseInt(tokens[i]);
        return out;
    }

    static String sanitize(String name) {
        String n = name == null ? "" : name.trim().replaceAll("[^A-Za-z0-9_.-]", "_");
        return n.isEmpty() ? "my_build" : n;
    }

    // ------------------------------------------------------------------
    // Import tab
    // ------------------------------------------------------------------

    private void initImport() {
        importFiles = listImports();
        if (s.importIndex >= importFiles.size()) s.importIndex = 0;

        button(Text.literal("<"), colX, row(0), 20, b -> {
            if (!importFiles.isEmpty()) s.importIndex = (s.importIndex - 1 + importFiles.size()) % importFiles.size();
            clearAndInit();
        });
        Text fileLabel = importFiles.isEmpty() ? tr("import.no_file", "No .obj in imports/ (click to refresh)")
                : Text.literal(importFiles.get(s.importIndex));
        button(fileLabel, colX + 22, row(0), colW - 44, b -> clearAndInit());
        button(Text.literal(">"), colX + colW - 20, row(0), 20, b -> {
            if (!importFiles.isEmpty()) s.importIndex = (s.importIndex + 1) % importFiles.size();
            clearAndInit();
        });

        addDrawableChild(new StudioSlider(colX, row(1), colW, 18, 4, 256, 1, s.importScale,
                v -> tr("import.size", "Size: %s blocks (largest side)", (int) v), v -> s.importScale = (int) v));

        ButtonWidget importBtn = button(tr("import.file", "Import this file"), colX, row(2), colW, b -> {
            if (importFiles.isEmpty()) return;
            runCommand("import3d \"" + importFiles.get(s.importIndex).replace("\"", "") + "\" " + s.importScale);
            close();
        });
        importBtn.active = !importFiles.isEmpty();

        TextFieldWidget prompt = new TextFieldWidget(textRenderer, colX, row(4), colW, 18, tr("import.prompt", "Prompt"));
        prompt.setMaxLength(ImportService.MAX_PROMPT); // NVIDIA's limit
        prompt.setText(s.aiPrompt);
        prompt.setPlaceholder(tr("import.prompt_hint", "e.g. a medieval tower (77 characters max)"));
        prompt.setChangedListener(v -> s.aiPrompt = v);
        addDrawableChild(prompt);

        button(tr("import.generate", "Generate with AI"), colX, row(5), colW, b -> {
            if (ModConfig.getInstance().getApiKey() == null || ModConfig.getInstance().getApiKey().isBlank()) {
                s.setStatus(tr("err.no_key", "Add your NVIDIA API key in Settings first."), StudioState.ERROR);
                return;
            }
            if (s.aiPrompt.isBlank()) {
                s.setStatus(tr("err.no_prompt", "Describe what to generate."), StudioState.ERROR);
                return;
            }
            runCommand("import3d ai " + s.importScale + " " + s.aiPrompt.trim());
            close();
        });

        int half = (colW - 4) / 2;
        addDrawableChild(ButtonWidget.builder(ditherLabel(), b -> {
            Voxelizer.dithering = !Voxelizer.dithering;
            b.setMessage(ditherLabel());
        }).dimensions(colX, row(6), half, 18).tooltip(Tooltip.of(tr("import.dither_tip",
                "Mixes two blocks in a pattern when no block has the right color (like map art). "
                        + "More faithful from a distance. OFF = flat colors."))).build());
        button(tr("import.open", "Open imports folder"), colX + half + 4, row(6), colW - half - 4, b -> {
            File dir = new File(FabricLoader.getInstance().getGameDir().toFile(), "imports");
            dir.mkdirs();
            openFile(dir);
        });
    }

    private static Text ditherLabel() {
        return Voxelizer.dithering ? tr("import.dither_on", "Dithering: ON") : tr("import.dither_off", "Dithering: OFF");
    }

    private static List<String> listImports() {
        File dir = new File(FabricLoader.getInstance().getGameDir().toFile(), "imports");
        String[] names = dir.list((d, n) -> n.toLowerCase(Locale.ROOT).endsWith(".obj"));
        if (names == null) return new ArrayList<>();
        Arrays.sort(names, String.CASE_INSENSITIVE_ORDER);
        return new ArrayList<>(Arrays.asList(names));
    }

    // ------------------------------------------------------------------
    // Print tab
    // ------------------------------------------------------------------

    private void initPrint() {
        addDrawableChild(new StudioSlider(colX, row(0), colW, 18, 2, 60, 1, ImportManager.distance,
                v -> tr("print.distance", "Hologram distance: %s blocks", (int) v), v -> ImportManager.distance = v));

        addDrawableChild(ButtonWidget.builder(rotationLabel(), b -> {
            ImportManager.rotationSteps = (ImportManager.rotationSteps + 1) % 4;
            b.setMessage(rotationLabel());
        }).dimensions(colX, row(1), colW, 18).build());

        button(tr("print.place", "Place instantly"), colX, row(2), colW, b -> {
            runCommand("place3d");
            close();
        });

        addDrawableChild(new StudioSlider(colX, row(3), colW, 18, 1, 200, 1, s.printSpeedMs,
                v -> tr("print.speed", "Speed: %s ms per block", (int) v), v -> s.printSpeedMs = (int) v));

        button(tr("print.print", "Print block by block"), colX, row(4), colW, b -> {
            runCommand("print3d " + s.printSpeedMs);
            close();
        });

        int half = (colW - 4) / 2;
        button(tr("print.stop", "Stop printing"), colX, row(5), half, b -> {
            PrinterManager.stop();
            s.setStatus(tr("print.stopped", "Printing stopped."), StudioState.INFO);
        });
        button(tr("print.clear", "Remove hologram"), colX + half + 4, row(5), colW - half - 4, b -> {
            ImportManager.clear();
            s.setStatus(tr("print.cleared", "Hologram removed."), StudioState.INFO);
        });
    }

    private static Text rotationLabel() {
        return tr("print.rotation", "Rotation: %s°", ImportManager.rotationSteps * 90);
    }

    // ------------------------------------------------------------------
    // Selection tab
    // ------------------------------------------------------------------

    private void initSelection() {
        button(tr("sel.pos1", "Corner 1 = my feet"), colX, row(0), colW, b -> {
            ClientPlayerEntity p = client.player;
            if (p != null) Mcto3dFabric.MANAGER.setPos1(p.getUuid(), p.getBlockPos());
        });
        button(tr("sel.pos2", "Corner 2 = my feet"), colX, row(1), colW, b -> {
            ClientPlayerEntity p = client.player;
            if (p != null) Mcto3dFabric.MANAGER.setPos2(p.getUuid(), p.getBlockPos());
        });
        int q = (colW - 9) / 4;
        button(Text.literal("+1"), colX, row(2), q, b -> expand(1));
        button(Text.literal("+5"), colX + q + 3, row(2), q, b -> expand(5));
        button(Text.literal("-1"), colX + 2 * (q + 3), row(2), q, b -> expand(-1));
        button(Text.literal("-5"), colX + 3 * (q + 3), row(2), colW - 3 * (q + 3), b -> expand(-5));
        button(tr("sel.to_export", "Export this selection"), colX, row(4), colW, b -> {
            s.tab = Tab.EXPORT;
            clearAndInit();
        });
    }

    /** Same as /expand: moves the top of the selection up (or down). */
    private void expand(int amount) {
        ClientPlayerEntity p = client.player;
        if (p == null) return;
        UUID id = p.getUuid();
        if (!Mcto3dFabric.MANAGER.hasSelection(id)) {
            s.setStatus(tr("err.no_selection", "No selection: use the golden hoe or the Selection tab."), StudioState.ERROR);
            return;
        }
        BlockPos p1 = Mcto3dFabric.MANAGER.getPos1(id);
        BlockPos p2 = Mcto3dFabric.MANAGER.getPos2(id);
        if (p1.getY() >= p2.getY()) Mcto3dFabric.MANAGER.setPos1(id, p1.up(amount));
        else Mcto3dFabric.MANAGER.setPos2(id, p2.up(amount));
    }

    // ------------------------------------------------------------------
    // Settings tab
    // ------------------------------------------------------------------

    private void initSettings() {
        apiKeyField = new TextFieldWidget(textRenderer, colX, row(0), colW, 18, tr("settings.key", "NVIDIA API key"));
        apiKeyField.setMaxLength(200);
        apiKeyField.setPlaceholder(tr("settings.key_hint", "nvapi-... (paste with the Copy button)"));
        addDrawableChild(apiKeyField);
        button(tr("settings.save_key", "Save API key"), colX, row(1), colW, b -> {
            String key = apiKeyField.getText().trim();
            if (key.startsWith("Bearer ")) key = key.substring(7).trim();
            if (!key.startsWith("nvapi-")) {
                s.setStatus(tr("err.key_format", "The key must start with nvapi- (copy it with the button on NVIDIA's site)."), StudioState.ERROR);
                return;
            }
            ModConfig.getInstance().setApiKey(key);
            apiKeyField.setText("");
            s.setStatus(tr("settings.key_saved", "API key saved."), StudioState.OK);
        });

        addDrawableChild(ButtonWidget.builder(filamentsLabel(), b -> {
            FilamentLibrary.Data d = FilamentLibrary.load();
            d.useMyFilaments = !d.useMyFilaments;
            FilamentLibrary.save(d);
            b.setMessage(filamentsLabel());
        }).dimensions(colX, row(2), colW, 18).build());
        button(tr("settings.edit_filaments", "Edit my filament list"), colX, row(3), colW, b -> {
            FilamentLibrary.load(); // creates the file if missing
            openFile(FabricLoader.getInstance().getConfigDir().toFile());
            s.setStatus(tr("settings.filaments_hint", "Edit mcto3d_filaments.json, then reopen this menu."), StudioState.INFO);
        });

        addDrawableChild(new StudioSlider(colX, row(4), colW, 18, 0.5, 20, 0.5, currentScale(),
                v -> tr("settings.scale", "Default scale: %s mm/block", fmt(v)),
                v -> {
                    ClientPlayerEntity p = client.player;
                    if (p != null) Mcto3dFabric.MANAGER.setScale(p.getUuid(), (float) v);
                }));

        button(tr("settings.open_exports", "Open exports folder"), colX, row(5), colW, b -> {
            File dir = new File(FabricLoader.getInstance().getGameDir().toFile(), "exports");
            dir.mkdirs();
            openFile(dir);
        });
        button(tr("settings.star", "★ Star McTo3D on GitHub"), colX, row(6), colW, b -> {
            try {
                Util.getOperatingSystem().open(URI.create(GITHUB_URL));
            } catch (Exception e) {
                s.setStatus(Text.literal(GITHUB_URL), StudioState.INFO);
            }
        });
    }

    // ------------------------------------------------------------------
    // Drawing
    // ------------------------------------------------------------------

    @Override
    public void renderBackground(DrawContext ctx, int mouseX, int mouseY, float delta) {
        super.renderBackground(ctx, mouseX, mouseY, delta);
        ctx.fill(px, py, px + pw, py + ph, PANEL);
        frame(ctx, px, py, pw, ph, BORDER);
        ctx.fill(px + 1, py + 29, px + pw - 1, py + 30, BORDER);
        ctx.fill(infoX, infoY, infoX + infoW, infoY + infoH - (s.tab == Tab.EXPORT ? 22 : 0), PANEL_LIGHT);
        frame(ctx, infoX, infoY, infoW, infoH - (s.tab == Tab.EXPORT ? 22 : 0), BORDER);
    }

    @Override
    public void render(DrawContext ctx, int mouseX, int mouseY, float delta) {
        for (ButtonWidget b : busySensitive) b.active = !s.busy;
        if (autoRotateButton != null) autoRotateButton.setMessage(autoRotateLabel());
        if (explodeButton != null) {
            explodeButton.setMessage(explodeLabel());
            explodeButton.active = s.result != null && s.result.parts.size() > 1;
        }

        super.render(ctx, mouseX, mouseY, delta);

        // header: logo, title, selection
        ctx.drawTexture(RenderPipelines.GUI_TEXTURED, LOGO, px + 5, py + 3, 0f, 0f, 24, 24, 256, 256, 256, 256);
        ctx.drawTextWithShadow(textRenderer, title, px + 34, py + 6, TEXT);
        ctx.drawTextWithShadow(textRenderer, tr("subtitle", "Minecraft to 3D printer"), px + 34, py + 17, TEXT_DIM);
        Text sel = selectionSummary();
        ctx.drawTextWithShadow(textRenderer, sel, px + pw - 8 - textRenderer.getWidth(sel), py + 11, TEXT_DIM);
        // active tab underline
        int tabW = (pw - 12) / Tab.values().length;
        int tx = px + 6 + s.tab.ordinal() * tabW;
        ctx.fill(tx, py + 51, tx + tabW - 2, py + 53, ACCENT);

        switch (s.tab) {
            case EXPORT -> renderExport(ctx, mouseX, mouseY);
            case IMPORT -> renderImport(ctx);
            case PRINT -> renderPrint(ctx);
            case SELECTION -> renderSelection(ctx);
            case SETTINGS -> renderSettings(ctx);
        }

        // status line + progress, under the left column
        int statusY = row(s.tab == Tab.EXPORT && s.lastExportDir != null ? 8 : 7) + 4;
        if (s.busy) {
            ctx.fill(colX, statusY, colX + colW, statusY + 4, 0xFF2A2F37);
            ctx.fill(colX, statusY, colX + (int) (colW * Math.max(0f, Math.min(1f, s.progress))), statusY + 4, ACCENT);
            statusY += 8;
        }
        drawWrapped(ctx, s.status, colX, statusY, colW, s.statusColor, py + ph - 6);
    }

    private void renderExport(DrawContext ctx, int mx, int my) {
        int ax = infoX + 1, ay = infoY + 1, aw = infoW - 2, ah = infoH - 24;

        if (s.result == null || !s.preview.hasScene()) {
            int cy = ay + ah / 2 - 16;
            centered(ctx, tr("preview.empty1", "Select a build with the golden hoe,"), ax + aw / 2, cy, TEXT_DIM);
            centered(ctx, tr("preview.empty2", "then press Preview 3D."), ax + aw / 2, cy + 12, TEXT_DIM);
            centered(ctx, tr("preview.empty3", "You will see the exact print, in its final colors."), ax + aw / 2, cy + 30, 0xFF6C7682);
            return;
        }

        // rotate: drag, or auto spin
        long now = System.nanoTime();
        float dt = lastNanos == 0 ? 0f : Math.min(0.1f, (now - lastNanos) / 1e9f);
        lastNanos = now;
        handleDrag(mx, my, ax, ay, aw, ah);
        if (s.autoRotate && !dragging) s.yaw += dt * 0.5f;
        float target = s.exploded ? 1f : 0f;
        s.explode += (target - s.explode) * Math.min(1f, dt * 5f);
        if (Math.abs(target - s.explode) < 0.002f) s.explode = target;

        double sf = client.getWindow().getScaleFactor();
        double k = Math.min(1.0, 600.0 / Math.max(aw * sf, ah * sf));
        int w = Math.max(16, (int) (aw * sf * k));
        int h = Math.max(16, (int) (ah * sf * k));
        s.preview.request(w, h, s.yaw, s.pitch, s.zoom, s.explode);
        PreviewRenderer.Frame frame = s.preview.poll();
        if (frame != null) upload(frame);
        if (previewTexture != null) {
            ctx.drawTexture(RenderPipelines.GUI_TEXTURED, PREVIEW_ID, ax, ay, 0f, 0f, aw, ah, texW, texH, texW, texH);
        }

        // palette (top left of the preview)
        AmsPipeline.Result r = s.result;
        int y = ay + 5;
        for (int i = 0; i < r.palette.length; i++) {
            int rgb = r.palette[i];
            ctx.fill(ax + 5, y, ax + 14, y + 9, 0xFF000000);
            ctx.fill(ax + 6, y + 1, ax + 13, y + 8, 0xFF000000 | rgb);
            ctx.drawTextWithShadow(textRenderer, (i + 1) + ". " + r.names[i], ax + 18, y + 1, TEXT);
            y += 11;
            if (y > ay + ah - 40) break;
        }

        // facts (bottom left of the preview)
        List<Text> lines = new ArrayList<>();
        for (AmsPipeline.Part part : r.parts) {
            lines.add(Text.literal(String.format(Locale.ROOT, "%s  %.0f x %.0f x %.0f mm",
                    part.name, part.widthMm, part.depthMm, part.heightMm)));
        }
        lines.add(tr("preview.facts", "1 block = %s mm  |  %s triangles", fmt(r.mmPerBlock), r.triangles));
        if (r.pegCount > 0) lines.add(tr("preview.pegs", "%s pegs to stack the floors", r.pegCount));
        int ly = ay + ah - 4 - lines.size() * 10;
        if (r.floatingGroups > 0) ly -= 10;
        if (!r.warnings.isEmpty()) ly -= 10;
        for (Text line : lines) {
            ctx.drawTextWithShadow(textRenderer, line, ax + 5, ly, TEXT_DIM);
            ly += 10;
        }
        if (r.floatingGroups > 0) {
            ctx.drawTextWithShadow(textRenderer, tr("preview.floating", "⚠ %s floating group(s): supports needed", r.floatingGroups),
                    ax + 5, ly, StudioState.WARN);
            ly += 10;
        }
        if (!r.warnings.isEmpty()) {
            String wtext = r.warnings.get(0);
            if (textRenderer.getWidth(wtext) > aw - 10) wtext = textRenderer.trimToWidth(wtext, aw - 16) + "...";
            ctx.drawTextWithShadow(textRenderer, "⚠ " + wtext, ax + 5, ly, StudioState.WARN);
        }
    }

    private void handleDrag(int mx, int my, int ax, int ay, int aw, int ah) {
        boolean down = GLFW.glfwGetMouseButton(client.getWindow().getHandle(), GLFW.GLFW_MOUSE_BUTTON_LEFT) == GLFW.GLFW_PRESS;
        boolean inside = mx >= ax && mx < ax + aw && my >= ay && my < ay + ah;
        if (down && !wasMouseDown && inside) {
            dragging = true;
            s.autoRotate = false;
            lastMx = mx;
            lastMy = my;
        }
        if (!down) dragging = false;
        if (dragging) {
            s.yaw += (mx - lastMx) * 0.015f;
            s.pitch = Math.max(-1.45f, Math.min(1.45f, s.pitch + (my - lastMy) * 0.015f));
            lastMx = mx;
            lastMy = my;
        }
        wasMouseDown = down;
    }

    private void upload(PreviewRenderer.Frame f) {
        if (previewTexture == null || texW != f.width || texH != f.height) {
            if (previewTexture != null) client.getTextureManager().destroyTexture(PREVIEW_ID);
            previewTexture = new NativeImageBackedTexture(() -> "mcto3d_studio_preview", new NativeImage(f.width, f.height, true));
            client.getTextureManager().registerTexture(PREVIEW_ID, previewTexture);
            texW = f.width;
            texH = f.height;
        }
        NativeImage img = previewTexture.getImage();
        if (img == null) return;
        for (int y = 0; y < f.height; y++) {
            int rowStart = y * f.width;
            for (int x = 0; x < f.width; x++) img.setColorArgb(x, y, f.pixels[rowStart + x]);
        }
        previewTexture.upload();
    }

    private void renderImport(DrawContext ctx) {
        ctx.drawTextWithShadow(textRenderer, tr("import.ai_title", "AI generation (NVIDIA Trellis)"), colX, row(3) + 6, ACCENT);
        int x = infoX + 8, y = infoY + 8;
        if (ImportService.isBusy()) {
            ctx.drawTextWithShadow(textRenderer, tr("import.busy", "Import in progress... (the game stays playable)"), x, y, ACCENT);
        } else if (ImportManager.isActive && ImportManager.currentVoxels != null) {
            ctx.drawTextWithShadow(textRenderer, tr("import.loaded", "Hologram loaded: %s blocks", ImportManager.currentVoxels.size()), x, y, StudioState.OK);
        } else {
            ctx.drawTextWithShadow(textRenderer, tr("import.none", "No hologram loaded."), x, y, TEXT_DIM);
        }
        y += 16;
        y = paragraph(ctx, tr("import.help1", "1. Put .obj files in the imports folder (from Printables, Thingiverse, Blender...)."), x, y);
        y = paragraph(ctx, tr("import.help2", "2. Size = largest side in blocks. The model is resized, put on the ground and centered."), x, y);
        y = paragraph(ctx, tr("import.help3", "3. After import, the hologram follows your view: arrows rotate/move, Enter places it."), x, y);
        y = paragraph(ctx, tr("import.help4", "Then use the Print tab to build it block by block."), x, y);
        if (!Voxelizer.lastReport.isEmpty()) {
            paragraph(ctx, tr("import.last", "Last import: %s", Voxelizer.lastReport), x, y + 4);
        }
    }

    private void renderPrint(DrawContext ctx) {
        int x = infoX + 8, y = infoY + 8;
        boolean loaded = ImportManager.isActive && ImportManager.currentVoxels != null;
        ctx.drawTextWithShadow(textRenderer, loaded
                ? tr("import.loaded", "Hologram loaded: %s blocks", ImportManager.currentVoxels.size())
                : tr("print.no_model", "No hologram: import a model first (Import tab)."), x, y, loaded ? StudioState.OK : StudioState.WARN);
        y += 12;
        if (PrinterManager.isPrinting()) {
            ctx.drawTextWithShadow(textRenderer, tr("print.printing", "Printing in progress..."), x, y, ACCENT);
            y += 12;
        }
        y += 6;
        y = paragraph(ctx, tr("print.help1", "Place instantly puts every block at once where the hologram is."), x, y);
        y = paragraph(ctx, tr("print.help2", "Print block by block builds it like a real 3D printer: great for videos."), x, y);
        paragraph(ctx, tr("print.help3", "The menu closes so you can watch. Press M to come back."), x, y);
    }

    private void renderSelection(DrawContext ctx) {
        int x = infoX + 8, y = infoY + 8;
        ClientPlayerEntity p = client.player;
        if (p != null && Mcto3dFabric.MANAGER.hasSelection(p.getUuid())) {
            BlockPos a = Mcto3dFabric.MANAGER.getPos1(p.getUuid());
            BlockPos b = Mcto3dFabric.MANAGER.getPos2(p.getUuid());
            Cuboid c = Mcto3dFabric.MANAGER.getSelection(p.getUuid());
            int sx = c.getMaxX() - c.getMinX() + 1, sy = c.getMaxY() - c.getMinY() + 1, sz = c.getMaxZ() - c.getMinZ() + 1;
            ctx.drawTextWithShadow(textRenderer, tr("sel.corner1", "Corner 1: %s", a.toShortString()), x, y, TEXT);
            ctx.drawTextWithShadow(textRenderer, tr("sel.corner2", "Corner 2: %s", b.toShortString()), x, y + 12, TEXT);
            ctx.drawTextWithShadow(textRenderer, tr("sel.size", "Size: %s x %s x %s blocks (%s)", sx, sy, sz, (long) sx * sy * sz), x, y + 24, StudioState.OK);
            if ((long) sx * sy * sz > VoxelCapture.MAX_CELLS) {
                ctx.drawTextWithShadow(textRenderer, tr("sel.too_big", "Too big to export (max about 180 x 180 x 180)."), x, y + 36, StudioState.ERROR);
            }
            y += 54;
        } else {
            ctx.drawTextWithShadow(textRenderer, tr("sel.none", "No selection yet."), x, y, StudioState.WARN);
            y += 18;
        }
        y = paragraph(ctx, tr("sel.help1", "Golden hoe: left click a block = corner 1, right click = corner 2."), x, y);
        y = paragraph(ctx, tr("sel.help2", "+1 / +5 move the top of the zone up, -1 / -5 down."), x, y);
        paragraph(ctx, tr("sel.help3", "The zone is shown with particles in the world."), x, y);
    }

    private void renderSettings(DrawContext ctx) {
        int x = infoX + 8, y = infoY + 8;
        String key = ModConfig.getInstance().getApiKey();
        boolean hasKey = key != null && !key.isBlank();
        String shown = hasKey ? "nvapi-..." + key.substring(Math.max(0, key.length() - 4)) : "-";
        ctx.drawTextWithShadow(textRenderer, tr("settings.key_status", "API key: %s", shown), x, y, hasKey ? StudioState.OK : StudioState.WARN);
        y += 16;

        FilamentLibrary.Data lib = FilamentLibrary.load();
        ctx.drawTextWithShadow(textRenderer, tr("settings.my_filaments", "My filaments (%s):", lib.filaments.size()), x, y, TEXT);
        y += 12;
        int cx = x;
        for (FilamentLibrary.Filament f : lib.filaments) {
            int rgb;
            try {
                rgb = ColorMath.parseHex(f.hex);
            } catch (Exception e) {
                continue;
            }
            if (cx + 14 > infoX + infoW - 6) {
                cx = x;
                y += 14;
            }
            ctx.fill(cx, y, cx + 12, y + 12, 0xFF000000);
            ctx.fill(cx + 1, y + 1, cx + 11, y + 11, 0xFF000000 | rgb);
            cx += 14;
        }
        y += 22;
        y = paragraph(ctx, tr("settings.help1", "Press M anywhere in game to open McTo3D Studio (change it in Controls)."), x, y);
        y = paragraph(ctx, tr("settings.help2", "McTo3D is free and open source. A star on GitHub helps a lot!"), x, y);
        String version = FabricLoader.getInstance().getModContainer("mcto3d-fabric")
                .map(m -> m.getMetadata().getVersion().getFriendlyString()).orElse("dev");
        ctx.drawTextWithShadow(textRenderer, "McTo3D " + version, x, infoY + infoH - 14, 0xFF6C7682);
    }

    // ------------------------------------------------------------------
    // Helpers
    // ------------------------------------------------------------------

    private Text selectionSummary() {
        ClientPlayerEntity p = client.player;
        if (p == null || !Mcto3dFabric.MANAGER.hasSelection(p.getUuid())) return tr("sel.header_none", "No selection");
        Cuboid c = Mcto3dFabric.MANAGER.getSelection(p.getUuid());
        return tr("sel.header", "Selection %s x %s x %s",
                c.getMaxX() - c.getMinX() + 1, c.getMaxY() - c.getMinY() + 1, c.getMaxZ() - c.getMinZ() + 1);
    }

    private int paragraph(DrawContext ctx, Text text, int x, int y) {
        return drawWrapped(ctx, text, x, y, infoW - 16, TEXT_DIM, infoY + infoH - 4) + 4;
    }

    /** Draws wrapped text, returns the y after the last line. */
    private int drawWrapped(DrawContext ctx, Text text, int x, int y, int width, int color, int maxY) {
        for (OrderedText line : textRenderer.wrapLines(text, width)) {
            if (y + 9 > maxY) break;
            ctx.drawTextWithShadow(textRenderer, line, x, y, color);
            y += 10;
        }
        return y;
    }

    private void centered(DrawContext ctx, Text text, int cx, int y, int color) {
        ctx.drawTextWithShadow(textRenderer, text, cx - textRenderer.getWidth(text) / 2, y, color);
    }

    private static void frame(DrawContext ctx, int x, int y, int w, int h, int color) {
        ctx.fill(x, y, x + w, y + 1, color);
        ctx.fill(x, y + h - 1, x + w, y + h, color);
        ctx.fill(x, y, x + 1, y + h, color);
        ctx.fill(x + w - 1, y, x + w, y + h, color);
    }

    private static String fmt(double v) {
        return v == Math.rint(v) ? String.valueOf((long) v) : String.format(Locale.ROOT, "%.2f", v);
    }

    private void runCommand(String command) {
        ClientPlayerEntity p = client.player;
        if (p != null) p.networkHandler.sendChatCommand(command);
    }

    private void openFile(File file) {
        try {
            Util.getOperatingSystem().open(file);
        } catch (Exception e) {
            s.setStatus(Text.literal(file.getAbsolutePath()), StudioState.INFO);
        }
    }

    @Override
    public void removed() {
        if (previewTexture != null) {
            client.getTextureManager().destroyTexture(PREVIEW_ID);
            previewTexture = null;
        }
        super.removed();
    }
}
