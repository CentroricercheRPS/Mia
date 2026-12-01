#!/usr/bin/env bash
# Builds Mia with Gradle when the sources changed since the last build, then starts it.
#
#   ./mia.sh [mia arguments...]        e.g. ./mia.sh, ./mia.sh status demo
#   ./mia.sh --rebuild [arguments...]  forces the build
#
# Needs a JDK 21 or later. It uses JAVA_HOME if new enough, otherwise java on the PATH, otherwise the newest
# JDK in ~/.jdks or /usr/lib/jvm. The Billionaire credentials go in ~/.gradle/gradle.properties (see README).
set -euo pipefail

root="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
launcher="$root/build/install/mia/bin/mia"
stamp="$root/build/install/mia/.mia-built"
min_java=21

# Major version of a java executable (0 if it does not run)
java_major() {
    local v
    v=$("$1" -version 2>&1 | sed -n 's/.*version "\([^"]*\)".*/\1/p' | head -n1) || true
    case "$v" in
        1.*) v="${v#1.}" ;;
    esac
    v="${v%%[.+-]*}"
    [[ "$v" =~ ^[0-9]+$ ]] && echo "$v" || echo 0
}

find_jdk() {
    local home
    if [ -n "${JAVA_HOME:-}" ] && [ "$(java_major "$JAVA_HOME/bin/java")" -ge "$min_java" ]; then
        echo "$JAVA_HOME"; return
    fi
    if command -v java >/dev/null 2>&1 && [ "$(java_major java)" -ge "$min_java" ]; then
        # the JDK that contains the java on the PATH
        home=$(java -XshowSettings:properties -version 2>&1 | sed -n 's/^ *java\.home = //p' | head -n1)
        if [ -n "$home" ]; then echo "$home"; return; fi
    fi
    # newest JDK in the usual folders
    local best="" best_v=0 d v
    for d in "$HOME"/.jdks/* /usr/lib/jvm/* /opt/java/*; do
        [ -x "$d/bin/java" ] || [ -x "$d/bin/java.exe" ] || continue
        v=$(java_major "$d/bin/java")
        if [ "$v" -gt "$best_v" ]; then best="$d"; best_v="$v"; fi
    done
    if [ "$best_v" -ge "$min_java" ]; then echo "$best"; return; fi
    return 1
}

if ! JAVA_HOME="$(find_jdk)"; then
    echo "mia.sh: a JDK $min_java or later is required. Install one, or set JAVA_HOME." >&2
    exit 1
fi
export JAVA_HOME
export PATH="$JAVA_HOME/bin:$PATH"

rebuild=0
if [ "${1:-}" = "--rebuild" ]; then rebuild=1; shift; fi

needs_build() {
    [ "$rebuild" = 1 ] && return 0
    [ -x "$launcher" ] && [ -f "$stamp" ] || return 0
    # any build input newer than the last build
    [ -n "$(cd "$root" && find src gradle build.gradle.kts settings.gradle.kts gradle.properties \
        -type f -newer "$stamp" -print -quit 2>/dev/null)" ]
}

if needs_build; then
    echo "Building Mia (JDK: $JAVA_HOME)…" >&2
    if ! (cd "$root" && ./gradlew installDist --console=plain -q); then
        echo "mia.sh: the build failed. If Billionaire cannot be downloaded, check the credentials in ~/.gradle/gradle.properties (see README)." >&2
        exit 1
    fi
    touch "$stamp"
fi

exec "$launcher" "$@"
