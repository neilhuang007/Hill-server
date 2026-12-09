#!/usr/bin/env bash
set -euo pipefail

REPO_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
AUTH_ENV_FILE="${HILL175_AUTH_ENV_FILE:-/etc/hill175/hill175.env}"
AUTH_MODE="$(python3 "${REPO_DIR}/ops/check-auth-config.py" --file "${AUTH_ENV_FILE}" --print mode)"
RUNTIME_DIR="${HILL175_RUNTIME_DIR:-/opt/hill175}"
MANIFEST="${HILL175_WORLDGEN_MANIFEST:-${REPO_DIR}/server-assets/survival-worldgen-manifest.tsv}"
DATAPACKS_DIR="${RUNTIME_DIR}/world/datapacks"
SERVER_PROPERTIES="${RUNTIME_DIR}/server.properties"
PLUGIN_CONFIG="${RUNTIME_DIR}/plugins/Hill175/config.yml"
WORLDGEN_STATE_DIR="${RUNTIME_DIR}/assets/survival-worldgen"
SURVIVAL_SEED_FILE="${WORLDGEN_STATE_DIR}/survival-seed.txt"
PRIMARY_TRANSITION_MARKER="${WORLDGEN_STATE_DIR}/primary-trio-managed.env"
LAST_TRANSITION_ARCHIVE_FILE="${WORLDGEN_STATE_DIR}/last-transition-archive.txt"
RETIRED_PERSONAL_CAMPUS_ARCHIVE_FILE="/etc/hill175/retired-personal-campus-archive.txt"
EXPECTED_HEADER=$'load_order\trole\tdimension\tproject_title\tslug\tproject_id\tversion_id\tversion_number\tgame_versions\tloader\tclient_side\tserver_side\tfilename\tsize\tsha512\tsha1\tdownload_url\tlicense_id\tlicense_url\tproject_url'
source "${REPO_DIR}/ops/load-server-binaries.sh"
load_server_binaries "${HILL175_SERVER_BINARIES:-${REPO_DIR}/server-assets/server-binaries.env}"
CHUNKY_CONFIG="${RUNTIME_DIR}/plugins/Chunky/config.yml"
PEOPLE_TEMPLATE_DIR="${RUNTIME_DIR}/world-templates/hill_people_template"
HUB_TEMPLATE_DIR="${RUNTIME_DIR}/world-templates/hill_hub"
AUTH_TEMPLATE_DIR="${RUNTIME_DIR}/world-templates/hill_auth"

fail() {
  echo "verify-server failed: $*" >&2
  exit 1
}

verify_sha512() {
  local file="$1"
  local expected="$2"
  echo "${expected}  ${file}" | sha512sum --check --status
}

