param(
    [Parameter(Mandatory)][string]$Standalone,
    [Parameter(Mandatory)][string]$SmallPlate,
    [Parameter(Mandatory)][string]$LabeledPlate,
    [string]$JavaHome = $env:JAVA_HOME,
    [string]$WorkflowJar,
    [string]$PicoExamples,
    [string]$IncucyteArchive
)
$ErrorActionPreference = 'Stop'
$root = (Resolve-Path -LiteralPath $Standalone).Path
$repo = Split-Path $PSScriptRoot
$jdk = (Resolve-Path -LiteralPath $JavaHome).Path
$app = Join-Path $root 'QuPath-v0.7.0-Windows/app'
$jar = Get-ChildItem (Join-Path $repo 'build/libs') -Filter 'qupath-ci-hcs-ome-zarr-*.jar' |
    Sort-Object LastWriteTime -Descending | Select-Object -First 1
if (!$jar) { throw 'Build the HCS extension JAR before running this test.' }
$small = (Resolve-Path -LiteralPath $SmallPlate).Path
$labeled = (Resolve-Path -LiteralPath $LabeledPlate).Path
$tag = [guid]::NewGuid().ToString('N').Substring(0,8)
$work = (New-Item -ItemType Directory -Force (Join-Path $repo "build/hcs-smoke-$tag")).FullName
$fixture = Join-Path $work 'fixture.ome.zarr'
$python = Join-Path $root 'PythonEnvs/qupathenv/python.exe'
& $python (Join-Path $PSScriptRoot 'fixture.py') $fixture
if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }
$classpath = "$app\*;$($jar.FullName)"
& (Join-Path $jdk 'bin/javac.exe') -cp $classpath -d $work (Join-Path $PSScriptRoot 'HcsSmoke.java')
if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }
& (Join-Path $jdk 'bin/java.exe') '--enable-native-access=ALL-UNNAMED' '-Djava.awt.headless=true' "-Dqupath.prefs.name=io.github.qupath/ci-hcs-headless-$tag" -cp "$classpath;$work" qupath.ext.cihcs.HcsSmoke $small $labeled $work $fixture
if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }

$qualityFixture = Join-Path $work 'qc-fixture.ome.zarr'
& $python (Join-Path $PSScriptRoot 'fixture.py') $qualityFixture
if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }
& (Join-Path $jdk 'bin/javac.exe') -cp $classpath -d $work (Join-Path $PSScriptRoot 'HcsQualitySmoke.java')
if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }
& (Join-Path $jdk 'bin/java.exe') '--enable-native-access=ALL-UNNAMED' '-Djava.awt.headless=true' -cp "$classpath;$work" qupath.ext.cihcs.HcsQualitySmoke $qualityFixture $work
if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }

& (Join-Path $jdk 'bin/javac.exe') -cp $classpath -d $work (Join-Path $PSScriptRoot 'HcsReplicatesSmoke.java')
if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }
& (Join-Path $jdk 'bin/java.exe') '--enable-native-access=ALL-UNNAMED' '-Djava.awt.headless=true' -cp "$classpath;$work" qupath.ext.cihcs.HcsReplicatesSmoke $fixture $work
if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }

if ($IncucyteArchive) {
    $archive = (Resolve-Path -LiteralPath $IncucyteArchive).Path
    & (Join-Path $jdk 'bin/javac.exe') -cp $classpath -d $work (Join-Path $PSScriptRoot 'IncucyteSmoke.java')
    if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }
    & (Join-Path $jdk 'bin/java.exe') '--enable-native-access=ALL-UNNAMED' '-Djava.awt.headless=true' -cp "$classpath;$work" qupath.ext.cihcs.IncucyteSmoke $archive $work
    if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }
    $calibrationFixture = Join-Path $work 'calibration.ome.zarr'
    & $python (Join-Path $PSScriptRoot 'fixture.py') $calibrationFixture
    if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }
    & (Join-Path $jdk 'bin/javac.exe') -cp $classpath -d $work (Join-Path $PSScriptRoot 'HcsCalibrationSmoke.java')
    if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }
    & (Join-Path $jdk 'bin/java.exe') '--enable-native-access=ALL-UNNAMED' '-Djava.awt.headless=true' "-Dqupath.prefs.name=io.github.qupath/ci-hcs-calibration-$tag" -cp "$classpath;$work" qupath.ext.cihcs.HcsCalibrationSmoke $calibrationFixture $archive
    if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }
}

if ($PicoExamples) {
    $examples = (Resolve-Path -LiteralPath $PicoExamples).Path
    & (Join-Path $jdk 'bin/javac.exe') -cp $classpath -d $work (Join-Path $PSScriptRoot 'HcsPicoSmoke.java')
    if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }
    & (Join-Path $jdk 'bin/java.exe') '--enable-native-access=ALL-UNNAMED' '-Djava.awt.headless=true' "-Dqupath.prefs.name=io.github.qupath/ci-hcs-pico-$tag" -cp "$classpath;$work" qupath.ext.cihcs.HcsPicoSmoke (Join-Path $examples 'Cells') (Join-Path $examples 'Screen_TKI') $small $work
    if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }
    $env:CI_HCS_PICO = Join-Path $examples 'Cells/images-0.db'
}

if ($WorkflowJar) {
    $extensions = (New-Item -ItemType Directory -Force (Join-Path $work 'profile/extensions')).FullName
    Copy-Item -LiteralPath $jar.FullName,(Resolve-Path -LiteralPath $WorkflowJar).Path -Destination $extensions
    $env:CI_HCS_TEST = $work
    $env:CI_HCS_SMALL = $small
    $env:CI_HCS_LABELED = $labeled
    $env:CI_HCS_FIXTURE = $fixture
    $env:QUPATH_BASE = $root
    $log = Join-Path $work 'desktop.log'
    Write-Host $log
    $arguments = @('-q', "-Dqupath.prefs.name=io.github.qupath/ci-hcs-test-$tag",
        'script', (Join-Path $PSScriptRoot 'desktop-smoke.groovy'))
    & (Join-Path $root 'QuPath-v0.7.0-Windows/QuPath-0.7.0 (console).exe') @arguments *> $log
    $code = $LASTEXITCODE
    Get-Content -LiteralPath $log -Tail 30
    if ($code -ne 0) { exit $code }
    if (!(Select-String -LiteralPath $log -Quiet -SimpleMatch 'HCS_DESKTOP_WORKFLOW_OK')) {
        throw 'Missing desktop verification. See the desktop log.'
    }
}
