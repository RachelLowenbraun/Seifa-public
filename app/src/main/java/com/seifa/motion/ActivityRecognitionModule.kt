package com.seifa.motion

import android.content.Context
import com.google.android.gms.location.ActivityRecognition
import com.google.android.gms.location.ActivityRecognitionClient
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent

/**
 * Same reasoning as [com.seifa.location.LocationModule]: ActivityRecognitionClient
 * has no @Inject constructor of its own, only a static factory
 * (ActivityRecognition.getClient), so it needs one @Provides method here.
 */
@Module
@InstallIn(SingletonComponent::class)
object ActivityRecognitionModule {

    @Provides
    fun provideActivityRecognitionClient(
        @ApplicationContext context: Context
    ): ActivityRecognitionClient = ActivityRecognition.getClient(context)
}
