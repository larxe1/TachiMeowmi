package app.tachimeowmi.data

import android.content.Context
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.BindingContainer
import dev.zacsweers.metro.ContributesTo
import dev.zacsweers.metro.Provides
import dev.zacsweers.metro.SingleIn

@ContributesTo(AppScope::class)
@BindingContainer
object MeowmiBindings {

    @Provides
    @SingleIn(AppScope::class)
    fun providesMeowmiMetaDatabase(context: Context): MeowmiMetaDatabase {
        return MeowmiMetaDatabase(context)
    }
}
