package org.skaldpdf.layout.canvas;

import org.skaldpdf.colors.Color;
import org.skaldpdf.colors.ColorConstants;

import java.util.Objects;

public final class SolidLine {
    private final float lineWidth;
    private final Color color;

    public SolidLine() {
        this(1f);
    }

    public SolidLine(float lineWidth) {
        this(lineWidth, ColorConstants.BLACK);
    }

    public SolidLine(float lineWidth, Color color) {
        if (lineWidth < 0 || !Float.isFinite(lineWidth)) {
            throw new IllegalArgumentException("Line width must be non-negative and finite");
        }
        this.lineWidth = lineWidth;
        this.color = Objects.requireNonNull(color, "color");
    }

    public float lineWidth() {
        return lineWidth;
    }

    public Color color() {
        return color;
    }
}
