package com.opencapture.openpocketcine.sony

import android.content.Context
import androidx.core.content.edit
import com.opencapture.opencine.dji.KeystoreSeal
import com.opencapture.opencine.vocabulary.CameraModel
import com.opencapture.opencine.vocabulary.FoundCamera
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/**
 * A Sony body this phone controls over Wi-Fi (PTP/IP, "PC Remote" over an access point).
 * [host] is optional: empty means "find it on the shared network". [user] / [password] are the
 * camera's Access Authentication values (empty: pairing without authentication).
 */
data class SonyCameraConfig(
    val id: String = UUID.randomUUID().toString(),
    val name: String,
    val model: String,
    val host: String = "",
    val user: String = "",
    val password: String = "",
    /** SSH host key fingerprint accepted the first time (trust on first use). */
    val hostKey: String = "",
) {
    val usesAuthentication: Boolean get() = user.isNotBlank() && password.isNotEmpty()

    /** The stage's camera value for this body. */
    fun asFound(): FoundCamera = FoundCamera(
        id = ID_PREFIX + id,
        address = host,
        name = name,
        model = CameraModel(name = "Sony $model", family = FAMILY),
        modelId = null,
    )

    companion object {
        const val ID_PREFIX = "sony:"
        const val FAMILY = "sony"
    }
}

/** Known Sony bodies, by model code (PTP/IP responder name). */
object SonyModels {
    val known: List<Pair<String, String>> = listOf(
        "ILCE-7M4" to "Sony A7 IV",
        "ILCE-7SM3" to "Sony A7S III",
    )

    fun displayName(model: String): String = known.firstOrNull { it.first.equals(model, true) }?.second ?: "Sony $model"
}

val FoundCamera.isSony: Boolean get() = id.startsWith(SonyCameraConfig.ID_PREFIX) || model.family == SonyCameraConfig.FAMILY

/** Saved Sony cameras. Passwords are sealed in the Android Keystore. */
object SonyStore {
    private const val PREFS = "sony_cameras"
    private const val KEY = "cameras"
    private val seal by lazy { KeystoreSeal("opc_sony_auth") }

    fun load(context: Context): List<SonyCameraConfig> {
        val raw = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY, null) ?: return emptyList()
        val array = runCatching { JSONArray(raw) }.getOrNull() ?: return emptyList()
        return (0 until array.length()).mapNotNull { i ->
            val o = array.optJSONObject(i) ?: return@mapNotNull null
            SonyCameraConfig(
                id = o.optString("id").ifEmpty { return@mapNotNull null },
                name = o.optString("name"),
                model = o.optString("model"),
                host = o.optString("host"),
                user = o.optString("user"),
                password = o.optString("password").takeIf { it.isNotEmpty() }?.let { seal.open(it) }.orEmpty(),
                hostKey = o.optString("hostKey"),
            )
        }
    }

    fun save(context: Context, cameras: List<SonyCameraConfig>) {
        val array = JSONArray()
        for (c in cameras) {
            array.put(
                JSONObject()
                    .put("id", c.id).put("name", c.name).put("model", c.model).put("host", c.host)
                    .put("user", c.user)
                    .put("password", if (c.password.isEmpty()) "" else seal.seal(c.password).orEmpty())
                    .put("hostKey", c.hostKey),
            )
        }
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit { putString(KEY, array.toString()) }
    }

    fun upsert(context: Context, camera: SonyCameraConfig) {
        val list = load(context).filter { it.id != camera.id } + camera
        save(context, list)
    }

    fun remove(context: Context, id: String) = save(context, load(context).filter { it.id != id })

    fun find(context: Context, camera: FoundCamera): SonyCameraConfig? =
        load(context).firstOrNull { SonyCameraConfig.ID_PREFIX + it.id == camera.id }

    /** A stable PTP/IP GUID for this install, so the camera's pairing remembers this phone. */
    fun installGuid(context: Context): ByteArray {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val hex = prefs.getString("guid", null) ?: run {
            val u = UUID.randomUUID()
            val s = "%016x%016x".format(u.mostSignificantBits, u.leastSignificantBits)
            prefs.edit { putString("guid", s) }
            s
        }
        return ByteArray(16) { hex.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
    }
}
