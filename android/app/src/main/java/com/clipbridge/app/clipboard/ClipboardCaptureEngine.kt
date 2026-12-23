package com.clipbridge.app.clipboard

/**
 * Contract for background clipboard monitoring engines (Shizuku on Android 16, fakes in tests).
 */
interface ClipboardCaptureEngine {
    val isActive: Boolean

    /**
     * Starts observing clipboard text changes. [onStatusChanged] reports user-facing status
     * transitions such as "Shizuku active", "Shizuku stopped", or "Shizuku permission needed".
     */
    fun start(
        onTextCaptured: (String) -> Unit,
        onStatusChanged: (isActive: Boolean, statusMessage: String) -> Unit
    )

    /**
     * Stops observing clipboard changes and releases registered listeners/bindings.
     */
    fun stop()
}
