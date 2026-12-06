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

import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * Writes a standard 3MF file (the format of Bambu Studio, OrcaSlicer, PrusaSlicer and Cura).
 *
 * Layout:
 *  - one color per filament (3MF Materials extension "colorgroup", the format OpenSCAD and
 *    Fusion use, read by Bambu Studio 2.5+ through its "Standard 3MF import color" dialog);
 *  - one mesh object per (part, color), named "Level 1 - Red";
 *  - one object per part that groups its colors, so the slicer shows each part as a single
 *    object made of several sub-parts.
 *
 * The color is written on every triangle, because that is where slicers look for it:
 *  - pid/p1: the standard 3MF way (Bambu Studio 2.5+, OrcaSlicer, Windows 3D viewer...);
 *  - slic3rpe:mmu_segmentation: PrusaSlicer filament painting (filament 1 = "4", 2 = "8"...).
 * Bambu's own "paint_color" attribute is not written: it has no namespace, so it makes the file
 * invalid for strict 3MF readers, and Bambu Studio ignores it in files it did not create anyway.
 */
public final class ThreeMfWriter {

    private ThreeMfWriter() {}

    public static void write(File file, String title, AmsPipeline.Result result) throws IOException {
        try (ZipOutputStream zip = new ZipOutputStream(new BufferedOutputStream(new FileOutputStream(file)))) {
            zip.putNextEntry(new ZipEntry("[Content_Types].xml"));
            text(zip, "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n"
                    + "<Types xmlns=\"http://schemas.openxmlformats.org/package/2006/content-types\">"
                    + "<Default Extension=\"rels\" ContentType=\"application/vnd.openxmlformats-package.relationships+xml\"/>"
                    + "<Default Extension=\"model\" ContentType=\"application/vnd.ms-package.3dmanufacturing-3dmodel+xml\"/>"
                    + "</Types>\n");
            zip.closeEntry();

            zip.putNextEntry(new ZipEntry("_rels/.rels"));
            text(zip, "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n"
                    + "<Relationships xmlns=\"http://schemas.openxmlformats.org/package/2006/relationships\">"
                    + "<Relationship Target=\"/3D/3dmodel.model\" Id=\"rel0\" "
                    + "Type=\"http://schemas.microsoft.com/3dmanufacturing/2013/01/3dmodel\"/>"
                    + "</Relationships>\n");
            zip.closeEntry();

            zip.putNextEntry(new ZipEntry("3D/3dmodel.model"));
            Writer w = new OutputStreamWriter(zip, StandardCharsets.UTF_8);
            writeModel(w, title, result);
            w.flush(); // do not close: it would close the zip
            zip.closeEntry();
        }
    }

