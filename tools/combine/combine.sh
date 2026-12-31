#!/usr/bin/env bash
# Makes ONE mod jar that runs on every Minecraft version, from the separate builds. How: see Combine.java.
#
#   tools/combine/combine.sh OUT.jar BUILD.jar...
#
# The class path (Fabric Loader, Mixin, Mod Menu, ASM, Gson) comes from this project's Gradle dependencies, which any
# normal build has already fetched. Needs a JDK 21 or newer: JAVA_HOME, else one Gradle downloaded, else the one on PATH.
set -euo pipefail
[ $# -ge 2 ] || { echo "usage: $0 OUT.jar BUILD.jar..." >&2; exit 2; }
abs() { case $1 in /*) printf '%s\n' "$1" ;; *) printf '%s\n' "$PWD/$1" ;; esac; }
out=$(abs "$1"); shift
builds=(); for b in "$@"; do builds+=("$(abs "$b")"); done
here=$(cd "$(dirname "$0")" && pwd); root=$(cd "$here/../.." && pwd)

# The newest JDK around: the 26.x libraries (Mod Menu, Minecraft) are Java 25 class files, which only javac 25+ reads.
javac=""; best=0
for j in "${JAVA_HOME:+$JAVA_HOME/bin/javac}" $(find "$HOME/.gradle/jdks" -maxdepth 7 -path '*/bin/javac' 2>/dev/null) \
         $(ls -d /Library/Java/JavaVirtualMachines/*/Contents/Home/bin/javac 2>/dev/null) "$(command -v javac || true)"; do
    [ -n "$j" ] && [ -x "$j" ] || continue
    v=$("$j" -version 2>&1 | sed -n 's/^javac \([0-9][0-9]*\).*/\1/p')
    if [ -n "$v" ] && [ "$v" -gt "$best" ]; then javac=$j; best=$v; fi
done
[ -n "$javac" ] || { echo "no JDK found (needs 21 or newer)" >&2; exit 1; }
java=${javac%javac}java

work=$root/build/combine; mkdir -p "$work"
if [ ! -s "$work/classpath.txt" ] || [ "$root/build.gradle" -nt "$work/classpath.txt" ]; then
    (cd "$root" && { ./gradlew -q --offline -I "$here/classpath.gradle" printCombineClasspath \
        || ./gradlew -q -I "$here/classpath.gradle" printCombineClasspath; }) | sed -n 's/^CP:://p' > "$work/classpath.txt"
fi
cp=$(cat "$work/classpath.txt")
[ -n "$cp" ] || { echo "could not get the class path from Gradle" >&2; exit 1; }

rm -rf "$work/boot"; mkdir -p "$work/boot"
"$javac" --release 21 -nowarn -d "$work/boot" -cp "$cp" "$here"/boot/net/townymap/boot/*.java
"$java" -cp "$cp" "$here/Combine.java" "$out" "$work/boot" "${builds[@]}"
