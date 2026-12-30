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
cp -R "$root/examples/books/"{*.gradle.kts,gradle,gradlew,src} "$work/"
unzip -q "$archive" -d "$work"
for module in contract service-sdk client-sdk; do
    base="$work/maven/agent-runtime-service/$module/$version/$module-$version"
    for suffix in .aar .pom .module -sources.jar; do
        test -s "$base$suffix" || { echo "Missing $base$suffix" >&2; exit 1; }
    done
done
cd "$work"
./gradlew assembleDebug testDebugUnitTest "$@"
