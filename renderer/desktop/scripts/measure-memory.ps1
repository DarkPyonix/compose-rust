<#
.SYNOPSIS
Measures what an application costs in memory on Windows, every process it started included.

.DESCRIPTION
Starts the application -Launches times, one after another, and reads its memory at each of
the seconds in -At. Every reading is the sum over the process it started and every process
that one started in turn (a server, a webview's processes), and has all of these:

  working set          pages in RAM, the ones shared with other processes included
  private working set  pages in RAM that no other process shares; Task Manager's "Memory" column
  private bytes        memory this application asked for and the system has promised (commit),
                       in RAM or not
  shared               working set without the private part: mostly the code of DLLs. Counted
                       once for each process that has it
  GPU dedicated        memory on the graphics card
  GPU shared           memory of the computer the graphics card uses

No single one of them says what an application costs, and the smallest is the one that looks
best, so the report shows all of them and names the LARGEST as the one to judge by. A value
that could not be read is written as `unread`, never as 0. GPU memory is unread on a machine
whose graphics driver does not count it, such as one without a card.

With -Regions the last reading of the first launch also lists what the process's address
space is made of: each DLL, each mapped file, and its private memory by the size of the piece
it was asked for in. That needs a 64-bit PowerShell.

Nothing here makes a number smaller: no working set is emptied and nothing is asked of the
application but to close.

Writes into -Out:
  samples.json           every reading, and every process of it
  summary.md             the table, which is also printed
  regions.txt            with -Regions
  launch-<n>.out.log     and launch-<n>.err.log, what the application printed on that start

Exits 1 when the application was not running at its first reading, or nothing could be read.
A high number fails nothing unless -Limit is given.

Works in Windows PowerShell 5.1 and in PowerShell 7, in every display language.

.PARAMETER Exe
The application to measure.

.PARAMETER Arguments
What to start it with.

.PARAMETER Out
The directory to write into. Made if missing.

.PARAMETER Title
The table's heading.

.PARAMETER Launches
How many times to start it. The median of the launches is the number to quote.

.PARAMETER At
Seconds after each start to read at. 300 after the application came to rest is what it holds
on to.

.PARAMETER Limit
The largest value, in MB, that the last reading may have. Over it, or unread, exits 3.

.PARAMETER Regions
Also list what the address space of each process is made of.

.EXAMPLE
.\measure-memory.ps1 -Exe .\ember-app.exe -At 10,330 -Launches 3 -Regions
#>
[CmdletBinding()]
param(
    [Parameter(Mandatory = $true)][string]$Exe,
    [string[]]$Arguments = @(),
    [string]$Out = 'memory-report',
    [string]$Title = '',
    [int]$Launches = 3,
    [int[]]$At = @(10, 60),
    [double]$Limit = 0,
    [switch]$Regions
)

$ErrorActionPreference = 'Stop'

if (-not (Test-Path -LiteralPath $Exe -PathType Leaf)) {
    Write-Host "error: $Exe is not a file"
    exit 2
}
$At = @($At | Sort-Object -Unique)
if ($Launches -lt 1 -or $At.Count -lt 1 -or $At[0] -lt 1) {
    Write-Host 'error: -Launches and every second of -At must be at least 1'
    exit 2
}
$Exe = (Resolve-Path -LiteralPath $Exe).Path
New-Item -ItemType Directory -Force -Path $Out | Out-Null
$Out = (Resolve-Path -LiteralPath $Out).Path
if (-not $Title) { $Title = [System.IO.Path]::GetFileName($Exe) }

# The values, in the order the table has them. Judged by the largest of them.
$columns = @(
    [ordered]@{ key = 'working_set_kb'; label = 'Working set' },
    [ordered]@{ key = 'private_working_set_kb'; label = 'Private working set' },
    [ordered]@{ key = 'private_bytes_kb'; label = 'Private bytes' },
    [ordered]@{ key = 'shared_kb'; label = 'Shared' },
    [ordered]@{ key = 'gpu_dedicated_kb'; label = 'GPU dedicated' },
    [ordered]@{ key = 'gpu_shared_kb'; label = 'GPU shared' }
)

if (-not ('DxcMemory' -as [type])) {
    # Windows PowerShell leaves out the library Linq is in; PowerShell 7 has it already and
    # would leave out everything else if it were named.
    $library = @{}
    if ($PSVersionTable.PSVersion.Major -lt 6) { $library.ReferencedAssemblies = 'System.Core' }
    Add-Type @library -TypeDefinition @'
using System;
using System.Collections.Generic;
using System.IO;
using System.Linq;
using System.Runtime.InteropServices;
using System.Text;

public static class DxcMemory {
    [StructLayout(LayoutKind.Sequential)]
    public struct RECT { public int Left, Top, Right, Bottom; }
    [DllImport("user32.dll")]
    public static extern bool GetClientRect(IntPtr window, out RECT rect);

    [StructLayout(LayoutKind.Sequential)]
    struct Region {
        public IntPtr Base, AllocationBase;
        public uint AllocationProtect;
        public uint Partition;
        public IntPtr Size;
        public uint State, Protect, Type;
    }
    [StructLayout(LayoutKind.Sequential)]
    struct Page { public IntPtr Address; public UIntPtr Flags; }

    [DllImport("kernel32.dll", SetLastError = true)]
    static extern IntPtr OpenProcess(uint access, bool inherit, int id);
    [DllImport("kernel32.dll")]
    static extern bool CloseHandle(IntPtr handle);
    [DllImport("kernel32.dll")]
    static extern IntPtr VirtualQueryEx(IntPtr process, IntPtr address, out Region region, IntPtr length);
    [DllImport("kernel32.dll", EntryPoint = "K32QueryWorkingSetEx")]
    static extern bool QueryWorkingSetEx(IntPtr process, [In, Out] Page[] pages, int bytes);
    [DllImport("kernel32.dll", EntryPoint = "K32GetMappedFileNameW", CharSet = CharSet.Unicode)]
    static extern int GetMappedFileName(IntPtr process, IntPtr address, StringBuilder name, int length);

    class Sum { public long Committed, Resident, Own; public int Pieces; }

    // What the address space of a process is made of: committed memory, how much of it is in
    // RAM, and how much of that no other process shares, for each file and, for private
    // memory, for each size of the pieces it was asked for in.
    public static string Regions(int id) {
        IntPtr process = OpenProcess(0x0410, false, id); // query information and read
        if (process == IntPtr.Zero) return "process " + id + ": unread, error " + Marshal.GetLastWin32Error() + "\n";
        try {
            var sums = new Dictionary<string, Sum>();
            var pieces = new List<KeyValuePair<Region, long[]>>();
            var sizes = new Dictionary<long, long>();
            long at = 0;
            Region region;
            IntPtr length = new IntPtr(Marshal.SizeOf(typeof(Region)));
            while (VirtualQueryEx(process, new IntPtr(at), out region, length) != IntPtr.Zero) {
                long size = region.Size.ToInt64();
                if (region.State == 0x1000) {
                    int count = (int)(size / 4096);
                    var pages = new Page[count];
                    for (int i = 0; i < count; i++) pages[i].Address = new IntPtr(region.Base.ToInt64() + i * 4096L);
                    long resident = 0, own = 0;
                    if (QueryWorkingSetEx(process, pages, count * Marshal.SizeOf(typeof(Page)))) {
                        foreach (var page in pages) {
                            ulong flags = page.Flags.ToUInt64();
                            if ((flags & 1) == 0) continue;
                            resident += 4096;
                            if ((flags & 0x8000) == 0) own += 4096;
                        }
                    }
                    pieces.Add(new KeyValuePair<Region, long[]>(region, new[] { size, resident, own }));
                    long key = region.AllocationBase.ToInt64();
                    long known;
                    sizes.TryGetValue(key, out known);
                    sizes[key] = known + size;
                }
                long next = region.Base.ToInt64() + size;
                if (next <= at) break;
                at = next;
            }
            var counted = new HashSet<long>();
            foreach (var piece in pieces) {
                string name;
                long allocation = piece.Key.AllocationBase.ToInt64();
                if (piece.Key.Type == 0x20000) {
                    long whole = sizes[allocation];
                    string bucket = whole >= 16L << 20 ? "16 MB and more" : whole >= 4L << 20 ? "4 to 16 MB"
                        : whole >= 1L << 20 ? "1 to 4 MB" : whole >= 256L << 10 ? "256 KB to 1 MB" : "under 256 KB";
                    name = "private, pieces of " + bucket;
                } else {
                    var file = new StringBuilder(1024);
                    name = GetMappedFileName(process, piece.Key.Base, file, file.Capacity) > 0
                        ? file.ToString().Substring(file.ToString().LastIndexOf('\\') + 1) : "(no file)";
                    name = (piece.Key.Type == 0x1000000 ? "image, " : "mapped, ") + name;
                }
                Sum sum;
                if (!sums.TryGetValue(name, out sum)) sums[name] = sum = new Sum();
                sum.Committed += piece.Value[0];
                sum.Resident += piece.Value[1];
                sum.Own += piece.Value[2];
                if (counted.Add(allocation)) sum.Pieces++;
            }
            var text = new StringBuilder();
            text.AppendLine(string.Format("{0,12} {1,12} {2,12} {3,7}  {4}", "committed kB", "in RAM kB", "own RAM kB", "pieces", "what"));
            foreach (var kind in new[] { "private", "image", "mapped" }) {
                var ours = sums.Where(s => s.Key.StartsWith(kind)).ToList();
                text.AppendLine(Line("all " + kind, ours.Sum(s => s.Value.Committed), ours.Sum(s => s.Value.Resident),
                    ours.Sum(s => s.Value.Own), ours.Sum(s => s.Value.Pieces)));
            }
            foreach (var sum in sums.OrderByDescending(s => s.Value.Resident).Take(60)) {
                text.AppendLine(Line(sum.Key, sum.Value.Committed, sum.Value.Resident, sum.Value.Own, sum.Value.Pieces));
            }
            return text.ToString();
        } finally {
            CloseHandle(process);
        }
    }

    static string Line(string what, long committed, long resident, long own, int pieces) {
        return string.Format("{0,12} {1,12} {2,12} {3,7}  {4}", committed / 1024, resident / 1024, own / 1024, pieces, what);
    }
}
'@
}

# Every process the application has started so far, by id, with when it was started: an id is
# used again once its process has ended, and a child outlives the process that started it.
function Update-Family([hashtable]$Family) {
    $running = @(Get-CimInstance -ClassName Win32_Process -Property ProcessId, ParentProcessId, CreationDate, Name)
    do {
        $found = $false
        foreach ($one in $running) {
            $id = [int]$one.ProcessId
            $parent = [int]$one.ParentProcessId
            if ($Family.ContainsKey($id) -or -not $Family.ContainsKey($parent)) { continue }
            if ($null -eq $one.CreationDate -or $one.CreationDate -lt $Family[$parent].started) { continue }
            $Family[$id] = @{ name = $one.Name; started = $one.CreationDate }
            $found = $true
        }
    } while ($found)
    $alive = @{}
    foreach ($one in $running) {
        $id = [int]$one.ProcessId
        if ($Family.ContainsKey($id) -and $Family[$id].started -eq $one.CreationDate) { $alive[$id] = $one.Name }
    }
    return $alive
}

# The system's own counters, read as classes and not by counter name, because the names are
# translated on a Windows that is not in English.
function Read-Memory([hashtable]$Alive) {
    $counted = @{}
    foreach ($row in @(Get-CimInstance -ClassName Win32_PerfRawData_PerfProc_Process)) {
        if ($row.Name -ne '_Total') { $counted[[int]$row.IDProcess] = $row }
    }
    $gpu = @{}
    $gpuRead = $false
    try {
        foreach ($row in @(Get-CimInstance -ClassName Win32_PerfRawData_GPUPerformanceCounters_GPUProcessMemory -ErrorAction Stop)) {
            if ($row.Name -notmatch '^pid_(\d+)_') { continue }
            $gpuRead = $true
            $id = [int]$Matches[1]
            if (-not $gpu.ContainsKey($id)) { $gpu[$id] = @{ dedicated = 0.0; shared = 0.0 } }
            $gpu[$id].dedicated += [double]$row.DedicatedUsage
            $gpu[$id].shared += [double]$row.SharedUsage
        }
    } catch {
        Write-Host "  GPU memory could not be read: $($_.Exception.Message)"
    }
    $processes = @()
    foreach ($id in @($Alive.Keys | Sort-Object)) {
        $one = [ordered]@{ pid = $id; name = $Alive[$id] }
        foreach ($column in $columns) { $one[$column.key] = $null }
        if ($counted.ContainsKey($id)) {
            $row = $counted[$id]
            $one.working_set_kb = [math]::Round([double]$row.WorkingSet / 1024)
            $one.private_working_set_kb = [math]::Round([double]$row.WorkingSetPrivate / 1024)
            $one.private_bytes_kb = [math]::Round([double]$row.PrivateBytes / 1024)
            $one.shared_kb = $one.working_set_kb - $one.private_working_set_kb
        }
        # A process that never used the graphics card has no row, which is a 0 only where the
        # card's memory is counted at all.
        if ($gpu.ContainsKey($id)) {
            $one.gpu_dedicated_kb = [math]::Round($gpu[$id].dedicated / 1024)
            $one.gpu_shared_kb = [math]::Round($gpu[$id].shared / 1024)
        } elseif ($gpuRead) {
            $one.gpu_dedicated_kb = 0
            $one.gpu_shared_kb = 0
        }
        $processes += , $one
    }
    return , $processes
}

# The sum over the processes, or nothing where one of them was not read: a sum that leaves a
# process out is a smaller number than the truth.
function Get-Sum($Processes, [string]$Key) {
    $sum = 0
    foreach ($one in $Processes) {
        if ($null -eq $one[$Key]) { return $null }
        $sum += $one[$Key]
    }
    return $sum
}

function Get-Median($Values) {
    $sorted = @($Values | Sort-Object)
    if ($sorted.Count -eq 0) { return $null }
    $middle = [int][math]::Floor($sorted.Count / 2)
    if ($sorted.Count % 2) { return $sorted[$middle] }
    return ($sorted[$middle - 1] + $sorted[$middle]) / 2
}

function Format-MB($Kb) {
    if ($null -eq $Kb) { return 'unread' }
    return ($Kb / 1024).ToString('0.0', [System.Globalization.CultureInfo]::InvariantCulture)
}

function Close-Family([System.Diagnostics.Process]$Process, [hashtable]$Family) {
    if (-not $Process.HasExited) {
        # Asked first, as a person closing the window would; then ended by its id.
        [void]$Process.CloseMainWindow()
        if (-not $Process.WaitForExit(5000)) { Stop-Process -Id $Process.Id -Force -ErrorAction SilentlyContinue }
    }
    Start-Sleep -Seconds 1
    foreach ($id in (Update-Family $Family).Keys) { Stop-Process -Id $id -Force -ErrorAction SilentlyContinue }
}

$samples = New-Object System.Collections.Generic.List[object]
$window = 'unknown'
$notStarted = 0

for ($launch = 1; $launch -le $Launches; $launch++) {
    $stdout = Join-Path $Out "launch-$launch.out.log"
    $stderr = Join-Path $Out "launch-$launch.err.log"
    $start = @{
        FilePath = $Exe
        PassThru = $true
        WorkingDirectory = (Split-Path -Parent $Exe)
        RedirectStandardOutput = $stdout
        RedirectStandardError = $stderr
    }
    if ($Arguments.Count -gt 0) { $start.ArgumentList = $Arguments }
    $clock = [System.Diagnostics.Stopwatch]::StartNew()
    $process = Start-Process @start
    # Held from the start, or the exit code of a process that ended cannot be read.
    [void]$process.Handle
    Write-Host "launch ${launch}: pid $($process.Id)"
    $family = @{}
    $root = Get-CimInstance -ClassName Win32_Process -Filter "ProcessId=$($process.Id)"
    if ($null -ne $root) { $family[$process.Id] = @{ name = $root.Name; started = $root.CreationDate } }
    try {
        foreach ($second in $At) {
            # Looked at on the way, so that a child is known even when what started it is gone.
            while (($left = $second - $clock.Elapsed.TotalSeconds) -gt 0) {
                Start-Sleep -Milliseconds ([int](1000 * [math]::Min($left, 2)))
                if ($left -gt 2) { [void](Update-Family $family) }
            }
            $process.Refresh()
            if ($process.HasExited) {
                Write-Host "::error title=The application ended::launch $launch (pid $($process.Id)) exited with code $($process.ExitCode) before $second s. What it printed:"
                Get-Content $stdout, $stderr -ErrorAction SilentlyContinue | ForEach-Object { Write-Host "  $_" }
                $notStarted++
                break
            }
            $alive = Update-Family $family
            $processes = Read-Memory $alive
            $sample = [ordered]@{ launch = $launch; at_s = $second; processes = $processes }
            foreach ($column in $columns) { $sample[$column.key] = Get-Sum $processes $column.key }
            $samples.Add($sample)
            $said = @($columns | ForEach-Object { "$($_.label) $(Format-MB $sample[$_.key])" }) -join ', '
            Write-Host "launch $launch at $second s, $($processes.Count) processes, MB: $said"
            if ($window -eq 'unknown' -and $process.MainWindowHandle -ne [IntPtr]::Zero) {
                $rect = New-Object DxcMemory+RECT
                if ([DxcMemory]::GetClientRect($process.MainWindowHandle, [ref]$rect)) {
                    $window = "$($rect.Right - $rect.Left)x$($rect.Bottom - $rect.Top) client pixels"
                }
            }
            if ($Regions -and $launch -eq 1 -and $second -eq $At[-1]) {
                $text = foreach ($id in @($alive.Keys | Sort-Object)) { "== $($alive[$id]), pid $id"; [DxcMemory]::Regions($id) }
                Set-Content -LiteralPath (Join-Path $Out 'regions.txt') -Value $text -Encoding utf8
            }
        }
    } finally {
        Close-Family $process $family
    }
}

$cards = @(Get-CimInstance -ClassName Win32_VideoController | ForEach-Object { $_.Name }) -join ', '
$system = (Get-CimInstance -ClassName Win32_OperatingSystem)
$report = [ordered]@{
    os = "$($system.Caption) $($system.Version)"
    graphics = $cards
    application = [System.IO.Path]::GetFileName($Exe)
    window = $window
    launches = $Launches
    readings_s = $At
    columns = $columns
    samples = $samples.ToArray()
}
Set-Content -LiteralPath (Join-Path $Out 'samples.json') -Value (ConvertTo-Json -InputObject $report -Depth 8) -Encoding utf8

$lines = @("### $Title", '',
    "- ``$($report.application)``, window $window, $Launches launches, on $($report.os) with $cards",
    '- MB (1 MB = 1024 kB), the median of the launches with the lowest and highest. Every process the application started is added in', '',
    "| Reading | Processes | $(@($columns | ForEach-Object { $_.label }) -join ' | ') | Largest |",
    "|$('---|' * ($columns.Count + 3))")
$judged = $null
foreach ($second in $At) {
    $there = @($samples | Where-Object { $_.at_s -eq $second })
    $largest = $null
    $named = 'unread'
    $cells = foreach ($column in $columns) {
        $values = @($there | ForEach-Object { $_[$column.key] } | Where-Object { $null -ne $_ })
        $median = Get-Median $values
        if ($null -eq $median) { 'unread'; continue }
        if ($null -eq $largest -or $median -gt $largest) { $largest = $median; $named = $column.label }
        $spread = $values | Measure-Object -Minimum -Maximum
        $cell = "$(Format-MB $median) ($(Format-MB $spread.Minimum) to $(Format-MB $spread.Maximum))"
        if ($values.Count -ne $Launches) { $cell += ", $($values.Count) of $Launches" }
        $cell
    }
    $count = Get-Median @($there | ForEach-Object { $_.processes.Count })
    $lines += "| +$second s | $count | $($cells -join ' | ') | **$(Format-MB $largest)**, $named |"
    $judged = $largest
}
if ($samples.Count -gt 0) {
    $last = $samples[$samples.Count - 1]
    if ($last.processes.Count -gt 1) {
        $lines += @('', "Each process at +$($last.at_s) s of launch $($last.launch):", '',
            "| Process | $(@($columns | ForEach-Object { $_.label }) -join ' | ') |", "|$('---|' * ($columns.Count + 1))")
        foreach ($one in $last.processes) {
            $lines += "| $($one.name) | $(@($columns | ForEach-Object { Format-MB $one[$_.key] }) -join ' | ') |"
        }
    }
}
Set-Content -LiteralPath (Join-Path $Out 'summary.md') -Value $lines -Encoding utf8
$lines | ForEach-Object { Write-Host $_ }

if ($notStarted -gt 0 -or $samples.Count -eq 0) {
    Write-Host "error: the application did not stay up on $notStarted of $Launches launches"
    exit 1
}
if ($Limit -gt 0 -and ($null -eq $judged -or $judged / 1024 -gt $Limit)) {
    Write-Host "::error title=Over the memory limit::the largest value at +$($At[-1]) s is $(Format-MB $judged) MB, and the limit is $Limit MB"
    exit 3
}
exit 0
