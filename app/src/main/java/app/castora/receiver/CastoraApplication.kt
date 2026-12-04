package app.castora.receiver

import android.app.Application
import app.castora.core.Receiver

class CastoraApplication : Application() {
    // Protocol listeners belong to the application. This build ships with none installed.
    internal val receiver = Receiver()
}
