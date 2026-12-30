#!/usr/bin/env bash
set -euo pipefail

root=$(cd "$(dirname "$0")/.." && pwd)
archive=${1:?Usage: scripts/test-sdk.sh agent-runtime-sdk-VERSION.zip [Gradle options]}
shift
version=${archive##*/}
version=${version#agent-runtime-sdk-}
version=${version%.zip}
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
unzip -q "$(dirname "$archive")/notes-example.zip" -d "$work"
test ! -e "$work/notes/maven"
unzip -q "$archive" -d "$work"
cmp "$root/LICENSE" "$work/LICENSE"
cmp "$root/LICENSE" "$work/notes/LICENSE"
cmp "$root/THIRD_PARTY_NOTICES" "$work/notes/THIRD_PARTY_NOTICES"
for module in contract service-sdk client-sdk; do
    base="$work/maven/com/kylinos/ai/capability/$module/$version/$module-$version"
    for suffix in .aar .pom .module -sources.jar; do
        test -s "$base$suffix" || { echo "Missing $base$suffix" >&2; exit 1; }
    done
    grep -Fq '<name>Apache License, Version 2.0</name>' "$base.pom"
    if [[ "$module" == contract ]]; then
        unzip -p "$base-sources.jar" '*.java' > "$work/aidl-sources.txt"
        if grep -Fq ' * Using:' "$work/aidl-sources.txt"; then
            echo "AIDL compiler command in sources jar" >&2
            exit 1
        fi
    fi
done
mv "$work/maven" "$work/notes/"
cd "$work/notes"
./gradlew assembleDebug testDebugUnitTest "$@"
