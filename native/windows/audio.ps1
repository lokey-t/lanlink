param([switch]$Capture,[switch]$Microphone,[switch]$Probe,[switch]$MuteWhileConnected)
$ErrorActionPreference = 'Stop'
Add-Type -Path (Join-Path $PSScriptRoot 'Audio.cs')
if($MuteWhileConnected){ [LanLink.RemoteAudio]::MuteWhileConnected(); exit 0 }
if($Probe){ if(-not [LanLink.RemoteAudio]::HasVirtualMicrophone()){exit 2}; exit 0 }
[LanLink.RemoteAudio]::Run($Capture.IsPresent,$Microphone.IsPresent)
