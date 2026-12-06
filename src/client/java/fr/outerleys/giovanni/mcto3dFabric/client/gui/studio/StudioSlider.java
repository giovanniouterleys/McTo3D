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

import net.minecraft.client.gui.widget.SliderWidget;
import net.minecraft.text.Text;

import java.util.function.DoubleConsumer;
import java.util.function.DoubleFunction;

/** A slider with a real range, a step and a label computed from the value. */
public class StudioSlider extends SliderWidget {

    private final double min, max, step;
    private final DoubleFunction<Text> label;
    private final DoubleConsumer onChange;

    public StudioSlider(int x, int y, int width, int height, double min, double max, double step, double value,
                        DoubleFunction<Text> label, DoubleConsumer onChange) {
        super(x, y, width, height, Text.empty(), (Math.max(min, Math.min(max, value)) - min) / (max - min));
        this.min = min;
        this.max = max;
        this.step = step;
        this.label = label;
        this.onChange = onChange;
        updateMessage();
    }

    public double get() {
        double v = min + value * (max - min);
        v = Math.round(v / step) * step;
        return Math.max(min, Math.min(max, v));
    }

    @Override
    protected void updateMessage() {
        setMessage(label.apply(get()));
    }

    @Override
    protected void applyValue() {
        onChange.accept(get());
    }
}
