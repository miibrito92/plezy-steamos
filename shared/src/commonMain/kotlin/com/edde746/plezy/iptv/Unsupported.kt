package com.edde746.plezy.iptv

import com.edde746.plezy.backend.MediaBackend

/**
 * steamos fork: a [MediaBackend] whose every member throws [UnsupportedOperationException] naming itself and [owner]:
 * what an IPTV source delegates the members it has no use for to.
 */
internal expect fun unsupportedMediaBackend(owner: String): MediaBackend
