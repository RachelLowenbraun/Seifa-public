package com.seifa.location

import android.content.Context
import com.google.android.gms.location.FusedLocationProviderClient
import com.google.android.gms.location.LocationServices
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent

/**
 * FusedLocationProviderClient has no @Inject constructor of its own (it's
 * built via the static LocationServices.getFusedLocationProviderClient
 * factory), so it needs one @Provides method here rather than manual
 * wiring at each call site — [LocationTracker] just asks Hilt for it.
 */
@Module
@InstallIn(SingletonComponent::class)
object LocationModule {

    @Provides
    fun provideFusedLocationProviderClient(
        @ApplicationContext context: Context
    ): FusedLocationProviderClient = LocationServices.getFusedLocationProviderClient(context)
}
