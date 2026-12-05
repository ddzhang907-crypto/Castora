package com.echo.xcast.sender.discovery

import com.echo.xcast.sender.api.SenderDevice

internal data class DiscoveredDevices(
    val devices: List<SenderDevice>,
    val selected: SenderDevice?,
    val connectedId: String?,
)

/** Merge live discovery snapshots without implicitly connecting to a newly discovered receiver. */
internal fun mergeDiscoveredDevices(media: List<SenderDevice>, mirrors: List<ReceiverDevice>,
    selected: SenderDevice?, connectedId: String?, keepSelected: Boolean): DiscoveredDevices {
    val merged = media.associateBy { it.id }.toMutableMap()
    mirrors.forEach { mirror ->
        val id = mirror.id.removePrefix("uuid:").lowercase()
        merged[id] = merged[id]?.copy(name = mirror.name, address = mirror.address, mirrorPort = mirror.port)
            ?: SenderDevice(id, mirror.name, mirror.address, mirrorPort = mirror.port)
    }
    if (keepSelected && selected != null) {
        val discovered = merged[selected.id]
        if (discovered == null) merged[selected.id] = selected
        else if (discovered.address == selected.address && discovered.mirrorPort == null) {
            // A restarted browser can briefly leave only DLNA data for the same receiver.
            // Missing mirror discovery is not a new endpoint for an established selection.
            merged[selected.id] = discovered.copy(mirrorPort = selected.mirrorPort)
        }
    }
    val current = selected?.let { merged[it.id] }
    val sameEndpoint = current?.id == selected?.id && current?.address == selected?.address && current?.mirrorPort == selected?.mirrorPort
    return DiscoveredDevices(merged.values.sortedWith(compareBy({ it.name }, { it.id })), current,
        connectedId.takeIf { it == current?.id && sameEndpoint })
}
