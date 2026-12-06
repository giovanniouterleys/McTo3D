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

import java.util.Locale;

/**
 * Ready-made export settings. Every value can be overridden from the command
 * (colors, size), so a preset is just a good starting point for a kind of print.
 */
public enum AmsPreset {

    AMS4("ams4", "4 colors, 150 mm. One AMS / AMS lite.",
            4, 150f, false, 0f, false),
    AMS8("ams8", "8 colors, 150 mm. Two AMS units.",
            8, 150f, false, 0f, false),
    AMS16("ams16", "16 colors, 150 mm. Four AMS units.",
            16, 150f, false, 0f, false),
    FIGURINE("figurine", "4 colors, 60 mm, with a 2 mm base. Desk toy / gift.",
            4, 60f, true, 2f, false),
    DOLLHOUSE("dollhouse", "4 colors, 160 mm. Floors lift off with pegs to see inside.",
            4, 160f, true, 0f, true),
    MONO("mono", "1 color, 150 mm. Any printer, no AMS.",
            1, 150f, true, 0f, false);

    public final String id;
    public final String description;
    /** Number of filaments. */
    public final int colors;
    /** Largest dimension of the print in mm (0 = use /setscale). */
    public final float targetMaxMm;
    /** Keep small decorative blocks (torches, lanterns, flower pots, buttons...). */
    public final boolean includeDecor;
    /** Base plate thickness under the model, 0 = none. */
    public final float basePlateMm;
    /** Split into floors that stack with pegs. */
    public final boolean dollhouse;

    // Printability settings shared by every preset
    /** Thinner parts (fence posts, panes, carpets) are thickened to this, in mm. */
    public final float minFeatureMm = 0.8f;
    /** Gap between peg and hole, per side, in mm (0.2 mm fits most FDM printers). */
    public final float pegClearanceMm = 0.2f;
    /** Pegs per cut between two floors. */
    public final int pegsPerCut = 4;

    AmsPreset(String id, String description, int colors, float targetMaxMm,
              boolean includeDecor, float basePlateMm, boolean dollhouse) {
        this.id = id;
        this.description = description;
        this.colors = colors;
        this.targetMaxMm = targetMaxMm;
        this.includeDecor = includeDecor;
        this.basePlateMm = basePlateMm;
        this.dollhouse = dollhouse;
    }

    public static AmsPreset byId(String id) {
        String s = id.toLowerCase(Locale.ROOT);
        if (s.equals("maison") || s.equals("house") || s.equals("casa")) return DOLLHOUSE;
        for (AmsPreset p : values()) if (p.id.equals(s)) return p;
        return null;
    }
}
