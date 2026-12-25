package com.twig.app.ui

import androidx.media3.exoplayer.ExoPlayer
import java.lang.reflect.Proxy

/**
 * Builds an [ExoPlayer] test double from method-name handlers. Methods without a
 * handler return false, 0, 0L, 0f, or null according to their return type.
 */
internal fun fakeExoPlayer(
    vararg handlers: Pair<String, (Array<Any?>?) -> Any?>,
): ExoPlayer {
    val byName = handlers.toMap()
    return Proxy.newProxyInstance(
        ExoPlayer::class.java.classLoader,
        arrayOf(ExoPlayer::class.java),
    ) { _, method, args ->
        val handler = byName[method.name]
        if (handler != null) {
            handler(args)
        } else {
            when (method.returnType) {
                java.lang.Boolean.TYPE -> false
                java.lang.Integer.TYPE -> 0
                java.lang.Long.TYPE -> 0L
                java.lang.Float.TYPE -> 0f
                else -> null
            }
        }
    } as ExoPlayer
}
