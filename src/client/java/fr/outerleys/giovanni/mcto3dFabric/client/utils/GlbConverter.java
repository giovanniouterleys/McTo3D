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

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import java.io.BufferedWriter;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Locale;

/**
 * Converts a binary glTF (.glb) received as Base64 (NVIDIA Trellis) into an OBJ + MTL + texture.
 *
 * Fixes compared to v0.2.1:
 *  - Numbers are always written with a dot (Locale.ROOT). Before, on a French/German/Spanish/...
 *    system, the OBJ contained "0,123", the Voxelizer could not read it and every AI model came out empty.
 *  - "byteOffset" is optional in glTF (default 0): no more NullPointerException when it is missing.
 *  - Supports accessor offsets, interleaved buffers (byteStride), 8/16/32-bit indices,
 *    non-indexed primitives and quantized UVs.
 *  - Exports every mesh / primitive of the file, not only the first one.
 *  - The texture format is detected from its bytes if "mimeType" is missing.
 */
public class GlbConverter {

    private static final int GLB_MAGIC = 0x46546C67;  // "glTF"
    private static final int CHUNK_JSON = 0x4E4F534A; // "JSON"
    private static final int CHUNK_BIN = 0x004E4942;  // "BIN\0"

    private static final int TYPE_BYTE = 5120;
    private static final int TYPE_UNSIGNED_BYTE = 5121;
    private static final int TYPE_SHORT = 5122;
    private static final int TYPE_UNSIGNED_SHORT = 5123;
    private static final int TYPE_UNSIGNED_INT = 5125;
    private static final int TYPE_FLOAT = 5126;

    private static final int MODE_TRIANGLES = 4;

