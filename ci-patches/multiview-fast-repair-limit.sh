#!/usr/bin/env bash
# Runs after multiview-p3-poke.sh.
# 1) The fast decoder repair fired every 5 s for as long as a Pocket 3 picture stayed frozen and
#    returned Handled each time, so the normal ladder (UDP rebuild, session rejoin) never ran.
#    Allow two fast repairs per freeze; a fresh picture re-arms them.
# 2) A poke that could not restore the format (driver replaced, 5 failed restores) left the camera
#    in the kick format, and the next poke took that as the "original": the format drifted for good.
#    The original is kept until a restore is confirmed.
set -euo pipefail
f=Apps/Android/app/src/main/kotlin/com/opencapture/openpocketcine/multiview/MultiviewSession.kt
perl -0pi -e 's/(        private var formatPokeRunning = false\n)/$1        private var fastRepairsThisFreeze = 0\n        private var pokeOriginal: com.opencapture.opencine.vocabulary.VideoFormat? = null\n/' "$f"
perl -0pi -e 's/(            val fastCam = camera\n            if \(fastCam != null )/            if (presentedAge != null \&\& presentedAge < LiveViewEnablePolicy.STALL_MS \&\& !decoder.failedThisGeneration) fastRepairsThisFreeze = 0\n            val fastCam = camera\n            if (fastRepairsThisFreeze < 2 \&\& fastCam != null /' "$f"
perl -0pi -e 's/(                lastFastRepairAt = now\n)/$1                fastRepairsThisFreeze += 1\n/' "$f"
perl -0pi -e 's/val original = com\.opencapture\.opencine\.vocabulary\.VideoFormat\.firstPictureOriginal\(live\)\n/val original = pokeOriginal ?: com.opencapture.opencine.vocabulary.VideoFormat.firstPictureOriginal(live)\n            pokeOriginal = original\n/' "$f"
perl -0pi -e 's/(back\.fpsIndex == original\.frameRate\.rawValue\)) break\n/$1 { pokeOriginal = null; break }\n/' "$f"
for s in 'private var fastRepairsThisFreeze = 0' 'fastRepairsThisFreeze = 0' 'if (fastRepairsThisFreeze < 2 && fastCam != null' 'fastRepairsThisFreeze += 1' 'val original = pokeOriginal ?: ' 'pokeOriginal = original' '{ pokeOriginal = null; break }'; do
  grep -qF "$s" "$f" || { echo "multiview-fast-repair-limit missing: $s" >&2; exit 1; }
done
grep -n 'fastRepairsThisFreeze\|pokeOriginal' "$f"
