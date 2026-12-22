package com.twig.fs.smb

import com.twig.core.FsException

/** Called on the SMB IO thread so errors are captured before any other native call. */
internal fun <T> smbRequest(
    operation: String,
    failed: (T) -> Boolean,
    error: () -> String,
    denied: () -> Boolean,
    reconnect: () -> Boolean,
    request: () -> T,
): T {
    val first = request()
    if (!failed(first)) return first
    val original = errorDetail(first, error())
    if (denied()) throw FsException("$operation\n$original")
    if (!reconnect()) throw FsException("$operation\n$original\nSMB reconnect failed")
    val retry = request()
    if (!failed(retry)) return retry
    val retryDetail = errorDetail(retry, error())
    throw FsException("$operation\nRetry: $retryDetail\nInitial: $original")
}

private fun errorDetail(result: Any?, error: String): String =
    if (error.isBlank()) "Native result $result" else "$error (native result $result)"
