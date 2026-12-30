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
cp -R "$root/testing/sdk-consumer/"{*.gradle.kts,src} "$work/"
unzip -q "$archive" -d "$work"
for module in contract service-sdk client-sdk; do
    base="$work/maven/agent-runtime-service/$module/$version/$module-$version"
    for suffix in .aar .pom .module -sources.jar; do
        test -s "$base$suffix" || { echo "Missing $base$suffix" >&2; exit 1; }
    done
done
"${GRADLE_8:-gradle}" -p "$work" -PsdkVersion="$version" assembleDebug testDebugUnitTest "$@"
