# Hill Minecraft deployment

## Release workflow

1. Work on local `main`. Preserve other contributors' edits and integrate upstream changes before pushing.
2. Build with JDK 25. On Windows run `.\gradlew.bat clean test jar`. On Linux run `bash ./gradlew clean test jar`.
3. Push the tested revision to GitHub `main`. A request to prepare a release ends with the push and local verification. Make live changes when Neil requests deployment and the school network is reachable.
4. Deploy to the Ubuntu guest `mctest` on the school network. Its VM display name is `Minecraft Test`. Use PuTTY for SSH from Windows.

```powershell
plink.exe -hostkey "SHA256:kZqoupB3yuZeNK7x7T86/B5R9tIxWs3OUobFY9BLvBQ" -i "$env:USERPROFILE/.ssh/hillprk.ppk" hilladmin@10.99.47.102
```

5. Check the active Paper unit and its working directory. The last recorded unit was `hill175-ms-link-preview.service`. Preserve the current worlds and configuration. In the server source checkout, run `git pull --ff-only origin main`, check the commit against GitHub, build, and update the existing service. Keep one Paper server on Java TCP port `25565`. From Windows, `.\ops\deploy-mctest.ps1` does all of this: it builds the Bedrock map pack, uploads it with the sign-in lobby from `runtime\lobby-red-spawn\hill_auth` (Red Spawn by BreadBuilds; keep it out of Git), then runs `ops/mctest-update.sh` on the VM, which takes the shared update lock, checks the production settings, installs and verifies. `-BedrockOnly` updates only Geyser, Floodgate, ViaVersion, their configs and the Bedrock map pack. Write only settings that differ from a component's defaults.

## School configuration

* Keep personal campuses enabled. Offer the optional campus pack when a player opens the map. Keep the gallery disabled and leave `HILL175_GALLERY_PUBLIC_URL` unset.
* Keep the Microsoft link available to new players. In link preview mode the browser can open Microsoft. Full school admission requires a working callback.
* At the login lobby, any player who supplies the shared administrator password through `/admin <password>` or the `/admin` form enters as Administrator. Access lasts for that connection. Test with two fresh accounts using the same password, and check that a wrong password leaves the player in the lobby.
* Paper creates the 15 minute personal download link and serves the ZIP on `127.0.0.1:8791`. In Microsoft mode, the installer routes `/student-map/` on the existing school sign in hostname to Paper through Cloudflare and nginx with a valid origin certificate. Leave `HILL175_STUDENT_DOWNLOAD_URL` unset to use that hostname. Java players click the chat link. Bedrock players copy the link from the native form. Both receive a Java world ZIP. Keep passwords, bearer URLs and download audit records outside Git.
* On deployment day, use a signed in player with a saved personal campus. Run `/download`, accept the terms, open the link from a school client and fetch the ZIP. Match the copy ID in `world/.hill175-copy.txt` to the entry in `student-downloads/fingerprints.tsv`. The [download guide](docs/operations/student-map-downloads.md) covers the region reader and expiry.

## Writing for Neil

Use sentences, commas, parentheses, numbered lists or asterisk bullets. Avoid dash punctuation in prose. Preserve verbatim evidence, command syntax, paths and URLs.
