package com.echo.xcast.sender.input

import android.content.Context
import android.content.pm.PackageManager

/** No UI permission request, shell helper or accessibility fallback. */
internal object SystemInputAccess {
    fun available(context: Context): Boolean = create(context)?.let { it.close(); true } ?: false
    fun create(context: Context): InputInjector? = systemInputOrNull(
        context.checkSelfPermission("android.permission.INJECT_EVENTS") == PackageManager.PERMISSION_GRANTED
    ) { PrivilegedInputInjector(context.getSystemService(Context.INPUT_SERVICE)) }
}

internal fun <T> systemInputOrNull(granted: Boolean, factory: () -> T): T? {
    if (!granted) return null
    return try { factory() } catch (_: ReflectiveOperationException) { null }
    catch (_: SecurityException) { null } catch (_: IllegalStateException) { null }
}
