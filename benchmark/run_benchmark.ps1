param(
    [string]$MapFile = "test\Big test map.mm",
    [string]$FreeplaneDir = "C:\Program Files\Freeplane"
)

$ErrorActionPreference = "Stop"

$java  = Join-Path $FreeplaneDir "runtime\bin\java.exe"
$javac = Join-Path $FreeplaneDir "runtime\bin\javac.exe"

if (-not (Test-Path $java)) {
    throw "Freeplane bundled Java not found at $java"
}

$fpCp = @(
    (Join-Path $FreeplaneDir "*")
    (Join-Path $FreeplaneDir "core\org.freeplane.core\lib\*")
    (Join-Path $FreeplaneDir "plugins\org.freeplane.plugin.script\lib\*")
) -join ";"

$jumperOut = "benchmark\build\jumper-classes"
$benchOut  = "benchmark\build\bench-classes"

New-Item -ItemType Directory -Force -Path $jumperOut, $benchOut | Out-Null

Write-Host "1/3 Compiling unmodified Freeplane-Jumper Groovy sources..."
$jumperSources = (Get-ChildItem -Path "src\main\groovy" -Recurse -Filter "*.groovy").FullName
& $java -cp $fpCp org.codehaus.groovy.tools.FileSystemCompiler -d $jumperOut @jumperSources
if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }

Write-Host "2/3 Compiling benchmark Java & @CompileStatic Groovy sources..."
$benchCp = "$jumperOut;$fpCp"
# Compile Java engines first (MapLoader, FlatColumnarIndex, TrigramInvertedIndex)
& $javac -cp $benchCp -d $benchOut `
    "benchmark\src\MapLoader.java" `
    "benchmark\src\FlatColumnarIndex.java" `
    "benchmark\src\TrigramInvertedIndex.java"
if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }

# Compile @CompileStatic Groovy engine
& $java -cp "$benchOut;$benchCp" org.codehaus.groovy.tools.FileSystemCompiler -d $benchOut `
    "benchmark\src\StaticGroovyFlatIndex.groovy"
if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }

# Compile Benchmark harness
& $javac -cp "$benchOut;$benchCp" -d $benchOut "benchmark\src\JumperBenchmark.java"
if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }

Write-Host "3/3 Running benchmark..."
& $java -Xms512m -Xmx2g -cp "$benchOut;$benchCp" JumperBenchmark $MapFile
exit $LASTEXITCODE
