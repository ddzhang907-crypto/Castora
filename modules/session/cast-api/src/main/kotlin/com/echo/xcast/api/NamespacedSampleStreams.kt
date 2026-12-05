package com.echo.xcast.api

/** Explicit composition; both operations route to exactly the same resource owner. */
class NamespacedSampleStreams(private val owners: Map<String, SampleStreamResolver>) : SampleStreamResolver {
    private fun owner(resource: MediaResourceId): SampleStreamResolver =
        requireNotNull(owners[resource.value.substringBefore(':', "")]) { "Unknown sample resource namespace" }
    override fun open(resource: MediaResourceId, trackId: Long) = owner(resource).open(resource, trackId)
    override fun tracks(resource: MediaResourceId) = owner(resource).tracks(resource)
}
