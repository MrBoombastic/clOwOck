package com.mrboombastic.buwudzik.data

/** Stored in [DeviceProfile.batteryType] and QR [DeviceShareData.batteryType]. */
object BatteryType {
    const val ALKALINE = "alkaline"
    const val NIMH = "nimh"

    /** Disposable lithium (LiFeS2). Older versions of the app take it for alkaline. */
    const val LITHIUM = "lithium"
    val all = listOf(ALKALINE, NIMH, LITHIUM)
}
