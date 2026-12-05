package com.echo.xcast.sender.input

import com.echo.xcast.wire.InputCapabilities
import com.echo.xcast.wire.InputEvent
import com.echo.xcast.wire.InputGeometry

import com.echo.xcast.wire.*

internal interface InputInjector : AutoCloseable {
    val capabilities: InputCapabilities
    fun inject(event: InputEvent, geometry: InputGeometry)
    fun reset()
    override fun close() = reset()
}