    public static File convertGlbToObj(String base64Glb, File outputObjFile) throws Exception {
        byte[] glbBytes = Base64.getDecoder().decode(base64Glb.trim());
        ByteBuffer buffer = ByteBuffer.wrap(glbBytes).order(ByteOrder.LITTLE_ENDIAN);

        if (glbBytes.length < 20) throw new IOException("The API returned a file that is too small to be a 3D model.");

        // --- 1. GLB Header ---
        if (buffer.getInt() != GLB_MAGIC) throw new IOException("Invalid GLB header (the API did not return a 3D model).");
        buffer.getInt(); // Version
        buffer.getInt(); // Total length

        // --- 2. JSON Chunk ---
        int jsonChunkLength = buffer.getInt();
        if (buffer.getInt() != CHUNK_JSON) throw new IOException("Error reading the JSON chunk of the GLB.");
        byte[] jsonBytes = new byte[jsonChunkLength];
        buffer.get(jsonBytes);
        JsonObject gltf = new Gson().fromJson(new String(jsonBytes, StandardCharsets.UTF_8), JsonObject.class);

        rejectUnsupportedExtensions(gltf);

        // --- 3. Binary Chunk ---
        if (buffer.remaining() < 8) throw new IOException("The GLB has no binary data (empty model).");
        int binChunkLength = buffer.getInt();
        if (buffer.getInt() != CHUNK_BIN) throw new IOException("Error reading the binary chunk of the GLB.");
        int binStart = buffer.position();
        if (binStart + binChunkLength > glbBytes.length) throw new IOException("The GLB is truncated.");

        String baseName = stripExtension(outputObjFile.getName());
        File outDir = outputObjFile.getAbsoluteFile().getParentFile();

        // --- 4. Texture (first image) ---
        String textureFilename = null;
        JsonArray images = gltf.has("images") ? gltf.getAsJsonArray("images") : null;
        if (images != null && images.size() > 0) {
            JsonObject imageJson = images.get(0).getAsJsonObject();
            if (imageJson.has("bufferView")) {
                byte[] imageBytes = readBufferView(gltf, glbBytes, binStart, imageJson.get("bufferView").getAsInt());
                String mimeType = imageJson.has("mimeType") ? imageJson.get("mimeType").getAsString() : "";
                String ext = detectImageExtension(mimeType, imageBytes);

                textureFilename = baseName + ext;
                deleteOldTextures(outDir, baseName); // avoid loading a stale .png when the new one is .jpg
                try (FileOutputStream fos = new FileOutputStream(new File(outDir, textureFilename))) {
                    fos.write(imageBytes);
                }
                System.out.println("[McTo3D] Texture extracted: " + textureFilename);
            }
        }

        // --- 5. Geometry (every triangle primitive of every mesh) ---
        List<float[]> vertices = new ArrayList<>();
        List<float[]> uvs = new ArrayList<>();
        List<int[]> faces = new ArrayList<>();
        boolean allHaveUV = true;

        JsonArray meshes = gltf.has("meshes") ? gltf.getAsJsonArray("meshes") : new JsonArray();
        for (JsonElement meshEl : meshes) {
            JsonArray primitives = meshEl.getAsJsonObject().getAsJsonArray("primitives");
            if (primitives == null) continue;

            for (JsonElement primEl : primitives) {
                JsonObject primitive = primEl.getAsJsonObject();
                int mode = primitive.has("mode") ? primitive.get("mode").getAsInt() : MODE_TRIANGLES;
                if (mode != MODE_TRIANGLES) continue; // points / lines cannot be voxelized as surfaces

                JsonObject attributes = primitive.getAsJsonObject("attributes");
                if (attributes == null || !attributes.has("POSITION")) continue;

                int base = vertices.size();
                List<float[]> primVerts = readAccessor(gltf, glbBytes, binStart, attributes.get("POSITION").getAsInt());
                vertices.addAll(primVerts);

                if (attributes.has("TEXCOORD_0")) {
                    List<float[]> primUVs = readAccessor(gltf, glbBytes, binStart, attributes.get("TEXCOORD_0").getAsInt());
                    // keep UVs aligned 1:1 with vertices
                    for (int i = 0; i < primVerts.size(); i++) {
                        uvs.add(i < primUVs.size() ? primUVs.get(i) : new float[]{0f, 0f});
                    }
                } else {
                    allHaveUV = false;
                    for (int i = 0; i < primVerts.size(); i++) uvs.add(new float[]{0f, 0f});
                }

                if (primitive.has("indices")) {
                    int[] idx = readIndices(gltf, glbBytes, binStart, primitive.get("indices").getAsInt());
                    for (int i = 0; i + 2 < idx.length; i += 3) {
                        faces.add(new int[]{base + idx[i], base + idx[i + 1], base + idx[i + 2]});
                    }
                } else {
                    for (int i = 0; i + 2 < primVerts.size(); i += 3) {
                        faces.add(new int[]{base + i, base + i + 1, base + i + 2});
                    }
                }
            }
        }

        if (vertices.isEmpty() || faces.isEmpty()) {
            throw new IOException("The AI model contains no triangles (empty generation). Try another prompt.");
        }

        boolean writeUV = textureFilename != null && allHaveUV;

        // --- 6. MTL ---
        String mtlFilename = baseName + ".mtl";
        if (textureFilename != null) {
            try (Writer w = newWriter(new File(outDir, mtlFilename))) {
                w.write("newmtl default_ai\n");
                w.write("Kd 1.0 1.0 1.0\n");
                w.write("map_Kd " + textureFilename + "\n");
            }
        }

        // --- 7. OBJ ---
        try (Writer writer = newWriter(outputObjFile)) {
            writer.write("# Nvidia Trellis via McTo3D\n");
            if (textureFilename != null) writer.write("mtllib " + mtlFilename + "\n");

            // Locale.ROOT: always "0.123", never "0,123"
            for (float[] v : vertices) {
                writer.write(String.format(Locale.ROOT, "v %.6f %.6f %.6f\n", v[0], v[1], v[2]));
            }
            if (writeUV) {
                // OBJ V axis points up, glTF V axis points down
                for (float[] uv : uvs) {
                    writer.write(String.format(Locale.ROOT, "vt %.6f %.6f\n", uv[0], 1.0f - uv[1]));
                }
            }

            if (textureFilename != null) writer.write("usemtl default_ai\n");

            StringBuilder sb = new StringBuilder(32);
            for (int[] f : faces) {
                int a = f[0] + 1, b = f[1] + 1, c = f[2] + 1; // OBJ indices start at 1
                sb.setLength(0);
                if (writeUV) {
                    sb.append("f ").append(a).append('/').append(a)
                      .append(' ').append(b).append('/').append(b)
                      .append(' ').append(c).append('/').append(c).append('\n');
                } else {
                    sb.append("f ").append(a).append(' ').append(b).append(' ').append(c).append('\n');
                }
                writer.write(sb.toString());
            }
        }

        System.out.println("[McTo3D] GLB converted: " + vertices.size() + " vertices, " + faces.size() + " triangles.");
        return outputObjFile;
    }

