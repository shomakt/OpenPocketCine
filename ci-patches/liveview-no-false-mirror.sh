#!/usr/bin/env bash
# Live View (full screen) mirrored the Pocket 4P picture while Multiview showed it right: the session's
# pose seed latches commanded180 when the first attitude after join reads |yaw| > 90 deg (a head panned
# sideways at connect), and gimbalPoseViewFlip followed it. Same rule as the Multiview tile
# (multiview-no-false-mirror.sh): the view mirrors only when the body itself reports the selfie face.
# Stick inversion (invertPan) is unchanged.
set -euo pipefail
f=../OpenCine/Android/dji/src/main/kotlin/com/opencapture/opencine/dji/PocketCameraSession.kt
perl -0pi -e 's/_gimbalPoseViewFlip\.value = gimbalStickMapping\.poseViewFlip\n/_gimbalPoseViewFlip.value = gimbalStickMapping.poseViewFlip \&\&\n            gimbalStickMapping.face == CameraCommands.GIMBAL_FACE_SELFIE\n/' "$f"
grep -q 'gimbalStickMapping.face == CameraCommands.GIMBAL_FACE_SELFIE' "$f" || { echo "liveview-no-false-mirror did not apply" >&2; exit 1; }
grep -n -A1 '_gimbalPoseViewFlip.value =' "$f"
