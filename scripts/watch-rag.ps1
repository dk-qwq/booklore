param(
    [switch]$Once,
    [ValidateRange(1, 3600)][int]$IntervalSeconds = 10,
    [string]$DevDir = (Join-Path $PSScriptRoot '..\local\windows-dev')
)

$ErrorActionPreference = 'Stop'
$properties = Join-Path $DevDir 'application-windows.properties'
$snapshot = Join-Path $DevDir 'rag-progress.json'
$url = 'http://127.0.0.1:6333'
foreach ($line in (Get-Content -LiteralPath $properties -Encoding UTF8)) {
    if ($line -match '^\s*QDRANT_URL\s*=\s*(\S+)') { $url = $Matches[1].TrimEnd('/') }
    if ($line -match '^\s*RAG_PROGRESS_FILE\s*=\s*(.+?)\s*$') { $snapshot = $Matches[1] }
}
if ($env:QDRANT_URL) { $url = $env:QDRANT_URL.TrimEnd('/') }
if ($env:RAG_PROGRESS_FILE) { $snapshot = $env:RAG_PROGRESS_FILE }
if (![IO.Path]::IsPathRooted($snapshot)) { $snapshot = Join-Path "$PSScriptRoot\..\booklore-api" $snapshot }

function Format-RagDuration([double]$Seconds) {
    $span = [TimeSpan]::FromSeconds([math]::Max(0, $Seconds))
    '{0:00}:{1:00}:{2:00}' -f [math]::Floor($span.TotalHours), $span.Minutes, $span.Seconds
}

function Format-RagSnapshot($Run, [long]$Now) {
    $phase = $Run.phase
    if ($phase -in 'RUNNING','INDEXING') {
        $worker = Get-Process -Id $Run.pid -ErrorAction SilentlyContinue
        if (!$worker -or ([DateTimeOffset]$worker.StartTime).ToUnixTimeMilliseconds() -gt $Run.startedAt) {
            $phase = 'STALE'
        }
    }
    $end = if ($phase -in 'RUNNING','INDEXING') { $Now } else { $Run.updatedAt }
    $elapsed = Format-RagDuration (($end - $Run.startedAt) / 1000)
    $start = [DateTimeOffset]::FromUnixTimeMilliseconds($Run.startedAt).ToLocalTime().ToString('HH:mm:ss')
    $processed = $Run.changed + $Run.skipped + $Run.failed
    "$phase  start=$start  elapsed=$elapsed  processed=$processed/$($Run.total)  published=$($Run.changed)  skipped=$($Run.skipped)"
    "  failed=$($Run.failed)  retries=$($Run.retries)  cleanupFailed=$($Run.cleanupFailed)  previousFailed=$($Run.previousFailures)  previousInterrupted=$($Run.interrupted)"
    if ($phase -eq 'INDEXING') {
        $age = [math]::Max(0, [int](($Now - $Run.updatedAt) / 1000))
        $status = "  #$($Run.fileId) $($Run.fileName)  updated ${age}s ago"
        if ($Run.totalChunks -gt 0) {
            $ratio = $Run.chunks / $Run.totalChunks
            $bars = [int][math]::Floor(20 * $ratio)
            $status += '  [{0}{1}] {2}/{3} ({4:P1})' -f ('#' * $bars), ('-' * (20 - $bars)), $Run.chunks, $Run.totalChunks, $ratio
            if ($Run.chunks -gt 0 -and $Now -gt $Run.fileStartedAt) {
                $rate = $Run.chunks * 1000.0 / ($Now - $Run.fileStartedAt)
                $eta = Format-RagDuration (($Run.totalChunks - $Run.chunks) / $rate)
                $status += '  {0:F2} chunks/s  file ETA={1}' -f $rate, $eta
            }
        }
        $status
    }
}

$legacy = Join-Path $DevDir 'RagProgress.java'
$lastFailures = ''
do {
    $run = $null
    $failures = ''
    if (Test-Path -LiteralPath $snapshot) {
        try { $run = Get-Content -Raw -Encoding UTF8 -LiteralPath $snapshot | ConvertFrom-Json }
        catch { Write-Warning 'Cannot read the sync snapshot. Will check again.' }
    }
    $collection = 'book_chunks_qwen3_v1'
    if ($run) {
        $collection = $run.collection
        $lines = @(Format-RagSnapshot $run ([DateTimeOffset]::Now.ToUnixTimeMilliseconds()))
        if ($run.failed -gt 0) { $failures = "Run $($run.startedAt) failed file IDs: $($run.failedIds -join ', ')" }
    } elseif (Test-Path -LiteralPath $legacy) {
        # Compatibility with a backend started before progress snapshots were enabled.
        $driver = Get-ChildItem "$HOME\.gradle\caches\modules-2\files-2.1\org.mariadb.jdbc\mariadb-java-client" -Recurse -Filter 'mariadb-java-client-*.jar' | Select-Object -First 1
        $db = @(& java -cp $driver.FullName $legacy $properties)
        if ($LASTEXITCODE -ne 0 -or !$db.Count) { throw 'Database check failed' }
        $lines = @("DB history only (no run snapshot)  $($db[-1])")
        $failures = ($db | Select-Object -SkipLast 1) -join [Environment]::NewLine
    } else {
        $lines = @('Waiting for a sync snapshot. Check RAG_PROGRESS_FILE if the backend is already running.')
    }
    try {
        $info = (Invoke-RestMethod -Uri "$url/collections/$collection" -TimeoutSec 6).result
        $points = "$($info.points_count) ($($info.status))"
    } catch { $points = 'unavailable' }
    "$(Get-Date -Format HH:mm:ss)  $($lines[0])  Qdrant points=$points"
    $lines | Select-Object -Skip 1
    if ($failures -and $failures -ne $lastFailures) { $failures }
    $lastFailures = $failures
    if (!$Once) { Start-Sleep -Seconds $IntervalSeconds }
} while (!$Once)
