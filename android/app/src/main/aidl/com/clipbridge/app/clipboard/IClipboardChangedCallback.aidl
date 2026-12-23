package com.clipbridge.app.clipboard;

// Synchronous (non-oneway) so a full 512 KiB UTF-8 payload fits inside Binder's 1 MiB transaction
// buffer without hitting the ~512 KiB shared oneway limit. ShizukuClipboardEngine immediately
// dispatches work off the Binder pool thread so callbacks never block the UserService.
interface IClipboardChangedCallback {
    void onTextChanged(in byte[] utf8Bytes);
    void onNotice(String code, String message);
    void onError(String message);
}
