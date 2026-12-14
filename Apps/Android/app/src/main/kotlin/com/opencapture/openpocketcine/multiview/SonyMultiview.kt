package com.opencapture.openpocketcine.multiview

import android.content.Context
import com.opencapture.opencine.core.MulticamQualification
import com.opencapture.opencine.core.MultiviewCameraPolicy
import com.opencapture.opencine.core.NearbyCameraScanner
import com.opencapture.opencine.core.StationCameraRecord
import com.opencapture.opencine.core.StationCommission
import com.opencapture.opencine.core.StationCommissionOutcome
import com.opencapture.opencine.core.StationCommissioner
import com.opencapture.opencine.core.StationNetwork
import com.opencapture.opencine.core.StationRestoreResult
import com.opencapture.opencine.vocabulary.FoundCamera
import com.opencapture.openpocketcine.sony.SonyCameraConfig
import com.opencapture.openpocketcine.sony.SonyStore
import com.opencapture.openpocketcine.sony.isSony
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/*
 * sony-build: one Multiview stage for DJI and Sony bodies. The coordinator stays DJI's; these
 * wrappers let a Sony camera (saved in the Sony screen, PC Remote over the same Wi-Fi) pass
 * through the same stage: qualified with a picture, joined without Bluetooth (the camera joins
 * the network from its own menu), found by probing its PTP/IP (or SSH) port, nothing to restore.
 */

/** The stage's identity placeholder for a Sony camera until its PTP/IP GUID is read. */
internal fun sonyPlaceholderIdentity(camera: FoundCamera): ByteArray = camera.id.toByteArray()

internal fun sonyAwarePolicy(base: MultiviewCameraPolicy<FoundCamera>): MultiviewCameraPolicy<FoundCamera> =
    MultiviewCameraPolicy(
        discoversByProbe = base.discoversByProbe,
        hostKey = base::hostKey,
        qualification = { camera, experimental ->
            if (camera.isSony) MulticamQualification.Qualified else base.qualification(camera, experimental)
        },
        hasPreview = { camera -> camera.isSony || base.hasPreview(camera) },
        seenNearby = { camera -> camera.isSony || base.seenNearby(camera) },
    )

internal class SonyAwareCommissioner(
    private val base: StationCommissioner<FoundCamera>,
) : StationCommissioner<FoundCamera> {
    override val scansNetworks: Boolean get() = base.scansNetworks
    override val joinsExperimentally: Boolean get() = base.joinsExperimentally
    override val asksApprovalOnCamera: Boolean get() = base.asksApprovalOnCamera

    override fun record(camera: FoundCamera): StationCameraRecord = base.record(camera)

    override suspend fun connect(camera: FoundCamera, progress: (String) -> Unit): StationCommission {
        if (!camera.isSony) return base.connect(camera, progress)
        return object : StationCommission {
            override suspend fun identity(): ByteArray = sonyPlaceholderIdentity(camera)

            override suspend fun join(
                network: StationNetwork,
                identity: ByteArray,
                experimental: Boolean,
                progress: (String) -> Unit,
                verifyOnNetwork: suspend () -> Boolean,
            ): StationCommissionOutcome {
                progress("Finding Sony camera on Wi-Fi")
                verifyOnNetwork()
                return StationCommissionOutcome.VERIFIED
            }

            override fun close() = Unit
        }
    }

    override fun closeCommissions() = base.closeCommissions()

    override suspend fun restoreAccessPoint(record: StationCameraRecord): StationRestoreResult =
        if (record.id.startsWith(SonyCameraConfig.ID_PREFIX)) StationRestoreResult.Restored else base.restoreAccessPoint(record)

    override suspend fun scanNetworks(
        camera: FoundCamera,
        beforeStationChange: () -> Unit,
        onRestored: (Boolean) -> Unit,
        onFound: (String) -> Unit,
    ) = base.scanNetworks(camera, beforeStationChange, onRestored, onFound)
}

/** DJI's nearby scan plus every saved Sony camera (offered while the stage scans). */
internal class SonyAwareScanner(
    private val app: Context,
    private val base: NearbyCameraScanner<FoundCamera>,
) : NearbyCameraScanner<FoundCamera> {
    override val sightingLifetimeMillis: Long? get() = base.sightingLifetimeMillis

    override suspend fun waitUntilReady(): Boolean {
        base.waitUntilReady()
        return true
    }

    override suspend fun scan(found: (FoundCamera) -> Unit) = coroutineScope {
        launch { runCatching { base.scan(found) } }
        while (true) {
            for (camera in SonyStore.load(app)) found(camera.asFound())
            delay(SONY_SIGHTING_MS)
        }
    }

    override fun stop() = base.stop()

    private companion object {
        const val SONY_SIGHTING_MS = 2_000L
    }
}
