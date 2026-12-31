package net.townymap.boot;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import net.fabricmc.loader.api.FabricLoader;
import net.fabricmc.loader.api.ModContainer;
import net.fabricmc.loader.api.Version;
import net.fabricmc.loader.api.VersionParsingException;
import net.fabricmc.loader.api.metadata.version.VersionPredicate;

/**
 * The builds packed into this jar, one per Minecraft version, each in its own package, and which of them this game
 * needs. tools/combine writes the list into {@value #LIST}.
 *
 * <p>Nothing in this package may touch Minecraft's own classes: their names differ between 1.21.11 and 26.x, and this
 * code runs on all of them. It is compiled for Java 21 for the same reason.
 */
public final class Variants {
    public static final String LIST = "/townymapaddon-variants.txt";

    /** One build: the Minecraft versions it is for, its package, its entry points and the mods it needs. */
    public static final class Variant {
        public final String name;
        public String pkg = "";
        public final List<String> minecraft = new ArrayList<>();
        public final Map<String, String> entrypoints = new LinkedHashMap<>();
        public final Map<String, String> requires = new LinkedHashMap<>();

        Variant(String name) {
            this.name = name;
        }
    }

    private static List<Variant> all;
    private static Variant current;
    private static boolean picked;

    private Variants() {
    }

    public static synchronized List<Variant> all() {
        if (all == null) all = Collections.unmodifiableList(read());
        return all;
    }

    /** The build for the running Minecraft, or null if this jar has none. */
    public static synchronized Variant current() {
        if (!picked) {
            picked = true;
            Version mc = installed("minecraft");
            if (mc != null) {
                for (Variant v : all()) {
                    if (matchesAny(v.minecraft, mc)) {
                        current = v;
                        break;
                    }
                }
            }
        }
        return current;
    }

    /** The running Minecraft version, as Fabric reports it. */
    public static String minecraft() {
        Version mc = installed("minecraft");
        return mc == null ? "?" : mc.getFriendlyString();
    }

    /**
     * What the build needs that is missing or too old, in words, such as
     * "Xaero's World Map 1.47.3 or newer (1.46.0 is installed)". Empty when everything is there.
     *
     * <p>fabric.mod.json can only ask for the loosest of the builds' needs, since one file cannot say "this much on that
     * Minecraft". This is the exact need of the one build that will run.
     */
    public static List<String> problems(Variant v) {
        List<String> out = new ArrayList<>();
        for (Map.Entry<String, String> need : v.requires.entrySet()) {
            Optional<ModContainer> mod = FabricLoader.getInstance().getModContainer(need.getKey());
            String range = words(need.getValue());
            String what = mod.map(m -> m.getMetadata().getName()).orElse(need.getKey()) + (range.isEmpty() ? "" : " " + range);
            if (mod.isEmpty()) {
                out.add(what + " (not installed)");
            } else if (!matchesAny(List.of(need.getValue()), mod.get().getMetadata().getVersion())) {
                out.add(what + " (" + mod.get().getMetadata().getVersion().getFriendlyString() + " is installed)");
            }
        }
        return out;
    }

    /** Makes an object of one of the builds' classes. */
    public static <T> T create(String className, Class<T> type) {
        try {
            Class<?> c = Class.forName(className, true, Variants.class.getClassLoader());
            return type.cast(c.getDeclaredConstructor().newInstance());
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("EarthMC Map Addon could not load " + className, e);
        }
    }

    private static String words(String range) {
        String r = range.trim();
        if (r.equals("*")) return "";
        if (r.startsWith(">=") && !r.contains(" ")) return r.substring(2) + " or newer";
        return r;
    }

    private static Version installed(String id) {
        return FabricLoader.getInstance().getModContainer(id).map(m -> m.getMetadata().getVersion()).orElse(null);
    }

    private static boolean matchesAny(List<String> ranges, Version version) {
        for (String r : ranges) {
            try {
                if (VersionPredicate.parse(r).test(version)) return true;
            } catch (VersionParsingException e) {
                // a range this loader cannot read counts as not matching
            }
        }
        return false;
    }

    private static List<Variant> read() {
        List<Variant> out = new ArrayList<>();
        try (InputStream in = Variants.class.getResourceAsStream(LIST)) {
            if (in == null) return out;
            BufferedReader r = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8));
            Variant v = null;
            for (String line; (line = r.readLine()) != null; ) {
                line = line.trim();
                if (line.isEmpty() || line.startsWith("#")) continue;
                String[] p = line.split(" ", 2);
                String key = p[0];
                String rest = p.length > 1 ? p[1].trim() : "";
                if (key.equals("variant")) {
                    v = new Variant(rest);
                    out.add(v);
                } else if (v == null) {
                    continue;
                } else if (key.equals("package")) {
                    v.pkg = rest;
                } else if (key.equals("minecraft")) {
                    v.minecraft.add(rest);
                } else if (key.equals("entrypoint") || key.equals("requires")) {
                    String[] q = rest.split(" ", 2);
                    if (q.length == 2) (key.equals("entrypoint") ? v.entrypoints : v.requires).put(q[0], q[1].trim());
                }
            }
        } catch (IOException e) {
            throw new IllegalStateException("EarthMC Map Addon could not read " + LIST, e);
        }
        return out;
    }
}
