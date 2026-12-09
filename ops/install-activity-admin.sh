#!/usr/bin/env bash
# Adds the staff activity dashboard to the school VM's existing minecraft.thehill.org nginx site and sets a login.
# Run on mctest from the deployed checkout:
#   sudo bash ~/hill175-staging/ms-link-source/ops/install-activity-admin.sh <dashboard-username>
# Run it again with another username to add a login, or with the same one to change its password.
set -euo pipefail
umask 022

user=${1:-}
[[ "$user" =~ ^[A-Za-z0-9._-]{1,32}$ ]] || {
  echo "Usage: sudo bash $0 <dashboard-username>   (letters, digits, dot, dash or underscore)" >&2; exit 2;
}
[[ $EUID -eq 0 ]] || { echo "Run this with sudo." >&2; exit 1; }

here=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
site=/etc/nginx/conf.d/hill175-mctest.conf
zone=/etc/nginx/conf.d/hill175-activity-zone.conf
snippet=/etc/nginx/snippets/hill175-activity-admin.conf
logins=/etc/nginx/hill175-activity.htpasswd
[[ -f "$site" ]] || { echo "Cannot find the campus site at $site." >&2; exit 1; }

read -rsp "New dashboard password for $user: " password; echo
read -rsp "Type it again: " again; echo
[[ "$password" == "$again" ]] || { echo "The passwords did not match. Nothing changed." >&2; exit 1; }
(( ${#password} >= 10 )) || { echo "Use at least 10 characters. Nothing changed." >&2; exit 1; }
hash=$(printf '%s\n' "$password" | openssl passwd -6 -stdin)
unset password again

backup=/var/backups/hill175-nginx-$(date +%Y%m%d-%H%M%S)
mkdir -p "$backup"
for file in "$site" "$zone" "$snippet" "$logins"; do
  if [[ -e "$file" ]]; then cp -a "$file" "$backup/"; fi
done
restore() {
  for file in "$site" "$zone" "$snippet" "$logins"; do
    if [[ -e "$backup/$(basename "$file")" ]]; then cp -a "$backup/$(basename "$file")" "$file"; else rm -f -- "$file"; fi
  done
  echo "Restored the previous nginx files from $backup." >&2
}
trap 'restore' ERR

install -m 0644 "$here/nginx/hill175-activity-zone.conf" "$zone"
install -D -m 0644 "$here/nginx/hill175-activity-admin.conf" "$snippet"
if ! grep -qF "include $snippet;" "$site"; then
  # The dashboard locations go into the existing server block, ahead of its catch-all location.
  awk -v line="    include $snippet;" '!done && /^[[:space:]]*location \/ \{/ { print line; done = 1 } { print }' "$site" > "$site.new"
  grep -qF "include $snippet;" "$site.new" || { rm -f -- "$site.new"; false; }
  install -m 0644 "$site.new" "$site"
  rm -f -- "$site.new"
fi

staged=$(mktemp /etc/nginx/.hill175-activity.XXXXXX)
{ if [[ -f "$logins" ]]; then grep -v "^$user:" "$logins" || true; fi; printf '%s:%s\n' "$user" "$hash"; } > "$staged"
chown root:www-data "$staged"
chmod 0640 "$staged"
mv -f "$staged" "$logins"

nginx -t
systemctl reload nginx
trap - ERR
echo "The dashboard is ready at https://minecraft.thehill.org/admin/password (login: $user)."
