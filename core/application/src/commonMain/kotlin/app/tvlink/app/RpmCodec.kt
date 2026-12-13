package app.tvlink.app

import app.tvlink.link.ModuleKey
import app.tvlink.protocol.readIntBE
import app.tvlink.protocol.writeIntBE
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put

/**
 * RPM wire format of the TV's `com.yunos.idc.appstore` module: a VConn payload is a
 * big-endian int32 packet id, an int32 request id and a UTF-8 JSON body. One bad
 * application item invalidates the whole list page instead of being skipped, so a
 * partially understood page can never be merged into the displayed list.
 */
internal object RpmCodec {
    val MODULE_KEY = ModuleKey(name = "com.yunos.idc.appstore", category = "")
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

    private const val MIN_FRAME_BYTES = 10
    private const val MAX_FRAME_BYTES = 262_144
    private const val MAX_APPS_PER_PAGE = 1024
    private const val MAX_PACKAGE_CHARS = 256
    private const val MAX_NAME_CHARS = 256
    private const val MAX_VERSION_CHARS = 128

    private val json = Json { ignoreUnknownKeys = true }

    data class Message(
        val type: Int,
        val requestId: Int,
        val body: JsonObject,
    ) {
        fun string(key: String): String = (body[key] as? JsonPrimitive)?.contentOrNull.orEmpty()

        fun int(key: String): Int? = (body[key] as? JsonPrimitive)?.intOrNull

        fun flag(key: String): Boolean = (body[key] as? JsonPrimitive)?.booleanOrNull == true
    }

    /** Frame-level decode; null means the frame is ignored and its deadline settles it. */
    fun decode(bytes: ByteArray): Message? {
        if (bytes.size !in MIN_FRAME_BYTES..MAX_FRAME_BYTES) return null
        val type = bytes.readIntBE(0)
        val request = bytes.readIntBE(4)
        val body =
            runCatching {
                json.parseToJsonElement(
                    bytes.decodeToString(startIndex = 8),
                ) as? JsonObject
            }.getOrNull() ?: return null
        return Message(type, request, body)
    }

    fun encode(
        type: Int,
        request: Int,
        body: JsonObject = JsonObject(emptyMap()),
    ): ByteArray {
        val bytes = body.toString().encodeToByteArray()
        val frame = ByteArray(8 + bytes.size)
        frame.writeIntBE(0, type)
        frame.writeIntBE(4, request)
        bytes.copyInto(frame, destinationOffset = 8)
        return frame
    }

    fun systemRequest(request: Int): ByteArray = encode(SYSTEM_REQUEST, request)

    fun listRequest(
        request: Int,
        pageSize: Int,
    ): ByteArray = encode(LIST_REQUEST, request, buildJsonObject { put("pageSize", pageSize) })

    fun operationRequest(
        kind: AppsOperationKind,
        request: Int,
        packageName: String,
        url: String? = null,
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

    /**
     * The applications of one list page, or null when the page is invalid as a
     * whole. The `apps` field is an array normally, a single object for a
     * one-application TV, and absent for an empty page.
     */
    fun apps(message: Message): List<TvApp>? {
        val elements =
            when (val raw = message.body["apps"]) {
                is JsonArray -> raw.toList()
                is JsonObject -> listOf(raw)
                null -> emptyList()
                else -> return null
            }
        if (elements.size > MAX_APPS_PER_PAGE) return null
        val result = mutableListOf<TvApp>()
        for (element in elements) {
            val app = element as? JsonObject ?: return null

            fun text(key: String): String = (app[key] as? JsonPrimitive)?.contentOrNull.orEmpty()
            val packageName = text("packageName")
            val displayName = text("appName")
            val versionName = text("versionName")
            val isBounded =
                packageName.length <= MAX_PACKAGE_CHARS &&
                    displayName.length <= MAX_NAME_CHARS &&
                    versionName.length <= MAX_VERSION_CHARS
            if (packageName.isBlank() || !isBounded) return null
            result += TvApp(packageName = packageName, name = displayName, versionName = versionName)
        }
        return result
    }

    fun installedPackage(message: Message): String {
        val info = message.body["appInfo"] as? JsonObject
        val nestedPackage = (info?.get("packageName") as? JsonPrimitive)?.contentOrNull
        return nestedPackage ?: message.string("packageName")
    }

    /** Install result codes: 2 only means the download started, never that it installed. */
    fun operationStage(
        kind: AppsOperationKind,
        resultCode: Int,
    ): AppsStage {
        if (kind != AppsOperationKind.INSTALL) {
            return if (resultCode == 0) AppsStage.CONFIRMED else AppsStage.REJECTED
        }
        return when (resultCode) {
            2 -> AppsStage.DOWNLOAD_STARTED
            0 -> AppsStage.ACKNOWLEDGED
            else -> AppsStage.REJECTED
        }
    }

    fun installationStage(statusCode: Int): AppsStage =
        when (statusCode) {
            2 -> AppsStage.SENDING

            10 -> AppsStage.DOWNLOAD_STARTED

            18 -> AppsStage.CONFIRMED

            20 -> AppsStage.REJECTED

            // Wire status 22 is UNINSTALLED (re/05: 22 -> onPackageRemoved), never a rejection.
            22 -> AppsStage.UNINSTALLED

            else -> AppsStage.ACKNOWLEDGED
        }
}
