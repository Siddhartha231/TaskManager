#!/usr/bin/env bash
set -euo pipefail

cd -- "$(dirname -- "${BASH_SOURCE[0]}")/.."
root=$(pwd -P)
input="$root/daymark-desktop/target/package-input"
dist="$root/target/dist"

case "$(uname -s)" in
    Darwin) image="$dist/Daymark.app" ;;
    Linux) image="$dist/Daymark" ;;
    *) printf 'Use package-windows.ps1 on Windows.\n' >&2; exit 1 ;;
esac

jpackage="${JAVA_HOME:?Set JAVA_HOME to a JDK 21 installation.}/bin/jpackage"
jpackage_version=$("$jpackage" --version)
if [[ ! "$jpackage_version" =~ ^21([.-]|$) ]]; then
    printf 'Packaging requires JDK 21. jpackage reported %s.\n' "$jpackage_version" >&2
    exit 1
fi
if [[ -e "$image" ]]; then
    printf 'Move the existing image before rebuilding: %s\n' "$image" >&2
    exit 1
fi

mvn --batch-mode --no-transfer-progress -Ddaymark.desktop-only -pl daymark-desktop -am -DskipTests package
shopt -s nullglob
app_jars=("$input"/daymark-[0-9]*.jar)
if (( ${#app_jars[@]} != 1 )); then
    printf 'Expected one Daymark application JAR in %s.\n' "$input" >&2
    exit 1
fi
main_jar=${app_jars[0]##*/}
version=${main_jar#daymark-}
version=${version%.jar}
if [[ ! "$version" =~ ^([0-9]+)\.([0-9]+)(\.([0-9]+))?(-[A-Za-z0-9.-]+)?$ ]]; then
    printf 'Unsupported Maven project version: %s\n' "$version" >&2
    exit 1
fi
app_version="${BASH_REMATCH[1]}.${BASH_REMATCH[2]}.${BASH_REMATCH[4]:-0}"

mkdir -p "$dist"
"$jpackage" --type app-image --name Daymark --app-version "$app_version" \
    --input "$input" --dest "$dist" --main-jar "$main_jar" \
    --main-class com.daymark.app.DaymarkLauncher --vendor Daymark \
    --jlink-options '--strip-debug --no-man-pages --no-header-files'
test -d "$image"
printf 'Package created: %s\n' "$image"
