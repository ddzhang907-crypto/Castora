package com.echo.xcast.api

import kotlinx.coroutines.flow.StateFlow
import java.security.SecureRandom

/** Only exposed to a host displaying the current TV prompt. Never include its digits in diagnostics. */
class AirPlayPairingPin(val digits: String) {
    init { require(isValid(digits)) { "Expected four ASCII digits" } }
    override fun toString() = "AirPlayPairingPin"

    companion object {
        private val random = SecureRandom()
        fun generate() = AirPlayPairingPin(random.nextInt(10_000).toString().padStart(4, '0'))
        fun isValid(pin: String) = pin.length == 4 && pin.all { it in '0'..'9' }
    }
}

/** Optional receiver UI capability. Pairing precedes creation of a cast session. */
interface AirPlayPairingControl {
    val fixedAirPlayPinEnabled: StateFlow<Boolean>
    val pendingAirPlayPin: StateFlow<AirPlayPairingPin?>
    suspend fun setAirPlayPin(pin: String?): Boolean
}
