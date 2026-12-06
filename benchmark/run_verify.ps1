param(
    [string]$MapFile = "test\Big test map.mm",
    [string]$FreeplaneDir = "C:\Program Files\Freeplane"
)

$ErrorActionPreference = "Stop"

$java  = Join-Path $FreeplaneDir "runtime\bin\java.exe"
$javac = Join-Path $FreeplaneDir "runtime\bin\javac.exe"

$fpCp = @(
    "lib\jumper.jar"
    (Join-Path $FreeplaneDir "*")
    (Join-Path $FreeplaneDir "core\org.freeplane.core\lib\*")
    (Join-Path $FreeplaneDir "plugins\org.freeplane.plugin.script\lib\*")
) -join ";"

$testOut = "benchmark\build\verify-classes"
New-Item -ItemType Directory -Force -Path $testOut | Out-Null

& $javac -cp $fpCp -d $testOut `
    "benchmark\src\MapLoader.java" `
    "benchmark\src\FlatColumnarIndex.java" `
    "benchmark\src\IntegratedJumperTest.java"
if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }

& $java -Xms256m -Xmx1g -cp "$testOut;$fpCp" IntegratedJumperTest $MapFile
exit $LASTEXITCODE
