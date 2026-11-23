package app.tvlink.apps

import app.tvlink.proto.idc.IdcModuleKey
import java.nio.ByteBuffer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

internal object RpmCodec {
    val key = IdcModuleKey("com.yunos.idc.appstore")
    const val WAKE_ACTION = "yunos.appstore.startprocessservice"
    const val LIST_REQUEST = 4
    const val LIST_RESPONSE = 5
    const val INSTALL_REQUEST = 7
    const val INSTALL_RESPONSE = 8
    const val INSTALL_STATUS = 9
    const val UNINSTALL_REQUEST = 11
    const val UNINSTALL_RESPONSE = 12
    const val OPEN_REQUEST = 14
    const val OPEN_RESPONSE = 15
    const val SYSTEM_REQUEST = 40
    const val SYSTEM_RESPONSE = 41
    private val json = Json { ignoreUnknownKeys = true }

    data class Message(
        val type: Int,
        val requestId: Int,
        val body: JsonObject,
    ) {
        fun string(key: String) = (body[key] as? JsonPrimitive)?.contentOrNull.orEmpty()

        fun int(key: String) = (body[key] as? JsonPrimitive)?.intOrNull

        fun flag(key: String) = (body[key] as? JsonPrimitive)?.booleanOrNull == true
    }

    fun decode(bytes: ByteArray): Message? {
        if (bytes.size !in 10..262_144) return null
        val buffer = ByteBuffer.wrap(bytes)
        val type = buffer.int
        val request = buffer.int
        val body =
            runCatching {
                json.parseToJsonElement(
                    String(bytes, 8, bytes.size - 8, Charsets.UTF_8),
                ) as? JsonObject
            }.getOrNull()
                ?: return null
        return Message(type, request, body)
    }

    fun encode(
        type: Int,
        request: Int,
        body: JsonObject = JsonObject(emptyMap()),
    ): ByteArray {
        val bytes = body.toString().toByteArray(Charsets.UTF_8)
        return ByteBuffer
            .allocate(8 + bytes.size)
            .putInt(type)
            .putInt(request)
            .put(bytes)
            .array()
    }

    fun list(
        request: Int,
        pageSize: Int,
    ) = encode(LIST_REQUEST, request, buildJsonObject { put("pageSize", pageSize) })

    fun operation(
        kind: AppsOperationKind,
        request: Int,
        packageName: String,
        url: String?,
    ): ByteArray {
        val type =
            when (kind) {
                AppsOperationKind.OPEN -> OPEN_REQUEST
                AppsOperationKind.INSTALL -> INSTALL_REQUEST
                AppsOperationKind.UNINSTALL -> UNINSTALL_REQUEST
            }
        val body =
            buildJsonObject {
                put("packageName", packageName)
                if (kind == AppsOperationKind.INSTALL) {
                    put("apkUrl", checkNotNull(url))
                    put("appName", "")
                    put("iconUrl", "")
                    put("apkSize", "")
                    put("versionNeeded", 0)
                }
            }
        return encode(type, request, body)
    }

    fun apps(message: Message): List<TvApp>? {
        val raw = message.body["apps"]
        val elements =
            when (raw) {
                is JsonArray -> raw.toList()
                is JsonObject -> listOf(raw)
                null -> emptyList()
                else -> return null
            }
        if (elements.size > 1024) return null
        return elements.mapNotNull { item ->
            val app = item as? JsonObject ?: return null

            fun text(key: String) = (app[key] as? JsonPrimitive)?.contentOrNull.orEmpty()
            val name = text("packageName")
            val title = text("appName")
            val version = text("versionName")
            val isBounded = name.length <= 256 && title.length <= 256 && version.length <= 128
            if (name.isBlank() || !isBounded) return null
            TvApp(name, title, version, (app["versionCode"] as? JsonPrimitive)?.longOrNull ?: 0)
        }
    }

    fun installationStatus(code: Int): InstallationStatus =
        when (code) {
            2 -> InstallationStatus.INSTALLING
            10 -> InstallationStatus.DOWNLOADING
            18 -> InstallationStatus.INSTALLED
            20 -> InstallationStatus.FAILED
            22 -> InstallationStatus.UNINSTALLED
            else -> InstallationStatus.OTHER
        }

    fun installedPackage(message: Message): String {
        val info = message.body["appInfo"] as? JsonObject
        return (info?.get("packageName") as? JsonPrimitive)?.contentOrNull ?: message.string("packageName")
    }
}
