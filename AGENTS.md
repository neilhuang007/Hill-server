# Connect to the Hill Minecraft server

Connect to The Hill School network first.

* Java Edition: Select Multiplayer, then Add Server. Enter `java.thehill.org` and join.
* Bedrock Edition: Select Play, then Servers, then Add Server. Enter `bedrock.thehill.org`, set the port to `19132`, and join.

## Connect to the server VM

For shell access to `mctest` (Minecraft Test) from Windows, use PuTTY:

```powershell
plink.exe -hostkey "SHA256:kZqoupB3yuZeNK7x7T86/B5R9tIxWs3OUobFY9BLvBQ" -i "$env:USERPROFILE/.ssh/hillprk.ppk" hilladmin@10.99.47.102
```

## Deploy

All deployment is on `mctest`. Push `main` to GitHub, then run `./ops/deploy-mctest.ps1` from the school network. See `docs/operations/deployment.md`.

## Repository

Work, build and commit only on `main` in this checkout. `main` is the only branch. Do not create other branches, forks, git worktrees or release copies of the repository, and never reset, clean or stash the uncommitted work here.
