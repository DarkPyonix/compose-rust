# Links the minimal C host to the Windows renderer and runs it.
#
# UNTESTED: authored on macOS. With -RequireClick, click the button before the 30 second
# timeout. The script fails unless the Host receives a dispatch event and run returns zero.
# Without -RequireClick it fails unless the window opened, its scene was made on the native
# image's own main dispatcher, a frame was drawn and run returned zero (smoke-startup.sh).
[CmdletBinding()]
param(
    [switch]$RequireClick
)

$ErrorActionPreference = "Stop"
Set-StrictMode -Version Latest

# Every native command in this script goes through here. With ErrorActionPreference set to
# Stop, PowerShell turns anything a native program writes to stderr into a terminating
# error, so a single warning line kills the script and reports NativeCommandError with the
# pipeline as the culprit. The renderer prints two JDK warnings about restricted native
# access on every start, which is how a working smoke test came back red.
function Invoke-Native {
    param([scriptblock]$Command)
    $previous = $ErrorActionPreference
    $ErrorActionPreference = "Continue"
    try { & $Command } finally { $ErrorActionPreference = $previous }
}

function Fail([string]$Message) {
    [Console]::Error.WriteLine("error: $Message")
    exit 1
}

if ([Environment]::OSVersion.Platform -ne [PlatformID]::Win32NT) {
    Fail "smoke-test-windows.ps1 must run on Windows x64"
}

$ScriptsDir = $PSScriptRoot
$NativeDir = Split-Path -Parent $ScriptsDir
$ProjectDir = Split-Path -Parent $NativeDir
$BuildDir = Join-Path $ProjectDir "build\native-image"
$BinDir = Join-Path $BuildDir "dist\bin"
$ObjDir = Join-Path $BuildDir "obj-windows"
$LibraryName = "libcompose_rust_renderer"
$ImportLibrary = Join-Path $BinDir "$LibraryName.lib"
$SmokeSource = Join-Path $NativeDir "c\smoke_host.c"
$SmokeHost = Join-Path $ObjDir "smoke_host.exe"
$SmokeLog = Join-Path $BuildDir "smoke-windows.log"

if (-not (Test-Path -LiteralPath $ImportLibrary -PathType Leaf)) {
    Fail "$ImportLibrary not found; run build-native-windows.ps1 first"
}
$VsWhere = Join-Path ${env:ProgramFiles(x86)} "Microsoft Visual Studio\Installer\vswhere.exe"
if (-not (Test-Path -LiteralPath $VsWhere -PathType Leaf)) {
    Fail "vswhere.exe is missing; install Visual Studio 2022 Build Tools with Desktop development with C++"
}
$VsInstall = (& $VsWhere -latest -products * `
    -requires Microsoft.VisualStudio.Component.VC.Tools.x86.x64 `
    -property installationPath | Select-Object -First 1)
