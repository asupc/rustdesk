# Run on the PC that launches mstsc.exe, then reopen Remote Desktop.
[CmdletBinding(SupportsShouldProcess)]
param(
    [ValidateSet('Status', 'Enable', 'Undo')][string]$Action = 'Status',
    [string]$Path = 'HKCU:\Software\Microsoft\Terminal Server Client'
)

$ErrorActionPreference = 'Stop'
$name = 'RemoteDesktop_SuppressWhenMinimized'
$key = Get-Item -LiteralPath $path -ErrorAction SilentlyContinue
$value = if ($null -ne $key) { $key.GetValue($name, $null) } else { $null }
if ($null -ne $value -and ($key.GetValueKind($name) -ne 'DWord' -or $value -ne 2)) {
    throw "Existing custom setting ($value). Not changing $path\$name."
}

if ($Action -eq 'Enable' -and $null -eq $value) {
    if ($PSCmdlet.ShouldProcess($path, "Set $name to DWORD 2")) {
        New-Item -Path $path -Force | Out-Null
        New-ItemProperty -LiteralPath $path -Name $name -PropertyType DWord -Value 2 -Force | Out-Null
    }
} elseif ($Action -eq 'Undo' -and $null -ne $value) {
    if ($PSCmdlet.ShouldProcess($path, "Remove $name")) {
        Remove-ItemProperty -LiteralPath $path -Name $name -ErrorAction SilentlyContinue
    }
}

$currentKey = Get-Item -LiteralPath $path -ErrorAction SilentlyContinue
$current = if ($null -ne $currentKey) { $currentKey.GetValue($name, 'not set') } else { 'not set (key not found)' }
Write-Output "$path\$name = $current"
if ($Action -ne 'Status' -and (Get-Process mstsc -ErrorAction SilentlyContinue)) {
    Write-Warning 'Close and reopen mstsc.exe for changes to take effect. Do not sign out of Windows.'
}
