import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.commons.ClassRemapper;
import org.objectweb.asm.commons.Remapper;

/**
 * Makes ONE mod jar that runs on every Minecraft version we have a build for.
 *
 * <pre>java -cp ASM:ASM-COMMONS:GSON Combine.java OUT.jar BOOT_CLASSES_DIR BUILD.jar...</pre>
 *
 * (tools/combine/combine.sh finds those libraries and compiles the boot classes first.)
 *
 * <p>Every build keeps its own compiled code, moved into its own package (net/townymap/... becomes
 * net/townymap/v26_4/... and so on), and its own mixin config, which net.townymap.boot.MixinGate switches on only on
 * that build's Minecraft. The boot classes in net/townymap/boot pick the build when the game starts. Fabric sees one
 * plain mod, so it never has to choose between builds. Nested builds made Fabric do that, and when something else
 * stopped the game it named a random wrong build of ours as a second reason.
 */
public class Combine {
    static final String OURS = "net/townymap/";
    static final String BOOT = OURS + "boot/";
    static final String VARIANTS = "townymapaddon-variants.txt";
    static final Gson GSON = new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create();
    static final LocalDateTime FIXED_TIME = LocalDateTime.of(1980, 2, 1, 0, 0);

    record Build(Path file, JsonObject meta, Map<String, byte[]> entries, String name, String variant,
                 List<String> minecraft, String mixinConfig) {
    }