    // ------------------------------------------------------------------
    // Accessors
    // ------------------------------------------------------------------

    /** Reads a VEC2 / VEC3 / VEC4 / SCALAR accessor as floats (normalized integers are converted to 0..1). */
    private static List<float[]> readAccessor(JsonObject gltf, byte[] glb, int binStart, int accessorIdx) throws IOException {
        JsonObject accessor = gltf.getAsJsonArray("accessors").get(accessorIdx).getAsJsonObject();
        int count = accessor.get("count").getAsInt();
        int componentType = accessor.get("componentType").getAsInt();
        int components = componentCount(accessor.get("type").getAsString());
        boolean normalized = accessor.has("normalized") && accessor.get("normalized").getAsBoolean();

        List<float[]> out = new ArrayList<>(count);
        if (count <= 0) return out;
        if (!accessor.has("bufferView")) {
            // glTF allows accessors with no bufferView: all zeros
            for (int i = 0; i < count; i++) out.add(new float[components]);
            return out;
        }

        JsonObject bufferView = getBufferView(gltf, accessor.get("bufferView").getAsInt());
        int compSize = componentSize(componentType);
        int elementSize = compSize * components;
        int stride = optInt(bufferView, "byteStride", 0);
        if (stride == 0) stride = elementSize;

        int start = binStart + optInt(bufferView, "byteOffset", 0) + optInt(accessor, "byteOffset", 0);
        checkRange(glb, start, stride * (long) (count - 1) + elementSize);

        ByteBuffer bb = ByteBuffer.wrap(glb).order(ByteOrder.LITTLE_ENDIAN);
        for (int i = 0; i < count; i++) {
            int pos = start + i * stride;
            float[] vec = new float[components];
            for (int k = 0; k < components; k++) {
                vec[k] = readComponent(bb, pos + k * compSize, componentType, normalized);
            }
            out.add(vec);
        }
        return out;
    }

    private static int[] readIndices(JsonObject gltf, byte[] glb, int binStart, int accessorIdx) throws IOException {
        JsonObject accessor = gltf.getAsJsonArray("accessors").get(accessorIdx).getAsJsonObject();
        int count = accessor.get("count").getAsInt();
        int componentType = accessor.get("componentType").getAsInt();
        if (count <= 0 || !accessor.has("bufferView")) return new int[0];

        JsonObject bufferView = getBufferView(gltf, accessor.get("bufferView").getAsInt());
        int compSize = componentSize(componentType);
        int stride = optInt(bufferView, "byteStride", 0);
        if (stride == 0) stride = compSize;
        int start = binStart + optInt(bufferView, "byteOffset", 0) + optInt(accessor, "byteOffset", 0);
        checkRange(glb, start, stride * (long) (count - 1) + compSize);

        ByteBuffer bb = ByteBuffer.wrap(glb).order(ByteOrder.LITTLE_ENDIAN);
        int[] out = new int[count];
        for (int i = 0; i < count; i++) {
            int pos = start + i * stride;
            switch (componentType) {
                case TYPE_UNSIGNED_BYTE -> out[i] = bb.get(pos) & 0xFF;
                case TYPE_UNSIGNED_SHORT -> out[i] = bb.getShort(pos) & 0xFFFF;
                case TYPE_UNSIGNED_INT -> out[i] = bb.getInt(pos);
                default -> throw new IOException("Unsupported index type: " + componentType);
            }
        }
        return out;
    }

