<#
.SYNOPSIS
Measures every step of README.md, at 100% and at 200% scale, with measure-memory.ps1.

.PARAMETER Programs
The directory build.sh wrote into.

.PARAMETER Out
The directory to write into: one folder a step, and frames.txt.
#>
param(
    [Parameter(Mandatory = $true)][string]$Programs,
    [Parameter(Mandatory = $true)][string]$Out
)
$ErrorActionPreference = 'Stop'
$measure = Join-Path $PSScriptRoot '../../renderer/desktop/scripts/measure-memory.ps1'
New-Item -ItemType Directory -Force $Out | Out-Null
$steps = @(
    @('floor-c', 0, 'an empty window in C'),
    @('floor-runtime', 0, 'the Kotlin runtime linked, not started'),
    @('floor-runtime', 1, 'the Kotlin runtime started'),
    @('floor-skia', 0, 'Skia linked, nothing started'),
    @('floor-skia', 1, 'Skia with a font open'),
    @('floor-skia', 2, 'Skia drawing on the CPU'),
    @('floor-compose', 0, 'Compose linked, nothing started'),
    @('floor-compose', 1, 'a Compose scene laid out, not drawn'),
    @('floor-compose', 2, 'a Compose scene drawn on the CPU'),
    @('floor-compose', 3, 'a long Compose list drawn on the CPU'),
    @('floor-compose', 4, 'a Compose scene, one line drawn on the CPU')
)
$failed = 0
foreach ($scale in 1, 2) {
    foreach ($step in $steps) {
        $name = "$($step[0])-$($step[1])-x$scale"
        # The frames are timed in a launch of their own, so that they are in no memory reading.
        & $measure -Exe (Join-Path $Programs "$($step[0]).exe") -Arguments "$($step[1])", '--scale', "$scale" `
            -Title "$($step[2]), $($scale * 100)%" -Launches 3 -At 5, 15 -Regions -Out (Join-Path $Out $name)
        if ($LASTEXITCODE -ne 0) { $failed = $LASTEXITCODE }
        if ($step[1] -ge 2) {
            & $measure -Exe (Join-Path $Programs "$($step[0]).exe") -Arguments "$($step[1])", '--scale', "$scale", '--frames', '300' `
                -Title "$($step[2]), $($scale * 100)%, after 300 frames" -Launches 1 -At 30 -Out (Join-Path $Out "$name-frames")
            if ($LASTEXITCODE -ne 0) { $failed = $LASTEXITCODE }
            "$name $((Get-Content (Join-Path $Out "$name-frames/launch-1.out.log")) -match '^frames=')" |
                Add-Content (Join-Path $Out 'frames.txt')
        }
    }
}
exit $failed
