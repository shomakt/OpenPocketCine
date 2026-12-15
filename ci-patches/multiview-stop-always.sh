#!/usr/bin/env bash
# Multiview: Stop always works (tablet, 2026-12-15). While the Pocket 4P was reconnecting the group
# Stop did nothing for four minutes: the record plan was STRICT over every member, so one camera in
# a connection step refused the whole plan, and the still-running group start (waiting on that
# camera) kept groupRecordingBusy, which also disabled each tile's own Stop.
#  1) A stop plan commands only the cameras that report recording, as an eligible subset, and does
#     not count connection / recovery / earlier record steps as busy.
#  2) A stop is sent whatever else runs (coordinator busy, a group press in flight); only closing
#     blocks it. Starts keep the strict rules.
#  3) Stop is sent at once, without the confirmation dialog (group button and tile option).
#  4) A tile that is not recording while others are reads "Join recording".
set -euo pipefail
python3 - <<'PY'
import sys
root = "../OpenCine/Android/appkit/src/main/kotlin/com/opencapture/opencine/appkit/"
def patch(path, pairs):
    p = root + path
    s = open(p, encoding="utf-8").read()
    for old, new in pairs:
        n = s.count(old)
        if n != 1:
            sys.exit(f"multiview-stop-always: {path}: expected 1 match, found {n}: {old[:70]!r}")
        s = s.replace(old, new)
    open(p, "w", encoding="utf-8").write(s)

patch("MultiviewCoordinatorRecord.kt", [
("""public fun <Camera, Link : MultiviewMemberLink<Camera>> MultiviewCoordinator<Camera, Link>.multicamSnapshot(
    slots: List<Int>? = null,
): MulticamSnapshot {""",
"""public fun <Camera, Link : MultiviewMemberLink<Camera>> MultiviewCoordinator<Camera, Link>.multicamSnapshot(
    slots: List<Int>? = null,
    stopping: Boolean = false,
): MulticamSnapshot {"""),
("""        busy = chosen.filter { members[it].recordingBusy || members[it].connecting || members[it].recovering }
            .map { members[it].entryID }.toSet(),""",
"""        busy = if (stopping) emptySet() else chosen.filter { members[it].recordingBusy || members[it].connecting || members[it].recovering }
            .map { members[it].entryID }.toSet(),"""),
("""    val requested = slot?.let { listOf(it) } ?: memberSlots
    return RecordAll.plan(""",
"""    val requested = slot?.let { listOf(it) } ?: memberSlots
    // multiview-stop-always: stop the cameras that roll, whatever the others are doing.
    val rolling = requested.filter { recordingActive(it) == true }
    if (rolling.isNotEmpty()) return RecordPlan.make(
        RecordDirection.STOP, com.opencapture.opencine.multicam.TargetPolicy.ELIGIBLE_SUBSET,
        rolling.map { members[it].entryID }, multicamGroup(rolling), multicamSnapshot(rolling, stopping = true),
    )
    return RecordAll.plan("""),
("""): MultiviewRecordContext = MultiviewRecordContext(recordPlan(slot), busy = busy || groupRecordingBusy, closing = closing)""",
"""): MultiviewRecordContext = recordPlan(slot).let { plan ->
    MultiviewRecordContext(plan, busy = plan.direction != RecordDirection.STOP && (busy || groupRecordingBusy), closing = closing)
}"""),
("""    if (busy || closing || groupRecordingBusy) return
    if (together) {
        groupRecordingBusy = true
        groupRecordingNote = RecordAll.progress(plan.direction)
    }""",
"""    val stopping = plan.direction == RecordDirection.STOP
    if (closing || (!stopping && (busy || groupRecordingBusy))) return
    val ownsGroup = together && !groupRecordingBusy
    if (together) {
        groupRecordingBusy = true
        groupRecordingNote = RecordAll.progress(plan.direction)
    }"""),
("""        val result = RecordAll.run(plan, multicamGroup(), multicamSnapshot(), sessions)""",
"""        val result = RecordAll.run(plan, multicamGroup(), multicamSnapshot(stopping = stopping), sessions)"""),
("""    } finally {
        if (together) groupRecordingBusy = false
    }""",
"""    } finally {
        if (ownsGroup) groupRecordingBusy = false
    }"""),
("""            MultiviewCameraAction.RECORD, if (recording == true) "Stop recording" else "Start recording",
            MultiviewCameraAction.Kind.RECORD,
            enabled = member.recordingAvailable && !member.recordingBusy && !groupRecordingBusy && !closing,""",
"""            MultiviewCameraAction.RECORD,
            when {
                recording == true -> "Stop recording"
                anyRecording -> "Join recording"
                else -> "Start recording"
            },
            MultiviewCameraAction.Kind.RECORD,
            enabled = !closing && (recording == true || (member.recordingAvailable && !member.recordingBusy && !groupRecordingBusy)),"""),
])

patch("MultiviewStageView.kt", [
("""                    if (confirm) pending = GroupRecordApproval(now.plan) else actions.record(now.plan, null)""",
"""                    if (confirm && !now.stopping) pending = GroupRecordApproval(now.plan) else actions.record(now.plan, null)"""),
("""                                    if (confirmRecording) confirmRecord = plan else actions.record(plan, index)""",
"""                                    if (confirmRecording && context?.stopping != true) confirmRecord = plan else actions.record(plan, index)"""),
])
print("multiview-stop-always: applied")
PY
