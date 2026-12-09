# Deploy the pushed main branch to the school LAN server (VM "mctest", Minecraft Test).
# Builds the Bedrock campus map pack here, uploads it with the sign-in lobby, then runs
# ops/mctest-update.sh on the VM, which pulls, builds, checks settings, installs and verifies.
#
#   .\ops\deploy-mctest.ps1                      # jar + lobby + Bedrock pack
#   .\ops\deploy-mctest.ps1 -SkipLobby           # keep the lobby already on the VM
#   .\ops\deploy-mctest.ps1 -BedrockOnly         # only Geyser, Floodgate, ViaVersion, configs and the Bedrock pack
#   .\ops\deploy-mctest.ps1 -CheckOnly           # only test the connection and the checkout
#   .\ops\deploy-mctest.ps1 -EnableMinigames    # provision or refresh dedicated Minigame Paper
# The Bedrock pack is built from the pushed origin/main, the same revision the VM installs.
param(
    [string]$Lobby = (Join-Path $PSScriptRoot '..\runtime\lobby-red-spawn\hill_auth'),
    [string]$MapAssets = (Join-Path $PSScriptRoot '..\runtime\hill175-bedrock-sim\plugins\Hill175\gallery-assets'),
    [switch]$SkipLobby,
    [switch]$SkipBedrockPack,
    [switch]$BedrockOnly,
    [switch]$EnableMinigames,
    [switch]$Tests,
    [switch]$CheckOnly
)
$ErrorActionPreference = 'Stop'
$root = Resolve-Path (Join-Path $PSScriptRoot '..')
$target = 'hilladmin@10.99.47.102'
$ssh = @('-batch', '-hostkey', 'SHA256:kZqoupB3yuZeNK7x7T86/B5R9tIxWs3OUobFY9BLvBQ', '-i', "$env:USERPROFILE/.ssh/hillprk.ppk")
$source = '~/hill175-staging/ms-link-source'

function Invoke-Remote([string]$command) {
    & plink.exe @ssh $target $command
    if ($LASTEXITCODE -ne 0) { throw "Remote command failed ($LASTEXITCODE)." }
}

# The VM pulls from GitHub, so deploy only what is pushed.
git -C $root fetch --quiet origin main
$local = (git -C $root rev-parse HEAD).Trim()
$remote = (git -C $root rev-parse origin/main).Trim()
if ($local -ne $remote) { throw "This checkout ($local) must match the pushed origin/main ($remote)." }
if (-not (Test-NetConnection 10.99.47.102 -Port 22 -InformationLevel Quiet -WarningAction SilentlyContinue)) {
    throw 'mctest (10.99.47.102:22) is unreachable. Connect to the school network first.'
}
Invoke-Remote "cd $source && git fetch --quiet origin main && echo VM checkout: `$(git rev-parse HEAD), GitHub main: `$(git rev-parse origin/main)"
if ($CheckOnly) { Write-Host "Connection and checkout OK; GitHub main is $remote."; return }

$stamp = Get-Date -Format 'yyyyMMdd-HHmmss'
$stage = "hill175-staging/deploy-$stamp"
Invoke-Remote "mkdir -p ~/$stage"
$arguments = @()
if ($EnableMinigames -and $BedrockOnly) { throw 'A full update is required to enable minigames.' }
if ($EnableMinigames) { $arguments += '--enable-minigames' }
if ($BedrockOnly) { $arguments += '--bedrock-only' }
if (-not $SkipLobby -and -not $BedrockOnly) {
    py -3 (Join-Path $root 'ops\check-world-template.py') $Lobby
    if ($LASTEXITCODE -ne 0) { throw "The lobby at $Lobby is not a valid map folder." }
    & pscp.exe @ssh -r -q $Lobby "${target}:$stage/"
    if ($LASTEXITCODE -ne 0) { throw 'Uploading the lobby failed.' }
    $arguments += "--lobby ~/$stage/$(Split-Path $Lobby -Leaf)"
}
if (-not $SkipBedrockPack) {
    # Build from the pushed revision, not the working tree, so the pack matches the code on the VM.
    $packSource = Join-Path ([System.IO.Path]::GetTempPath()) "hill175-pack-$stamp"
    $archive = "$packSource.zip"
    git -C $root archive --format=zip -o $archive origin/main ops/package-bedrock-ui.py server-assets src/main/resources
    if ($LASTEXITCODE -ne 0) { throw 'Exporting the pack sources from origin/main failed.' }
    Expand-Archive -Path $archive -DestinationPath $packSource -Force
    $builder = Join-Path $packSource 'ops\package-bedrock-ui.py'
    $pack = Join-Path $root 'build\bedrock-ui\hill-campus-ui.mcpack'
    $packArguments = @('--output', $pack)
    $usesMapAssets = Select-String -Path $builder -Pattern '--map-assets' -SimpleMatch -Quiet
    if ($usesMapAssets) { $packArguments += @('--map-assets', $MapAssets) }
    py -3 $builder @packArguments
    $built = $LASTEXITCODE
    Remove-Item -Recurse -Force $packSource, $archive
    if ($built -ne 0) { throw 'Building the Bedrock campus map pack failed.' }
    & pscp.exe @ssh -q $pack "${target}:$stage/hill-campus-ui.mcpack"
    if ($LASTEXITCODE -ne 0) { throw 'Uploading the Bedrock pack failed.' }
    $arguments += "--bedrock-pack ~/$stage/hill-campus-ui.mcpack"
    if ($usesMapAssets) {
        $mapSha1 = (Get-FileHash -Algorithm SHA1 (Join-Path $MapAssets 'campus-pack.zip')).Hash.ToLowerInvariant()
        $arguments += "--map-sha1 $mapSha1"
    }
}
if ($Tests) { $arguments += '--tests' }

# Take the shared update lock before pulling, then run the pulled update script under it.
$update = "set -e; cd $source; exec 9>~/hill175-staging/lan-update.lock; flock -n 9 || { echo 'Another update holds the lock.'; exit 1; }; " +
          "git pull --ff-only origin main; HILL175_LOCK_HELD=1 bash ops/mctest-update.sh $($arguments -join ' ')"
Invoke-Remote $update
Write-Host "Deployed $remote to mctest." -ForegroundColor Green
