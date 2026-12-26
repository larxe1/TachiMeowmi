package app.tachimeowmi.sync

import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.BindingContainer
import dev.zacsweers.metro.ContributesTo
import dev.zacsweers.metro.Provides
import dev.zacsweers.metro.SingleIn

@ContributesTo(AppScope::class)
@BindingContainer
object MeowmiSyncBindings {

    @Provides
    @SingleIn(AppScope::class)
    fun providesMeowmiDriveClient(): MeowmiDriveClient {
        return MeowmiDriveClient()
    }
}
