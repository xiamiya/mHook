#!/usr/bin/env pwsh
# 构建 zfart Zygisk 模块
# 依赖（通过环境变量指定，或在运行前 export）：
#   ANDROID_HOME       Android SDK 根目录（需含 platforms/android-36、ndk/27.0.12077973、build-tools/37.0.0）
#   JAVA_HOME          JDK 17
#   PYTHON             带 Python 3 的可执行文件（默认 python）
param(
    [string]$AndroidSdk = $(if ($env:ANDROID_HOME) { $env:ANDROID_HOME } else { '' }),
    [string]$JdkHome = $(if ($env:JAVA_HOME) { $env:JAVA_HOME } else { '' }),
    [string]$Python = $(if ($env:PYTHON) { $env:PYTHON } else { 'python' })
)
$ErrorActionPreference = 'Stop'
if (-not $AndroidSdk) { throw '请设置 ANDROID_HOME 或传入 -AndroidSdk' }
if (-not $JdkHome) { throw '请设置 JAVA_HOME 或传入 -JdkHome' }
$ROOT = $PSScriptRoot
$JDK = Join-Path $JdkHome 'bin'
$NDK = Join-Path $AndroidSdk 'ndk\27.0.12077973'
$BT = Join-Path $AndroidSdk 'build-tools\37.0.0'
$ANDROID_JAR = Join-Path $AndroidSdk 'platforms\android-36\android.jar'

$build = Join-Path $ROOT 'build'
Remove-Item $build -Recurse -Force -ErrorAction SilentlyContinue
New-Item -ItemType Directory -Force -Path "$build\classes","$build\dex","$build\out\zygisk" | Out-Null

Write-Host '[1/5] javac'
& "$JDK\javac.exe" -encoding UTF-8 -source 8 -target 8 -bootclasspath $ANDROID_JAR `
    -d "$build\classes" (Get-ChildItem "$ROOT\payload" -Recurse -Filter *.java | ForEach-Object { $_.FullName })
if ($LASTEXITCODE -ne 0) { throw 'javac failed' }

Write-Host '[2/5] d8'
$cls = Get-ChildItem "$build\classes" -Recurse -Filter *.class | ForEach-Object { $_.FullName }
& "$BT\d8.bat" --min-api 24 --output "$build\dex" @cls
if ($LASTEXITCODE -ne 0) { throw 'd8 failed' }

Write-Host '[3/5] dex -> header'
& $Python -c @"
import sys
dex = open(r'$build\dex\classes.dex','rb').read()
out = open(r'$ROOT\jni\payload_dex.h','w',encoding='utf-8')
out.write('// auto-generated\n#pragma once\n#include <stddef.h>\n')
out.write('static const unsigned char kPayloadDex[] = {')
out.write(','.join(str(b) for b in dex))
out.write('};\nstatic const size_t kPayloadDexLen = %d;\n' % len(dex))
out.close()
print('payload dex', len(dex), 'bytes')
"@

Write-Host '[4/5] targets.h'
$targets = Get-Content "$ROOT\targets.txt" | Where-Object { $_.Trim() -ne '' -and -not $_.StartsWith('#') }
$h = "// auto-generated`n#pragma once`nstatic const char *kTargets[] = {"
$h += (($targets | ForEach-Object { '"' + $_.Trim() + '"' }) -join ',')
$h += "};`n"
Set-Content "$ROOT\jni\targets.h" $h -Encoding ascii

Write-Host '[5/5] clang'
& "$NDK\toolchains\llvm\prebuilt\windows-x86_64\bin\clang++.exe" `
    --target=aarch64-linux-android24 -shared -fPIC -O2 -fvisibility=hidden -fno-exceptions -fno-rtti `
    -I "$ROOT\jni" -o "$build\out\zygisk\arm64-v8a.so" "$ROOT\jni\module.cpp" `
    -llog -landroid -static-libstdc++
if ($LASTEXITCODE -ne 0) { throw 'clang failed' }

Copy-Item "$ROOT\module.prop" "$build\out\module.prop"
Copy-Item "$ROOT\customize.sh" "$build\out\customize.sh"
Write-Host ('产物: ' + (Get-Item "$build\out\zygisk\arm64-v8a.so").Length + ' 字节')
