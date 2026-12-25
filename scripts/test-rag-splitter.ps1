# Run one contract at a time. No real database, Qdrant or model credentials required.
[CmdletBinding()]
param(
    [ValidateSet('baseline','section','python','extractor','worker','index','reader','acceptance','summary','levels','all')]
    [string]$Stage = 'section'
)
$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent $PSScriptRoot
$tests = [ordered]@{
    section    = 'SectionTextTest'
    extractor  = 'SemanticEpubExtractorTest'
    worker     = 'PythonTextChunkSplitterTest'
    index      = 'SplitterRetryTest'
    acceptance = 'PythonSplitterIntegrationTest'
    summary    = 'BookSummaryServiceTest'
    levels     = 'MultiLevel*Test'
}
$names = @('RUN_LIVE_BOOKLORE_RAG','RUN_LOCAL_QDRANT_TESTS','RUN_RAG_SPLITTER_TESTS',
           'RAG_SPLITTER_PYTHON','RAG_SPLITTER_SCRIPT')
$prior = @{}
foreach ($name in $names) { $prior[$name] = [Environment]::GetEnvironmentVariable($name) }
Push-Location $root
try {
    $env:RUN_LIVE_BOOKLORE_RAG = 'false'
    $env:RUN_LOCAL_QDRANT_TESTS = 'false'
    $env:RUN_RAG_SPLITTER_TESTS = 'false'
    if ($Stage -in 'python','worker','acceptance','all') {
        if (-not $env:RAG_SPLITTER_PYTHON) {
            $venv = Join-Path $root 'local/rag-splitter-venv/Scripts/python.exe'
            $env:RAG_SPLITTER_PYTHON = if (Test-Path -LiteralPath $venv) {
                (Resolve-Path -LiteralPath $venv).Path
            } else { (Get-Command python -CommandType Application | Select-Object -First 1).Source }
        }
        if ($Stage -in 'python','all') {
            & $env:RAG_SPLITTER_PYTHON -B -X utf8 -m unittest discover -s scripts/rag-splitter -p 'test_*.py' -v
            if ($LASTEXITCODE) { throw 'Python splitter tests failed.' }
        }
        if ($Stage -in 'worker','acceptance','all') {
            $env:RUN_RAG_SPLITTER_TESTS = 'true'
            if (-not $env:RAG_SPLITTER_SCRIPT) {
                $env:RAG_SPLITTER_SCRIPT = (Resolve-Path -LiteralPath 'scripts/rag-splitter/worker.py').Path
            }
        }
    }
    if ($Stage -in 'reader','all') {
        npm.cmd --prefix .\booklore-ui test -- --watch=false --include="**/citation-target.spec.ts"
        if ($LASTEXITCODE) { throw 'Reader citation tests failed.' }
    }
    if ($Stage -notin 'python','reader') {
        $options = @('-p','.\booklore-api','test','-x','jacocoTestReport','--offline')
        $filter = '*'
        if ($tests.Contains($Stage)) {
            $filter = $tests[$Stage]
        }
        & .\booklore-api\gradlew.bat @options --tests "org.booklore.service.rag.$filter"
        if ($LASTEXITCODE) { throw "RAG test stage failed: $Stage" }
    }
} finally {
    Pop-Location
    foreach ($name in $names) { [Environment]::SetEnvironmentVariable($name, $prior[$name]) }
}
