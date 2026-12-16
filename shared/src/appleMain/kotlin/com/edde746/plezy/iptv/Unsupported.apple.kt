package com.edde746.plezy.iptv

import com.edde746.plezy.backend.MediaBackend

internal actual fun unsupportedMediaBackend(owner: String): MediaBackend =
    throw UnsupportedOperationException("$owner: IPTV sources need the JVM or Android")
