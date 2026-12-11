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
  local invocation logs deadline settle= inspect_minigames=${1:-0}
  systemctl --user restart "$unit" || return 1
  invocation=$(systemctl --user show "$unit" -p InvocationID --value) || return 1
  [[ -n "$invocation" ]] || return 1
  deadline=$((SECONDS + 360))
  while (( SECONDS < deadline )); do
    systemctl --user is-active --quiet "$unit" || return 1
    [[ "$(systemctl --user show "$unit" -p InvocationID --value)" == "$invocation" ]] || return 1
    logs=$(journalctl --user -u "$unit" "_SYSTEMD_INVOCATION_ID=$invocation" -o cat --no-pager |
      sed -n '/\[Hill175\].*enabled with Microsoft school verification\./p; /Available minigames:/p; /Minigame arena ready in the hub server\./p; /]: Done (/p') || return 1
    if [[ "$logs" == *"[Hill175]"*"enabled with Microsoft school verification."* &&
          "$logs" == *"]: Done ("* ]]; then
      if [[ "$inspect_minigames" == 1 && "$logs" == *"Available minigames:"* ]]; then
        echo "$logs" >&2
        return 1
      fi
      # Hill reports its minigames a few seconds after Paper's Done line, and not at all when they are disabled.
      settle=${settle:-$((SECONDS + 30))}
      if [[ "$inspect_minigames" == 1 && "$logs" != *"Minigame arena ready in the hub server."* ]] && (( SECONDS < settle )); then
        sleep 3
        continue
      fi
      return 0
    fi
    sleep 3
  done
  return 1
}

site_unit=campus-tour.service

site_ready() {
  local deadline=$((SECONDS + 60))
  while (( SECONDS < deadline )); do
    curl -fsS --max-time 2 http://127.0.0.1:8788/health >/dev/null 2>&1 && return 0
    sleep 2
  done
  return 1
}

# Rebuild the campus website from this checkout and swap it in when it changed. Players stay connected.
sync_site() {
  local action=$1 site_dir site_jar build
  site_dir=$(systemctl --user show "$site_unit" -p WorkingDirectory --value 2>/dev/null) || site_dir=
  site_jar="$site_dir/site.jar"
  [[ -n "$site_dir" && -f "$site_jar" ]] || { echo "The campus website is not installed. Skipping it."; return 0; }
  build=$(mktemp -d) || return 1
  if ! bash ./ops/build-campus-tour.sh "$build/site.jar"; then
    rm -rf -- "$build"; echo "The campus website build failed." >&2; return 1
  fi
  if cmp -s "$build/site.jar" "$site_jar"; then
    rm -rf -- "$build"; echo "The campus website is current."; return 0
  fi
  if [[ "$action" == --check ]]; then
    rm -rf -- "$build"; echo "A campus website update is ready for the next nightly run."; return 0
  fi
  # set -e is off inside this function because main ignores its status, so check each step.
  if ! { install -m 0600 "$site_jar" "$site_jar.previous" &&
         install -m 0600 "$build/site.jar" "$site_jar.next" && mv -fT "$site_jar.next" "$site_jar"; }; then
    rm -rf -- "$build" "$site_jar.next"; echo "Could not install the campus website." >&2; return 1
  fi
  rm -rf -- "$build"
  if systemctl --user restart "$site_unit" && site_ready; then
    rm -f -- "$site_jar.previous"; echo "Deployed the campus website from $(git rev-parse --short HEAD)."; return 0
  fi
  echo "The new campus website did not start. Restoring the previous one." >&2
  mv -fT "$site_jar.previous" "$site_jar"
  systemctl --user restart "$site_unit" && site_ready || echo "The campus website needs attention." >&2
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
  local action=${1:---apply} repo runtime revision installed_digest candidate_digest installed_plugins=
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
  export JAVA_HOME=/opt/java25 PATH="/opt/java25/bin:$PATH"
  # A website failure keeps the previous site and never blocks the plugin update.
  sync_site "$action" || true

  installed_digest=$(sha256sum < "$live_jar" | cut -d' ' -f1)
  if [[ -f "$state/verified" && "$(<"$state/verified")" == "$revision $installed_digest" ]]; then
    if [[ "$action" == --check ]]; then
      echo "Already deployed $revision. Paper is current."
      return 0
    fi
    if installed_plugins=$(python3 ops/install-minigame-plugins.py --offline --plugins "$runtime/plugins"); then
      if [[ -z "$installed_plugins" ]]; then
        bash ops/mctest-minigames.sh retire "$unit"
        echo "Already deployed $revision. Paper is current."
        return 0
      fi
      echo "$installed_plugins"
    fi
  fi
  bash ./gradlew --no-daemon --max-workers=2 -q clean test jar
  shopt -s nullglob
  jars=(build/libs/*.jar)
  [[ ${#jars[@]} == 1 ]] || { echo "Expected one Hill175 plugin jar." >&2; return 1; }
  candidate_digest=$(sha256sum < "${jars[0]}" | cut -d' ' -f1)
  if [[ "$installed_digest" != "$candidate_digest" && -f "$state/rejected" && "$(<"$state/rejected")" == "$candidate_digest" ]]; then
    echo "This plugin build previously failed startup. Waiting for a changed build." >&2
    return 1
  elif [[ "$action" == --check ]]; then
    echo "Verified build $revision is ready for the next nightly restart."
    return 0
  else
    systemctl --user is-active --quiet "$unit" || { echo "Paper stopped during the build. Deferring."; return 0; }
    local dependency_install
    dependency_install=$(python3 ops/install-minigame-plugins.py --offline --plugins "$runtime/plugins")
    [[ -z "$dependency_install" ]] || echo "$dependency_install"
    if [[ "$installed_digest" == "$candidate_digest" && -z "$installed_plugins$dependency_install" ]]; then
      echo "The installed plugin matches $revision. No restart needed."
    else
      mkdir -p "$state"
      install -m 0600 "$live_jar" "$backup.tmp"
      mv -fT "$backup.tmp" "$backup"
      replace_jar "${jars[0]}"
      if ! restart_and_verify 1; then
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
  fi
  if [[ "$action" == --apply ]]; then
    mkdir -p "$state"
    bash ops/mctest-minigames.sh retire "$unit"
    printf '%s %s\n' "$revision" "$candidate_digest" > "$state/verified.tmp"
    mv -fT "$state/verified.tmp" "$state/verified"
  fi
}

main "$@"
