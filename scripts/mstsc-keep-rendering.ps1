# Run on the PC that launches mstsc.exe, then reopen Remote Desktop.
[CmdletBinding(SupportsShouldProcess)]
param([ValidateSet('Status', 'Enable', 'Undo')][string]$Action = 'Status')

$ErrorActionPreference = 'Stop'
$path = 'HKCU:\Software\Microsoft\Terminal Server Client'
$name = 'RemoteDesktop_SuppressWhenMinimized'
$key = Get-Item -LiteralPath $path
$value = $key.GetValue($name)
if ($null -ne $value -and ($key.GetValueKind($name) -ne 'DWord' -or $value -ne 2)) {
    throw "Existing custom setting ($value). Not changing $path\$name."
}

if ($Action -eq 'Enable' -and $null -eq $value) {
    if ($PSCmdlet.ShouldProcess($path, "Set $name to DWORD 2")) {
        New-ItemProperty -LiteralPath $path -Name $name -PropertyType DWord -Value 2 | Out-Null
    }
} elseif ($Action -eq 'Undo' -and $null -ne $value) {
    if ($PSCmdlet.ShouldProcess($path, "Remove $name")) {
        Remove-ItemProperty -LiteralPath $path -Name $name
    }
}

$current = (Get-Item -LiteralPath $path).GetValue($name, 'not set')
Write-Output "$path\$name = $current"
if ($Action -ne 'Status' -and (Get-Process mstsc -ErrorAction SilentlyContinue)) {
    Write-Warning 'Close and reopen mstsc.exe for changes to take effect. Do not sign out of Windows.'
}
