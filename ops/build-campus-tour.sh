#!/usr/bin/env bash
set -euo pipefail
destination="${1:?Pass the destination site.jar path}"
root="$(cd "$(dirname "$0")/.." && pwd)"
classes="$(mktemp -d)"
trap 'rm -rf -- "$classes"' EXIT

"${JAVA_HOME:?Set JAVA_HOME to JDK 25}/bin/javac" -d "$classes" \
    -sourcepath "$root/src/main/java" "$root/ops/CampusSitePreview.java"
# A fixed entry date makes unchanged sources produce an identical jar, so the nightly job can compare builds.
"$JAVA_HOME/bin/jar" --create --file "$destination" --date 2026-01-01T00:00:00Z --main-class CampusSitePreview \
    -C "$classes" . -C "$root/src/main/resources" campus-site -C "$root/src/main/resources" auth/assets