    private static void writeModel(Writer w, String title, AmsPipeline.Result r) throws IOException {
        w.write("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n");
        w.write("<model unit=\"millimeter\" xml:lang=\"en-US\" "
                + "xmlns=\"http://schemas.microsoft.com/3dmanufacturing/core/2015/02\" "
                + "xmlns:m=\"http://schemas.microsoft.com/3dmanufacturing/material/2015/02\" "
                + "xmlns:slic3rpe=\"http://schemas.slic3r.org/3mf/2017/06\">\n");
        w.write(" <metadata name=\"Title\">" + xml(title) + "</metadata>\n");
        w.write(" <metadata name=\"Application\">McTo3D</metadata>\n");
        w.write(" <resources>\n");

        // 1 = materials with display colors (object level), 2 = colors (triangle level).
        // Same order: index c is filament c+1 in both.
        w.write("  <basematerials id=\"1\">\n");
        for (int c = 0; c < r.palette.length; c++) {
            w.write("   <base name=\"" + xml(r.names[c]) + "\" displaycolor=\"" + ColorMath.hex(r.palette[c]) + "FF\"/>\n");
        }
        w.write("  </basematerials>\n");
        w.write("  <m:colorgroup id=\"2\">\n");
        for (int c = 0; c < r.palette.length; c++) {
            w.write("   <m:color color=\"" + ColorMath.hex(r.palette[c]) + "FF\"/>\n");
        }
        w.write("  </m:colorgroup>\n");

        int nextId = 3;
        int[] partObject = new int[r.parts.size()];
        StringBuilder sb = new StringBuilder(1 << 16);

        for (int p = 0; p < r.parts.size(); p++) {
            AmsPipeline.Part part = r.parts.get(p);
            StringBuilder components = new StringBuilder();

            for (int c = 0; c < part.meshes.length; c++) {
                MeshBuilder mesh = part.meshes[c];
                if (mesh == null || mesh.isEmpty()) continue;
                int id = nextId++;
                String name = (r.parts.size() > 1 ? part.name + " - " : "") + r.names[c];
                w.write("  <object id=\"" + id + "\" type=\"model\" name=\"" + xml(name)
                        + "\" pid=\"1\" pindex=\"" + c + "\">\n   <mesh>\n    <vertices>\n");
                for (int v = 0; v < mesh.vertexCount(); v++) {
                    sb.append("     <vertex x=\"");
                    MeshBuilder.appendMm(sb, mesh.vx(v));
                    sb.append("\" y=\"");
                    MeshBuilder.appendMm(sb, mesh.vy(v));
                    sb.append("\" z=\"");
                    MeshBuilder.appendMm(sb, mesh.vz(v));
                    sb.append("\"/>\n");
                    if (sb.length() > 60000) { w.write(sb.toString()); sb.setLength(0); }
                }
                w.write(sb.toString());
                sb.setLength(0);
                w.write("    </vertices>\n    <triangles>\n");
                String colorAttrs = " pid=\"2\" p1=\"" + c
                        + "\" slic3rpe:mmu_segmentation=\"" + paintCode(c + 1) + "\"/>\n";
                for (int t = 0; t < mesh.triangleCount(); t++) {
                    sb.append("     <triangle v1=\"").append(mesh.t(t, 0))
                      .append("\" v2=\"").append(mesh.t(t, 1))
                      .append("\" v3=\"").append(mesh.t(t, 2)).append('"').append(colorAttrs);
                    if (sb.length() > 60000) { w.write(sb.toString()); sb.setLength(0); }
                }
                w.write(sb.toString());
                sb.setLength(0);
                w.write("    </triangles>\n   </mesh>\n  </object>\n");
                components.append("    <component objectid=\"").append(id).append("\"/>\n");
            }

            int groupId = nextId++;
            partObject[p] = groupId;
            w.write("  <object id=\"" + groupId + "\" type=\"model\" name=\"" + xml(part.name) + "\">\n"
                    + "   <components>\n" + components + "   </components>\n  </object>\n");
        }
        w.write(" </resources>\n <build>\n");
        for (int p = 0; p < r.parts.size(); p++) {
            AmsPipeline.Part part = r.parts.get(p);
            StringBuilder t = new StringBuilder("1 0 0 0 1 0 0 0 1 ");
            MeshBuilder.appendMm(t, (int) Math.round(part.offsetXmm * 1000));
            t.append(" 0 0");
            w.write("  <item objectid=\"" + partObject[p] + "\" transform=\"" + t + "\"/>\n");
        }
        w.write(" </build>\n</model>\n");
    }

    /**
     * Filament painting code of a whole triangle, as PrusaSlicer (mmu_segmentation) and
     * Bambu Studio (paint_color) store it: filament 1 = "4", 2 = "8", 3 = "0C", 4 = "1C"...
     */
    static String paintCode(int filament) {
        if (filament <= 0) return "";
        if (filament < 3) return Integer.toHexString(filament << 2).toUpperCase(java.util.Locale.ROOT);
        return Integer.toHexString(filament - 3).toUpperCase(java.util.Locale.ROOT) + "C";
    }

    private static void text(OutputStream out, String s) throws IOException {
        out.write(s.getBytes(StandardCharsets.UTF_8));
    }

    static String xml(String s) {
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;");
    }

