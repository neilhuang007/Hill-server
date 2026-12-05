#!/usr/bin/env bash
# Run as the owner of the school VM's Paper user service.
set -euo pipefail
umask 077

unit=hill175-ms-link-preview.service
state="${XDG_STATE_HOME:-$HOME/.local/state}/hill175-nightly"
backup="$state/pending.jar"

# Replace the file by rename so Paper always sees a complete jar.
replace_jar() {
  local staged
  staged=$(mktemp "${live_jar}.XXXXXX") || return 1
  if install -m 0644 "$1" "$staged" && mv -fT "$staged" "$live_jar"; then
    return 0
  fi
  rm -f -- "$staged"
  return 1
}

restart_and_verify() {
  local invocation logs deadline
  systemctl --user restart "$unit" || return 1
  invocation=$(systemctl --user show "$unit" -p InvocationID --value) || return 1
  [[ -n "$invocation" ]] || return 1
  deadline=$((SECONDS + 360))
  while (( SECONDS < deadline )); do
    systemctl --user is-active --quiet "$unit" || return 1
    [[ "$(systemctl --user show "$unit" -p InvocationID --value)" == "$invocation" ]] || return 1
    logs=$(journalctl --user -u "$unit" "_SYSTEMD_INVOCATION_ID=$invocation" -o cat --no-pager |
      sed -n '/\[Hill175\].*enabled with Microsoft school verification\./p; /]: Done (/p') || return 1
    if [[ "$logs" == *"[Hill175]"*"enabled with Microsoft school verification."* &&
          "$logs" == *"]: Done ("* ]]; then
      return 0
    fi
    sleep 3
  done
  return 1
}

restore_previous() {
  echo "Restoring the previous Hill175 plugin." >&2
  replace_jar "$backup" && restart_and_verify || {
    echo "Recovery requires attention. Previous jar: $backup" >&2
    return 1
  }
  rm -- "$backup"
}

# Read the whole operation before git pull can replace the script.
main() {
  local action=${1:---apply} repo runtime revision installed_digest candidate_digest
  local -a jars
  [[ $# -le 1 && ( "$action" == --check || "$action" == --apply ) ]] || {
    echo "Usage: mctest-nightly.sh [--check | --apply]" >&2; return 2
  }
  repo=$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)
  cd "$repo"
  exec 9>"$HOME/hill175-staging/lan-update.lock"
  flock -n 9 || { echo "Another school deployment holds the lock. Skipping this run."; return 0; }
  if ! systemctl --user is-active --quiet "$unit"; then
    echo "Paper is stopped. Skipping the nightly update."
    return 0
  fi
  runtime=$(systemctl --user show "$unit" -p WorkingDirectory --value)
  [[ -n "$runtime" && -d "$runtime" ]] || { echo "Cannot locate Paper." >&2; return 1; }
  local live_jar="$runtime/plugins/Hill175.jar"
  [[ -f "$live_jar" && ! -L "$live_jar" ]] || { echo "Cannot locate the installed plugin." >&2; return 1; }
  if [[ -e "$backup" ]]; then
    echo "A previous deployment was interrupted." >&2
    [[ "$action" == --apply ]] && restore_previous
    return 1
  fi

  [[ "$(git branch --show-current)" == main &&
     "$(git config --get remote.origin.url)" == https://github.com/neilhuang007/Hill-server.git ]] || {
    echo "Expected the school server GitHub main checkout." >&2; return 1
  }
  local changes
  changes=$(git status --porcelain --untracked-files=all)
  [[ -z "$changes" ]] || { echo "Source checkout has local edits. Skipping deployment." >&2; return 1; }
  export GIT_TERMINAL_PROMPT=0
  git -c merge.autoStash=false pull --ff-only --no-rebase origin main
  revision=$(git rev-parse HEAD)
  [[ "$revision" == "$(git rev-parse FETCH_HEAD)" ]] || { echo "Local main is ahead of GitHub." >&2; return 1; }

  installed_digest=$(sha256sum < "$live_jar" | cut -d' ' -f1)
  if [[ -f "$state/verified" && "$(<"$state/verified")" == "$revision $installed_digest" ]]; then
    echo "Already deployed $revision. Paper is current."
    return 0
  fi
  export JAVA_HOME=/opt/java25 PATH="/opt/java25/bin:$PATH"
  bash ./gradlew --no-daemon --max-workers=2 -q clean test jar
  shopt -s nullglob
  jars=(build/libs/*.jar)
  [[ ${#jars[@]} == 1 ]] || { echo "Expected one Hill175 plugin jar." >&2; return 1; }
  candidate_digest=$(sha256sum < "${jars[0]}" | cut -d' ' -f1)
  if [[ "$installed_digest" == "$candidate_digest" ]]; then
    echo "The installed plugin matches $revision. No restart needed."
  elif [[ -f "$state/rejected" && "$(<"$state/rejected")" == "$candidate_digest" ]]; then
    echo "This plugin build previously failed startup. Waiting for a changed build." >&2
    return 1
  elif [[ "$action" == --check ]]; then
    echo "Verified build $revision is ready for the next nightly restart."
    return 0
  else
    systemctl --user is-active --quiet "$unit" || { echo "Paper stopped during the build. Deferring."; return 0; }
    mkdir -p "$state"
    install -m 0600 "$live_jar" "$backup.tmp"
    mv -fT "$backup.tmp" "$backup"
    replace_jar "${jars[0]}"
    if ! restart_and_verify; then
      echo "Startup verification failed for $revision." >&2
      restore_previous
      printf '%s\n' "$candidate_digest" > "$state/rejected.tmp"
      mv -fT "$state/rejected.tmp" "$state/rejected"
      return 1
    fi
    rm -- "$backup"
    rm -f -- "$state/rejected"
    echo "Deployed $revision. Paper and the school plugin are ready."
  fi
  if [[ "$action" == --apply ]]; then
    mkdir -p "$state"
    printf '%s %s\n' "$revision" "$candidate_digest" > "$state/verified.tmp"
    mv -fT "$state/verified.tmp" "$state/verified"
  fi
}

main "$@"
