package net.townymap.util;

import net.townymap.model.TownData;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Pushes neighbouring claims off each other's colour, so a border between two of them is visible.
 *
 * <p>squaremap hands every town the colour its nation chose, and nothing stops two nations that share a
 * border from choosing the same one. EarthMC has 5,800 towns in 149 colour schemes, and among the pairs
 * of schemes that actually touch, two dozen are indistinguishable on screen -- two 400-town nations
 * side by side both filling pure red, with only a hairline between them. The map is then wrong about the
 * thing it exists to show: where one territory ends and the next begins.
 *
 * <p>Three decisions make this safe to leave on:
 *
 * <ul>
 *   <li><b>The unit is a colour scheme, not a town.</b> Towns sharing a scheme are a nation, and they
 *       are <i>meant</i> to match, so a scheme moves as one and towns that already looked related still
 *       do. It also shrinks the problem from 5,800 shapes to 149 colours.</li>
 *   <li><b>The threshold is on the composited colour.</b> A fill lands at about a quarter opacity, so
 *       three quarters of what the eye gets is the map underneath; judging the raw colours would call a
 *       pair separated while the screen showed one wash. See {@link ColorContrast#screenDistance}.</li>
 *   <li><b>The bigger scheme keeps its colour.</b> A nation's colour is its identity, so the smaller
 *       neighbour is the one that gives way, and only ever by the smallest step that clears.</li>
 * </ul>
 *
 * <p>Measured against the live map: of 593 neighbouring pairs of schemes, 24 were confusable on the
 * fill and 30 on the outline (20 of those on the minimap, which boosts outlines). All of them separate,
 * by moving 44 of the 149 schemes -- most by a nudge, a few by a real step. The other 105 schemes, and
 * every pair that already read apart, are left exactly as the server published them. The whole pass is
 * ~50 ms on 5,800 towns, on the fetch thread, once per refresh.
 */
public final class ClaimColorSeparator {

    private ClaimColorSeparator() {
    }

    /**
     * How far apart two claims must look once composited, as {@link ColorContrast#screenDistance}
     * measures it.
     *
     * <p>The outline needs the wider margin despite being the more opaque of the two: it is one pixel of
     * line, and a colour judged on a hairline needs more separation than one judged on a whole
     * territory. Both numbers come from sweeping the real map -- each is the smallest value that leaves
     * no confusable neighbouring pair behind, and going further only recolours more of the map to fix
     * pairs that were already distinct.
     */
    private static final double FILL_THRESHOLD = 0.035;
    private static final double OUTLINE_THRESHOLD = 0.060;

    /** The opacities claims are actually drawn at, so the thresholds above mean what they say. Fixed
     *  rather than read from the opacity sliders: which colours clash is a property of the data, and
     *  should not shift under a user nudging how strong the fills look. */
    private static final int FILL_ALPHA = 64;
    private static final int OUTLINE_ALPHA = 165;

    /** How close two claims must be to be worth separating: 8 chunks, the same neighbourhood the chunk
     *  counter uses. Claims further apart than this never read as one territory. */
    private static final int MARGIN_BLOCKS = 128;
    /** Side of the buckets claims are stamped into to find their neighbours, in blocks. */
    private static final int CELL_BLOCKS = 256;

    /** Past this many distinct colour schemes the map is already telling them apart by colour, and there
     *  is nothing for this pass to fix. Also the bound that keeps the pairwise work small. */
    private static final int MAX_SCHEMES = 1024;
    /** A town with a far-flung outpost has a huge, mostly empty bounding box. Stamping is per ring for
     *  that reason; this catches whatever is left. */
    private static final int MAX_CELLS_PER_RING = 4096;

    /** Hue turns tried first, in degrees: the smallest change that keeps the colour's own lightness. */
    private static final int HUE_STEP = 10;
    /** A near-grey cannot be turned on the hue wheel, so it is given some colour to turn instead. */
    private static final double CHROMA_FLOOR = 0.07;

    /**
     * The same towns, with any colour scheme that was confusable with a neighbour's moved off it.
     *
     * <p>Returns the list it was given, unchanged and identical, when nothing needs to move -- which
     * matters, because the renderer reuses town objects it recognises and re-bakes the outline tiles for
     * the ones it does not.
     */
    public static List<TownData> separate(List<TownData> towns) {
        if (towns == null || towns.size() < 2) return towns;

        Map<Long, Integer> schemeIds = new HashMap<>();
        int[] schemeOf = new int[towns.size()];
        List<int[]> schemes = new ArrayList<>();   // {outline, fill, townCount}
        for (int i = 0; i < towns.size(); i++) {
            TownData town = towns.get(i);
            int outline = town.rgbColor() & 0xFFFFFF;
            int fill = town.fillRgbColor() & 0xFFFFFF;
            long key = ((long) outline << 24) | fill;
            Integer id = schemeIds.get(key);
            if (id == null) {
                if (schemes.size() >= MAX_SCHEMES) return towns;
                id = schemes.size();
                schemeIds.put(key, id);
                schemes.add(new int[]{outline, fill, 0});
            }
            schemeOf[i] = id;
            schemes.get(id)[2]++;
        }
        int count = schemes.size();
        if (count < 2) return towns;

        List<Set<Integer>> neighbours = neighbours(towns, schemeOf, count);

        int[] outlines = new int[count];
        int[] fills = new int[count];
        int[] sizes = new int[count];
        for (int i = 0; i < count; i++) {
            outlines[i] = schemes.get(i)[0];
            fills[i] = schemes.get(i)[1];
            sizes[i] = schemes.get(i)[2];
        }
        int[] newOutlines = assign(outlines, sizes, neighbours, OUTLINE_ALPHA, OUTLINE_THRESHOLD, true);
        int[] newFills = assign(fills, sizes, neighbours, FILL_ALPHA, FILL_THRESHOLD, false);

        if (Arrays.equals(outlines, newOutlines) && Arrays.equals(fills, newFills)) return towns;

        List<TownData> out = new ArrayList<>(towns.size());
        for (int i = 0; i < towns.size(); i++) {
            TownData town = towns.get(i);
            int scheme = schemeOf[i];
            if (newOutlines[scheme] == outlines[scheme] && newFills[scheme] == fills[scheme]) {
                out.add(town);   // identical object, so this town's baked tiles stand
            } else {
                out.add(town.withColors(newOutlines[scheme], newFills[scheme]));
            }
        }
        return out;
    }

    /**
     * Which colour schemes come within {@link #MARGIN_BLOCKS} of each other.
     *
     * <p>Stamped per ring rather than per town: a town's rings are its separate claim blobs, and a town
     * with a distant outpost has a bounding box spanning everything in between, nearly all of it
     * somebody else's land.
     */
    private static List<Set<Integer>> neighbours(List<TownData> towns, int[] schemeOf, int count) {
        Map<Long, int[]> cells = new HashMap<>();
        for (int i = 0; i < towns.size(); i++) {
            int scheme = schemeOf[i];
            for (int[][] ring : towns.get(i).polygonRings()) {
                int minX = Integer.MAX_VALUE;
                int maxX = Integer.MIN_VALUE;
                int minZ = Integer.MAX_VALUE;
                int maxZ = Integer.MIN_VALUE;
                for (int[] point : ring) {
                    if (point.length < 2) continue;
                    minX = Math.min(minX, point[0]);
                    maxX = Math.max(maxX, point[0]);
                    minZ = Math.min(minZ, point[1]);
                    maxZ = Math.max(maxZ, point[1]);
                }
                if (minX == Integer.MAX_VALUE) continue;
                int cx0 = Math.floorDiv(minX - MARGIN_BLOCKS, CELL_BLOCKS);
                int cx1 = Math.floorDiv(maxX + MARGIN_BLOCKS, CELL_BLOCKS);
                int cz0 = Math.floorDiv(minZ - MARGIN_BLOCKS, CELL_BLOCKS);
                int cz1 = Math.floorDiv(maxZ + MARGIN_BLOCKS, CELL_BLOCKS);
                if ((long) (cx1 - cx0 + 1) * (cz1 - cz0 + 1) > MAX_CELLS_PER_RING) continue;
                for (int cx = cx0; cx <= cx1; cx++) {
                    for (int cz = cz0; cz <= cz1; cz++) {
                        long key = ((long) cx << 32) ^ (cz & 0xFFFFFFFFL);
                        cells.merge(key, new int[]{scheme}, ClaimColorSeparator::addScheme);
                    }
                }
            }
        }

        List<Set<Integer>> out = new ArrayList<>(count);
        for (int i = 0; i < count; i++) out.add(new HashSet<>());
        for (int[] present : cells.values()) {
            for (int a = 0; a < present.length; a++) {
                for (int b = a + 1; b < present.length; b++) {
                    out.get(present[a]).add(present[b]);
                    out.get(present[b]).add(present[a]);
                }
            }
        }
        return out;
    }

    /** Appends one scheme to a cell's list unless it is already there. Cells hold a handful each. */
    private static int[] addScheme(int[] existing, int[] added) {
        for (int scheme : existing) if (scheme == added[0]) return existing;
        int[] grown = Arrays.copyOf(existing, existing.length + 1);
        grown[existing.length] = added[0];
        return grown;
    }

    /**
     * Picks one channel's colour for every scheme.
     *
     * <p>Two passes, because one is not enough. A single greedy sweep lets the first scheme that has to
     * move take a colour out from under a neighbour that was perfectly readable, and that neighbour then
     * displaces the next -- one clash cascading through the palette. So every scheme already clear of all
     * its neighbours is pinned FIRST, and only then do the rest move, biggest first, around colours that
     * are already fixed.
     */
    private static int[] assign(int[] base, int[] sizes, List<Set<Integer>> neighbours,
                                int alpha, double threshold, boolean boosted) {
        int count = base.length;
        int[] out = new int[count];
        boolean[] settled = new boolean[count];
        for (int g = 0; g < count; g++) {
            if (clears(base[g], base, neighbours.get(g), alpha, threshold, boosted)) {
                out[g] = base[g];
                settled[g] = true;
            }
        }

        Integer[] order = new Integer[count];
        for (int g = 0; g < count; g++) order[g] = g;
        // Biggest first, so a nation that owns a region keeps its colour; ties broken on the colour
        // itself purely so the result does not depend on map order.
        Arrays.sort(order, (a, b) -> sizes[a] != sizes[b] ? Integer.compare(sizes[b], sizes[a])
                : Integer.compare(base[a], base[b]));

        for (int g : order) {
            if (settled[g]) continue;
            Set<Integer> adjacent = neighbours.get(g);
            // Settled neighbours are a hard constraint; the rest are a soft one, scored but not
            // required. Leaving the unsettled ones out of the hard set is what lets the biggest scheme
            // in a clashing group keep its own colour and make the smaller ones move instead.
            int[] hard = colorsOf(adjacent, out, settled, true, base);
            int[] soft = colorsOf(adjacent, out, settled, false, base);
            if (nearest(base[g], hard, alpha, boosted) >= threshold) {
                out[g] = base[g];
                settled[g] = true;
                continue;
            }
            int clearsBoth = -1;
            int clearsHard = -1;
            int best = base[g];
            double bestScore = -1.0;
            // Candidates come in order of how far they are from the colour the server chose, so the
            // first one that works is the smallest change that works.
            for (int candidate : candidates(base[g])) {
                double hardScore = nearest(candidate, hard, alpha, boosted);
                if (hardScore >= threshold) {
                    if (clearsHard < 0) clearsHard = candidate;
                    if (nearest(candidate, soft, alpha, boosted) >= threshold) {
                        clearsBoth = candidate;
                        break;
                    }
                }
                double score = Math.min(hardScore, nearest(candidate, soft, alpha, boosted));
                if (score > bestScore) {
                    bestScore = score;
                    best = candidate;
                }
            }
            // Nothing clears only in a region crowded enough that no colour is free; the best compromise
            // still beats sitting on a neighbour's exact colour.
            out[g] = clearsBoth >= 0 ? clearsBoth : clearsHard >= 0 ? clearsHard : best;
            settled[g] = true;
        }
        return out;
    }

    private static boolean clears(int rgb, int[] base, Set<Integer> adjacent,
                                  int alpha, double threshold, boolean boosted) {
        for (int other : adjacent) {
            if (separation(rgb, base[other], alpha, boosted) < threshold) return false;
        }
        return true;
    }

    /**
     * How far apart two colours stay across every way the map draws them.
     *
     * <p>The minimap pushes a town outline to full brightness when it sits on Xaero's own terrain rather
     * than on flat squaremap tiles, and that normalisation collapses colours that differ mainly in
     * lightness -- a dark red and a mid red both arrive at pure red. Measuring 14 of the pairs this pass
     * had just separated as confusable again on the minimap, so the outline has to clear in both states,
     * and the weaker of the two is the one that decides.
     */
    private static double separation(int rgbA, int rgbB, int alpha, boolean boosted) {
        double flat = ColorContrast.screenDistance(rgbA, rgbB, alpha);
        if (!boosted) return flat;
        return Math.min(flat, ColorContrast.screenDistance(ColorContrast.atFullBrightness(rgbA),
                ColorContrast.atFullBrightness(rgbB), alpha));
    }

    /** The colours of the settled (or unsettled) neighbours, which is what a candidate is judged on. */
    private static int[] colorsOf(Set<Integer> adjacent, int[] out, boolean[] settled,
                                  boolean wantSettled, int[] base) {
        int n = 0;
        for (int other : adjacent) if (settled[other] == wantSettled) n++;
        int[] colors = new int[n];
        int at = 0;
        for (int other : adjacent) {
            if (settled[other] == wantSettled) colors[at++] = wantSettled ? out[other] : base[other];
        }
        return colors;
    }

    private static double nearest(int rgb, int[] others, int alpha, boolean boosted) {
        double worst = Double.MAX_VALUE;
        for (int other : others) worst = Math.min(worst, separation(rgb, other, alpha, boosted));
        return worst;
    }

    /**
     * Where a colour could move to, nearest first.
     *
     * <p>Turning the hue at the original lightness and chroma comes first, because it is the change that
     * keeps a colour recognisably itself -- a mid blue becomes a mid teal, not a different brightness of
     * blue. A near-grey has no hue to turn, so it is offered some chroma to turn instead; white fill is
     * the case that needs this, since dropping it to grey measures as a change and then composites back
     * to the same wash. Lightness steps come last, as the thing to try when hue alone cannot escape.
     */
    private static int[] candidates(int rgb) {
        double[] lch = ColorContrast.toLch(rgb);
        double lightness = lch[0];
        double chroma = lch[1];
        double hue = lch[2];

        int[] buffer = new int[256];
        int n = 0;
        for (int degrees = HUE_STEP; degrees <= 180; degrees += HUE_STEP) {
            for (int sign = 1; sign >= -1; sign -= 2) {
                n = append(buffer, n, ColorContrast.fromLch(lightness, chroma,
                        hue + Math.toRadians(sign * degrees)));
            }
        }
        for (double lift = CHROMA_FLOOR; lift <= CHROMA_FLOOR * 3 + 1e-9; lift += CHROMA_FLOOR) {
            if (chroma >= lift * 0.9) continue;
            for (int degrees = 0; degrees < 360; degrees += 20) {
                n = append(buffer, n, ColorContrast.fromLch(lightness, lift, Math.toRadians(degrees)));
            }
        }
        for (double step : new double[]{0.10, -0.10, 0.20, -0.20, 0.30, -0.30}) {
            n = append(buffer, n, ColorContrast.fromLch(lightness + step, chroma, hue));
            for (int degrees = 0; degrees < 360; degrees += 45) {
                n = append(buffer, n, ColorContrast.fromLch(lightness + step,
                        Math.max(chroma, CHROMA_FLOOR), hue + Math.toRadians(degrees)));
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
        unique = Arrays.copyOf(unique, kept);
        // Sorted on the neat colours, not the composited ones: "how far did this town's colour move"
        // is a question about the colour the server chose, not about one backdrop it happens to sit on.
        Integer[] boxed = new Integer[kept];
        for (int i = 0; i < kept; i++) boxed[i] = unique[i];
        Arrays.sort(boxed, (a, b) -> {
            int cmp = Double.compare(ColorContrast.distance(a, rgb), ColorContrast.distance(b, rgb));
            return cmp != 0 ? cmp : Integer.compare(a, b);
        });
        for (int i = 0; i < kept; i++) unique[i] = boxed[i];
        return unique;
    }

    private static int append(int[] buffer, int n, int value) {
        if (n >= buffer.length) return n;
        buffer[n] = value;
        return n + 1;
    }
}
