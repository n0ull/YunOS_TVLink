package app.tvlink.device

data class DeviceTarget(
    val ip: String,
    val name: String = "",
    val model: String = "",
    val uuid: String = "",
    val mac: String = "",
    val projectionPort: Int = 0,
    val ibVer: String = "",
    val ibSid: String = "",
)
