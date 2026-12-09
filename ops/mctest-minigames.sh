#!/usr/bin/env bash
# Invoked by the school deployers while they hold the shared LAN update lock.
set -euo pipefail
umask 077

action=$1
hub=$2
hub_unit=$3
unit=hill175-minigames.service
user_units="${XDG_CONFIG_HOME:-$HOME/.config}/systemd/user"
runtime="$HOME/hill175-minigames"
live="$runtime/plugins/HillMinigames.jar"
candidate=build/minigames/HillMinigames.jar

if [[ "$action" != enable && ! -f "$user_units/$unit" ]]; then
  exit 0
fi

install_changed() {
  local source=$1 target=$2 mode=$3 temporary
  cmp -s "$source" "$target" && return 0
  temporary=$(mktemp "${target}.XXXXXX")
  if install -m "$mode" "$source" "$temporary" && mv -fT "$temporary" "$target"; then
    return 0
  fi
  rm -f -- "$temporary"
  return 1
}

verify() {
  local invocation logs deadline
  invocation=$(systemctl --user show "$unit" -p InvocationID --value) || return 1
  [[ -n "$invocation" ]] || return 1
  deadline=$((SECONDS + 360))
  while (( SECONDS < deadline )); do
    systemctl --user is-active --quiet "$unit" || return 1
    [[ "$(systemctl --user show "$unit" -p InvocationID --value)" == "$invocation" ]] || return 1
    logs=$(journalctl --user -u "$unit" "_SYSTEMD_INVOCATION_ID=$invocation" -o cat --no-pager |
      sed -n '/\[HillMinigames\].*Minigame admission ready/p; /]: Done (/p; /Started Geyser on /p') || return 1
    if [[ "$logs" == *"[HillMinigames]"*"Minigame admission ready"* &&
          "$logs" == *"]: Done ("* && "$logs" == *"Started Geyser on "* ]] &&
      ss -H -lnt '( sport = :25568 )' | grep -qF '10.99.47.102:25568' &&
      ss -H -lnu '( sport = :19134 )' | grep -qF '10.99.47.102:19134'; then
      return 0
    fi
    sleep 3
  done
  return 1
}

start_verified() {
  if ! systemctl --user start "$unit" || ! verify; then
    systemctl --user stop "$unit"
    echo "Minigame startup verification failed. Check journalctl --user -u $unit." >&2
    return 1
  fi
}

case "$action" in
  enable|refresh|bedrock)
    online_mode=$4
    paper=${5:-"$hub/paper.jar"}
    [[ "$action" != bedrock ]] || candidate=$live
    [[ -f "$candidate" ]] || { echo "Missing minigame plugin: $candidate." >&2; exit 1; }
    [[ ! -L "$runtime" ]] || { echo "The minigame runtime cannot be a symlink." >&2; exit 1; }
    mkdir -p "$runtime" "$user_units"
    if [[ ! -f "$user_units/$unit" && -n "$(find "$runtime" -mindepth 1 -maxdepth 1 -print -quit)" && ! -f "$runtime/endpoints.env" ]]; then
      echo "The minigame runtime exists and is unmanaged." >&2
      exit 1
    fi
    python3 ops/configure-minigames.py "$hub" "$runtime" "$candidate" "$paper" "$online_mode" --check
    if [[ -f "$user_units/$unit" ]]; then
      systemctl --user stop "$unit"
    fi
    python3 ops/configure-minigames.py "$hub" "$runtime" "$candidate" "$paper" "$online_mode"
    install_changed ops/systemd/hill175-minigames.service "$user_units/$unit" 0644
    systemctl --user daemon-reload
    start_verified
    systemctl --user enable "$unit"
    if [[ "$action" != bedrock ]]; then
      mkdir -p "$user_units/$hub_unit.d"
      printf '[Service]\nEnvironmentFile=%s\n' "$runtime/endpoints.env" > "$user_units/$hub_unit.d/minigames.conf"
      systemctl --user daemon-reload
    fi
    ;;
  nightly)
    [[ -f "$candidate" && -f "$live" && ! -L "$live" ]]
    if cmp -s "$candidate" "$live"; then
      start_verified
    else
      systemctl --user stop "$unit"
      install_changed "$live" "$live.previous" 0600
      install_changed "$candidate" "$live" 0644
      if ! start_verified; then
        install_changed "$live.previous" "$live" 0644
        start_verified
        exit 1
      fi
      rm -- "$live.previous"
    fi
    ;;
  *) exit 2 ;;
esac
echo "Minigame Paper is ready on TCP 25568 and UDP 19134."
