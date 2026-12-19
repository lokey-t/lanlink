param([switch]$Capture,[switch]$Microphone,[switch]$Probe)
$ErrorActionPreference = 'Stop'
Add-Type -Path (Join-Path $PSScriptRoot 'Audio.cs')
if($Probe){ if([LanLink.RemoteAudio]::Cable() -eq $null){exit 2}; exit 0 }
[LanLink.RemoteAudio]::Run($Capture.IsPresent,$Microphone.IsPresent)
