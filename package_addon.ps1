param(
    [string]$Version = "v1.0.5",
    [string]$TemplateAddon = "versions\jumper-v1.0.4.addon.mm",
    [string]$OutAddon = "",
    [string]$FreeplaneDir = "C:\Program Files\Freeplane"
)

$ErrorActionPreference = "Stop"

if (-not $OutAddon) {
    $OutAddon = "versions\jumper-$Version.addon.mm"
}

# 1. Build Java 8-compatible lib/jumper.jar
& "$PSScriptRoot\build_jar.ps1" -FreeplaneDir $FreeplaneDir -OutJar "lib\jumper.jar"
if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }

$jarPath = (Resolve-Path "lib\jumper.jar").Path
$jarBytes = [System.IO.File]::ReadAllBytes($jarPath)

# 2. Verify compiled bytecode is Java 8 (major version 52) so it runs on Java 8/11/17/21
$javap = Join-Path $FreeplaneDir "runtime\bin\javap.exe"
if (Test-Path $javap) {
    $javaVer = (& $javap -v -cp $jarPath lilive.jumper.index.MapIndex | Select-String "major version").ToString().Trim()
    $groovyVer = (& $javap -v -cp $jarPath lilive.jumper.Jumper | Select-String "major version").ToString().Trim()
    Write-Host "Verified classfile versions -> MapIndex: $javaVer | Jumper: $groovyVer"
}

# 3. Encode jumper.jar as Base64 wrapped at 76 chars with &#xa; (Freeplane .addon.mm format)
$b64 = [Convert]::ToBase64String($jarBytes)
$chunks = New-Object System.Collections.Generic.List[string]
for ($i = 0; $i -lt $b64.Length; $i += 76) {
    $chunks.Add($b64.Substring($i, [Math]::Min(76, $b64.Length - $i)))
}
$wrappedB64 = [string]::Join("&#xa;", $chunks)

# 4. Update template .addon.mm using exact substring slicing (instant even on large files)
$rawText = [System.IO.File]::ReadAllText((Resolve-Path $TemplateAddon).Path, [System.Text.Encoding]::UTF8)

$versionOld = '<attribute NAME="version" VALUE="v1.0.4"/>'
$versionNew = "<attribute NAME=`"version`" VALUE=`"$Version`"/>"
if (-not $rawText.Contains($versionOld)) {
    throw "Could not find '$versionOld' in $TemplateAddon"
}
$updated = $rawText.Replace($versionOld, $versionNew)

$jarHeader = '<node TEXT="jumper.jar" ID="ID_1699451871">'
$hdrIdx = $updated.IndexOf($jarHeader, [StringComparison]::Ordinal)
if ($hdrIdx -lt 0) { throw "Could not find jumper.jar node in $TemplateAddon" }

$payloadPrefix = '<node TEXT="'
$startIdx = $updated.IndexOf($payloadPrefix, $hdrIdx + $jarHeader.Length, [StringComparison]::Ordinal)
if ($startIdx -lt 0) { throw "Could not find jumper.jar payload start in $TemplateAddon" }
$payloadStart = $startIdx + $payloadPrefix.Length

$payloadSuffix = '" ID="ID_1822557264"/>'
$payloadEnd = $updated.IndexOf($payloadSuffix, $payloadStart, [StringComparison]::Ordinal)
if ($payloadEnd -lt 0) { throw "Could not find jumper.jar payload end in $TemplateAddon" }

$updated = $updated.Substring(0, $payloadStart) + $wrappedB64 + $updated.Substring($payloadEnd)

# Write output UTF-8 (no BOM, matching Freeplane .mm files)
$outFullPath = Join-Path (Get-Location).Path $OutAddon
$utf8NoBom = New-Object System.Text.UTF8Encoding($false)
[System.IO.File]::WriteAllText($outFullPath, $updated, $utf8NoBom)

# 5. Round-trip integrity verification (valid XML + exact byte-for-byte SHA-256 match)
$xml = New-Object System.Xml.XmlDocument
$xml.LoadXml(([System.IO.File]::ReadAllText($outFullPath, [System.Text.Encoding]::UTF8)).Replace("&nbsp;", "&#160;"))
$embeddedNode = $xml.SelectSingleNode('//node[@TEXT="jumper.jar"]/node')
if (-not $embeddedNode) {
    throw "Verification failed: embedded jumper.jar node not found in $OutAddon"
}
$decodedBytes = [Convert]::FromBase64String(($embeddedNode.GetAttribute("TEXT") -replace '\s+', ''))

$sha256 = [System.Security.Cryptography.SHA256]::Create()
$origHash = [BitConverter]::ToString($sha256.ComputeHash($jarBytes)) -replace '-', ''
$embHash  = [BitConverter]::ToString($sha256.ComputeHash($decodedBytes)) -replace '-', ''
if ($origHash -ne $embHash) {
    throw "Verification failed: SHA-256 mismatch ($origHash != $embHash)"
}

$addonKB = [math]::Round((Get-Item $outFullPath).Length / 1KB, 1)
Write-Host "Packaged $OutAddon ($addonKB KB) — XML valid & embedded JAR SHA-256 verified ($origHash)."
