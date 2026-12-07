#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
RAG_DIR="$ROOT_DIR/rag-service"
VENV_PY="$RAG_DIR/.venv/bin/python"

if [[ ! -x "$VENV_PY" ]]; then
  echo "[file-hub RAG] 初始化 Python 虚拟环境..."
  python3 -m venv "$RAG_DIR/.venv"
fi
if ! "$VENV_PY" -c 'import cryptography' 2>/dev/null; then
  "$VENV_PY" -m pip install -r "$RAG_DIR/requirements.txt"
fi

if [[ ! -f "$RAG_DIR/.env" ]]; then
  cp "$RAG_DIR/.env.example" "$RAG_DIR/.env"
  echo "[file-hub RAG] 已生成默认配置文件: $RAG_DIR/.env（对话、向量和重排序模型可在知识库页面配置）"
fi

# 安全的逐行纯文本 KEY=VALUE 解析（严禁 source 执行任意 shell 命令）
while IFS= read -r raw_line || [[ -n "$raw_line" ]]; do
  line="${raw_line%$'\r'}"
  line="${line#"${line%%[![:space:]]*}"}"
  line="${line%"${line##*[![:space:]]}"}"
  if [[ -z "$line" || "$line" == \#* || "$line" != *=* ]]; then
    continue
  fi
  key="${line%%=*}"
  val="${line#*=}"
  key="${key%"${key##*[![:space:]]}"}"
  val="${val#"${val%%[![:space:]]*}"}"
  val="${val%"${val##*[![:space:]]}"}"
  if [[ ! "$key" =~ ^[A-Za-z_][A-Za-z0-9_]*$ ]]; then
    continue
  fi
  if [[ ${#val} -ge 2 ]]; then
    if [[ ( "$val" == \"*\" && "$val" == *\" ) || ( "$val" == \'*\' && "$val" == *\' ) ]]; then
      val="${val:1:${#val}-2}"
    fi
  fi
  if [[ -z "${!key:-}" ]]; then
    export "$key=$val"
  fi
done < "$RAG_DIR/.env"

export QDRANT_MODE="${QDRANT_MODE:-local}"
export FILEHUB_BASE_URL="${FILEHUB_BASE_URL:-http://127.0.0.1:18080}"

is_invalid_secret() {
  local val="${1:-}"
  val="${val#"${val%%[![:space:]]*}"}"
  val="${val%"${val##*[![:space:]]}"}"
  val="$(printf '%s' "$val" | tr '[:upper:]' '[:lower:]')"
  [[ -z "$val" || "$val" == "change-me-local-secret" ]]
}

if is_invalid_secret "${RAG_INTERNAL_SECRET:-}"; then
  secret_candidates=()
  if [[ -n "${FILEHUB_DATA_DIR:-}" ]]; then
    secret_candidates+=("$FILEHUB_DATA_DIR/rag-internal.secret")
  fi
  secret_candidates+=("$HOME/FileHub/rag-internal.secret")
  for candidate in "${secret_candidates[@]}"; do
    if [[ -n "$candidate" && -f "$candidate" ]]; then
      auto_secret="$(tr -d '\r\n' < "$candidate")"
      if ! is_invalid_secret "$auto_secret"; then
        export RAG_INTERNAL_SECRET="$auto_secret"
        echo "[file-hub RAG] 已自动加载桌面端内部通信密钥: $candidate"
        break
      fi
    fi
  done
fi

if is_invalid_secret "${RAG_INTERNAL_SECRET:-}"; then
  echo "[file-hub RAG] 错误：未检测到有效的 RAG_INTERNAL_SECRET（不可留空或使用占位口令 change-me-local-secret）。" >&2
  echo "[file-hub RAG] 请先启动 FileHub 桌面端以自动生成密钥，或在 $RAG_DIR/.env 中配置强随机 RAG_INTERNAL_SECRET。" >&2
  exit 1
fi

cd "$RAG_DIR"
echo "[file-hub RAG] 启动桌面端伴生服务 -> http://127.0.0.1:8090 (上游: $FILEHUB_BASE_URL)"
exec "$VENV_PY" -m uvicorn app.main:create_app --factory --host 127.0.0.1 --port 8090
