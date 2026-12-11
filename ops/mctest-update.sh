#!/usr/bin/env bash
# Update the school LAN server (VM "mctest") in place. Run on the VM as the service user,
# from the server source checkout, normally through ops/deploy-mctest.ps1:
#
#   bash ops/mctest-update.sh [--unit NAME] [--lobby DIR] [--minigame-maps DIR] [--bedrock-pack FILE] [--tests] [--java-offline-passwords]
#   bash ops/mctest-update.sh --bedrock-only [--bedrock-pack FILE]
#
# --bedrock-only updates Geyser, Floodgate, ViaVersion, ViaBackwards, their configs and the Bedrock map pack,
# and leaves the running Hill: Minecraft Edition plugin, lobby and Paper settings as they are.
# Keeps the existing worlds, plugin data and environment. Writes only settings that differ
# from each component's defaults, and reports any production setting that is wrong.
set -euo pipefail

UNIT="hill175-ms-link-preview.service"
LAN_ADDRESS="10.99.47.102"
JAVA_PORT=25565
BEDROCK_PORT=19132
PACK_PORT=18789
LOBBY=""
MINIGAME_MAPS=""
BEDROCK_PACK=""
JAVA_OFFLINE_PASSWORDS=0
RUN_TESTS=0
BEDROCK_ONLY=0
MAP_SHA1=""
LOCK="${HOME}/hill175-staging/lan-update.lock"

while [[ $# -gt 0 ]]; do
  case "$1" in
    --unit) UNIT="$2"; shift 2 ;;
    --lobby) LOBBY="$2"; shift 2 ;;
    --minigame-maps) MINIGAME_MAPS="$2"; shift 2 ;;
    --bedrock-pack) BEDROCK_PACK="$2"; shift 2 ;;
    --map-sha1) MAP_SHA1="$2"; shift 2 ;;
    --tests) RUN_TESTS=1; shift ;;
    --java-offline-passwords) JAVA_OFFLINE_PASSWORDS=1; shift ;;
    --bedrock-only) BEDROCK_ONLY=1; shift ;;
    --enable-minigames) shift ;; # Kept for older deploy callers. The hub config controls minigames.
    *) echo "Unknown option: $1" >&2; exit 2 ;;
  esac
done

SOURCE="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "${SOURCE}"
problems=()
problem() { problems+=("$1"); echo "PROBLEM: $1" >&2; }
step() { echo; echo "== $1"; }
# The VM keeps JDK 25 at /opt/java25 without putting it on PATH.
if ! command -v java >/dev/null 2>&1 && [[ -x /opt/java25/bin/java ]]; then
  export JAVA_HOME=/opt/java25 PATH="/opt/java25/bin:${PATH}"
fi

# Another deployer (Codex) shares this lock. deploy-mctest.ps1 takes it before pulling.
if [[ "${HILL175_LOCK_HELD:-0}" != 1 ]]; then
  mkdir -p "$(dirname "${LOCK}")"
  exec 9>"${LOCK}"
  flock -n 9 || { echo "Another update holds ${LOCK}; retry when it finishes." >&2; exit 1; }
fi

step "Service"
RUNTIME="$(systemctl --user show "${UNIT}" -p WorkingDirectory --value)"
if [[ -z "${RUNTIME}" || ! -d "${RUNTIME}" || -L "${RUNTIME}" ]]; then
  echo "Cannot find the working directory of ${UNIT}." >&2
  exit 1
fi
echo "${UNIT} runs in ${RUNTIME} ($(systemctl --user is-active "${UNIT}" || true))"
for other in $(systemctl --user list-units --type=service --state=active --no-legend 'hill175*' | awk '{print $1}'); do
  if [[ "${other}" != "${UNIT}" && "${other}" != "hill175-lan-pack.service" && "${other}" != "hill175-minigames.service" ]]; then
    problem "Another Hill service is active: ${other}. Keep one Paper server on TCP ${JAVA_PORT}."
  fi
done

