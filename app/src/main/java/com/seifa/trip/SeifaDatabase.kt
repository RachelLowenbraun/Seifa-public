package com.seifa.trip

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.TypeConverter
import androidx.room.TypeConverters
import com.seifa.safety.data.JourneyEventEntity
import com.seifa.safety.data.SafetyContactEntity
import com.seifa.safety.data.SafetyDao
import com.seifa.safety.data.SafetySessionEntity

/**
 * Seifa Room Database
 * Singleton pattern ensures single database instance across the app
 * Handles Trip persistence with escalation and location tracking
 */
// Version 2 adds the end-of-drive safety tables (sessions, pilot event log,
// Safety Circle contacts). Still on fallbackToDestructiveMigration below:
// upgrading a development install wipes its local trips. A real Migration
// is needed before pilot phones hold data anyone wants to keep.
@Database(
    entities = [Trip::class, SafetySessionEntity::class, JourneyEventEntity::class, SafetyContactEntity::class],
    version = 2,
    exportSchema = false
)
@TypeConverters(TripStatusConverter::class)
abstract class SeifaDatabase : RoomDatabase() {

    abstract fun tripDao(): TripDao

    abstract fun safetyDao(): SafetyDao

    companion object {
        @Volatile
        private var INSTANCE: SeifaDatabase? = null

        fun getInstance(context: Context): SeifaDatabase {
            return INSTANCE ?: synchronized(this) {
                val instance = Room.databaseBuilder(
                    context.applicationContext,
                    SeifaDatabase::class.java,
                    "seifa_database"
                )
                    .fallbackToDestructiveMigration() // Phase 1 — dev only; production uses migrations
                    .build()
                INSTANCE = instance
                instance
            }
        }

        fun getTestInstance(context: Context): SeifaDatabase {
            return Room.inMemoryDatabaseBuilder(
                context.applicationContext,
                SeifaDatabase::class.java
            )
                .allowMainThreadQueries() // Tests only
                .build()
        }
    }
}

/**
 * Type converter for TripStatus enum
 * Stores enum as String in SQLite for readability
 */
class TripStatusConverter {

    @TypeConverter
    fun fromTripStatus(status: TripStatus?): String? {
        return status?.name
    }

    @TypeConverter
    fun toTripStatus(value: String?): TripStatus? {
        return value?.let { TripStatus.valueOf(it) }
    }
}
