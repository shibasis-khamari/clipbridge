package com.clipbridge.app.clipboard;

oneway interface IClipboardChangedCallback {
    void onTextChanged(String text);
    void onError(String message);
}
