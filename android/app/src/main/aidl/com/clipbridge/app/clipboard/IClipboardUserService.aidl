package com.clipbridge.app.clipboard;

import com.clipbridge.app.clipboard.IClipboardChangedCallback;

interface IClipboardUserService {
    boolean startListening(IClipboardChangedCallback callback, int userId, int deviceId) = 0;
    void stopListening() = 1;
    String readCurrentText(int userId, int deviceId) = 2;
    // Shizuku reserves transaction code 16777115 (FIRST_CALL_TRANSACTION + 16777114) for destroy().
    void destroy() = 16777114;
}