    /** Colored OBJ + MTL next to the 3MF, for older Bambu Studio versions and other software. */
    public static void writeObj(File objFile, AmsPipeline.Result r) throws IOException {
        String base = objFile.getName().replaceFirst("\\.obj$", "");
        File mtlFile = new File(objFile.getAbsoluteFile().getParentFile(), base + ".mtl");

        try (Writer w = new OutputStreamWriter(new FileOutputStream(mtlFile), StandardCharsets.UTF_8)) {
            for (int c = 0; c < r.palette.length; c++) {
                int rgb = r.palette[c];
                w.write("newmtl color_" + (c + 1) + "\n");
                w.write("Kd " + f3(ColorMath.r(rgb) / 255.0) + " " + f3(ColorMath.g(rgb) / 255.0) + " " + f3(ColorMath.b(rgb) / 255.0) + "\n\n");
            }
        }

        try (Writer w = new java.io.BufferedWriter(new OutputStreamWriter(new FileOutputStream(objFile), StandardCharsets.UTF_8))) {
            w.write("# McTo3D - " + r.palette.length + " colors\nmtllib " + mtlFile.getName() + "\n");
            StringBuilder sb = new StringBuilder(1 << 16);
            int vertexBase = 1;
            for (AmsPipeline.Part part : r.parts) {
                int offset = (int) Math.round(part.offsetXmm * 1000);
                for (int c = 0; c < part.meshes.length; c++) {
                    MeshBuilder mesh = part.meshes[c];
                    if (mesh == null || mesh.isEmpty()) continue;
                    sb.append("o ").append(part.name.replace(' ', '_')).append('_').append(r.names[c].replace(' ', '_')).append('\n');
                    sb.append("usemtl color_").append(c + 1).append('\n');
                    for (int v = 0; v < mesh.vertexCount(); v++) {
                        sb.append("v ");
                        MeshBuilder.appendMm(sb, mesh.vx(v) + offset);
                        sb.append(' ');
                        MeshBuilder.appendMm(sb, mesh.vy(v));
                        sb.append(' ');
                        MeshBuilder.appendMm(sb, mesh.vz(v));
                        sb.append('\n');
                        if (sb.length() > 60000) { w.write(sb.toString()); sb.setLength(0); }
                    }
                    for (int t = 0; t < mesh.triangleCount(); t++) {
                        sb.append("f ").append(vertexBase + mesh.t(t, 0))
                          .append(' ').append(vertexBase + mesh.t(t, 1))
                          .append(' ').append(vertexBase + mesh.t(t, 2)).append('\n');
                        if (sb.length() > 60000) { w.write(sb.toString()); sb.setLength(0); }
                    }
                    vertexBase += mesh.vertexCount();
                }
            }
            w.write(sb.toString());
        }
    }

    /** Plain-text legend: which filament goes where. */
    public static void writeLegend(File file, String title, AmsPipeline.Result r) throws IOException {
        StringBuilder sb = new StringBuilder();
        sb.append("McTo3D - ").append(title).append('\n');
        sb.append(String.format(java.util.Locale.ROOT, "Scale: 1 block = %.2f mm%n", r.mmPerBlock));
        sb.append("Parts: ").append(r.parts.size());
        if (r.pegCount > 0) sb.append(" (").append(r.pegCount).append(" pegs)");
        sb.append("\n\nFilaments:\n");
        for (int c = 0; c < r.palette.length; c++) {
            sb.append("  ").append(c + 1).append(". ").append(ColorMath.hex(r.palette[c])).append("  ").append(r.names[c]);
            List<String> blocks = r.blocksPerColor.get(c);
            if (!blocks.isEmpty()) sb.append("  <- ").append(String.join(", ", blocks));
            sb.append('\n');
        }
        for (AmsPipeline.Part part : r.parts) {
            sb.append(String.format(java.util.Locale.ROOT, "%n%s: %.0f x %.0f x %.0f mm", part.name, part.widthMm, part.depthMm, part.heightMm));
        }
        sb.append('\n');
        if (!r.warnings.isEmpty()) {
            sb.append("\nWarnings:\n");
            for (String warn : r.warnings) sb.append("  - ").append(warn).append('\n');
        }
        if (r.floatingGroups > 0) {
            sb.append("\nFloating blocks (need supports): ").append(r.floatingGroups).append(" group(s), e.g. at ")
              .append(String.join(" / ", r.floating)).append('\n');
        }
        java.nio.file.Files.writeString(file.toPath(), sb.toString(), StandardCharsets.UTF_8);
    }

    private static String f3(double v) {
        StringBuilder sb = new StringBuilder();
        MeshBuilder.appendMm(sb, (int) Math.round(v * 1000));
        return sb.toString();
    }
}
