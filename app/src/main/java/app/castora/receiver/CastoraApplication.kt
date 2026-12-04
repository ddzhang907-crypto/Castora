package app.castora.receiver

import android.app.Application
class CastoraApplication : Application() {
    internal val receiving by lazy { Receiving(this) }
}
