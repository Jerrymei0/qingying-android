param(
    [switch]$Setup,
    [switch]$SkipExport,
    [string[]]$Tasks = @('assembleDebug', 'testDebugUnitTest', 'lintDebug')
)
$ErrorActionPreference = 'Stop'
$taskRoot = $PSScriptRoot
Set-Location -LiteralPath $taskRoot
$taskBuildConfig = Get-Content -LiteralPath (Join-Path $taskRoot 'app\build.gradle.kts') -Raw
$taskVersionMatch = [regex]::Match($taskBuildConfig, '(?m)^\s*versionName\s*=\s*"([^"]+)"')
if (-not $taskVersionMatch.Success) { throw 'Android versionName is missing from app/build.gradle.kts.' }
$taskVersion = $taskVersionMatch.Groups[1].Value
if ($taskVersion -notmatch '^[0-9]+(?:\.[0-9]+){1,3}(?:-[A-Za-z0-9._-]+)?$') {
    throw 'Android versionName cannot be used as an APK file name.'
}
$taskTools = Join-Path $taskRoot '.android-tools'
if ($Setup -or -not (Test-Path -LiteralPath (Join-Path $taskTools 'jdk\bin\java.exe'))) {
    & python (Join-Path $taskRoot 'scripts\android_bootstrap.py')
    if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }
}
$env:JAVA_HOME = Join-Path $taskTools 'jdk'
$env:ANDROID_HOME = Join-Path $taskTools 'sdk'
$env:ANDROID_SDK_ROOT = $env:ANDROID_HOME
$env:ANDROID_USER_HOME = Join-Path $taskTools 'android-user'
$env:GRADLE_USER_HOME = Join-Path $taskTools 'gradle-home'
$env:PATH = (Join-Path $env:JAVA_HOME 'bin') + ';' + $env:PATH
$taskJavaOptions = @('-Djavax.net.ssl.trustStoreType=Windows-ROOT', ('-Duser.home=' + (Join-Path $taskTools 'user-home')))
$taskProxyUrl = if ($env:HTTPS_PROXY) { $env:HTTPS_PROXY } elseif ($env:HTTP_PROXY) { $env:HTTP_PROXY } else { $null }
if ($taskProxyUrl) {
    $taskProxy = [Uri]$taskProxyUrl
    $taskJavaOptions += @(('-Dhttps.proxyHost=' + $taskProxy.Host), ('-Dhttps.proxyPort=' + $taskProxy.Port),
                         ('-Dhttp.proxyHost=' + $taskProxy.Host), ('-Dhttp.proxyPort=' + $taskProxy.Port),
                         '-Dhttp.nonProxyHosts=localhost|127.*|repo.maven.apache.org|repo1.maven.org')
}
$env:JAVA_TOOL_OPTIONS = ($taskJavaOptions | ForEach-Object { '"' + $_ + '"' }) -join ' '
$taskKeystore = Join-Path $taskTools 'debug.keystore'
if (-not (Test-Path -LiteralPath $taskKeystore)) {
    & (Join-Path $env:JAVA_HOME 'bin\keytool.exe') -genkeypair -noprompt -keystore $taskKeystore -storepass android -keypass android -alias androiddebugkey -keyalg RSA -keysize 2048 -validity 36500 -dname 'CN=Qingying Development,O=Qingying,C=CN'
    if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }
}
$taskGradle = Join-Path $taskTools 'gradle\bin\gradle.bat'
& $taskGradle --no-daemon -p $taskRoot @Tasks
if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }
$taskApk = Join-Path $taskRoot 'app\build\outputs\apk\debug\app-debug.apk'
if (-not $SkipExport -and (Test-Path -LiteralPath $taskApk)) {
    $taskMetadataPath = Join-Path ([IO.Path]::GetDirectoryName($taskApk)) 'output-metadata.json'
    if (-not (Test-Path -LiteralPath $taskMetadataPath)) { throw 'APK output metadata is missing; run assembleDebug before exporting.' }
    $taskMetadata = Get-Content -LiteralPath $taskMetadataPath -Raw | ConvertFrom-Json
    if ($taskMetadata.elements[0].versionName -ne $taskVersion) {
        throw 'APK version does not match the current source; run assembleDebug before exporting.'
    }
    & (Join-Path $env:JAVA_HOME 'bin\java.exe') -jar (Join-Path $env:ANDROID_HOME 'build-tools\36.0.0\lib\apksigner.jar') verify --verbose $taskApk
    if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }
    & (Join-Path $env:ANDROID_HOME 'build-tools\36.0.0\zipalign.exe') -c -P 16 4 $taskApk
    if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }
    $taskExport = Join-Path $taskRoot 'exports'
    New-Item -ItemType Directory -Path $taskExport -Force | Out-Null
    $taskTarget = Join-Path $taskExport ('Qingying-Android-' + $taskVersion + '.apk')
    Copy-Item -LiteralPath $taskApk -Destination $taskTarget -Force
    $taskHash = Get-FileHash -LiteralPath $taskTarget -Algorithm SHA256
    Set-Content -LiteralPath ($taskTarget + '.sha256') -Value ($taskHash.Hash.ToLowerInvariant() + '  ' + [IO.Path]::GetFileName($taskTarget)) -Encoding ascii
    $taskHash | Format-List
}
exit 0
