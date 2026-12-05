#!/usr/bin/env bash
set -euo pipefail
destination="${1:?Pass the destination site.jar path}"
root="$(cd "$(dirname "$0")/.." && pwd)"
classes="$(mktemp -d)"
trap 'rm -rf -- "$classes"' EXIT

"${JAVA_HOME:?Set JAVA_HOME to JDK 25}/bin/javac" -d "$classes" \
    -sourcepath "$root/src/main/java" "$root/ops/CampusSitePreview.java"
"$JAVA_HOME/bin/jar" --create --file "$destination" --main-class CampusSitePreview \
    -C "$classes" . -C "$root/src/main/resources" campus-site