    public static void main(String[] args) throws Exception {
        if (args.length < 3) {
            System.err.println("usage: java Combine.java OUT.jar BOOT_CLASSES_DIR BUILD.jar...");
            System.exit(2);
        }
        Path out = Path.of(args[0]).toAbsolutePath();
        Path boot = Path.of(args[1]);
        List<Build> builds = new ArrayList<>();
        for (int i = 2; i < args.length; i++) builds.add(read(Path.of(args[i])));
        builds.sort((x, y) -> compareVersions(x.name(), y.name()));
        check(builds);

        TreeMap<String, byte[]> files = new TreeMap<>();
        Map<String, String> firstFrom = new HashMap<>();
        Map<String, Integer> classCounts = new LinkedHashMap<>();
        for (Build b : builds) {
            int classes = 0;
            for (Map.Entry<String, byte[]> e : b.entries().entrySet()) {
                String name = e.getKey();
                byte[] data = e.getValue();
                if (name.equals("fabric.mod.json") || name.equalsIgnoreCase("META-INF/MANIFEST.MF")) continue;
                if (name.equals(b.mixinConfig())) {
                    files.put(mixinConfigName(b), mixinConfig(data, b));
                } else if (name.startsWith(OURS)) {
                    if (name.startsWith(BOOT)) throw new IllegalStateException(b.file() + " already has " + name);
                    String moved = OURS + b.variant() + "/" + name.substring(OURS.length());
                    if (name.endsWith(".class")) {
                        data = moveClass(data, b.variant());
                        verify(moved, data, b.variant());
                        classes++;
                    }
                    files.put(moved, data);
                } else if (name.endsWith(".class")) {
                    throw new IllegalStateException(b.file() + " has a class outside " + OURS + ": " + name);
                } else {
                    byte[] had = files.putIfAbsent(name, data);
                    if (had != null && !Arrays.equals(had, data)) {
                        throw new IllegalStateException(name + " differs between the " + firstFrom.get(name) + " and "
                                + b.name() + " builds; this tool only takes files that are the same in all of them");
                    }
                    firstFrom.putIfAbsent(name, b.name());
                }
            }
            classCounts.put(b.name(), classes);
        }
        int bootClasses = 0;
        try (Stream<Path> walk = Files.walk(boot)) {
            for (Path p : walk.filter(Files::isRegularFile).sorted().toList()) {
                String name = boot.relativize(p).toString().replace(File.separatorChar, '/');
                if (!name.startsWith(BOOT) || !name.endsWith(".class")) {
                    throw new IllegalStateException("unexpected file among the boot classes: " + name);
                }
                files.put(name, Files.readAllBytes(p));
                bootClasses++;
            }
        }
        if (bootClasses == 0) throw new IllegalStateException("no boot classes in " + boot);
        files.put(VARIANTS, variants(builds));
        files.put("fabric.mod.json", fabricModJson(builds));
        write(out, files);
        readBack(out, files);

        byte[] jar = Files.readAllBytes(out);
        System.out.printf("Made %s: one mod, %.2f MB, sha256 %s%n", out.getFileName(), jar.length / 1e6,
                HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(jar)).substring(0, 12));
        for (Build b : builds) {
            Map<String, String> needs = new LinkedHashMap<>();
            for (Map.Entry<String, JsonElement> d : b.meta().getAsJsonObject("depends").entrySet()) {
                if (d.getKey().startsWith("xaero")) needs.put(d.getKey(), d.getValue().getAsString());
            }
            System.out.printf("  %-8s -> net.townymap.%-9s %3d classes, Minecraft %s, needs %s%n", b.name(), b.variant(),
                    classCounts.get(b.name()), String.join(" or ", b.minecraft()), needs);
        }
        System.out.println("  boot: " + bootClasses + " classes; shared files: " + firstFrom.keySet());
    }

    static Build read(Path p) throws IOException {
        Map<String, byte[]> entries = new LinkedHashMap<>();
        try (ZipInputStream z = new ZipInputStream(Files.newInputStream(p))) {
            for (ZipEntry e; (e = z.getNextEntry()) != null; ) {
                if (!e.isDirectory()) entries.put(e.getName(), z.readAllBytes());
            }
        }
        byte[] fmj = entries.get("fabric.mod.json");
        if (fmj == null) throw new IllegalStateException(p + " is not a Fabric mod");
        JsonObject meta = JsonParser.parseString(new String(fmj, StandardCharsets.UTF_8)).getAsJsonObject();
        List<String> mc = strings(meta.getAsJsonObject("depends").get("minecraft"));
        Matcher m = Pattern.compile("\\d+(\\.\\d+)+").matcher(mc.isEmpty() ? "" : mc.get(0));
        if (!m.find()) throw new IllegalStateException(p + ": cannot tell its Minecraft version from " + mc);
        JsonArray mixins = meta.getAsJsonArray("mixins");
        if (mixins == null || mixins.size() != 1 || !mixins.get(0).isJsonPrimitive()) {
            throw new IllegalStateException(p + ": expected exactly one mixin config, named by a plain string");
        }
        String name = m.group();
        return new Build(p, meta, entries, name, "v" + name.replace('.', '_'), mc, mixins.get(0).getAsString());
    }

    static void check(List<Build> builds) {
        Set<String> ids = new HashSet<>();
        Set<String> versions = new HashSet<>();
        Set<String> variants = new HashSet<>();
        Set<String> depIds = null;
        for (Build b : builds) {
            ids.add(b.meta().get("id").getAsString());
            versions.add(b.meta().get("version").getAsString());
            if (!variants.add(b.variant())) throw new IllegalStateException("two builds for Minecraft " + b.name());
            for (String k : List.of("accessWidener", "jars", "provides", "languageAdapters")) {
                if (b.meta().has(k)) throw new IllegalStateException(b.file() + " uses \"" + k + "\", which this tool does not handle");
            }
            for (Map.Entry<String, JsonElement> e : b.meta().getAsJsonObject("entrypoints").entrySet()) {
                if (!e.getKey().equals("client") && !e.getKey().equals("modmenu")) {
                    throw new IllegalStateException(b.file() + " has a \"" + e.getKey() + "\" entry point, which the boot classes do not hand over");
                }
                JsonArray list = e.getValue().getAsJsonArray();
                if (list.size() != 1 || !list.get(0).isJsonPrimitive()) {
                    throw new IllegalStateException(b.file() + ": expected one plain class name for the \"" + e.getKey() + "\" entry point");
                }
            }
            JsonObject depends = b.meta().getAsJsonObject("depends");
            Set<String> d = new TreeSet<>(depends.keySet());
            if (depIds == null) depIds = d;
            else if (!depIds.equals(d)) throw new IllegalStateException("the builds need different mods: " + depIds + " and " + d);
            for (Map.Entry<String, JsonElement> e : depends.entrySet()) {
                if (!e.getKey().equals("minecraft") && !e.getValue().isJsonPrimitive()) {
                    throw new IllegalStateException(b.file() + ": several ranges for " + e.getKey() + " are not handled");
                }
            }
        }
        if (ids.size() != 1 || versions.size() != 1) {
            throw new IllegalStateException("the builds must be the same mod and version, got " + ids + " " + versions);
        }
    }

    static String mixinConfigName(Build b) {
        return "townymapaddon." + b.variant() + ".mixins.json";
    }

    static byte[] mixinConfig(byte[] data, Build b) {
        JsonObject c = JsonParser.parseString(new String(data, StandardCharsets.UTF_8)).getAsJsonObject();
        if (c.has("plugin") || c.has("refmap")) {
            throw new IllegalStateException(b.file() + ": mixin config with its own plugin or refmap is not handled");
        }
        String pkg = c.get("package").getAsString();
        if (!pkg.startsWith("net.townymap.")) throw new IllegalStateException(b.file() + ": mixin package " + pkg);
        c.addProperty("package", "net.townymap." + b.variant() + "." + pkg.substring("net.townymap.".length()));
        c.addProperty("plugin", "net.townymap.boot.MixinGate");
        return (GSON.toJson(c) + "\n").getBytes(StandardCharsets.UTF_8);
    }

    static byte[] moveClass(byte[] cls, String variant) {
        String to = OURS + variant + "/";
        @SuppressWarnings("deprecation")
        Remapper r = new Remapper() {
            @Override
            public String map(String internalName) {
                return internalName.startsWith(OURS) ? to + internalName.substring(OURS.length()) : internalName;
            }
        };
        ClassWriter w = new ClassWriter(0);
        new ClassReader(cls).accept(new ClassRemapper(w, r), 0);
        return w.toByteArray();
    }

    /** Every name of ours left in a moved class must be in its new package: anything else would be a lookup by old name. */
    static void verify(String name, byte[] cls, String variant) {
        String slash = OURS + variant + "/";
        String dot = "net.townymap." + variant + ".";
        for (String s : utf8(cls)) {
            for (int i = s.indexOf(OURS); i >= 0; i = s.indexOf(OURS, i + 1)) {
                if (!s.startsWith(slash, i)) throw new IllegalStateException(name + " still names " + s);
            }
            for (int i = s.indexOf("net.townymap."); i >= 0; i = s.indexOf("net.townymap.", i + 1)) {
                if (!s.startsWith(dot, i)) throw new IllegalStateException(name + " still names " + s);
            }
        }
    }

    static List<String> utf8(byte[] b) {
        List<String> out = new ArrayList<>();
        int count = u2(b, 8);
        int i = 10;
        for (int k = 1; k < count; k++) {
            int tag = b[i] & 0xff;
            switch (tag) {
                case 1 -> {
                    int len = u2(b, i + 1);
                    out.add(new String(b, i + 3, len, StandardCharsets.UTF_8));
                    i += 3 + len;
                }
                case 3, 4 -> i += 5;
                case 5, 6 -> {
                    i += 9;
                    k++;
                }
                case 7, 8, 16, 19, 20 -> i += 3;
                case 9, 10, 11, 12, 17, 18 -> i += 5;
                case 15 -> i += 4;
                default -> throw new IllegalStateException("unknown constant pool tag " + tag);
            }
        }
        return out;
    }

    static int u2(byte[] b, int i) {
        return ((b[i] & 0xff) << 8) | (b[i + 1] & 0xff);
    }

    static byte[] variants(List<Build> builds) {
        StringBuilder s = new StringBuilder("# Written by tools/combine: one block per build in this jar. Read by net.townymap.boot.Variants.\n");
        for (Build b : builds) {
            s.append("\nvariant ").append(b.name()).append('\n');
            s.append("package net.townymap.").append(b.variant()).append('\n');
            for (String r : b.minecraft()) s.append("minecraft ").append(r).append('\n');
            for (Map.Entry<String, JsonElement> e : b.meta().getAsJsonObject("entrypoints").entrySet()) {
                String c = e.getValue().getAsJsonArray().get(0).getAsString();
                if (!c.startsWith("net.townymap.")) throw new IllegalStateException(b.file() + ": entry point " + c);
                s.append("entrypoint ").append(e.getKey()).append(" net.townymap.").append(b.variant()).append('.')
                        .append(c.substring("net.townymap.".length())).append('\n');
            }
            for (Map.Entry<String, JsonElement> e : b.meta().getAsJsonObject("depends").entrySet()) {
                if (!e.getKey().equals("minecraft")) s.append("requires ").append(e.getKey()).append(' ').append(e.getValue().getAsString()).append('\n');
            }
        }
        return s.toString().getBytes(StandardCharsets.UTF_8);
    }

    static byte[] fabricModJson(List<Build> builds) {
        Build newest = builds.get(builds.size() - 1);
        JsonObject m = newest.meta().deepCopy();
        JsonObject entrypoints = new JsonObject();
        entrypoints.add("preLaunch", array(List.of("net.townymap.boot.PreLaunch")));
        entrypoints.add("client", array(List.of("net.townymap.boot.Boot")));
        if (builds.stream().allMatch(b -> b.meta().getAsJsonObject("entrypoints").has("modmenu"))) {
            entrypoints.add("modmenu", array(List.of("net.townymap.boot.ModMenuBoot")));
        }
        m.add("entrypoints", entrypoints);
        m.add("mixins", array(builds.stream().map(Combine::mixinConfigName).toList()));

        // What Fabric checks before anything of ours runs. Minecraft: any version one of the builds is for. Other mods:
        // the loosest of the builds' needs; net.townymap.boot.PreLaunch then holds the chosen build to its own.
        Map<String, List<String>> per = new LinkedHashMap<>();
        for (Build b : builds) {
            for (Map.Entry<String, JsonElement> e : b.meta().getAsJsonObject("depends").entrySet()) {
                List<String> ranges = per.computeIfAbsent(e.getKey(), k -> new ArrayList<>());
                for (String r : strings(e.getValue())) if (!ranges.contains(r)) ranges.add(r);
            }
        }
        JsonObject depends = new JsonObject();
        for (Map.Entry<String, List<String>> e : per.entrySet()) {
            List<String> ranges = e.getValue();
            if (e.getKey().equals("minecraft")) {
                depends.add("minecraft", array(ranges));
            } else if (ranges.size() == 1) {
                depends.addProperty(e.getKey(), ranges.get(0));
            } else if (ranges.stream().allMatch(r -> r.matches(">=\\d+(\\.\\d+)*"))) {
                String lowest = ranges.stream().map(r -> r.substring(2)).min(Combine::compareVersions).orElseThrow();
                depends.addProperty(e.getKey(), ">=" + lowest);
            } else {
                depends.add(e.getKey(), array(ranges));
            }
        }
        m.add("depends", depends);
        return (GSON.toJson(m) + "\n").getBytes(StandardCharsets.UTF_8);
    }

    static JsonArray array(List<String> values) {
        JsonArray a = new JsonArray();
        values.forEach(a::add);
        return a;
    }

    static List<String> strings(JsonElement e) {
        List<String> out = new ArrayList<>();
        if (e == null) return out;
        if (e.isJsonArray()) {
            for (JsonElement x : e.getAsJsonArray()) out.add(x.getAsString());
        } else {
            out.add(e.getAsString());
        }
        return out;
    }

    static int compareVersions(String a, String b) {
        String[] x = a.split("\\D+");
        String[] y = b.split("\\D+");
        for (int i = 0; i < Math.max(x.length, y.length); i++) {
            long p = i < x.length && !x[i].isEmpty() ? Long.parseLong(x[i]) : 0;
            long q = i < y.length && !y[i].isEmpty() ? Long.parseLong(y[i]) : 0;
            if (p != q) return Long.compare(p, q);
        }
        return 0;
    }

    /** Same input, same bytes: sorted names, directories listed, one fixed time stamp. */
    static void write(Path out, TreeMap<String, byte[]> files) throws IOException {
        Files.createDirectories(out.getParent());
        TreeSet<String> names = new TreeSet<>(files.keySet());
        for (String n : files.keySet()) {
            for (int i = n.indexOf('/'); i >= 0; i = n.indexOf('/', i + 1)) names.add(n.substring(0, i + 1));
        }
        names.remove("META-INF/");
        names.remove("META-INF/MANIFEST.MF");
        List<String> order = new ArrayList<>(List.of("META-INF/", "META-INF/MANIFEST.MF"));
        order.addAll(names);
        Path tmp = out.resolveSibling(out.getFileName() + ".tmp");
        try (ZipOutputStream z = new ZipOutputStream(Files.newOutputStream(tmp))) {
            z.setLevel(9);
            for (String n : order) {
                ZipEntry e = new ZipEntry(n);
                e.setTimeLocal(FIXED_TIME);
                z.putNextEntry(e);
                if (n.equals("META-INF/MANIFEST.MF")) z.write("Manifest-Version: 1.0\r\n\r\n".getBytes(StandardCharsets.UTF_8));
                else if (!n.endsWith("/")) z.write(files.get(n));
                z.closeEntry();
            }
        }
        Files.move(tmp, out, StandardCopyOption.REPLACE_EXISTING);
    }

    /** Opens the written jar again: every file there, every class readable. */
    static void readBack(Path out, TreeMap<String, byte[]> files) throws IOException {
        try (ZipFile z = new ZipFile(out.toFile())) {
            for (Map.Entry<String, byte[]> e : files.entrySet()) {
                ZipEntry ze = z.getEntry(e.getKey());
                if (ze == null) throw new IllegalStateException("missing from the written jar: " + e.getKey());
                byte[] back = z.getInputStream(ze).readAllBytes();
                if (!Arrays.equals(back, e.getValue())) throw new IllegalStateException("changed in the written jar: " + e.getKey());
                if (e.getKey().endsWith(".class")) new ClassReader(back).accept(new org.objectweb.asm.ClassVisitor(org.objectweb.asm.Opcodes.ASM9) { }, 0);
            }
        }
    }
}
