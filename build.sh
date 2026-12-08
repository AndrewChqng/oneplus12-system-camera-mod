#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
MOD_DIR="$ROOT_DIR/module"
OUT_ZIP="$ROOT_DIR/unlock-system-camera.zip"

rm -f "$OUT_ZIP"
python3 - "$MOD_DIR" "$OUT_ZIP" <<'EOF'
import os, sys, zipfile

mod_dir, out_zip = sys.argv[1], sys.argv[2]
exclude = {"CameraHWConfiguration.config", "CameraHWConfiguration.config.tmp"}

with zipfile.ZipFile(out_zip, "w", compression=zipfile.ZIP_DEFLATED, compresslevel=9) as zf:
    for root, _, files in os.walk(mod_dir):
        for f in sorted(files):
            if f in exclude:
                continue
            full = os.path.join(root, f)
            rel = os.path.relpath(full, mod_dir)
            zf.write(full, rel)
EOF

echo "Built: $OUT_ZIP"
