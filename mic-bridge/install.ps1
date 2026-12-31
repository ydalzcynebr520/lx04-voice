# Keep the installer and its release manifest together.
param([switch]$NoOpenSettings, [switch]$Uninstall, [switch]$Restart, [switch]$Status)
& "$PSScriptRoot\artifacts\install.ps1" @PSBoundParameters
