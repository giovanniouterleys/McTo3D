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

/**
 * Color helpers.
 *
 * Colors are averaged in linear light (like real light mixing) and compared in OKLab,
 * a color space where the distance between two colors matches what the eye perceives.
 * Comparing raw RGB values (or HSB) makes greens look too close and browns too far apart.
 */
public final class ColorMath {

    private ColorMath() {}

    private static final float[] SRGB_TO_LINEAR = new float[256];
    static {
        for (int i = 0; i < 256; i++) {
            double c = i / 255.0;
            SRGB_TO_LINEAR[i] = (float) (c <= 0.04045 ? c / 12.92 : Math.pow((c + 0.055) / 1.055, 2.4));
        }
    }

    public static float toLinear(int srgb8) {
        return SRGB_TO_LINEAR[srgb8 & 0xFF];
    }

    public static int toSrgb8(double linear) {
        double c = Math.max(0.0, Math.min(1.0, linear));
        double s = c <= 0.0031308 ? c * 12.92 : 1.055 * Math.pow(c, 1.0 / 2.4) - 0.055;
        return (int) Math.round(s * 255.0);
    }

    public static int r(int rgb) { return (rgb >> 16) & 0xFF; }
    public static int g(int rgb) { return (rgb >> 8) & 0xFF; }
    public static int b(int rgb) { return rgb & 0xFF; }

    public static int rgb(int r, int g, int b) {
        return ((r & 0xFF) << 16) | ((g & 0xFF) << 8) | (b & 0xFF);
    }

    /** sRGB (0xRRGGBB) to OKLab {L, a, b}. */
    public static float[] toOklab(int rgb) {
        return linearToOklab(toLinear(r(rgb)), toLinear(g(rgb)), toLinear(b(rgb)));
    }

    public static float[] linearToOklab(double lr, double lg, double lb) {
        double l = 0.4122214708 * lr + 0.5363325363 * lg + 0.0514459929 * lb;
        double m = 0.2119034982 * lr + 0.6806995451 * lg + 0.1073969566 * lb;
        double s = 0.0883024619 * lr + 0.2817188376 * lg + 0.6299787005 * lb;
        double l_ = Math.cbrt(l), m_ = Math.cbrt(m), s_ = Math.cbrt(s);
        return new float[]{
                (float) (0.2104542553 * l_ + 0.7936177850 * m_ - 0.0040720468 * s_),
                (float) (1.9779984951 * l_ - 2.4285922050 * m_ + 0.4505937099 * s_),
                (float) (0.0259040371 * l_ + 0.7827717662 * m_ - 0.8086757660 * s_)
        };
    }

    /** OKLab {L, a, b} back to sRGB 0xRRGGBB. */
    public static int oklabToRgb(float[] lab) {
        double l_ = lab[0] + 0.3963377774 * lab[1] + 0.2158037573 * lab[2];
        double m_ = lab[0] - 0.1055613458 * lab[1] - 0.0638541728 * lab[2];
        double s_ = lab[0] - 0.0894841775 * lab[1] - 1.2914855480 * lab[2];
        double l = l_ * l_ * l_, m = m_ * m_ * m_, s = s_ * s_ * s_;
        double lr = 4.0767416621 * l - 3.3077115913 * m + 0.2309699292 * s;
        double lg = -1.2684380046 * l + 2.6097574011 * m - 0.3413193965 * s;
        double lb = -0.0041960863 * l - 0.7034186147 * m + 1.7076147010 * s;
        return rgb(toSrgb8(lr), toSrgb8(lg), toSrgb8(lb));
    }

    /** Squared perceptual distance. */
    public static double dist2(float[] a, float[] b) {
        double dl = a[0] - b[0], da = a[1] - b[1], db = a[2] - b[2];
        return dl * dl + da * da + db * db;
    }

    public static String hex(int rgb) {
        return String.format("#%06X", rgb & 0xFFFFFF);
    }

    /** Parses "#RRGGBB" or "RRGGBB". */
    public static int parseHex(String hex) {
        String h = hex.trim();
        if (h.startsWith("#")) h = h.substring(1);
        if (h.length() != 6) throw new IllegalArgumentException("Bad color: " + hex);
        return Integer.parseInt(h, 16);
    }

    /** A short human name for a color, used to label the parts in the slicer. */
    public static String name(int rgb) {
        float[] hsl = toHsl(rgb);
        float h = hsl[0], s = hsl[1], l = hsl[2];

        if (l < 0.12f) return "Black";
        if (l > 0.90f && s < 0.35f) return "White";
        if (s < 0.12f) return l < 0.45f ? "Dark gray" : "Light gray";

        // browns and beiges: orange/yellow hues that are dark or desaturated
        if (h >= 15 && h < 55) {
            if (l < 0.50f) return "Brown";
            if (s < 0.45f) return "Beige";
        }
        String base;
        if (h < 15 || h >= 345) base = "Red";
        else if (h < 40) base = "Orange";
        else if (h < 65) base = "Yellow";
        else if (h < 160) base = "Green";
        else if (h < 195) base = "Cyan";
        else if (h < 255) base = "Blue";
        else if (h < 290) base = "Purple";
        else base = "Pink";

        if (l < 0.30f) return "Dark " + base.toLowerCase();
        if (l > 0.72f) return "Light " + base.toLowerCase();
        return base;
    }

    /** {hue 0-360, saturation 0-1, lightness 0-1}. */
    public static float[] toHsl(int rgb) {
        float r = r(rgb) / 255f, g = g(rgb) / 255f, b = b(rgb) / 255f;
        float max = Math.max(r, Math.max(g, b)), min = Math.min(r, Math.min(g, b));
        float l = (max + min) / 2f, h = 0f, s = 0f;
        float d = max - min;
        if (d > 1e-6f) {
            s = l > 0.5f ? d / (2f - max - min) : d / (max + min);
            if (max == r) h = ((g - b) / d + (g < b ? 6f : 0f));
            else if (max == g) h = ((b - r) / d + 2f);
            else h = ((r - g) / d + 4f);
            h *= 60f;
        }
        return new float[]{h, s, l};
    }
}
