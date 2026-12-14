#!/usr/bin/env bash
# Multiview Bluetooth self-recovery (Pocket 3 on the tablet, 2026-12-14): after a dropped tile the
# camera's GATT connected but its DUML side never answered the pairing PIN, so add() waited 90 s,
# showed "Close other camera apps" and Reconnect repeated the same dead path until the camera was
# power-cycled.
#  1) BleLink: clear Android's GATT cache (hidden BluetoothGatt.refresh) before every close, so the
#     next connect discovers the camera's services afresh.
#  2) Provisioner: a camera that sends no frame at all after the PIN gets the wake + PIN once more at
#     10 s; still silent at 25 s fails at once (fresh GATT next) instead of waiting 90 s.
#  3) Coordinator add(): the Bluetooth pairing + identity step is tried three times with a fresh link
#     (4 s, then 12 s apart).
#  4) Coordinator tick(): a tile left with a failure gets an automatic Reconnect at 10 s, 30 s, 60 s
#     and 120 s; a live picture re-arms it, Remove clears it.
#  5) Clearer copy for the timeout: turn the camera off and on.
set -euo pipefail
python3 - <<'PY'
import sys
root = "../OpenCine/Android/"
def patch(path, pairs):
    p = root + path
    s = open(p, encoding="utf-8").read()
    for old, new in pairs:
        n = s.count(old)
        if n != 1:
            sys.exit(f"multiview-ble-recover: {path}: expected 1 match, found {n}: {old[:70]!r}")
        s = s.replace(old, new)
    open(p, "w", encoding="utf-8").write(s)

patch("dji/src/main/kotlin/com/opencapture/opencine/dji/BleLink.kt", [(
"""        val _ = runCatching { closing?.disconnect() }
        val _ = runCatching { closing?.close() }
""",
"""        val _ = runCatching { closing?.disconnect() }
        // Stale cached services after a dropped session left the camera silent until power-cycled.
        val _ = runCatching { closing?.javaClass?.getMethod("refresh")?.invoke(closing) }
        val _ = runCatching { closing?.close() }
""")])

patch("dji/src/main/kotlin/com/opencapture/opencine/dji/MultiviewNetwork.kt", [
("""    private var approved = false
""",
"""    private var approved = false
    @Volatile private var framesSeen = 0
"""),
("""            ble.frames.collect { frame ->
                if (closed) return@collect
""",
"""            ble.frames.collect { frame ->
                if (closed) return@collect
                framesSeen += 1
"""),
("""        send(DjiNative.CMD_SESSION_WAKE)
        val pair = send(DjiNative.CMD_SET_PAIRING_PIN, camera.model.pairingToken)
        val deadline = System.currentTimeMillis() + pairingTimeoutMs
        while (!approved && System.currentTimeMillis() < deadline) {
            if (closed) throw kotlinx.coroutines.CancellationException("provisioner closed")
""",
"""        send(DjiNative.CMD_SESSION_WAKE)
        var pair = send(DjiNative.CMD_SET_PAIRING_PIN, camera.model.pairingToken)
        val pairStart = System.currentTimeMillis()
        val deadline = pairStart + pairingTimeoutMs
        var pinResent = false
        while (!approved && System.currentTimeMillis() < deadline) {
            if (closed) throw kotlinx.coroutines.CancellationException("provisioner closed")
            val silentMs = System.currentTimeMillis() - pairStart
            if (framesSeen == 0 && !pinResent && silentMs > 10_000) {
                pinResent = true
                android.util.Log.i("Multiview", "multiview: BLE silent after PIN; sending wake + PIN again")
                send(DjiNative.CMD_SESSION_WAKE)
                pair = send(DjiNative.CMD_SET_PAIRING_PIN, camera.model.pairingToken)
            }
            if (framesSeen == 0 && silentMs > 25_000) {
                android.util.Log.i("Multiview", "multiview: BLE silent 25 s after PIN; giving up this link")
                throw MultiviewFailure.Timeout()
            }
"""),
("""    class Timeout : MultiviewFailure("Camera did not respond. Close other camera apps and try again.")""",
 """    class Timeout : MultiviewFailure("Camera did not answer over Bluetooth. Turn the camera off and on, then tap Reconnect.")"""),
])

patch("appkit/src/main/kotlin/com/opencapture/opencine/appkit/MultiviewCoordinator.kt", [
("""            stage = "Bluetooth pairing"
            val link = commissioner.connect(camera) { member.status = it }
            client = link
            stage = "camera Wi-Fi identity"
            val identity = link.identity()
""",
"""            var bleTry = 0
            var pairedLink: StationCommission? = null
            var pairedIdentity: ByteArray? = null
            while (pairedLink == null) {
                bleTry += 1
                stage = "Bluetooth pairing"
                try {
                    val attempt = commissioner.connect(camera) { member.status = it }
                    client = attempt
                    stage = "camera Wi-Fi identity"
                    pairedIdentity = attempt.identity()
                    pairedLink = attempt
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    client?.close()
                    client = null
                    if (bleTry >= 3 || !running || e is StageStopped) throw e
                    host?.log("multiview: $stage failed ${e.javaClass.simpleName}; fresh Bluetooth link ${bleTry + 1}/3")
                    member.status = "Bluetooth did not answer · retrying ${bleTry + 1}/3"
                    delay((if (bleTry == 1) 4 else 12).seconds)
                    if (!running) throw StageStopped()
                }
            }
            val link: StationCommission = pairedLink!!
            val identity: ByteArray = pairedIdentity!!
"""),
("""            if (contained("repair") { monitorPreview(slot) } == null) waitForOperator(member, MultiviewCopy.COULD_NOT_RESTORE)
        }
    }
""",
"""            if (contained("repair") { monitorPreview(slot) } == null) waitForOperator(member, MultiviewCopy.COULD_NOT_RESTORE)
            autoReconnect(slot)
        }
    }

    private val autoReconnectDue = HashMap<java.util.UUID, Long>()
    private val autoReconnectCount = HashMap<java.util.UUID, Int>()

    /** A failed tile reconnects by itself at 10 s, 30 s, 60 s and 120 s; a live picture re-arms it. */
    private fun autoReconnect(slot: Int) {
        val member = members[slot]
        if (member.camera == null || (member.publishing && member.failureMessage == null)) {
            autoReconnectDue.remove(member.id)
            autoReconnectCount.remove(member.id)
            return
        }
        if (member.failureMessage == null || member.connecting || member.recovering || busy || closing ||
            !applicationActive
        ) {
            return
        }
        val count = autoReconnectCount[member.id] ?: 0
        if (count >= 4) return
        val now = clock()
        val due = autoReconnectDue.getOrPut(member.id) { now + longArrayOf(10_000, 30_000, 60_000, 120_000)[count] }
        if (now < due) return
        autoReconnectDue.remove(member.id)
        autoReconnectCount[member.id] = count + 1
        host?.log("multiview: auto reconnect slot=$slot attempt=${count + 1}/4")
        tasks.launch { contained("auto reconnect") { reconnect(slot) } }
    }
"""),
])
print("multiview-ble-recover: applied")
PY
