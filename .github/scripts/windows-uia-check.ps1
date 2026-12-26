# Usage: powershell -File .github/scripts/windows-uia-check.ps1 <sample-owner-checks.exe>
#
# Reads the owner-checks sample the way a screen reader on Windows does: starts it, and asks
# for its controls through UI Automation from this process, which shares nothing with the
# sample. It opens the sample's "Screen reader" screen by pressing its button through UI
# Automation, then checks each control there: that it is found by its name, what kind of
# control it is, what state it reports, and that they come in the order of the screen. Last it
# switches the switch and waits for the new state, so a press from outside is known to reach
# the application.
#
# What Narrator says aloud is not checked here. A person listens to that.
#
# Windows PowerShell, not pwsh: UIAutomationClient is part of the .NET Framework it runs on.
[CmdletBinding()]
param([Parameter(Mandatory = $true)][string]$Sample)

$ErrorActionPreference = 'Stop'
Set-StrictMode -Version Latest
Add-Type -AssemblyName UIAutomationClient, UIAutomationTypes

$Automation = [System.Windows.Automation.AutomationElement]
$Scope = [System.Windows.Automation.TreeScope]
$Kind = [System.Windows.Automation.ControlType]
$Toggle = [System.Windows.Automation.ToggleState]
$failures = New-Object System.Collections.Generic.List[string]

# Asks until there is an answer. A window describes itself only once somebody asks, and a
# press is answered a few frames later.
function Wait-For([string]$What, [scriptblock]$Ask, [int]$Seconds = 30) {
    $until = (Get-Date).AddSeconds($Seconds)
    do {
        # A control can go away between finding it and asking it something.
        try { $answer = & $Ask } catch [System.Windows.Automation.ElementNotAvailableException] { $answer = $null }
        if ($answer) { return $answer }
        Start-Sleep -Milliseconds 200
    } while ((Get-Date) -lt $until)
    throw "$What did not come within $Seconds s"
}

function Find-Named($Window, [string]$Name, $ControlType) {
    $named = New-Object System.Windows.Automation.PropertyCondition($Automation::NameProperty, $Name)
    $typed = New-Object System.Windows.Automation.PropertyCondition($Automation::ControlTypeProperty, $ControlType)
    $both = New-Object System.Windows.Automation.AndCondition($named, $typed)
    return $Window.FindFirst($Scope::Descendants, $both)
}

function Get-Pattern($Element, $Pattern) {
    $found = $null
    if ($Element.TryGetCurrentPattern($Pattern, [ref]$found)) { return $found }
    return $null
}

function Show-Tree($Window) {
    Write-Host 'What UI Automation finds in the window:'
    foreach ($element in $Window.FindAll($Scope::Descendants, [System.Windows.Automation.Condition]::TrueCondition)) {
        try {
            $patterns = ($element.GetSupportedPatterns() | ForEach-Object { $_.ProgrammaticName -replace 'PatternIdentifiers.Pattern$', '' }) -join ' '
            Write-Host ("  {0} '{1}' {2}" -f $element.Current.ControlType.ProgrammaticName, $element.Current.Name, $patterns)
        } catch [System.Windows.Automation.ElementNotAvailableException] { }
    }
}

$TogglePattern = [System.Windows.Automation.TogglePattern]::Pattern
$InvokePattern = [System.Windows.Automation.InvokePattern]::Pattern
$RangePattern = [System.Windows.Automation.RangeValuePattern]::Pattern
$ValuePattern = [System.Windows.Automation.ValuePattern]::Pattern

# Each answers with what is wrong, or nothing.
function Test-Toggle($Element, $Wanted) {
    $pattern = Get-Pattern $Element $TogglePattern
    if (-not $pattern) { return 'cannot be toggled' }
    if ($pattern.Current.ToggleState -ne $Wanted) { return "is $($pattern.Current.ToggleState), not $Wanted" }
}