$VsDevCmd = Join-Path $VsInstall "Common7\Tools\VsDevCmd.bat"
if ([string]::IsNullOrWhiteSpace($VsInstall) -or
    -not (Test-Path -LiteralPath $VsDevCmd -PathType Leaf)) {
    Fail "MSVC x64 build tools are missing; install Desktop development with C++"
}
$DevEnvironment = & $env:ComSpec /d /s /c "`"$VsDevCmd`" -no_logo -arch=x64 -host_arch=x64 >nul && set"
if ($LASTEXITCODE -ne 0) {
    Fail "VsDevCmd.bat failed to initialise the x64 compiler environment"
}
foreach ($line in $DevEnvironment) {
    $separator = $line.IndexOf("=")
    if ($separator -gt 0) {
        [Environment]::SetEnvironmentVariable(
            $line.Substring(0, $separator),
            $line.Substring($separator + 1),
            "Process"
        )
    }
}
if (-not (Get-Command cl.exe -ErrorAction SilentlyContinue)) {
    Fail "cl.exe is unavailable after running $VsDevCmd"
}
New-Item -ItemType Directory -Force -Path $ObjDir | Out-Null

# __declspec(dllexport) in smoke_host.c is required: the renderer DLL forwards its existing
# host imports through GetProcAddress(GetModuleHandle(NULL), ...).
Invoke-Native { & cl.exe /nologo /O2 "/Fe$SmokeHost" $SmokeSource "/link" "/LIBPATH:$BinDir" "$LibraryName.lib" }
if ($LASTEXITCODE -ne 0) {
    Fail "MSVC could not link the smoke host"
}

$OldPath = $env:PATH
$OldAutoExit = $env:COMPOSE_RUST_AUTOEXIT_MS
try {
    $env:PATH = "$BinDir;$OldPath"
    $env:COMPOSE_RUST_AUTOEXIT_MS = if ($RequireClick) { "30000" } else { "5000" }
    # ToString first: merging stderr makes each of those lines an ErrorRecord, and letting
    # Tee-Object format one writes the whole PowerShell error block into the log instead of
    # the line the renderer actually printed, which the checks below then fail to match.
    Invoke-Native { & $SmokeHost 2>&1 } |
        ForEach-Object { $_.ToString() } |
        Tee-Object -FilePath $SmokeLog
    $ExitCode = $LASTEXITCODE
} finally {
    $env:PATH = $OldPath
    $env:COMPOSE_RUST_AUTOEXIT_MS = $OldAutoExit
}
# Came up means what it means on every desktop: the run exited 0, printed the three window
# start lines (WindowStartReport.kt) with Compose's main-thread work on the native image's own
# dispatcher, and the smoke host answered. smoke-startup.sh decides, as it does for the macOS
# and Linux smoke runs, so the three read one rule. It is bash, which Git for Windows brings;
# the one in System32 is WSL's and cannot read these paths.
$Bash = Join-Path $env:ProgramFiles "Git\bin\bash.exe"
if (-not (Test-Path -LiteralPath $Bash)) {
    Fail "Git for Windows' bash is needed for the shared start check, at $Bash"
}
$Checker = Join-Path $ScriptsDir "smoke-startup.sh"
# Tee-Object writes UTF-16 in Windows PowerShell, which grep does not read, so the checker is
# handed a UTF-8 copy.
$Output = [string](Get-Content -LiteralPath $SmokeLog -Raw)
$CheckedLog = "$SmokeLog.utf8"
[IO.File]::WriteAllText($CheckedLog, $Output, (New-Object System.Text.UTF8Encoding $false))
Invoke-Native { & $Bash $Checker check-log $CheckedLog "$ExitCode" }
if ($LASTEXITCODE -ne 0) {
    Fail "the renderer did not come up; see $SmokeLog"
}
# The host measures its own label twice from inside a frame, once as text and once as the
# node the renderer drew, and the two answers have to be the same numbers.
if ($Output -notmatch "compose_rust_renderer_measure: agree") {
    Fail "the measure round trip did not agree, or never ran; see $SmokeLog"
}
# A preview is drawn without a window.
$OldPath = $env:PATH
try {
    $env:PATH = "$BinDir;$OldPath"
    $env:COMPOSE_RUST_SMOKE_OFFSCREEN = "1"
    Invoke-Native { & $SmokeHost 2>&1 } | ForEach-Object { $_.ToString() }
    if ($LASTEXITCODE -ne 0) {
        Fail "the renderer did not draw a tree without a window"
    }
} finally {
    $env:PATH = $OldPath
    $env:COMPOSE_RUST_SMOKE_OFFSCREEN = $null
}
if ($RequireClick -and $Output -notmatch "compose_rust_host_dispatch_event: click") {
    Fail "no click reached the Host; click the button before the 30 second timeout and rerun"
}

Write-Host "ok    Windows renderer smoke test"
if ($RequireClick) {
    Write-Host "ok    Windows mouse input reached the Host"
}
