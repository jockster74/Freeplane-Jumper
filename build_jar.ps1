param(
    [string]$FreeplaneDir = "C:\Program Files\Freeplane",
    [string]$OutJar = "lib\jumper.jar"
)

$ErrorActionPreference = "Stop"

$java  = Join-Path $FreeplaneDir "runtime\bin\java.exe"
$javac = Join-Path $FreeplaneDir "runtime\bin\javac.exe"
$jar   = Join-Path $FreeplaneDir "runtime\bin\jar.exe"

if (-not (Test-Path $java)) {
    throw "Freeplane bundled JDK not found at $FreeplaneDir\runtime\bin"
}

$fpCp = @(
    (Join-Path $FreeplaneDir "*")
    (Join-Path $FreeplaneDir "core\org.freeplane.core\lib\*")
    (Join-Path $FreeplaneDir "plugins\org.freeplane.plugin.script\lib\*")
) -join ";"

$buildClasses = "build\classes\main"
if (Test-Path $buildClasses) {
    Remove-Item -Recurse -Force $buildClasses
}
New-Item -ItemType Directory -Force -Path $buildClasses | Out-Null
$outParent = Split-Path -Parent $OutJar
if ($outParent) {
    New-Item -ItemType Directory -Force -Path $outParent | Out-Null
}

Write-Host "1/3 Compiling Java index core (src/main/java, target Java 8 bytecode)..."
$javaSources = (Get-ChildItem -Path "src\main\java" -Recurse -Filter "*.java").FullName
& $javac --release 8 -cp $fpCp -d $buildClasses @javaSources
if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }

Write-Host "2/3 Compiling Groovy sources (src/main/groovy, target Java 8 bytecode)..."
$groovySources = (Get-ChildItem -Path "src\main\groovy" -Recurse -Filter "*.groovy").FullName
& $java "-Dgroovy.target.bytecode=1.8" -cp "$buildClasses;$fpCp" org.codehaus.groovy.tools.FileSystemCompiler -d $buildClasses @groovySources
if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }

Write-Host "3/3 Packaging $OutJar..."
if (Test-Path $jar) {
    & $jar cf $OutJar -C $buildClasses .
    if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }
} else {
    # Fallback using .NET ZipFile if jar.exe is omitted from a minimal JRE
    Add-Type -AssemblyName System.IO.Compression.FileSystem
    if (Test-Path $OutJar) { Remove-Item -Force $OutJar }
    [System.IO.Compression.ZipFile]::CreateFromDirectory((Resolve-Path $buildClasses).Path, (Join-Path (Get-Location).Path $OutJar))
}

$sizeKB = [math]::Round((Get-Item $OutJar).Length / 1KB, 1)
Write-Host "Built $OutJar ($sizeKB KB) successfully."
