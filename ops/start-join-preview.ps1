# Run one already-staged local Paper join preview in this console.
[CmdletBinding()]
param(
    [Parameter(Mandatory = $true)]
    [ValidateSet('Development', 'Microsoft')]
    [string]$Mode,
    [switch]$LinkOnly,

    # Microsoft only; omitted IDs are prompted for. Roles default to the plugin's app roles.
    [string]$TenantId,
    [string]$ClientId,
    [string]$PublicOrigin = 'https://minecraft.thehill.org',
    [string]$RequiredRole = 'Hill175.Student',
    [string]$StaffRole = 'Hill175.Staff',
    [string]$ModeratorRole = 'Hill175.Moderator',
    [string]$AdministratorRole = 'Hill175.Administrator'
)

$ErrorActionPreference = 'Stop'

function Assert-PaperProperties([string]$Path, [int]$Port) {
    $expected = @{ 'server-ip' = '127.0.0.1'; 'server-port' = "$Port"; 'online-mode' = 'true' }
    $seen = @{}
    $whitespace = [char[]]" `t`f"
    # Java Properties reads these bytes as ISO-8859-1. Accept ordinary staged keys,
    # refusing escaped keys or continuations so neither can hide an override.
    $text = [Text.Encoding]::GetEncoding(28591).GetString([IO.File]::ReadAllBytes($Path))
    foreach ($line in ($text -split '\r\n|\n|\r')) {
        if ($line -match '^[ \t\f]*(?:[#!]|$)') { continue }
        if ($line.EndsWith('\') -or $line -cnotmatch '^[ \t\f]*([^ \t\f:=]+)(.*)$') {
            throw "Use plain, single-line server properties in $Path."
        }
        $name = $Matches[1]
        $value = $Matches[2].TrimStart($whitespace)
        if ($name.Contains('\')) { throw "Escaped property names are not supported in $Path." }
        if ($name -cnotin $expected.Keys) { continue }
        if ($value.StartsWith('=') -or $value.StartsWith(':')) {
            $value = $value.Substring(1).TrimStart($whitespace)
        }
        if ($seen.ContainsKey($name) -or $value -cne $expected[$name]) {
            throw "Expected exactly one $name=$($expected[$name]) in $Path."
        }
        $seen[$name] = $true
    }
    foreach ($name in $expected.Keys) {
        if (-not $seen.ContainsKey($name)) { throw "Missing $name=$($expected[$name]) in $Path." }
    }
}

function Assert-GalleryDisabled([string]$Path) {
    # The staged Bukkit config uses an ordinary block mapping. Do not rewrite it.
    $text = [IO.File]::ReadAllText($Path)
    $headers = [regex]::Matches($text, '(?m)^(?:gallery|"gallery"|''gallery'')[ \t]*:.*$')
    if ($headers.Count -ne 1 -or $headers[0].Value -cnotmatch '^gallery:[ \t]*(?:#.*)?\r?$' -or
            $text -cmatch '(?m)^(?:gallery\.enabled|"gallery\.enabled"|''gallery\.enabled'')[ \t]*:') {
        throw "Stage a single gallery: block with enabled: false in $Path."
    }
    $section = $text.Substring($headers[0].Index + $headers[0].Length) -csplit '(?m)^[^ \t\r\n#]', 2
    $flags = [regex]::Matches($section[0], '(?m)^  (?:enabled|"enabled"|''enabled'')[ \t]*:.*$')
    if ($flags.Count -ne 1 -or $flags[0].Value -cnotmatch '^  enabled:[ \t]+false[ \t]*(?:#.*)?\r?$') {
        throw "Set gallery.enabled to false in $Path before launching the preview."
    }
}

function Assert-PortAvailable([int]$Port) {
    $listeners = [Net.NetworkInformation.IPGlobalProperties]::GetIPGlobalProperties().GetActiveTcpListeners()
    if ($listeners.Port -contains $Port) { throw "TCP port $Port is already listening; stop the other listener first." }
    $probe = [Net.Sockets.Socket]::new([Net.Sockets.AddressFamily]::InterNetwork,
        [Net.Sockets.SocketType]::Stream, [Net.Sockets.ProtocolType]::Tcp)
    try {
        $probe.ExclusiveAddressUse = $true
        $probe.Bind([Net.IPEndPoint]::new([Net.IPAddress]::Loopback, $Port))
    } catch {
        throw "Cannot bind 127.0.0.1:$Port. The port may be in use or reserved."
    } finally {
        $probe.Dispose()
    }
}

if ($env:OS -ne 'Windows_NT' -or $Host.Name -ne 'ConsoleHost' -or
        [Console]::IsInputRedirected -or [Console]::IsOutputRedirected -or [Console]::IsErrorRedirected) {
    throw 'Run this script directly in a visible Windows PowerShell console with no shell input/output redirection.'
}

$microsoft = $Mode -eq 'Microsoft'
if ($LinkOnly -and -not $microsoft) { throw '-LinkOnly requires -Mode Microsoft.' }
$variant = $Mode.ToLowerInvariant()
$port = if ($microsoft) { 25567 } else { 25566 }
$callbackPort = 8087
$root = Split-Path -Parent $PSScriptRoot
$runtime = Join-Path $root "runtime\hill175-join-preview\$variant"
$java = Join-Path $root 'runtime\tools\jdk25\jdk-25.0.4.1+1\bin\java.exe'
$properties = Join-Path $runtime 'server.properties'
$config = Join-Path $runtime 'plugins\Hill175\config.yml'
if (-not (Test-Path -LiteralPath $runtime -PathType Container)) { throw "Staged $Mode runtime not found: $runtime" }
foreach ($path in @($java, (Join-Path $runtime 'paper.jar'), $properties, $config)) {
    if (-not (Test-Path -LiteralPath $path -PathType Leaf)) { throw "Missing staged file: $path" }
}
Assert-PaperProperties $properties $port
Assert-GalleryDisabled $config
Assert-PortAvailable $port

$startInfo = [Diagnostics.ProcessStartInfo]::new()
$startInfo.FileName = $java
$startInfo.WorkingDirectory = $runtime
$previewOption = if ($LinkOnly) { '-Dhill175.preview.linkOnly=true ' } else { '' }
$startInfo.Arguments = $previewOption + '-Xms1G -Xmx2G -jar paper.jar --nogui'
# Use CreateProcess with a private environment and the original console/standard handles.
$startInfo.UseShellExecute = $false
$startInfo.CreateNoWindow = $false
$childEnv = $startInfo.EnvironmentVariables
foreach ($name in @($childEnv.Keys)) {
    if ($name -like 'HILL175_*' -or $name -in @('JAVA_TOOL_OPTIONS', 'JDK_JAVA_OPTIONS', '_JAVA_OPTIONS')) {
        $childEnv.Remove($name)
    }
}
$childEnv['HILL175_AUTH_MODE'] = $variant
$childEnv['HILL175_CAMPUS_PACK_PUBLIC_URL'] = 'http://127.0.0.1:18789'

if ($microsoft) {
    Assert-PortAvailable $callbackPort
    if (-not $PSBoundParameters.ContainsKey('TenantId')) { $TenantId = Read-Host 'Entra tenant (directory) ID' }
    if (-not $PSBoundParameters.ContainsKey('ClientId')) { $ClientId = Read-Host 'Entra application (client) ID' }
    foreach ($id in @($TenantId, $ClientId)) {
        $parsed = [Guid]::Empty
        if (-not [Guid]::TryParseExact($id, 'D', [ref]$parsed) -or $parsed -eq [Guid]::Empty -or
                $id -cnotmatch '^[0-9a-fA-F-]{36}$') {
            throw 'Supply real, nonzero tenant and client IDs as canonical GUIDs.'
        }
    }
    if (-not $LinkOnly -and -not $PSBoundParameters.ContainsKey('PublicOrigin')) {
        $enteredOrigin = Read-Host "Public HTTPS origin [$PublicOrigin]"
        if ($enteredOrigin) { $PublicOrigin = $enteredOrigin }
    }
    $uri = $null
    if ($PublicOrigin -notmatch '^https://(?:[A-Za-z0-9.-]+|\[[0-9A-Fa-f:.]+\])(?::443)?/?$' -or
            -not [Uri]::TryCreate($PublicOrigin, [UriKind]::Absolute, [ref]$uri) -or $uri.IsLoopback) {
        throw 'Supply a public HTTPS origin without credentials, a path, query, fragment, or non-default port.'
    }
    $origin = $uri.GetLeftPart([UriPartial]::Authority)
    $roles = [Collections.Generic.HashSet[string]]::new([StringComparer]::Ordinal)
    foreach ($role in @($RequiredRole, $StaffRole, $ModeratorRole, $AdministratorRole)) {
        if ($role -cnotmatch '^[A-Za-z0-9._-]{1,100}$' -or -not $roles.Add($role)) {
            throw 'Entra app role values must be valid and distinct.'
        }
    }
    $childEnv['HILL175_ENTRA_TENANT_ID'] = $TenantId
    $childEnv['HILL175_ENTRA_CLIENT_ID'] = $ClientId
    $childEnv['HILL175_AUTH_PUBLIC_URL'] = $origin
    $childEnv['HILL175_AUTH_PORT'] = "$callbackPort" # The plugin binds this port to 127.0.0.1.
    $childEnv['HILL175_ENTRA_REQUIRED_ROLE'] = $RequiredRole
    $childEnv['HILL175_ENTRA_STAFF_ROLE'] = $StaffRole
    $childEnv['HILL175_ENTRA_MODERATOR_ROLE'] = $ModeratorRole
    $childEnv['HILL175_ENTRA_ADMINISTRATOR_ROLE'] = $AdministratorRole
    if ($LinkOnly) {
        Write-Host 'Link-only preview: click [Open Microsoft sign-in] in Minecraft chat. Use /verify for a fresh link. Sign-in cannot complete in this preview.'
    } else {
        Write-Warning "Completing sign-in requires approved HTTPS routing for $origin/auth/start and $origin/auth/microsoft/callback to THIS preview at 127.0.0.1:$callbackPort, and the callback registered in Entra."
    }
} else {
    foreach ($name in @('TenantId', 'ClientId', 'PublicOrigin', 'RequiredRole', 'StaffRole', 'ModeratorRole', 'AdministratorRole')) {
        if ($PSBoundParameters.ContainsKey($name)) { throw "-$name is only valid with -Mode Microsoft." }
    }
}

$secret = $null
$secretBuffer = [IntPtr]::Zero
try {
    if ($LinkOnly) {
        $childEnv['HILL175_ENTRA_CLIENT_SECRET'] = [Guid]::NewGuid().ToString('N')
    } elseif ($microsoft) {
        $secret = Read-Host 'Rotated Entra application client secret VALUE (masked; do not enter the secret ID)' -AsSecureString
        if (-not $secret -or $secret.Length -eq 0) { throw 'A rotated Entra application client secret value is required.' }
        Assert-PortAvailable $callbackPort
        Assert-PortAvailable $port
        $secretBuffer = [Runtime.InteropServices.Marshal]::SecureStringToBSTR($secret)
        $childEnv['HILL175_ENTRA_CLIENT_SECRET'] = [Runtime.InteropServices.Marshal]::PtrToStringBSTR($secretBuffer)
        if ([string]::IsNullOrWhiteSpace($childEnv['HILL175_ENTRA_CLIENT_SECRET'])) {
            throw 'A rotated Entra application client secret value is required.'
        }
    }
    Write-Host "Starting $Mode Paper at 127.0.0.1:$port in $runtime. Type stop in this console to shut down."
    $paper = [Diagnostics.Process]::Start($startInfo)
} finally {
    # This is only the start-info copy. The launched Paper process keeps its own environment.
    $childEnv.Clear()
    if ($secretBuffer -ne [IntPtr]::Zero) { [Runtime.InteropServices.Marshal]::ZeroFreeBSTR($secretBuffer) }
    if ($secret) { $secret.Dispose() }
}
try {
    $paper.WaitForExit()
    if ($paper.ExitCode -ne 0) { throw "Paper exited with code $($paper.ExitCode). See its console output above." }
} finally {
    $paper.Dispose()
}
