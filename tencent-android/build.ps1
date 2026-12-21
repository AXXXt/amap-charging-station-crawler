$ErrorActionPreference='Stop'
$rt="$env:USERPROFILE\.cache\codex-runtimes\android-build"
if(Test-Path "$rt\jdk17\jdk-17.0.16+8"){ $env:JAVA_HOME="$rt\jdk17\jdk-17.0.16+8" }
if(Test-Path "$rt\sdk"){ $env:ANDROID_HOME="$rt\sdk" }
$gradle=(Get-ChildItem "$env:USERPROFILE\.gradle\wrapper\dists\gradle-8.9-bin\*\gradle-8.9\bin\gradle.bat" -ErrorAction SilentlyContinue | Select-Object -First 1).FullName
if(!$gradle){ $gradle='gradle' }
& $gradle -p "$PSScriptRoot\android" --console=plain :app:assembleDebug @args
if($LASTEXITCODE){throw 'Build failed'}
Copy-Item "$PSScriptRoot\android\app\build\outputs\apk\debug\app-debug.apk" "$PSScriptRoot\TencentCollector-debug.apk"