# The controls of the screen in their order. The names are SCREEN_READER_NAMES in
# samples/owner-checks/src/lib.rs. The window gives a switch as a button that toggles.
$controls = @(
    @{ Name = 'Test button'; Kind = $Kind::Button; Check = {
        param($e) if (-not (Get-Pattern $e $InvokePattern)) { 'cannot be pressed' } } },
    @{ Name = 'Test switch'; Kind = $Kind::Button; Check = { param($e) Test-Toggle $e $Toggle::Off } },
    @{ Name = 'Test checkbox'; Kind = $Kind::CheckBox; Check = { param($e) Test-Toggle $e $Toggle::Off } },
    @{ Name = 'Test mixed checkbox'; Kind = $Kind::CheckBox; Check = { param($e) Test-Toggle $e $Toggle::Indeterminate } },
    @{ Name = 'Test slider'; Kind = $Kind::Slider; Check = {
        param($e)
        $range = Get-Pattern $e $RangePattern
        if (-not $range) { return 'has no value' }
        $now = $range.Current
        $length = $now.Maximum - $now.Minimum
        if ($length -le 0) { return "goes from $($now.Minimum) to $($now.Maximum)" }
        $part = ($now.Value - $now.Minimum) / $length
        if ([Math]::Abs($part - 0.5) -gt 0.01) { "is at $part of its length, not at half" } } },
    @{ Name = 'Test text field'; Kind = $Kind::Edit; Check = {
        param($e) if (-not (Get-Pattern $e $ValuePattern)) { 'has no text to read' } } }
)

$process = Start-Process -FilePath (Resolve-Path $Sample).Path -PassThru
$window = $null
try {
    $mine = New-Object System.Windows.Automation.PropertyCondition($Automation::ProcessIdProperty, $process.Id)
    $window = Wait-For 'the window' {
        if ($process.HasExited) { throw "the sample ended with $($process.ExitCode)" }
        $Automation::RootElement.FindFirst($Scope::Children, $mine)
    } 60

    $page = Wait-For 'the button of the "Screen reader" screen' { Find-Named $window 'Screen reader' $Kind::Button }
    $press = Get-Pattern $page $InvokePattern
    if (-not $press) { throw 'the button of the "Screen reader" screen cannot be pressed' }
    $press.Invoke()
    [void](Wait-For 'the "Screen reader" screen, after its button was pressed,' { Find-Named $window 'Test button' $Kind::Button })

    foreach ($control in $controls) {
        $element = Find-Named $window $control.Name $control.Kind
        if (-not $element) {
            $failures.Add("no $($control.Kind.ProgrammaticName) is named '$($control.Name)'")
            continue
        }
        $wrong = & $control.Check $element
        if ($wrong) { $failures.Add("'$($control.Name)' $wrong") }
        else { Write-Host "ok    $($control.Kind.ProgrammaticName) '$($control.Name)'" }
    }

    # The order a reader walks them in.
    $names = @($controls | ForEach-Object { $_.Name })
    $met = @($window.FindAll($Scope::Descendants, [System.Windows.Automation.Condition]::TrueCondition) |
        ForEach-Object { $_.Current } |
        Where-Object { $names -contains $_.Name -and $_.ControlType -ne $Kind::Text } |
        ForEach-Object { $_.Name })
    if (($met -join ', ') -ne ($names -join ', ')) { $failures.Add("the controls come as: $($met -join ', ')") }

    $toSwitch = Find-Named $window 'Test switch' $Kind::Button
    $pattern = if ($toSwitch) { Get-Pattern $toSwitch $TogglePattern }
    if ($pattern) {
        $pattern.Toggle()
        try {
            [void](Wait-For 'the switch turning on' {
                $again = Find-Named $window 'Test switch' $Kind::Button
                $again -and (-not (Test-Toggle $again $Toggle::On))
            } 10)
            Write-Host "ok    'Test switch' turns on when it is switched from outside"
        } catch { $failures.Add("'Test switch' was switched from outside and stayed as it was: $_") }
    }
} catch {
    $failures.Add("$_")
} finally {
    if ($failures.Count -gt 0 -and $window) { try { Show-Tree $window } catch { Write-Host "the window could not be read: $_" } }
    if (-not $process.HasExited) { Stop-Process -Id $process.Id -Force }
}

foreach ($failure in $failures) { Write-Host "::error title=Windows accessibility::$failure" }
if ($failures.Count -gt 0) { exit 1 }
Write-Host 'windows accessibility: every control has its name, kind and state'
