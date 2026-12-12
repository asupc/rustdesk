[CmdletBinding()]
param(
    [Parameter(Mandatory = $true)]
    [ValidatePattern('\A(?:[A-Za-z0-9_][A-Za-z0-9_.-]*@)?[A-Za-z0-9][A-Za-z0-9.-]*\z')]
    [string] $Nas,

    [Parameter(Mandatory = $true)]
    [ValidatePattern('\A(?:/[A-Za-z0-9_-][A-Za-z0-9_.-]*)+\z')]
    [string] $DeployPath,

    [ValidateRange(1, 65535)]
    [int] $SshPort = 22,

    [ValidateRange(0, 44416)]
    [int] $PortOffset = 0,

    [ValidatePattern('\A[A-Za-z0-9][A-Za-z0-9.-]*\z')]
    [string] $RelayHost,

    [switch] $UseNamedVolume,

    [switch] $ExposeApi
)

$ErrorActionPreference = 'Stop'

function Invoke-Checked {
    param([string] $Tool, [string[]] $Arguments)
    # Native tools write progress and warnings to stderr. Under
    # $ErrorActionPreference = 'Stop', PowerShell 5.1 turns those lines into
    # terminating errors, so a successful build would abort the script. Keep
    # the preference local to this call and decide success by exit code.
    $previousPreference = $ErrorActionPreference
    $ErrorActionPreference = 'Continue'
    try {
        & $Tool @Arguments 2>&1 | ForEach-Object {
            if ($_ -is [System.Management.Automation.ErrorRecord]) {
                Write-Host $_.ToString()
            } else {
                $_
            }
        }
    } finally {
        $ErrorActionPreference = $previousPreference
    }
    if ($LASTEXITCODE -ne 0) {
        throw "$Tool exited with code $LASTEXITCODE. See the output above."
    }
}

$serverPath = Split-Path -Parent $PSScriptRoot
$sharedManifest = Join-Path $serverPath 'libs/hbb_common/Cargo.toml'
if (-not (Test-Path -LiteralPath $sharedManifest -PathType Leaf)) {
    throw 'Missing server/libs/hbb_common/Cargo.toml. Restore hbb_common from the matching server source checkout before building. See server/README.md.'
}

$docker = (Get-Command docker -CommandType Application | Select-Object -First 1).Source
$ssh = (Get-Command ssh -CommandType Application | Select-Object -First 1).Source
$scp = (Get-Command scp -CommandType Application | Select-Object -First 1).Source
$sshArgs = @('-o', 'BatchMode=yes', '-o', 'StrictHostKeyChecking=yes', '-p', "$SshPort", $Nas)
$scpArgs = @('-o', 'BatchMode=yes', '-o', 'StrictHostKeyChecking=yes', '-P', "$SshPort")

Write-Host 'Checking NAS Docker and Compose ...'
$platform = (Invoke-Checked $ssh ($sshArgs + "docker version --format '{{.Server.Os}}/{{.Server.Arch}}'") | Out-String).Trim()
if ($platform -cnotin @('linux/amd64', 'linux/arm64')) {
    throw "Unsupported NAS Docker platform: $platform. Expected linux/amd64 or linux/arm64."
}
$composeHelp = Invoke-Checked $ssh ($sshArgs + 'docker compose up --help') | Out-String
if ($composeHelp -notmatch '--wait-timeout\b') {
    throw 'NAS requires Docker Compose v2 with up --wait and --wait-timeout support.'
}

