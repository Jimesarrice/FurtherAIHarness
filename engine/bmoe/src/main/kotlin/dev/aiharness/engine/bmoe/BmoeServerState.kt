package dev.aiharness.engine.bmoe

/** bmoe-server 的状态。 */
enum class BmoeStatus { STOPPED, STARTING, LOADING, READY, ERROR }

data class BmoeServerState(
    val status: BmoeStatus = BmoeStatus.STOPPED,
    val modelName: String = "",
    val port: Int = BmoePlanner.PORT,
    val shareOnNetwork: Boolean = false,
    val lanIp: String? = null,
    val message: String = "",
    val loadElapsedSeconds: Double = 0.0,
) {
    val running: Boolean get() = status == BmoeStatus.STARTING || status == BmoeStatus.LOADING || status == BmoeStatus.READY
    val localBaseUrl: String get() = BmoePlanner.apiBaseUrl(port)
    val lanBaseUrl: String? get() = if (shareOnNetwork) BmoePlanner.lanBaseUrl(lanIp, port) else null
}
