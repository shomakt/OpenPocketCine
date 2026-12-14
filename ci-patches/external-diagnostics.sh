#!/usr/bin/env bash
# Keep the diagnostics journal in the app's external files dir so `adb shell cat
# /sdcard/Android/data/<pkg>/files/diagnostics/control-live.log` works on a non-debuggable build.
set -euo pipefail
f=../OpenCine/Android/appkit/src/main/kotlin/com/opencapture/opencine/appkit/diagnostics/DiagnosticCenterRuntime.kt
sed -i 's/return File(ctx.filesDir, "diagnostics").apply { mkdirs() }/return File(ctx.getExternalFilesDir(null) ?: ctx.filesDir, "diagnostics").apply { mkdirs() }/' "$f"
grep -n 'getExternalFilesDir(null) ?: ctx.filesDir, "diagnostics"' "$f"
