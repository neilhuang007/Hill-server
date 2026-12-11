# Nightly GitHub updates

All deployment is on `mctest`, the school Minecraft VM (see the
[deployment guide](deployment.md)). On `mctest`, the `hilladmin` user timer checks GitHub `main` every night at
**4:00 a.m. America/New_York**. Missed runs wait until the next night.
The job shares the manual deployment lock, pulls the clean source checkout,
and builds and tests the plugin while players are online. Only a changed
`plugins/Hill175.jar` triggers a graceful Paper restart. Connected players
can rejoin after startup. The same run rebuilds the campus website
(`campus-tour.service`) from the pulled checkout and restarts only the website
when its build changed, which leaves players connected. If the new site does not
answer on `/health`, the previous `site.jar` is restored. The updater leaves live settings, worlds, other
plugins and resource packs in place. An intentionally stopped server stays stopped.

Install the schedule as `hilladmin` from the school VM checkout:

```bash
cd ~/hill175-staging/ms-link-source
git pull --ff-only origin main
bash ops/mctest-nightly.sh --check
mkdir -p ~/.config/systemd/user
install -m 0644 ops/systemd/hill175-nightly.{service,timer} ~/.config/systemd/user/
systemctl --user daemon-reload
systemctl --user enable --now hill175-nightly.timer
systemctl --user list-timers hill175-nightly.timer --no-pager
```

`--check` pulls and tests source without installing the jar or restarting Paper.
The timer verifies Paper startup and Microsoft school verification in the new
service journal. If startup fails, it restores the previous jar and restarts
Paper. Later checks skip the rejected build until its contents change. To retry
the same build after correcting an external startup problem, remove
`~/.local/state/hill175-nightly/rejected`. If recovery also fails, the previous jar remains at
`~/.local/state/hill175-nightly/pending.jar` for the operator.
Read the result with `journalctl --user -u hill175-nightly.service`.
Pause future checks with `systemctl --user disable --now hill175-nightly.timer`.

## Run it now

To deploy GitHub `main` without waiting for the night, run the job on demand on
the VM. It takes the same update lock as a deployment; if another deployment
holds the lock, the job skips the run and leaves Paper alone.

```bash
systemctl --user start hill175-nightly.service
journalctl --user -u hill175-nightly.service -n 50 --no-pager
```

The nightly job installs only the plugin jar and the campus website. It leaves
the lobby, the Bedrock layer (Geyser, Floodgate, ViaVersion, ViaBackwards and the
Bedrock pack) and the minigame plugins and arenas as they are; use
`./ops/deploy-mctest.ps1` from Windows when those change. It does not install
unit files either: after a change to `ops/systemd/hill175-nightly.*`, install the
units again as above and run `systemctl --user daemon-reload`.

`ops/update-server.sh`, `ops/enable-auto-update.sh` and the `hill175-update`
units belong to a standalone root install under `/opt` and are not used.
No email or Slack alerts are configured; read the journal for each run's result.

References: [Git fast-forward pulls](https://git-scm.com/docs/git-pull) and
[systemd timer scheduling](https://www.freedesktop.org/software/systemd/man/latest/systemd.timer.html).