step "Source"
git fetch --quiet origin main
git pull --ff-only origin main
LOCAL="$(git rev-parse HEAD)"
REMOTE="$(git ls-remote origin refs/heads/main | cut -f1)"
echo "Checkout ${LOCAL}; GitHub main ${REMOTE}"
[[ "${LOCAL}" == "${REMOTE}" ]] || { echo "The checkout does not match GitHub main." >&2; exit 1; }

if [[ "${BEDROCK_ONLY}" == 0 ]]; then
step "Build"
java_major="$(java -XshowSettings:properties -version 2>&1 | awk -F'= ' '/java.specification.version/{print $2}')"
[[ "${java_major}" == "25" ]] || echo "Note: building with Java ${java_major:-unknown}; the release is built with JDK 25."
if [[ "${RUN_TESTS}" == 1 ]]; then
  bash ./gradlew --no-daemon -q clean test jar
else
  bash ./gradlew --no-daemon -q clean jar
fi
JAR="$(ls -1 build/libs/*.jar | grep -v -- '-plain' | head -n1)"
[[ -f "${JAR}" ]] || { echo "No plugin jar was built." >&2; exit 1; }
echo "Built ${JAR}"

if [[ -n "${LOBBY}" ]]; then
  python3 ops/check-world-template.py "${LOBBY}"
fi
fi
if [[ -n "${BEDROCK_PACK}" ]]; then
  [[ -f "${BEDROCK_PACK}" ]] || { echo "Missing Bedrock pack ${BEDROCK_PACK}" >&2; exit 1; }
fi
step "Bedrock plugins and settings"
python3 ops/install-bedrock.py prepare --runtime "${RUNTIME}" --port "${BEDROCK_PORT}" \
  --lan-address "${LAN_ADDRESS}" ${BEDROCK_PACK:+--pack "${BEDROCK_PACK}"}

if [[ "${BEDROCK_ONLY}" == 0 ]]; then
step "Production settings (only values that differ from defaults are required)"
prop() { sed -n "s/^$1=//p" "${RUNTIME}/server.properties" | tail -n1; }
[[ "$(prop server-ip)" == "${LAN_ADDRESS}" ]] || problem "server.properties needs server-ip=${LAN_ADDRESS} (LAN binding and the LAN HTTP map pack)."
[[ "$(prop server-port)" == "${JAVA_PORT}" ]] || problem "server.properties server-port must be ${JAVA_PORT}."
if [[ "${JAVA_OFFLINE_PASSWORDS}" == 1 || "$(prop online-mode)" == false ]]; then
  JAVA_OFFLINE_PASSWORDS=1
  python3 ops/configure-offline-java.py "${RUNTIME}" || problem "Java password enrollment preflight failed."
fi
[[ -z "$(prop resource-pack)" ]] || problem "server.properties resource-pack must be blank; the map pack is offered when the map opens."
[[ "$(prop require-resource-pack)" != "true" ]] || problem "server.properties require-resource-pack must stay false (the default)."
if ! python3 - "${RUNTIME}/spigot.yml" <<'PY'
import sys, re
text = open(sys.argv[1], encoding="utf-8").read()
block = re.search(r"(?ms)^commands:\n(.*?)(?=^\S)", text + "\nend:\n")
sys.exit(0 if block and re.search(r"(?m)^  log: false\s*$", block.group(1)) else 1)
PY
then
  problem "spigot.yml needs commands.log: false so /admin passwords never reach the log (Paper's default is true)."
fi
CONFIG="${RUNTIME}/plugins/Hill175/config.yml"
if [[ -f "${CONFIG}" ]]; then
  grep -A2 -E '^personal-campus:' "${CONFIG}" | grep -qE '^\s+enabled:\s*false' && problem "Hill: Minecraft Edition config.yml disables personal campuses; remove that override (enabled is the default)."
