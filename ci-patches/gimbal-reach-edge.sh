#!/usr/bin/env bash
# A gimbal resting on its mechanical stop a little past the shared reach (Pocket 4P on the tablet,
# 2026-12-14: yaw +225.1 against PAN_MAX 225.0) failed every programmed move and preset at Start
# ("Set reachable gimbal points again"): GimbalMoveEngine.start, canSendNativeTarget and
# nativeGimbalTargetIsSafe all require the live pose to equal its clamp. A pose within 3 degrees
# outside the reach now reads as the edge of the reach, both as program feedback and as the live
# pose that presets and A/B/C points are saved from.
set -euo pipefail
python3 - <<'PY'
import sys
root = "../OpenCine/Android/dji/src/main/kotlin/com/opencapture/opencine/dji/"
def patch(name, pairs):
    p = root + name
    s = open(p, encoding="utf-8").read()
    for old, new in pairs:
        n = s.count(old)
        if n != 1:
            sys.exit(f"gimbal-reach-edge: {name}: expected 1 match, found {n}: {old[:70]!r}")
        s = s.replace(old, new)
    open(p, "w", encoding="utf-8", newline="\n").write(s)

patch("GimbalProgram.kt", [(
"""fun GimbalWaypoint.clamped(): GimbalWaypoint = clamped(pocketGimbal.bounds)
""",
"""fun GimbalWaypoint.clamped(): GimbalWaypoint = clamped(pocketGimbal.bounds)

/** A pose up to 3 degrees past the reach (a gimbal resting on its stop) reads as the edge of the reach. */
fun GimbalWaypoint.onReach(): GimbalWaypoint {
    val edge = clamped()
    return if (abs(edge.yawDeg - yawDeg) <= 3.0 && abs(edge.pitchDeg - pitchDeg) <= 3.0) edge else this
}
""")])

patch("NativeGimbalProgramRunner.kt", [(
"""                CameraCommands.pitchTenthDeg(payload), zoom, CameraCommands.nativePitchTenthDeg(payload)) ?: return null
""",
"""                CameraCommands.pitchTenthDeg(payload), zoom, CameraCommands.nativePitchTenthDeg(payload))?.onReach() ?: return null
""")])

patch("PocketCameraSession.kt", [(
"""                    _zoomReadout.value, CameraCommands.nativePitchTenthDeg(frame.payload))
                lastNativePitchWire = attitudeLayout.nativePitch""",
"""                    _zoomReadout.value, CameraCommands.nativePitchTenthDeg(frame.payload))?.onReach()
                lastNativePitchWire = attitudeLayout.nativePitch""")])
print("gimbal-reach-edge: applied")
PY
