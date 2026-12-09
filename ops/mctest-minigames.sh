#!/usr/bin/env bash
# Called after a successful full hub deployment while holding the LAN update lock.
set -euo pipefail

action=$1
case "$action" in
  retire) ;;
  nightly|refresh|enable|bedrock)
    # A deployer already running when Git updated its checkout can still call this path.
    exit 0 ;;
  *) exit 2 ;;
esac
hub_unit=$2
legacy_unit=hill175-minigames.service
user_units="${XDG_CONFIG_HOME:-$HOME/.config}/systemd/user"
fragment="$user_units/$legacy_unit"
legacy_runtime="$HOME/hill175-minigames"
drop_in="$user_units/$hub_unit.d/minigames.conf"

[[ "$hub_unit" == hill175-ms-link-preview.service && -f "$fragment" && ! -L "$fragment" ]] || exit 0
[[ "$(systemctl --user show "$legacy_unit" -p FragmentPath --value)" == "$fragment" &&
   "$(systemctl --user show "$legacy_unit" -p WorkingDirectory --value)" == "$legacy_runtime" &&
   ! -L "$legacy_runtime" ]] || exit 0
grep -Fxq 'ExecStartPre=/usr/bin/python3 %h/hill175-minigames/check-access.py' "$fragment" || exit 0

state=$(systemctl --user is-enabled "$legacy_unit" 2>/dev/null || true)
if [[ "$state" != enabled && "$state" != enabled-runtime && ! -f "$drop_in" ]] &&
    ! systemctl --user is-active --quiet "$legacy_unit"; then
  exit 0
fi

# The invocation check keeps a matching line from an earlier release from authorizing the stop.
invocation=$(systemctl --user show "$hub_unit" -p InvocationID --value)
[[ -n "$invocation" ]] || exit 0
ready=0
for attempt in {1..10}; do
  systemctl --user is-active --quiet "$hub_unit" || break
  [[ "$(systemctl --user show "$hub_unit" -p InvocationID --value)" == "$invocation" ]] || break
  logs=$(journalctl --user -u "$hub_unit" "_SYSTEMD_INVOCATION_ID=$invocation" -o cat --no-pager)
  if [[ "$logs" == *"[Hill175] Minigame arena ready in the hub server."* && "$logs" == *"]: Done ("* ]]; then
    ready=1
    break
  fi
  [[ "$attempt" == 10 ]] || sleep 2
done
if [[ "$ready" == 0 ]]; then
  echo "Legacy minigame service retained until campus minigames are verified."
  exit 0
fi

systemctl --user disable --now "$legacy_unit"
if [[ -f "$drop_in" && ! -L "$drop_in" ]] &&
    cmp -s "$drop_in" <(printf '[Service]\nEnvironmentFile=%s\n' "$legacy_runtime/endpoints.env"); then
  mv --backup=numbered -T -- "$drop_in" "$drop_in.retired"
  systemctl --user daemon-reload
fi
echo "Retired $legacy_unit. Its worlds and data remain at $legacy_runtime."