fi
# Environment= lines, variables exported inside ExecStart and EnvironmentFile contents all count.
unit_env="$(systemctl --user show "${UNIT}" -p Environment --value) $(systemctl --user cat "${UNIT}" 2>/dev/null | tr '\n' ' ') $(systemctl --user cat "${UNIT}" 2>/dev/null | sed -n 's/^EnvironmentFile=-\{0,1\}//p' | xargs -r cat 2>/dev/null | tr '\n' ' ')"
has_env() { grep -qE "(^|[[:space:]\"'])$1=" <<<"${unit_env}"; }
env_value() { grep -oE "(^|[[:space:]\"'])$1=[^[:space:]\"']*" <<<"${unit_env}" | tail -n1 | sed "s/^[[:space:]\"']*$1=//"; }
[[ "$(env_value HILL175_AUTH_MODE)" == "microsoft" ]] || problem "The unit must set HILL175_AUTH_MODE=microsoft."
for name in HILL175_ENTRA_TENANT_ID HILL175_ENTRA_CLIENT_ID HILL175_ENTRA_CLIENT_SECRET HILL175_AUTH_PUBLIC_URL; do
  has_env "${name}" || problem "The unit must set ${name}."
done
PACK_URL="http://${LAN_ADDRESS}:${PACK_PORT}"
if [[ "$(env_value HILL175_CAMPUS_PACK_PUBLIC_URL)" != "${PACK_URL}" ]]; then
  # No default works here: without it the plugin falls back to localhost, which LAN clients cannot reach.
  mkdir -p "${HOME}/.config/systemd/user/${UNIT}.d"
  printf '[Service]\nEnvironment=HILL175_CAMPUS_PACK_PUBLIC_URL=%s\n' "${PACK_URL}" \
    > "${HOME}/.config/systemd/user/${UNIT}.d/campus-pack.conf"
  systemctl --user daemon-reload
  echo "Set HILL175_CAMPUS_PACK_PUBLIC_URL=${PACK_URL} in a drop-in for ${UNIT}."
fi
for name in HILL175_CAMPUS_SITE_PUBLIC_URL HILL175_STUDENT_DOWNLOAD_URL HILL175_STUDENT_DOWNLOAD_EXPORT; do
  has_env "${name}" && problem "Remove ${name} from the unit; the school leaves it unset."
done
LINK_ONLY=0
systemctl --user cat "${UNIT}" | grep -q -- '-Dhill175.preview.linkOnly=true' && LINK_ONLY=1
PUBLIC_URL="$(env_value HILL175_AUTH_PUBLIC_URL)"
if [[ "${LINK_ONLY}" == 1 ]]; then
  echo "Sign-in: link preview (Microsoft opens, verification cannot finish)."
  if [[ -n "${PUBLIC_URL}" ]] && curl -fsS --max-time 10 "${PUBLIC_URL}/" 2>/dev/null | grep -qi 'hill'; then
    echo "The sign-in hostname reaches this server; full verification and passwords can be enabled by removing -Dhill175.preview.linkOnly=true from ${UNIT}."
  else
    echo "The sign-in hostname does not reach this server yet, so players cannot finish Microsoft verification or set a password; /admin <password> still works."
  fi
else
  echo "Sign-in: full Microsoft verification."
fi

step "Java map pack"
ASSETS="${RUNTIME}/plugins/Hill175/gallery-assets"
if [[ -f "${ASSETS}/campus-pack.zip" ]] && ! systemctl --user cat hill175-lan-pack.service >/dev/null 2>&1; then
  # First install of the LAN pack server: serve a copy of exactly the plugin's pack.
  mkdir -p "${HOME}/hill175-lan-pack" "${HOME}/.config/systemd/user"
  install -m 0644 "${ASSETS}/campus-pack.zip" "${HOME}/hill175-lan-pack/campus-pack.zip"
  install -m 0644 ops/systemd/hill175-lan-pack.service "${HOME}/.config/systemd/user/hill175-lan-pack.service"
  systemctl --user daemon-reload
  systemctl --user enable --now hill175-lan-pack.service
  sleep 1
  echo "Installed hill175-lan-pack.service on ${PACK_URL}."
