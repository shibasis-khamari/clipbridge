package com.clipbridge.app.clipboard

import com.clipbridge.app.service.PreparedImage

/**
 * Contract for background clipboard monitoring engines (Shizuku on Android 16, fakes in tests).
 */
interface ClipboardCaptureEngine {
    val isActive: Boolean

    /**
     * Starts observing clipboard text and image changes. [onStatusChanged] reports user-facing
     * status transitions such as "Shizuku active", "Shizuku stopped", or "Shizuku permission needed".
     */
    fun start(
        onTextCaptured: (String) -> Unit,
        onStatusChanged: (isActive: Boolean, statusMessage: String) -> Unit,
        onImageCaptured: (PreparedImage) -> Unit = {}
    )

    /**
     * Stops observing clipboard changes and releases registered listeners/bindings.
     */
    fun stop()
}