verify_worldgen_datapacks() {
  local header_seen=false
  local expected_count=0
  local line
  local load_order role dimension project_title slug project_id version_id version_number game_versions loader client_side server_side filename size sha512 sha1 download_url license_id license_url project_url extra
  local expected_files=()
  local existing
  local expected
  local found

  [[ -f "${MANIFEST}" ]] || fail "missing worldgen manifest: ${MANIFEST}"
  [[ -d "${DATAPACKS_DIR}" ]] || fail "missing datapacks directory: ${DATAPACKS_DIR}"

  while IFS= read -r line || [[ -n "${line}" ]]; do
    [[ -z "${line}" || "${line:0:1}" == "#" ]] && continue
    if [[ "${header_seen}" == false ]]; then
      [[ "${line}" == "${EXPECTED_HEADER}" ]] || fail "unexpected worldgen manifest header"
      header_seen=true
      continue
    fi
    IFS=$'\t' read -r load_order role dimension project_title slug project_id version_id version_number game_versions loader client_side server_side filename size sha512 sha1 download_url license_id license_url project_url extra <<< "${line}"
    [[ -z "${extra:-}" ]] || fail "manifest has unexpected extra columns"
    [[ "${slug}" != "tectonic" && "${project_title}" != "Tectonic" ]] || fail "Tectonic is forbidden in the installed worldgen stack"
    [[ "${loader}" == "datapack" ]] || fail "${slug} is not a datapack"
    [[ ",${game_versions}," == *",26.2,"* ]] || fail "${slug} is not pinned for Minecraft 26.2"
    [[ "${sha512}" =~ ^[0-9a-f]{128}$ ]] || fail "${slug} has an invalid SHA-512 hash"
    [[ -f "${DATAPACKS_DIR}/${filename}" ]] || fail "missing installed datapack: ${DATAPACKS_DIR}/${filename}"
    verify_sha512 "${DATAPACKS_DIR}/${filename}" "${sha512}" || fail "datapack hash mismatch: ${filename}"
    expected_files+=("${filename}")
    expected_count=$((expected_count + 1))
  done < "${MANIFEST}"

  [[ "${header_seen}" == true ]] || fail "manifest header was not found"
  [[ "${expected_count}" -eq 7 ]] || fail "expected 7 worldgen datapacks, found ${expected_count} in manifest"

  shopt -s nullglob
  for existing in "${DATAPACKS_DIR}"/*.zip; do
    found=false
    for expected in "${expected_files[@]}"; do
      if [[ "$(basename "${existing}")" == "${expected}" ]]; then
        found=true
        break
      fi
    done
    [[ "${found}" == true ]] || fail "unexpected datapack zip installed: ${existing}"
  done
  shopt -u nullglob
}

check_latest_log() {
  local latest_log="${RUNTIME_DIR}/logs/latest.log"

  [[ -f "${latest_log}" ]] || fail "missing latest log: ${latest_log}"
  local provider_message='Hill: Minecraft Edition competition server enabled with development identity linking.'
  if [[ "${AUTH_MODE}" == microsoft ]]; then
    provider_message='Hill: Minecraft Edition competition server enabled with Microsoft school verification.'
  fi
  grep -Fq "${provider_message}" "${latest_log}" \
    || fail "Paper started without the configured Hill: Minecraft Edition authentication provider"
  if ! python3 "${REPO_DIR}/ops/check-startup-log.py" "${latest_log}"; then
    fail "latest.log contains datapack, registry, watchdog, exception, or ERROR lines"
  fi
}

verify_chunky_plugin() {
  local plugin_path="${RUNTIME_DIR}/plugins/${CHUNKY_FILENAME}"
  local existing

  [[ -f "${plugin_path}" ]] || fail "missing pinned Chunky plugin: ${plugin_path}"
  verify_sha512 "${plugin_path}" "${CHUNKY_SHA512}" || fail "Chunky plugin hash mismatch: ${plugin_path}"
  [[ -f "${CHUNKY_CONFIG}" ]] || fail "missing managed Chunky config: ${CHUNKY_CONFIG}"
  require_line "${CHUNKY_CONFIG}" "continue-on-restart: true"
  require_line "${CHUNKY_CONFIG}" "update-interval: 60"
  shopt -s nullglob
  for existing in "${RUNTIME_DIR}"/plugins/*[Cc]hunky*.jar; do
    if [[ "$(basename "${existing}")" != "${CHUNKY_FILENAME}" ]]; then
      fail "unexpected Chunky plugin jar installed: ${existing}"
    fi
  done
  shopt -u nullglob
}

verify_people_template() {
  [[ -f "${PLUGIN_CONFIG}" ]] || fail "missing Hill: Minecraft Edition plugin config: ${PLUGIN_CONFIG}"
  grep -Eq '^  template-folder:[[:space:]]*world-templates/hill_people_template[[:space:]]*$' "${PLUGIN_CONFIG}" \
    || fail "Hill: Minecraft Edition config does not point People entries at world-templates/hill_people_template"
  grep -Eq '^  require-template:[[:space:]]*true[[:space:]]*$' "${PLUGIN_CONFIG}" \
    || fail "Hill: Minecraft Edition config must fail closed when the People template is unavailable"
  python3 "${REPO_DIR}/ops/check-campus-template.py" "${PEOPLE_TEMPLATE_DIR}" \
    || fail "invalid operator-selected People template"
}

verify_supplied_maps() {
  local imports="${RUNTIME_DIR}/plugins/Hill175/imported-worlds.yml"

  require_line "${PLUGIN_CONFIG}" "  hub-template-folder: world-templates/hill_hub"
  require_line "${PLUGIN_CONFIG}" "  authentication-template-folder: world-templates/hill_auth"
  python3 "${REPO_DIR}/ops/check-world-template.py" "${HUB_TEMPLATE_DIR}" \
    || fail "invalid operator-supplied hub map"
  grep -Eq "^hill_hub: ['\"]?[0-9a-f]{64}['\"]?$" "${imports}" 2>/dev/null \
    || fail "the plugin did not record importing the hub from ${HUB_TEMPLATE_DIR}"
  [[ -d "${RUNTIME_DIR}/hill_hub" || -d "${RUNTIME_DIR}/world/dimensions/minecraft/hill_hub" ]] \
    || fail "the hub world is not installed"
  if [[ -e "${AUTH_TEMPLATE_DIR}" || -L "${AUTH_TEMPLATE_DIR}" ]]; then
    python3 "${REPO_DIR}/ops/check-world-template.py" "${AUTH_TEMPLATE_DIR}" \
      || fail "invalid operator-supplied lobby map"
    grep -Eq "^hill_auth: ['\"]?[0-9a-f]{64}['\"]?$" "${imports}" 2>/dev/null \
      || fail "the plugin did not record importing the lobby from ${AUTH_TEMPLATE_DIR}"
  fi
}

require_line() {
  local file="$1"
  local expected="$2"

  grep -Fxq "${expected}" "${file}" || fail "missing expected line in ${file}: ${expected}"
}

is_excluded_restored_dimension() {
  local name="$1"

  case "${name}" in
    overworld|the_nether|the_end|hill_survival|hill_survival_nether|hill_survival_the_end)
      return 0
      ;;
    *)
      return 1
      ;;
  esac
}

verify_archived_primary_world_state_restored() {
  local archive_dir
  local retired_dir=''
  local source_root
  local destination_root
  local namespace_source
  local namespace
  local source
  local name
  local state_name

  [[ -f "${LAST_TRANSITION_ARCHIVE_FILE}" ]] || return
  archive_dir="$(tr -d '\r\n' < "${LAST_TRANSITION_ARCHIVE_FILE}")"
  [[ -n "${archive_dir}" ]] || fail "empty transition archive pointer: ${LAST_TRANSITION_ARCHIVE_FILE}"
  [[ -d "${archive_dir}" ]] || fail "missing transition archive directory: ${archive_dir}"
  if [[ -f "${RETIRED_PERSONAL_CAMPUS_ARCHIVE_FILE}" ]]; then
    retired_dir="$(tr -d '\r\n' < "${RETIRED_PERSONAL_CAMPUS_ARCHIVE_FILE}")"
    [[ "${retired_dir}" = /* && -f "${retired_dir}/reset-manifest.json" ]] \
      || fail "invalid retired personal campus archive: ${RETIRED_PERSONAL_CAMPUS_ARCHIVE_FILE}"
  fi

  source_root="${archive_dir}/world/dimensions"
  destination_root="${RUNTIME_DIR}/world/dimensions"
  if [[ -d "${source_root}" ]]; then
    shopt -s nullglob
    for namespace_source in "${source_root}"/*; do
      [[ -d "${namespace_source}" ]] || continue
      namespace="$(basename "${namespace_source}")"
      for source in "${namespace_source}"/*; do
        [[ -d "${source}" ]] || continue
        name="$(basename "${source}")"
        if [[ "${namespace}" == "minecraft" ]] && is_excluded_restored_dimension "${name}"; then
          continue
        fi
        [[ -d "${destination_root}/${namespace}/${name}" ]] && continue
        if [[ -n "${retired_dir}" && "${namespace}" == minecraft && "${name}" =~ ^hill_people_[a-f0-9]{12}$ ]] \
            && python3 "${REPO_DIR}/ops/check-campus-template.py" "${retired_dir}/world/dimensions/${namespace}/${name}"; then
          echo "Retired personal campus preserved outside the live world: ${namespace}:${name}"
          continue
        fi
        fail "archived custom dimension was not restored into new primary world: ${namespace}:${name}"
      done
    done
    shopt -u nullglob
  fi

  for state_name in players playerdata data stats advancements; do
    source="${archive_dir}/world/${state_name}"
    [[ -d "${source}" ]] || continue
    [[ -d "${RUNTIME_DIR}/world/${state_name}" ]] || fail "archived primary world ${state_name} directory was not restored"
  done
}

verify_primary_trio_seed_and_config() {
  local seed
  local old_name
  local nested

  [[ -f "${SURVIVAL_SEED_FILE}" ]] || fail "missing survival seed file: ${SURVIVAL_SEED_FILE}"
  seed="$(tr -d '[:space:]' < "${SURVIVAL_SEED_FILE}")"
  [[ "${seed}" =~ ^[0-9]+$ ]] || fail "survival seed file is not a positive integer"
  [[ -f "${PRIMARY_TRANSITION_MARKER}" ]] || fail "missing primary-trio transition marker: ${PRIMARY_TRANSITION_MARKER}"
  [[ -f "${SERVER_PROPERTIES}" ]] || fail "missing server.properties: ${SERVER_PROPERTIES}"
  [[ -f "${PLUGIN_CONFIG}" ]] || fail "missing Hill: Minecraft Edition plugin config: ${PLUGIN_CONFIG}"

  require_line "${PRIMARY_TRANSITION_MARKER}" "format=hill175-primary-trio-worldgen-v1"
  require_line "${PRIMARY_TRANSITION_MARKER}" "primary_world=world"
  require_line "${PRIMARY_TRANSITION_MARKER}" "survival_world=world"
  require_line "${PRIMARY_TRANSITION_MARKER}" "survival_nether_world=world_nether"
  require_line "${PRIMARY_TRANSITION_MARKER}" "survival_end_world=world_the_end"
  require_line "${PRIMARY_TRANSITION_MARKER}" "seed=${seed}"

  require_line "${SERVER_PROPERTIES}" "allow-flight=true"
  require_line "${SERVER_PROPERTIES}" "level-name=world"
  require_line "${SERVER_PROPERTIES}" "level-seed=${seed}"
  require_line "${SERVER_PROPERTIES}" "generate-structures=true"
  require_line "${SERVER_PROPERTIES}" "allow-nether=true"
  require_line "${SERVER_PROPERTIES}" "difficulty=normal"
  require_line "${SERVER_PROPERTIES}" "pvp=true"

  require_line "${PLUGIN_CONFIG}" "  survival: world"
  require_line "${PLUGIN_CONFIG}" "  survival-nether: world_nether"
  require_line "${PLUGIN_CONFIG}" "  survival-end: world_the_end"
  require_line "${PLUGIN_CONFIG}" "  seed: ${seed}"

  for old_name in hill_survival hill_survival_nether hill_survival_the_end; do
    [[ ! -e "${RUNTIME_DIR}/${old_name}" ]] || fail "old custom survival world still exists live: ${RUNTIME_DIR}/${old_name}"
    nested="${RUNTIME_DIR}/world/dimensions/minecraft/${old_name}"
    [[ ! -e "${nested}" ]] || fail "old custom survival world still exists live: ${nested}"
  done

  verify_archived_primary_world_state_restored
}

systemctl is-active --quiet hill175.service
systemctl --no-pager --full status hill175.service
ss -ltnp | grep -E '(:25566)([[:space:]]|$)'
verify_chunky_plugin
verify_people_template
verify_supplied_maps
verify_worldgen_datapacks
verify_primary_trio_seed_and_config
python3 "${REPO_DIR}/ops/install-campus-recovery.py" verify --runtime "${RUNTIME_DIR}"
if [[ "$(python3 "${REPO_DIR}/ops/check-auth-config.py" --file "${AUTH_ENV_FILE}" --print packet-replay-enabled)" == true ]]; then
  bash "${REPO_DIR}/ops/install-packet-replay.sh" verify --runtime "${RUNTIME_DIR}"
  grep -Fq 'Private packet replay enabled:' "${RUNTIME_DIR}/logs/latest.log" \
    || fail "Private packet recorder did not initialize"
fi
if grep -Fq 'Blueprint initialization/recovery failed' "${RUNTIME_DIR}/logs/latest.log"; then
  fail "Blueprint did not initialize"
elif grep -Fq 'Personal campuses and blueprint ready' "${RUNTIME_DIR}/logs/latest.log"; then
  # Personal campuses keep blueprint recovery snapshots; shared-campus Restic recovery only runs in shared mode.
  :
else
  grep -Fq 'Campus recovery: Restic every 300 seconds' "${RUNTIME_DIR}/logs/latest.log" \
    || fail "Campus recovery did not initialize"
fi
if [[ "${AUTH_MODE}" == microsoft ]]; then
  require_line "${SERVER_PROPERTIES}" "online-mode=true"
  auth_port="$(python3 "${REPO_DIR}/ops/check-auth-config.py" --file "${AUTH_ENV_FILE}" --print port)"
  ss -ltn | grep -Eq "127\\.0\\.0\\.1:${auth_port}[[:space:]]" \
    || fail "Microsoft authentication listener is missing on loopback"
else
  require_line "${PLUGIN_CONFIG}" "  provider: always-approve-development-stub"
  require_line "${PLUGIN_CONFIG}" "  development-stub-acknowledged: true"
fi
bedrock_enabled="$(python3 "${REPO_DIR}/ops/check-auth-config.py" --file "${AUTH_ENV_FILE}" --print bedrock-enabled)"
if [[ "${bedrock_enabled}" == true ]]; then
  bedrock_port="$(python3 "${REPO_DIR}/ops/check-auth-config.py" --file "${AUTH_ENV_FILE}" --print bedrock-port)"
  python3 "${REPO_DIR}/ops/install-bedrock.py" verify --runtime "${RUNTIME_DIR}" --port "${bedrock_port}"
  require_line "${SERVER_PROPERTIES}" "enforce-secure-profile=false"
  ss -lun | grep -Eq ":${bedrock_port}[[:space:]]" || fail "Bedrock RakNet listener is missing"
  ss -lun | grep -Eq ":$((bedrock_port + 1))[[:space:]]" || fail "Bedrock WebRTC listener is missing"
  ss -ltn | grep -Eq ":${bedrock_port}[[:space:]]" || fail "Bedrock signaling listener is missing"
  grep -Fq '[floodgate] Enabling floodgate' "${RUNTIME_DIR}/logs/latest.log" || fail "Floodgate was not enabled"
else
  python3 "${REPO_DIR}/ops/install-bedrock.py" verify --runtime "${RUNTIME_DIR}" --java-only
fi
for plugin in ViaVersion ViaBackwards; do
  grep -Fq "[${plugin}] Enabling ${plugin}" "${RUNTIME_DIR}/logs/latest.log" || fail "${plugin} was not enabled"
done
check_latest_log
journalctl -u hill175.service -n 160 --no-pager | grep -E 'Hill175|Done \(|datapack|ERROR|WARN' || true
echo "File/log smoke checks passed. In-game smoke still must run /datapack list and survival chunk/structure checks."
