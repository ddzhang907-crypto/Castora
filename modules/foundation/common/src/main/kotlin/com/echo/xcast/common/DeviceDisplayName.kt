package com.echo.xcast.common

/** Public branding only; does not alter system properties or determine codec eligibility. */
fun displayDeviceModel(rawModel: String): String = rawModel.replace("konka", "echo", ignoreCase = true)
