package net.townymap.util;

import java.util.Arrays;

/**
 * Perceptual colour comparison, for keeping one overlay's colours from reading as another's.
 *
 * <p>Distances are Euclidean in OkLab rather than RGB, because one threshold then means the same
 * thing for a yellow pair as for a blue pair -- in RGB it does not, and a cutoff tuned on one hue
 * misfires on the next.
 *
 * <p>The distance a THRESHOLD belongs on is rarely this one, though. An overlay colour is seen
 * composited, not neat, so {@link #screenDistance} and {@link #standOutOver} are what a legibility rule
 * should ask; {@link #distance} answers the narrower question of how far a colour has moved from the
 * one somebody chose.
 */
public final class ColorContrast {

    private ColorContrast() {
    }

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

    /**
     * How much a wash of {@code rgb} at {@code alpha} changes the ground it is laid over.
     *
     * <p>This is the question an overlay fill actually poses: not "what colour is it" but "can I see
     * that it is there". A translucent wash only shifts the pixel by its own distance from what is
     * already underneath, scaled by its opacity, so a colour close to the ground it covers is invisible
     * however vivid it looks on its own.
     *
     * <p>{@code under} is the layer between the wash and the terrain -- a claim fill at
     * {@code underAlpha} -- or {@code underAlpha} 0 for bare ground. As everywhere here, the backdrop
     * that hides the difference best is the one that decides.
     */
    public static double standOutOver(int rgb, int alpha, int under, int underAlpha) {
        double worst = Double.MAX_VALUE;
        for (int backdrop : BACKDROPS) {
            int layer = underAlpha <= 0 ? backdrop : over(under, underAlpha, backdrop);
            worst = Math.min(worst, distance(over(rgb, alpha, layer), layer));
        }
        return worst;
    }

    /**
     * Colours to try when one has to move, nearest first.
     *
     * <p>Nearest first is the whole point: taking the first candidate that satisfies a constraint is
     * then the smallest change that satisfies it, so a colour gives up as little of its identity as the
     * situation demands. Hue turns at the original lightness and chroma come first because they keep a
     * colour recognisably itself; chroma and lightness follow, since a near-grey has no hue to turn and
     * a colour boxed in on the wheel may still escape by getting lighter or darker.
     *
     * <p>Deliberately a bounded grid rather than a fine sweep. Callers test each candidate against every
     * claim colour and backdrop in play, so the cost of this list is paid many times over, and the
     * nearest-first ordering means a finer grid would mostly refine answers that were already good
     * enough.
     */
    public static int[] nearbyColors(int rgb) {
        double[] lch = toLch(rgb);
        int[] buffer = new int[320];
        int n = 0;
        for (double lightness : new double[]{0, 0.10, -0.10, 0.22, -0.22}) {
            for (double chroma : new double[]{0, 0.07, 0.14, -0.07}) {
                for (int degrees = 0; degrees <= 180; degrees += 30) {
                    for (int sign = 1; sign >= -1; sign -= 2) {
                        if (n >= buffer.length) break;
                        buffer[n++] = fromLch(lch[0] + lightness,
                                Math.max(0.0, Math.min(0.40, lch[1] + chroma)),
                                lch[2] + Math.toRadians(sign * degrees));
                        if (degrees == 0 || degrees == 180) break;   // no second sign to try
                    }
                }
            }
        }
        int[] unique = new int[n];
        int kept = 0;
        for (int i = 0; i < n; i++) {
            if (buffer[i] == rgb) continue;
            boolean seen = false;
            for (int j = 0; j < kept; j++) if (unique[j] == buffer[i]) { seen = true; break; }
            if (!seen) unique[kept++] = buffer[i];
        }
        Integer[] boxed = new Integer[kept];
        for (int i = 0; i < kept; i++) boxed[i] = unique[i];
        Arrays.sort(boxed, (a, b) -> {
            int cmp = Double.compare(distance(a, rgb), distance(b, rgb));
            return cmp != 0 ? cmp : Integer.compare(a, b);
        });
        int[] out = new int[kept];
        for (int i = 0; i < kept; i++) out[i] = boxed[i];
        return out;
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
}
