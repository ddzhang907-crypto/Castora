package app.castora.receiver

import androidx.lifecycle.SavedStateHandle
import app.castora.core.*
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test

class HomeViewModelTest {
    private val device = DeviceIdentity.from("Acme", "TV", "Meeting room")
    private val receiver = Receiver()
    private val link = MutableStateFlow(NetworkLink.Wifi)

    @Test fun openingGuideAndReturningCannotEnableReception() {
        val home = HomeViewModel(device, receiver.state, link, SavedStateHandle())
        assertEquals(HomePage.Home, home.page.value)
        home.open(HomePage.Guide)
        assertEquals(HomePage.Guide, home.page.value)
        home.open(HomePage.Home)
        assertEquals(HomePage.Home, home.page.value)
        assertEquals(Reception.Unavailable, home.receiver.value.reception)
    }

    @Test fun restoredSettingsKeepCurrentHardware() {
        val saved = SavedStateHandle()
        HomeViewModel(device, receiver.state, link, saved).open(HomePage.Settings)
        val restored = HomeViewModel(DeviceIdentity.from(null, "Tablet"), receiver.state, link,
            SavedStateHandle(saved.keys().associateWith { saved.get<Any?>(it) }))
        assertEquals(HomePage.Settings, restored.page.value)
        assertEquals("Tablet", restored.device.value.deviceName)
    }

    @Test fun returningFromSystemSettingsRefreshesTheDeviceNameAndPreservesNavigation() {
        val home = HomeViewModel(device, receiver.state, link, SavedStateHandle())
        home.open(HomePage.Settings)
        home.updateDevice(DeviceIdentity.from("Acme", "TV", "Upstairs"))
        assertEquals("Upstairs", home.device.value.deviceName)
        assertEquals("Acme TV", home.device.value.deviceModel)
        assertEquals(Reception.Unavailable, home.receiver.value.reception)
        assertEquals(HomePage.Settings, home.page.value)
    }

    @Test fun t001DeviceInformationRestoresToSettingsOnlyOnce() {
        val saved = SavedStateHandle(mapOf("showingDeviceInfo" to true))
        val home = HomeViewModel(device, receiver.state, link, saved)
        assertEquals(HomePage.Settings, home.page.value)
        home.open(HomePage.Home)
        assertEquals(HomePage.Home, HomeViewModel(device, receiver.state, link, saved).page.value)
    }

    @Test fun recreatedPageObservesTheSameLiveReceiver() = runBlocking {
        val listening = CompletableDeferred<ReceiverInput>()
        val adapter = object : ProtocolAdapter {
            override val protocol = CastProtocol.Dlna
            override suspend fun listen(input: ReceiverInput) {
                input.ready()
                listening.complete(input)
                awaitCancellation()
            }
        }
        val core = Receiver(listOf(adapter))
        try {
            val home = HomeViewModel(device, core.state, link, SavedStateHandle())
            assertEquals(Reception.Inactive, home.receiver.value.reception)
            core.start()
            val input = listening.await()
            assertEquals(Reception.Ready, home.receiver.value.reception)
            val active = CompletableDeferred<Unit>()
            val transport = object : ProtocolSession {
                override suspend fun run(events: SessionEvents) {
                    events.report(1, SessionEvent.Connected)
                    active.complete(Unit)
                    awaitCancellation()
                }
                override suspend fun control(command: SessionCommand, positionMs: Long?) = false
                override suspend fun close() = Unit
            }
            val session = input.admit(SessionOffer("test-attempt", ContentKind.Image, false), transport) as Admission.Accepted
            active.await()
            home.open(HomePage.Guide)
            val recreated = HomeViewModel(device, core.state, link, SavedStateHandle())
            assertEquals(Reception.Active, recreated.receiver.value.reception)
            assertEquals(session.id, recreated.receiver.value.sessions.single().id)
            core.stop()
            assertEquals(EndReason.ReceiverStopped, session.awaitEnd().reason)
            assertEquals(Reception.Inactive, home.receiver.value.reception)
            assertEquals(Reception.Inactive, recreated.receiver.value.reception)
        } finally {
            core.stop()
        }
    }
}
