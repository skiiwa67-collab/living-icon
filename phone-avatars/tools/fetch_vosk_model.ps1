# Fetches the offline Vosk speech model (Apache-2.0, no key) into app assets. Run from the project root.
$ErrorActionPreference = 'Stop'
$url = 'https://alphacephei.com/vosk/models/vosk-model-small-en-us-0.15.zip'
$sha = '30f26242c4eb449f948e42cb302dd7a686cb29a3423a8367f99ff41780942498'
$zip = Join-Path $env:TEMP 'vosk-model-small-en-us-0.15.zip'
$dest = 'app\src\main\assets\vosk-model-small-en-us'
if (Test-Path "$dest\uuid") { if ((Get-Content "$dest\uuid").Trim() -eq $sha) { Write-Output 'model already present'; exit 0 } }
if (-not (Test-Path $zip) -or (Get-FileHash $zip -Algorithm SHA256).Hash.ToLower() -ne $sha) { Invoke-WebRequest -Uri $url -OutFile $zip -UseBasicParsing }
if ((Get-FileHash $zip -Algorithm SHA256).Hash.ToLower() -ne $sha) { throw 'model checksum mismatch' }
$tmp = Join-Path $env:TEMP 'vosk-model-extract'
if (Test-Path $tmp) { Remove-Item $tmp -Recurse -Force }
Expand-Archive $zip -DestinationPath $tmp
New-Item -ItemType Directory -Force $dest | Out-Null
Copy-Item "$tmp\vosk-model-small-en-us-0.15\*" $dest -Recurse -Force
Set-Content -Path "$dest\uuid" -Value $sha -NoNewline
Write-Output "model ready in $dest"
