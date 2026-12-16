package com.edde746.plezy.iptv

import com.edde746.plezy.backend.MediaBackend
import java.lang.reflect.Proxy

internal actual fun unsupportedMediaBackend(owner: String): MediaBackend =
    Proxy.newProxyInstance(MediaBackend::class.java.classLoader, arrayOf(MediaBackend::class.java)) { proxy, method, args ->
        when (method.name) {
            "toString" -> "Unsupported($owner)"
            "hashCode" -> System.identityHashCode(proxy)
            "equals" -> proxy === args?.firstOrNull()
            else -> throw UnsupportedOperationException("$owner: ${method.name} is not supported")
        }
    } as MediaBackend
