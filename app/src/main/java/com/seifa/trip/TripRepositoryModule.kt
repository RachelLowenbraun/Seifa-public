package com.seifa.trip

import android.content.Context
import dagger.Binds
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
abstract class TripRepositoryModule {

    @Binds
    abstract fun bindTripRepository(impl: RoomTripRepository): TripRepository

    companion object {
        // RoomTripRepository (bound above) needs a TripDao, and nothing in
        // the graph was providing SeifaDatabase/TripDao at all — the switch
        // from InMemoryTripRepository to RoomTripRepository added the
        // @Binds target but not what it actually depends on.
        @Provides
        @Singleton
        fun provideSeifaDatabase(@ApplicationContext context: Context): SeifaDatabase =
            SeifaDatabase.getInstance(context)

        @Provides
        fun provideTripDao(database: SeifaDatabase): TripDao = database.tripDao()

        @Provides
        fun provideSafetyDao(database: SeifaDatabase): com.seifa.safety.data.SafetyDao = database.safetyDao()
    }
}