$id = [Guid]::NewGuid().ToString('N')
$localTemp = Join-Path ([System.IO.Path]::GetTempPath()) "rustdesk-nas-$id"
$remoteTemp = "$DeployPath/.rustdesk-upload-$id"
$archive = Join-Path $localTemp 'image.tar'
$remoteTempCreated = $false
$image = 'rustdesk-nas:local'
$portEnv = @()
if ($PortOffset -ne 0) {
    if (-not $RelayHost) {
        $RelayHost = ($Nas -split '@', 2)[-1]
    }
    $portEnv += "RUSTDESK_API_PORT=$($PortOffset + 21114)"
    $portEnv += "RUSTDESK_NAT_PORT=$($PortOffset + 21115)"
    $portEnv += "RUSTDESK_ID_PORT=$($PortOffset + 21116)"
    $portEnv += "RUSTDESK_RELAY_PORT=$($PortOffset + 21117)"
    $portEnv += "RUSTDESK_ID_WS_PORT=$($PortOffset + 21118)"
    $portEnv += "RUSTDESK_RELAY_WS_PORT=$($PortOffset + 21119)"
}
$apiBind = if ($ExposeApi) { '0.0.0.0' } else { '127.0.0.1' }
$portEnv += "RUSTDESK_API_BIND=$apiBind"
if ($RelayHost) {
    $portEnv += "RUSTDESK_RELAY_ADDRESS=${RelayHost}:$($PortOffset + 21117)"
}
$envLines = ($portEnv | ForEach-Object { "'$_'" }) -join ' '
$compose = "docker compose --env-file '$DeployPath/rustdesk.env' -f '$DeployPath/rustdesk.compose.yml' --project-directory '$DeployPath'"
$stagedCompose = "docker compose --env-file '$remoteTemp/rustdesk.env' -f '$remoteTemp/nas.compose.yml' --project-directory '$DeployPath'"
$uploads = @($archive, (Join-Path $PSScriptRoot 'nas.compose.yml'))
$installOverride = ''
if ($UseNamedVolume) {
    $uploads += (Join-Path $PSScriptRoot 'nas.volume.compose.yml')
    $compose += " -f '$DeployPath/nas.volume.compose.yml'"
    $stagedCompose += " -f '$remoteTemp/nas.volume.compose.yml'"
    $installOverride = "mv -f '$remoteTemp/nas.volume.compose.yml' '$DeployPath/nas.volume.compose.yml' && "
}

New-Item -ItemType Directory -Path $localTemp | Out-Null
try {
    Write-Host "Building hbbs and hbbr for $platform ..."
    Invoke-Checked $docker @('buildx', 'build', '--platform', $platform, '--load', '--tag', $image,
        '--file', (Join-Path $PSScriptRoot 'nas.Dockerfile'), $serverPath)
    Invoke-Checked $docker @('image', 'save', '--output', $archive, $image)

    Write-Host 'Uploading the image and Compose file ...'
    Invoke-Checked $ssh ($sshArgs + "umask 077 && mkdir -p '$DeployPath/data' && mkdir '$remoteTemp'")
    $remoteTempCreated = $true
    Invoke-Checked $ssh ($sshArgs + "umask 077 && printf '%s\n' $envLines > '$remoteTemp/rustdesk.env'")
    Invoke-Checked $scp ($scpArgs + $uploads + "${Nas}:${remoteTemp}/")

    Write-Host 'Starting hbbs and hbbr on the NAS ...'
    Invoke-Checked $ssh ($sshArgs + (
        "$stagedCompose config --quiet && " +
        "docker image load -i '$remoteTemp/image.tar' && " +
        "mv -f '$remoteTemp/nas.compose.yml' '$DeployPath/rustdesk.compose.yml' && " +
        "mv -f '$remoteTemp/rustdesk.env' '$DeployPath/rustdesk.env' && " + $installOverride +
        "$compose up -d --wait --wait-timeout 90 && $compose ps"))
    Write-Host 'Deployment is healthy. Client public key:'
    Invoke-Checked $ssh ($sshArgs + "$compose exec -T hbbs cat /data/id_ed25519.pub")
} finally {
    if ($remoteTempCreated) {
        & $ssh @sshArgs "rm -f '$remoteTemp/image.tar' '$remoteTemp/nas.compose.yml' '$remoteTemp/nas.volume.compose.yml' '$remoteTemp/rustdesk.env' && rmdir '$remoteTemp'"
        if ($LASTEXITCODE -ne 0) {
            Write-Warning "Could not clean up upload directory on NAS: $remoteTemp"
        }
    }
    Remove-Item -LiteralPath $localTemp -Recurse -Force
}
