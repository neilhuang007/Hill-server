# Hill Minecraft deployment

Connect to The Hill School network first.

* Java Edition: Select Multiplayer, then Add Server. Enter `java.thehill.org` and join.
* Bedrock Edition: Select Play, then Servers, then Add Server. Enter `bedrock.thehill.org`, set the port to `19132`, and join.

## Release workflow

1. Work, build and commit only on `main` in this checkout. `main` is the only branch. Do not create other branches, forks, git worktrees or release copies of the repository. Preserve other contributors' edits and integrate upstream changes before pushing.
2. Build with JDK 25. On Windows run `.\gradlew.bat clean test jar`. On Linux run `bash ./gradlew clean test jar`.
3. Push the tested revision to GitHub `main`. A request to prepare a release ends with the push and local verification. Make live changes when Neil requests deployment and the school network is reachable.
4. Deploy to the Ubuntu guest `mctest` on the school network. Its VM display name is `Minecraft Test`. Use PuTTY for SSH from Windows.

```powershell
plink.exe -hostkey "SHA256:kZqoupB3yuZeNK7x7T86/B5R9tIxWs3OUobFY9BLvBQ" -i "$env:USERPROFILE/.ssh/hillprk.ppk" hilladmin@10.99.47.102
```

5. Update the existing user service `hill175-ms-link-preview.service` in `/home/hilladmin/hill175-ms-link-preview`. Keep one Paper process on Java TCP port `25565`. Preserve its worlds and plugin data. The source checkout is `/home/hilladmin/hill175-staging/ms-link-source`. Pull with `git pull --ff-only origin main` and check the revision against GitHub. From Windows, `.\ops\deploy-mctest.ps1` takes the shared update lock, installs the release and verifies it. The script also uploads the Bedrock map pack and the sign in lobby from `runtime\lobby-red-spawn\hill_auth`. Keep the Red Spawn lobby by BreadBuilds outside Git. Use `-BedrockOnly` for a transport and pack update.

## School configuration

* Keep personal campuses enabled. Offer the optional campus pack when a player opens the map. Keep the gallery disabled and leave `HILL175_GALLERY_PUBLIC_URL` unset.
* Run full Microsoft sign in on the school VM. The Web redirect URI is `https://minecraft.thehill.org/auth/microsoft/callback`. nginx accepts school HTTPS traffic on port `443` and forwards sign in to `127.0.0.1:18087`. The test browser must trust the certificate for this hostname. Keep Entra credentials outside Git.
* At the login lobby, any player who supplies the shared administrator password through `/admin <password>` or the `/admin` form enters as Administrator. Save a permanent Administrator grant. Test that two fresh accounts using the same password can reconnect directly, and that a wrong password leaves the player in the lobby.
* Paper creates the 15 minute personal download link and serves the ZIP on `127.0.0.1:8791`. On the school VM, nginx routes `/student-map/` on the same HTTPS hostname to Paper. Leave `HILL175_STUDENT_DOWNLOAD_URL` unset to use that hostname. Java players click the chat link. Bedrock players copy the link from the native form. Both receive a Java world ZIP. Keep passwords, bearer URLs and download audit records outside Git.
* On deployment day, use a signed in player with a saved personal campus. Run `/download`, accept the terms, open the link from a school client and fetch the ZIP. Match the copy ID in `world/.hill175-copy.txt` to the entry in `student-downloads/fingerprints.tsv`. The [download guide](docs/operations/student-map-downloads.md) covers the region reader and expiry.

## Writing for Neil

Use sentences, commas, parentheses, numbered lists or asterisk bullets. Avoid dash punctuation in prose. Preserve verbatim evidence, command syntax, paths and URLs.