    private static float readComponent(ByteBuffer bb, int pos, int type, boolean normalized) throws IOException {
        switch (type) {
            case TYPE_FLOAT:
                return bb.getFloat(pos);
            case TYPE_UNSIGNED_BYTE: {
                int v = bb.get(pos) & 0xFF;
                return normalized ? v / 255f : v;
            }
            case TYPE_BYTE: {
                int v = bb.get(pos);
                return normalized ? Math.max(v / 127f, -1f) : v;
            }
            case TYPE_UNSIGNED_SHORT: {
                int v = bb.getShort(pos) & 0xFFFF;
                return normalized ? v / 65535f : v;
            }
            case TYPE_SHORT: {
                int v = bb.getShort(pos);
                return normalized ? Math.max(v / 32767f, -1f) : v;
            }
            case TYPE_UNSIGNED_INT:
                return (float) (bb.getInt(pos) & 0xFFFFFFFFL);
            default:
                throw new IOException("Unsupported component type: " + type);
        }
    }

    private static byte[] readBufferView(JsonObject gltf, byte[] glb, int binStart, int bufferViewIdx) throws IOException {
        JsonObject bufferView = getBufferView(gltf, bufferViewIdx);
        int start = binStart + optInt(bufferView, "byteOffset", 0);
        int length = bufferView.get("byteLength").getAsInt();
        checkRange(glb, start, length);
        byte[] data = new byte[length];
        System.arraycopy(glb, start, data, 0, length);
        return data;
    }

    // ------------------------------------------------------------------
    // Helpers
    // ------------------------------------------------------------------

    private static JsonObject getBufferView(JsonObject gltf, int idx) {
        return gltf.getAsJsonArray("bufferViews").get(idx).getAsJsonObject();
    }

    private static int optInt(JsonObject obj, String key, int def) {
        return obj.has(key) && !obj.get(key).isJsonNull() ? obj.get(key).getAsInt() : def;
    }

    private static int componentCount(String type) throws IOException {
        return switch (type) {
            case "SCALAR" -> 1;
            case "VEC2" -> 2;
            case "VEC3" -> 3;
            case "VEC4" -> 4;
            default -> throw new IOException("Unsupported accessor type: " + type);
        };
    }

    private static int componentSize(int type) throws IOException {
        return switch (type) {
            case TYPE_BYTE, TYPE_UNSIGNED_BYTE -> 1;
            case TYPE_SHORT, TYPE_UNSIGNED_SHORT -> 2;
            case TYPE_UNSIGNED_INT, TYPE_FLOAT -> 4;
            default -> throw new IOException("Unsupported component type: " + type);
        };
    }

    private static void checkRange(byte[] glb, int start, long length) throws IOException {
        if (start < 0 || length < 0 || start + length > glb.length) {
            throw new IOException("The GLB is corrupted (data out of bounds).");
        }
    }

    private static void rejectUnsupportedExtensions(JsonObject gltf) throws IOException {
        if (!gltf.has("extensionsRequired")) return;
        for (JsonElement ext : gltf.getAsJsonArray("extensionsRequired")) {
            String name = ext.getAsString();
            if (name.equals("KHR_draco_mesh_compression") || name.equals("EXT_meshopt_compression")) {
                throw new IOException("This GLB is compressed (" + name + "), which McTo3D does not support yet.");
            }
        }
    }

    private static String detectImageExtension(String mimeType, byte[] bytes) {
        if (mimeType.contains("png")) return ".png";
        if (mimeType.contains("jpeg") || mimeType.contains("jpg")) return ".jpg";
        if (bytes.length > 3 && (bytes[0] & 0xFF) == 0x89 && bytes[1] == 'P' && bytes[2] == 'N' && bytes[3] == 'G') return ".png";
        if (bytes.length > 2 && (bytes[0] & 0xFF) == 0xFF && (bytes[1] & 0xFF) == 0xD8) return ".jpg";
        return ".png";
    }

    private static void deleteOldTextures(File dir, String baseName) {
        for (String ext : new String[]{".png", ".jpg", ".jpeg"}) {
            File old = new File(dir, baseName + ext);
            if (old.exists() && !old.delete()) {
                System.err.println("[McTo3D] Could not delete old texture " + old.getName());
            }
        }
    }

    private static String stripExtension(String name) {
        int dot = name.lastIndexOf('.');
        return dot > 0 ? name.substring(0, dot) : name;
    }

    private static Writer newWriter(File file) throws IOException {
        return new BufferedWriter(new OutputStreamWriter(new FileOutputStream(file), StandardCharsets.UTF_8));
    }
}
