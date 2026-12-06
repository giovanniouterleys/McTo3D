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
import fr.outerleys.giovanni.mcto3dFabric.client.ams.AmsPreset;
import net.minecraft.text.Text;

import java.io.File;

/**
 * What the Studio remembers while the game runs: last settings, last export and its 3D preview,
 * so closing and reopening the menu (key M) brings everything back.
 */
public final class StudioState {

    private static final StudioState INSTANCE = new StudioState();

    public static StudioState get() {
        return INSTANCE;
    }

    public static final int INFO = 0xFFB8C2CF;
    public static final int OK = 0xFF6EE07A;
    public static final int WARN = 0xFFFFC857;
    public static final int ERROR = 0xFFFF6B6B;

    public StudioScreen.Tab tab = StudioScreen.Tab.EXPORT;

    // Export
    public String exportName = "my_build";
    public AmsPreset preset = AmsPreset.AMS4;
    public int colors = AmsPreset.AMS4.colors;
    /** Largest side in mm, 0 = use /setscale. */
    public int sizeMm = (int) AmsPreset.AMS4.targetMaxMm;
    public String cuts = "";
    public volatile boolean busy = false;
    public volatile float progress = 0f;
    public AmsPipeline.Result result;
    public File lastExportDir;

    // Preview
    public final PreviewRenderer preview = new PreviewRenderer();
    public float yaw = -0.75f;
    public float pitch = 0.55f;
    public float zoom = 1.0f;
    public boolean autoRotate = true;
    public boolean exploded = false;
    public float explode = 0f;

    // Import
    public int importIndex = 0;
    /** Import size: largest side of the model, in blocks. */
    public int importScale = 64;
    public String aiPrompt = "";

    // Print
    public int printSpeedMs = 20;

    // Status line under the left column
    public Text status = Text.empty();
    public int statusColor = INFO;

    public void setStatus(Text text, int color) {
        this.status = text;
        this.statusColor = color;
    }

    private StudioState() {}
}
