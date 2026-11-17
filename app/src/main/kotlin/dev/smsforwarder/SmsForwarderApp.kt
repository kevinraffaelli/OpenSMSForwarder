package dev.smsforwarder

import android.app.Application
import dev.smsforwarder.di.AppContainer
import dev.smsforwarder.di.AppContainerImpl

class SmsForwarderApp : Application() {

    val container: AppContainer by lazy { AppContainerImpl(this) }
}
