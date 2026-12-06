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

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import net.fabricmc.loader.api.FabricLoader;

import java.io.Reader;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * The player's own filaments, stored in config/mcto3d_filaments.json.
 *
 * When "useMyFilaments" is true, the exporter picks the best N spools from this list
 * instead of inventing N colors. Players edit the file to match the spools they own.
 */
public final class FilamentLibrary {

    public static final class Filament {
        public String name;
        public String hex;

        public Filament() {}

        public Filament(String name, String hex) {
            this.name = name;
            this.hex = hex;
        }
    }

    public static final class Data {
        public boolean useMyFilaments = false;
        public List<Filament> filaments = new ArrayList<>();
    }

    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();

    public static Path file() {
        return FabricLoader.getInstance().getConfigDir().resolve("mcto3d_filaments.json");
    }

    public static Data load() {
        Path path = file();
        if (Files.exists(path)) {
            try (Reader r = Files.newBufferedReader(path, StandardCharsets.UTF_8)) {
                Data data = GSON.fromJson(r, Data.class);
                if (data != null && data.filaments != null && !data.filaments.isEmpty()) return data;
            } catch (Exception e) {
                System.err.println("[McTo3D] Could not read " + path + ": " + e + " (using the default list)");
            }
        }
        Data data = defaults();
        save(data);
        return data;
    }

    public static void save(Data data) {
        try {
            Files.createDirectories(file().getParent());
            try (Writer w = Files.newBufferedWriter(file(), StandardCharsets.UTF_8)) {
                GSON.toJson(data, w);
            }
        } catch (Exception e) {
            System.err.println("[McTo3D] Could not save " + file() + ": " + e);
        }
    }

    /** A generic starter list. Players should replace the hex codes with their own spools. */
    public static Data defaults() {
        Data d = new Data();
        d.filaments.add(new Filament("White", "#F4F4F2"));
        d.filaments.add(new Filament("Black", "#1C1C1E"));
        d.filaments.add(new Filament("Light gray", "#A8A9AD"));
        d.filaments.add(new Filament("Dark gray", "#55575B"));
        d.filaments.add(new Filament("Red", "#C1272D"));
        d.filaments.add(new Filament("Orange", "#F28C28"));
        d.filaments.add(new Filament("Yellow", "#F5D033"));
        d.filaments.add(new Filament("Grass green", "#5E9B2E"));
        d.filaments.add(new Filament("Dark green", "#2F5A2A"));
        d.filaments.add(new Filament("Sky blue", "#5DA9E9"));
        d.filaments.add(new Filament("Blue", "#1F4FA3"));
        d.filaments.add(new Filament("Purple", "#6B3FA0"));
        d.filaments.add(new Filament("Pink", "#E88AB0"));
        d.filaments.add(new Filament("Brown", "#6B4423"));
        d.filaments.add(new Filament("Wood", "#A7804F"));
        d.filaments.add(new Filament("Sand", "#DCCB98"));
        return d;
    }
}