fi
if [[ -f "${ASSETS}/campus-pack.zip" ]]; then
  expected="$(sha1sum "${ASSETS}/campus-pack.zip" | cut -d' ' -f1)"
  served="$(curl -fsS --max-time 20 "${PACK_URL}/campus-pack.zip" | sha1sum | cut -d' ' -f1 || true)"
  systemctl --user is-active --quiet hill175-lan-pack.service || problem "hill175-lan-pack.service is not active."
  [[ "${served}" == "${expected}" ]] || problem "${PACK_URL}/campus-pack.zip is missing or differs from ${ASSETS}/campus-pack.zip (sha1 ${expected})."
  [[ "${served}" == "${expected}" ]] && echo "Served pack matches the plugin's copy (sha1 ${expected})."
  if [[ -n "${BEDROCK_PACK}" && -n "${MAP_SHA1}" && "${MAP_SHA1}" != "${expected}" ]]; then
    problem "The Bedrock pack was built from map assets with campus-pack sha1 ${MAP_SHA1}, but this server uses ${expected}; rebuild it from this server's gallery-assets so pins match the Java map."
  fi
else
  problem "${ASSETS}/campus-pack.zip is missing; Java players would only get the building list."
fi
fi

if (( ${#problems[@]} )); then
  echo; echo "Fix the problems above, then run this again. Paper and its plugins were not changed." >&2
  exit 1
fi

step "Install"
if [[ "${BEDROCK_ONLY}" == 0 ]]; then
  python3 ops/install-minigame-plugins.py --offline --plugins "${RUNTIME}/plugins"
  python3 ops/install-minigame-data.py --check --runtime "${RUNTIME}" ${MINIGAME_MAPS:+--maps "${MINIGAME_MAPS}"}
fi
log="${RUNTIME}/logs/latest.log"
previous_log="$(stat -c %i "${log}" 2>/dev/null || echo none)"
systemctl --user stop "${UNIT}"
stamp="$(date +%Y%m%d-%H%M%S)"
if [[ "${BEDROCK_ONLY}" == 0 ]]; then
  mkdir -p "${RUNTIME}/assets/deploy-backups/${stamp}"
  cp -p "${RUNTIME}/plugins/Hill175.jar" "${RUNTIME}/assets/deploy-backups/${stamp}/" 2>/dev/null || true
  if [[ "${JAVA_OFFLINE_PASSWORDS}" == 1 ]]; then
    cp -p "${RUNTIME}/server.properties" "${RUNTIME}/plugins/Hill175/config.yml" "${RUNTIME}/assets/deploy-backups/${stamp}/"
    python3 ops/configure-offline-java.py "${RUNTIME}" --apply
  fi
  install -m 0644 "${JAR}" "${RUNTIME}/plugins/Hill175.jar"
fi
if [[ -n "${LOBBY}" ]]; then
  # Paper imports a changed lobby on the next start and keeps the old world under replaced-worlds/.
  target="${RUNTIME}/world-templates/hill_auth"
  [[ -d "${target}" ]] && mv "${target}" "${RUNTIME}/assets/deploy-backups/${stamp}/hill_auth-template"
  mkdir -p "${RUNTIME}/world-templates"
  cp -r "${LOBBY}" "${target}"
  echo "Installed the sign-in lobby template."
fi
if [[ "${BEDROCK_ONLY}" == 0 ]]; then
  # Arenas, plugin settings and maps go in while Paper is stopped: TNTRun and Spleef save their arenas when they stop.
  python3 ops/install-minigame-data.py --runtime "${RUNTIME}" ${MINIGAME_MAPS:+--maps "${MINIGAME_MAPS}"} \
    --backup "${RUNTIME}/assets/deploy-backups/${stamp}/minigames"
fi
python3 ops/install-bedrock.py install --runtime "${RUNTIME}" --port "${BEDROCK_PORT}" \
  --lan-address "${LAN_ADDRESS}" ${BEDROCK_PACK:+--pack "${BEDROCK_PACK}"}
# ViaVersion translates newer Java clients and Geyser down to this server's version. Its packet limiter
# (800 per second, or 200 sustained) kicked players with "You are sending too many packets", so both of
# its limits are off (-1). Paper's own packet limiter still stops real floods.
via_config="${RUNTIME}/plugins/ViaVersion/config.yml"
if [[ -f "${via_config}" ]]; then
  python3 - "${via_config}" <<'PY'
import re, sys
path = sys.argv[1]
text = open(path, encoding="utf-8").read()
block = re.search(r"(?ms)^packet-limiter:\n(.*?)(?=^\S|\Z)", text)
if not block:
    sys.exit("ViaVersion config has no packet-limiter section; check it by hand.")
body = re.sub(r"(?m)^(  (?:max-per-second|sustained-max-per-second):) *-?\d+[ \t]*$", r"\1 -1", block.group(1))
if body != block.group(1):
    open(path, "w", encoding="utf-8").write(text[:block.start(1)] + body + text[block.end(1):])
    print("ViaVersion packet limiter turned off.")
else:
    print("ViaVersion packet limiter already off.")
PY
fi
systemctl --user start "${UNIT}"

step "Verify"
# Paper rolls latest.log over at startup; wait for the new file before looking for "Done (".
for _ in $(seq 1 180); do
  [[ "$(stat -c %i "${log}" 2>/dev/null || echo none)" != "${previous_log}" ]] && grep -q 'Done (' "${log}" 2>/dev/null && break
  systemctl --user is-active --quiet "${UNIT}" || { echo "${UNIT} stopped during startup." >&2; tail -n 40 "${log}" >&2; exit 1; }
  sleep 2
done
[[ "$(stat -c %i "${log}" 2>/dev/null || echo none)" != "${previous_log}" ]] && grep -q 'Done (' "${log}" || {
  echo "Paper did not finish starting." >&2; exit 1;
}
grep -E 'Loading Geyser version|Started Geyser|to boot Floodgate|ERROR.*(Geyser|floodgate|pack)' "${log}" | tail -n 6 || true
for plugin in ViaVersion ViaBackwards; do
  grep -F "[${plugin}] Enabling ${plugin}" "${log}" || { echo "${plugin} did not enable." >&2; exit 1; }
done
python3 ops/check-startup-log.py "${log}" || echo "Review the startup log lines above."
ss -H -lnt "( sport = :${JAVA_PORT} )" | grep -q . && echo "Java TCP ${JAVA_PORT} listening." || problem "Java TCP ${JAVA_PORT} is not listening."
ss -H -lnu "( sport = :${BEDROCK_PORT} )" | grep -q . && echo "Bedrock UDP ${BEDROCK_PORT} listening." || problem "Bedrock UDP ${BEDROCK_PORT} is not listening."
python3 ops/install-bedrock.py verify --runtime "${RUNTIME}" --port "${BEDROCK_PORT}" \
  --lan-address "${LAN_ADDRESS}" ${BEDROCK_PACK:+--pack "${BEDROCK_PACK}"}
grep -E 'Installed hill_auth|Campus map pack|Hill175.*(enabled|ready)' "${log}" | tail -n 5 || true
(( ${#problems[@]} == 0 )) || exit 1
if [[ "${BEDROCK_ONLY}" == 1 ]]; then
  echo; echo "Deployed the Bedrock layer from ${LOCAL} to ${UNIT}. Previous Bedrock files are under ${RUNTIME}/assets/bedrock-backups."
else
  # Hill reports its minigames a few seconds after Paper's Done line, and not at all when they are disabled.
  for _ in $(seq 1 15); do
    grep -Eq 'Minigame arena ready in the hub server\.|Available minigames:' "${log}" && break
    sleep 2
  done
  grep -F 'Minigame arena ready in the hub server.' "${log}" || true
  if grep -Fq 'Available minigames:' "${log}"; then
    grep -F 'Available minigames:' "${log}" >&2
    exit 1
  fi
  bash ops/mctest-minigames.sh retire "${UNIT}"
  echo; echo "Deployed ${LOCAL} to ${UNIT}. Previous jar and lobby template: ${RUNTIME}/assets/deploy-backups/${stamp}"
fi
