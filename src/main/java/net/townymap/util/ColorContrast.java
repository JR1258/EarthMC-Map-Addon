package net.townymap.util;

/**
 * Perceptual colour comparison, for keeping one overlay's colours from reading as another's.
 *
 * <p>Distances are Euclidean in OkLab rather than RGB, because one threshold then means the same
 * thing for a yellow pair as for a blue pair -- in RGB it does not, and a cutoff tuned on one hue
 * misfires on the next. Calibrated against the chunk counter's own palette: its closest pair
 * (yellow/orange) is 0.153 apart and plainly reads as two colours, so {@link #SAME_COLOR} sits just
 * under that.
 */
public final class ColorContrast {

    private ColorContrast() {
    }

    /**
     * Below this distance two fills read as the same colour.
     *
     * <p>Deliberately under the counter palette's own closest pair (0.153), so a palette that was
     * chosen to be distinguishable is never judged indistinguishable by its own rule.
     */
    public static final double SAME_COLOR = 0.13;

    /** Perceptual distance between two {@code 0xRRGGBB} colours. 0 is identical; sRGB spans ~1.2. */
    public static double distance(int rgbA, int rgbB) {
        double[] a = oklab(rgbA);
        double[] b = oklab(rgbB);
        double dl = a[0] - b[0];
        double da = a[1] - b[1];
        double db = a[2] - b[2];
        return Math.sqrt(dl * dl + da * da + db * db);
    }

    /** OkLab {@code (L, a, b)} for a {@code 0xRRGGBB} colour -- Bjorn Ottosson's sRGB matrices. */
    public static double[] oklab(int rgb) {
        double r = linear((rgb >> 16) & 0xFF);
        double g = linear((rgb >> 8) & 0xFF);
        double b = linear(rgb & 0xFF);
        double l = Math.cbrt(0.4122214708 * r + 0.5363325363 * g + 0.0514459929 * b);
        double m = Math.cbrt(0.2119034982 * r + 0.6806995451 * g + 0.1073969566 * b);
        double s = Math.cbrt(0.0883024619 * r + 0.2817188376 * g + 0.6299787005 * b);
        return new double[]{
                0.2104542553 * l + 0.7936177850 * m - 0.0040720468 * s,
                1.9779984951 * l - 2.4285922050 * m + 0.4505937099 * s,
                0.0259040371 * l + 0.7827717662 * m - 0.8086757660 * s,
        };
    }

    private static double linear(int channel) {
        double c = channel / 255.0;
        return c <= 0.04045 ? c / 12.92 : Math.pow((c + 0.055) / 1.055, 2.4);
    }

    /**
     * Alpha-composites {@code rgb} over {@code backdrop} -- what the eye actually receives.
     *
     * <p>An overlay colour is never seen neat. The fill goes down at about a quarter opacity and the
     * outline at about two thirds, so most of what reaches the screen is the map underneath, and a pair
     * of source colours that measure far apart can land almost on top of each other once composited.
     */
    public static int over(int rgb, int alpha, int backdrop) {
        double a = (alpha & 0xFF) / 255.0;
        int out = 0;
        for (int shift = 16; shift >= 0; shift -= 8) {
            double c = ((rgb >> shift) & 0xFF) * a + ((backdrop >> shift) & 0xFF) * (1 - a);
            out |= clamp255((int) Math.round(c)) << shift;
        }
        return out;
    }

    /**
     * The backdrops a claim is judged against: a dark, a mid and a light map.
     *
     * <p>Terrain cannot be sampled -- squaremap tiles keep only a GL handle and Xaero's imagery is off
     * limits -- so the next best thing is to require the separation to hold over the whole range the map
     * can be, rather than over one assumed grey.
     */
    private static final int[] BACKDROPS = {0x303030, 0x7F7F7F, 0xC0C0C0};

    /**
     * Perceptual distance between two overlay colours as they appear ON the map at {@code alpha},
     * taking the backdrop that hides the difference best.
     *
     * <p>This, not {@link #distance}, is what a legibility threshold belongs on: one number then means
     * the same thing for a near-opaque outline as for a wash of fill, instead of being 4x stricter on
     * whichever of the two happens to be more transparent.
     */
    public static double screenDistance(int rgbA, int rgbB, int alpha) {
        double worst = Double.MAX_VALUE;
        for (int backdrop : BACKDROPS) {
            worst = Math.min(worst, distance(over(rgbA, alpha, backdrop), over(rgbB, alpha, backdrop)));
        }
        return worst;
    }

