#!/usr/bin/env bash
# Run with Git Bash on Windows. Package only the remote shell and its loader.
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
if [[ $# != 1 ]]; then
    echo '用法：bash scripts/build-client.sh "https://主机名.ts.net"' >&2
    exit 2
fi
export FILEHUB_PACKAGE_URL="$1"
URL=$(powershell -NoProfile -NonInteractive -Command '
    $uri = $null
    if (![Uri]::TryCreate($env:FILEHUB_PACKAGE_URL, [UriKind]::Absolute, [ref]$uri) -or
        $uri.Scheme -notin @("https","http") -or !$uri.Host -or $uri.UserInfo -or
        $uri.AbsolutePath -ne "/" -or $uri.Query -or $uri.Fragment) { exit 2 }
    $uri.GetLeftPart([UriPartial]::Authority)
') || { echo '请输入 HTTP(S) 服务根地址。' >&2; exit 2; }
OUT="$ROOT/build/client"
IMAGE="$OUT/FileHub"
bash "$ROOT/scripts/build-shell.sh" --client "$IMAGE"
printf '%s\n' "${URL%$'\r'}" > "$IMAGE/server.url"
export FILEHUB_PACKAGE_DIR="$(cygpath -w "$IMAGE")"
powershell -NoProfile -NonInteractive -Command '
    $ErrorActionPreference = "Stop"
    $files = @("FileHub.exe","FileHub.exe.config","server.url","Microsoft.Web.WebView2.Core.dll",
               "Microsoft.Web.WebView2.WinForms.dll","WebView2Loader.dll") |
            ForEach-Object { Join-Path $env:FILEHUB_PACKAGE_DIR $_ }
    $zip = Join-Path (Split-Path $env:FILEHUB_PACKAGE_DIR) "FileHub-client-win64.zip"
    Add-Type -AssemblyName System.IO.Compression.FileSystem
    $temp = "$zip.$([Guid]::NewGuid()).tmp"
    $archive = [IO.Compression.ZipFile]::Open($temp, "Create")
    try {
        foreach ($file in $files) {
            [IO.Compression.ZipFileExtensions]::CreateEntryFromFile(
                    $archive, $file, [IO.Path]::GetFileName($file)) | Out-Null
        }
    } finally { $archive.Dispose() }
    Move-Item -LiteralPath $temp -Destination $zip -Force
    Get-Item $zip | Select-Object Name,Length
'

WIX_BIN="${WIX_BIN:-}"
if [ -z "$WIX_BIN" ]; then
    for candidate in "/c/Program Files (x86)/WiX Toolset v3.14/bin" "/d/Tools/wix314"; do
        if [ -x "$candidate/candle.exe" ] && [ -x "$candidate/light.exe" ]; then
            WIX_BIN="$candidate"
            break
        fi
    done
fi

if [ -z "$WIX_BIN" ]; then
    echo "未找到 WiX Toolset 3.x，跳过 MSI 安装包（便携 ZIP 仍可直接使用）。" >&2
    exit 0
fi

APP_VERSION=$(powershell -NoProfile -NonInteractive -Command '
    [xml]$pom = Get-Content -LiteralPath "pom.xml" -Encoding UTF8
    $v = ($pom.project.version | Out-String).Trim()
    if ($v -notmatch "^[0-9]+(\.[0-9]+){1,3}$") { $v = "1.0.0" }
    $v
')
APP_VERSION="${APP_VERSION%$'\r'}"
MSI_WORK="$OUT/wix"
MSI_FILE="$OUT/FileHub-client-${APP_VERSION}.msi"
rm -rf "$MSI_WORK"
mkdir -p "$MSI_WORK"

echo "==> 生成联机客户端 MSI 安装包（v$APP_VERSION）"
"$WIX_BIN/candle.exe" -nologo -arch x64 \
    -dAppVersion="$APP_VERSION" \
    -dSourceDir="$(cygpath -w "$IMAGE")" \
    -dIconPath="$(cygpath -w "$ROOT/desktop-shell/FileHub.ico")" \
    -ext WixUIExtension -ext WixUtilExtension \
    -out "$(cygpath -w "$MSI_WORK/FileHubClient.wixobj")" \
    "$(cygpath -w "$ROOT/desktop-shell/FileHubClient.wxs")"

"$WIX_BIN/light.exe" -nologo -sice:ICE91 \
    -ext WixUIExtension -ext WixUtilExtension \
    -cultures:zh-CN \
    -out "$(cygpath -w "$MSI_FILE")" \
    "$(cygpath -w "$MSI_WORK/FileHubClient.wixobj")"

ls -lh "$MSI_FILE"
