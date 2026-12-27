param(
  [string]$Abi = 'all',
  [string]$OutDir = "$PSScriptRoot\..\app\src\main\jniLibs",
  [string]$ExtraDefs = ''
)
$ndk = 'G:\AndroidSDK\ndk\27.0.12077973\toolchains\llvm\prebuilt\windows-x86_64\bin'
$src = "$PSScriptRoot\vault_jni.c"
$ecc = "$PSScriptRoot\micro-ecc\uECC.c"
$hdr = "$PSScriptRoot\expected_text_sha.h"

function Dump-TextSha($so) {
  $tmp = [System.IO.Path]::GetTempFileName()
  & "$ndk\llvm-objcopy.exe" --dump-section ".text=$tmp" $so 2>$null | Out-Null
  $b = [System.IO.File]::ReadAllBytes($tmp); Remove-Item $tmp -Force
  return [System.Security.Cryptography.SHA256]::Create().ComputeHash($b)
}
function Write-Expected($val) {
  $txt = "#ifndef EXPECTED_TEXT_SHA_H`r`n#define EXPECTED_TEXT_SHA_H`r`nstatic const volatile unsigned char EXPECTED_TEXT_SHA[32] = $val;`r`n#endif`r`n"
  [System.IO.File]::WriteAllText($hdr, $txt, [System.Text.Encoding]::ASCII)
}
function Build-Abi($cc, $so) {
  $val = "{" + ((1..32 | ForEach-Object { '0x00' }) -join ',') + "}"
  for ($i = 0; $i -lt 6; $i++) {
    Write-Expected $val
    $cargs = @('-shared','-fPIC','-O2','-fvisibility=hidden','-ffunction-sections','-fdata-sections','-Wl,--gc-sections','-Wl,-s','-llog')
    if ($ExtraDefs -ne '') { $cargs += $ExtraDefs }
    $cargs += @('-o',$so,$src,$ecc)
    & "$ndk\$cc" @cargs 2>&1 | Where-Object { $_ -match 'error' } | Select-Object -First 5
    $hex = "{" + (((Dump-TextSha $so) | ForEach-Object { '0x{0:x2}' -f $_ }) -join ',') + "}"
    if ($hex -eq $val) { return $hex }
    $val = $hex
  }
  return $val
}

$targets = @()
if ($Abi -eq 'all' -or $Abi -eq 'arm64')  { $targets += @('aarch64-linux-android24-clang.cmd', "$OutDir\arm64-v8a\libmhookvault.so") }
if ($Abi -eq 'all' -or $Abi -eq 'x86_64') { $targets += @('x86_64-linux-android24-clang.cmd',  "$OutDir\x86_64\libmhookvault.so") }
for ($i = 0; $i -lt $targets.Count; $i += 2) {
  $final = Build-Abi $targets[$i] $targets[$i+1]
  Write-Host "[$($targets[$i])] .text sha = $final"
}
