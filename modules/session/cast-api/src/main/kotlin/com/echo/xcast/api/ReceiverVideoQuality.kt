package com.echo.xcast.api

/** Persisted receiver preference; a new cast still negotiates the hardware capability intersection. */
enum class ReceiverVideoQuality(val width: Int, val height: Int) {
    CLEAR(3840, 2160),
    NORMAL(1920, 1080),
    SMOOTH(1280, 720);

    fun allows(width: Int, height: Int, fps: Int): Boolean =
        maxOf(width, height) <= this.width && minOf(width, height) <= this.height && fps in 1..60

    companion object {
        fun fromStored(value: String?): ReceiverVideoQuality = entries.firstOrNull { it.name == value } ?: NORMAL
    }
}
