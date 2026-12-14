#!/usr/bin/env bash
# When a tile's view goes away (Multiview tile enlarged, joystick/Live View opened) the decoder kept
# rendering into the dying Surface: dequeueOutput threw IllegalStateException, the codec was rebuilt
# and had to wait for a keyframe (the Pocket 3 sends none on its own -> black tile).
# Park the codec's output on a private ImageReader that drains itself, so the codec never sees a dead
# Surface; attachSurface already swaps back with setOutputSurface.
set -euo pipefail
f=../OpenCine/Android/decoder/src/main/kotlin/com/opencapture/opencine/decoder/HevcDecoder.kt
perl -0pi -e 's/(\n    private var surface: Surface\? = null\n)/$1    private var parkReader: android.media.ImageReader? = null\n\n    private fun parkOutputLocked() {\n        if (!configured) return\n        val decoder = codec ?: return\n        val reader = parkReader ?: android.media.ImageReader.newInstance(64, 64, android.graphics.ImageFormat.PRIVATE, 3).also { r ->\n            r.setOnImageAvailableListener({ runCatching { it.acquireLatestImage()?.close() } }, android.os.Handler(android.os.Looper.getMainLooper()))\n            parkReader = r\n        }\n        runCatching { decoder.setOutputSurface(reader.surface) }.onFailure { Log.w(TAG, "park output failed", it) }\n    }\n/' "$f"
perl -0pi -e 's/(            \/\/ next connect sat on WAITING FOR LIVE VIEW until process death\.\n            surface = null\n)/$1            parkOutputLocked()\n/' "$f"
perl -0pi -e 's/synchronized\(lock\) \{ if \(surface === expected\) surface = null \}/synchronized(lock) { if (surface === expected) { surface = null; parkOutputLocked() } }/' "$f"
[ "$(grep -c 'parkOutputLocked()' "$f")" -ge 3 ] || { echo "decoder-park did not apply" >&2; exit 1; }
grep -n 'parkOutputLocked' "$f"