    /** {@code 0xRRGGBB} for an OkLab triple, clamped back into sRGB. Inverse of {@link #oklab}. */
    public static int fromOklab(double lightness, double a, double b) {
        double l_ = lightness + 0.3963377774 * a + 0.2158037573 * b;
        double m_ = lightness - 0.1055613458 * a - 0.0638541728 * b;
        double s_ = lightness - 0.0894841775 * a - 1.2914855480 * b;
        double l = l_ * l_ * l_;
        double m = m_ * m_ * m_;
        double s = s_ * s_ * s_;
        return (encode(4.0767416621 * l - 3.3077115913 * m + 0.2309699292 * s) << 16)
                | (encode(-1.2684380046 * l + 2.6097574011 * m - 0.3413193965 * s) << 8)
                | encode(-0.0041960863 * l - 0.7034186147 * m + 1.7076147010 * s);
    }

    /** OkLCh {@code (lightness, chroma, hue-radians)} -- OkLab in polar form, where a hue turn is a
     *  rotation and "how colourful" is one number instead of two. */
    public static double[] toLch(int rgb) {
        double[] lab = oklab(rgb);
        return new double[]{lab[0], Math.hypot(lab[1], lab[2]), Math.atan2(lab[2], lab[1])};
    }

    /** {@code 0xRRGGBB} for an OkLCh triple. Out-of-gamut values clamp, which costs a little chroma. */
    public static int fromLch(double lightness, double chroma, double hue) {
        return fromOklab(Math.max(0.0, Math.min(1.0, lightness)),
                chroma * Math.cos(hue), chroma * Math.sin(hue));
    }

    private static int encode(double linear) {
        double c = Math.max(0.0, Math.min(1.0, linear));
        double srgb = c <= 0.0031308 ? c * 12.92 : 1.055 * Math.pow(c, 1 / 2.4) - 0.055;
        return clamp255((int) Math.round(srgb * 255.0));
    }

    private static int clamp255(int v) {
        return v < 0 ? 0 : Math.min(v, 255);
    }

    /**
     * Scales all three channels up until the strongest hits 255.
     *
     * <p>Keeps the hue and the relative channel mix exactly as they were -- it only stops a mid-tone
     * sinking into Minecraft's own terrain, which is what an overlay line drawn over Xaero's imagery
     * needs and what one drawn over flat squaremap tiles does not. Clamping channels one at a time, or
     * mixing toward white, would both shift the hue instead.
     */
    public static int atFullBrightness(int rgb) {
        int r = (rgb >> 16) & 0xFF;
        int g = (rgb >> 8) & 0xFF;
        int b = rgb & 0xFF;
        int peak = Math.max(r, Math.max(g, b));
        if (peak <= 0) return rgb;
        return ((r * 255 / peak) << 16) | ((g * 255 / peak) << 8) | (b * 255 / peak);
    }

    /**
     * A hue-wheel colour in the same light, clearly-chromatic family as the counter's palette, so a
     * group pushed off its default still looks like it belongs to the same set of controls.
     */
    public static int wheel(int degrees) {
        return hsv(degrees, 0.62f, 1.0f);
    }

    /** HSV to {@code 0xRRGGBB}. Hue in degrees, saturation and value in 0..1. */
    public static int hsv(int degrees, float saturation, float value) {
        float h = Math.floorMod(degrees, 360) / 60.0f;
        int sector = (int) h;
        float f = h - sector;
        float p = value * (1 - saturation);
        float q = value * (1 - saturation * f);
        float t = value * (1 - saturation * (1 - f));
        float r;
        float g;
        float b;
        switch (sector % 6) {
            case 0 -> { r = value; g = t; b = p; }
            case 1 -> { r = q; g = value; b = p; }
            case 2 -> { r = p; g = value; b = t; }
            case 3 -> { r = p; g = q; b = value; }
            case 4 -> { r = t; g = p; b = value; }
            default -> { r = value; g = p; b = q; }
        }
        return ((int) (r * 255) << 16) | ((int) (g * 255) << 8) | (int) (b * 255);
    }
}
