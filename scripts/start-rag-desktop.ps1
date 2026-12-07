$ErrorActionPreference = "Stop"

$RootDir = Split-Path -Parent $PSScriptRoot
$RagDir = Join-Path $RootDir "rag-service"
$VenvPy = Join-Path $RagDir ".venv\Scripts\python.exe"

if (-not (Test-Path $VenvPy)) {
    Write-Host "[file-hub RAG] 初始化 Python 虚拟环境..."
    python -m venv (Join-Path $RagDir ".venv")
}
& $VenvPy -c "import importlib.util, sys; sys.exit(importlib.util.find_spec('cryptography') is None)"
if ($LASTEXITCODE -ne 0) {
    & $VenvPy -m pip install -r (Join-Path $RagDir "requirements.txt")
    if ($LASTEXITCODE -ne 0) { throw "安装 RAG 依赖失败" }
}

$EnvFile = Join-Path $RagDir ".env"
if (-not (Test-Path $EnvFile)) {
    Copy-Item (Join-Path $RagDir ".env.example") $EnvFile
    Write-Host "[file-hub RAG] 已生成默认配置文件: $EnvFile（对话、向量和重排序模型可在知识库页面配置）"
}

Get-Content $EnvFile | ForEach-Object {
    $line = $_.Trim()
    if ($line -and -not $line.StartsWith("#") -and $line.Contains("=")) {
        $idx = $line.IndexOf("=")
        $key = $line.Substring(0, $idx).Trim()
        $val = $line.Substring($idx + 1).Trim()
        if ($key -match '^[A-Za-z_][A-Za-z0-9_]*$') {
            if ($val.Length -ge 2 -and (
                ($val.StartsWith('"') -and $val.EndsWith('"')) -or
                ($val.StartsWith("'") -and $val.EndsWith("'"))
            )) {
                $val = $val.Substring(1, $val.Length - 2)
            }
            if (-not [Environment]::GetEnvironmentVariable($key)) {
                [Environment]::SetEnvironmentVariable($key, $val, "Process")
            }
        }
    }
}

if (-not $env:QDRANT_MODE) { $env:QDRANT_MODE = "local" }
if (-not $env:FILEHUB_BASE_URL) { $env:FILEHUB_BASE_URL = "http://127.0.0.1:18080" }

if (-not $env:RAG_INTERNAL_SECRET -or -not $env:RAG_INTERNAL_SECRET.Trim() -or $env:RAG_INTERNAL_SECRET.Trim() -eq "change-me-local-secret") {
    $SecretCandidates = @()
    if ($env:FILEHUB_DATA_DIR) { $SecretCandidates += (Join-Path $env:FILEHUB_DATA_DIR "rag-internal.secret") }
    if ($env:LOCALAPPDATA) { $SecretCandidates += (Join-Path $env:LOCALAPPDATA "FileHubData\rag-internal.secret") }
    if ($env:USERPROFILE) { $SecretCandidates += (Join-Path $env:USERPROFILE "FileHub\rag-internal.secret") }
    foreach ($Candidate in $SecretCandidates) {
        if (Test-Path $Candidate) {
            $AutoSecret = (Get-Content $Candidate -Raw).Trim()
            if ($AutoSecret -and $AutoSecret -ne "change-me-local-secret") {
                $env:RAG_INTERNAL_SECRET = $AutoSecret
                Write-Host "[file-hub RAG] 已自动加载桌面端内部通信密钥: $Candidate"
                break
            }
        }
    }
}

if (-not $env:RAG_INTERNAL_SECRET -or -not $env:RAG_INTERNAL_SECRET.Trim() -or $env:RAG_INTERNAL_SECRET.Trim() -eq "change-me-local-secret") {
    Write-Error "[file-hub RAG] 未检测到有效的 RAG_INTERNAL_SECRET（不可留空或使用占位口令 change-me-local-secret）。请先启动 FileHub 桌面端自动生成密钥，或在 $EnvFile 中配置强随机 RAG_INTERNAL_SECRET。"
    exit 1
}

Set-Location $RagDir
Write-Host "[file-hub RAG] 启动桌面端伴生服务 -> http://127.0.0.1:8090 (上游: $env:FILEHUB_BASE_URL)"
& $VenvPy -m uvicorn app.main:create_app --factory --host 127.0.0.1 --port 8090
