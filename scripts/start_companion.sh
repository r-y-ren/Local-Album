#!/usr/bin/env bash
set -euo pipefail

REPO_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$REPO_ROOT"

PYTHON_BIN=""
for cand in \
  "$REPO_ROOT/.venv/bin/python" \
  "$REPO_ROOT/venv/bin/python" \
  "$REPO_ROOT/pc_scanner/.venv/bin/python"; do
  if [ -x "$cand" ]; then
    PYTHON_BIN="$cand"
    break
  fi
done
if [ -z "$PYTHON_BIN" ]; then
  if command -v python3 >/dev/null 2>&1; then
    PYTHON_BIN="$(command -v python3)"
  elif command -v python >/dev/null 2>&1; then
    PYTHON_BIN="$(command -v python)"
  else
    echo "[LocalAlbum] 错误: 未找到 python3，请先安装 Python 3.10+。" >&2
    exit 1
  fi
fi

# Include pip-installed nvidia/*/lib directories in LD_LIBRARY_PATH if present
NVIDIA_LIBS="$("$PYTHON_BIN" -c '
import glob, os, site
roots = []
try: roots.extend(site.getsitepackages())
except Exception: pass
try: roots.append(site.getusersitepackages())
except Exception: pass
found = []
for r in roots:
    for d in glob.glob(os.path.join(r, "nvidia", "*", "lib")):
        if os.path.isdir(d):
            found.append(d)
print(":".join(dict.fromkeys(found)))
' 2>/dev/null || true)"

if [ -n "$NVIDIA_LIBS" ]; then
  export LD_LIBRARY_PATH="${NVIDIA_LIBS}${LD_LIBRARY_PATH:+:$LD_LIBRARY_PATH}"
fi
export PYTHONUTF8=1

exec "$PYTHON_BIN" "$REPO_ROOT/LocalAlbum.py" "$@"
