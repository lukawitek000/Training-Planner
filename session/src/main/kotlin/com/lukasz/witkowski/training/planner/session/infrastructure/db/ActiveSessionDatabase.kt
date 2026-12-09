package com.lukasz.witkowski.training.planner.session.infrastructure.db

import android.content.Context
import androidx.room3.Database
import androidx.room3.Room
import androidx.room3.RoomDatabase

@Database(
    entities = [ActiveSessionEntity::class],
    version = 1,
    exportSchema = false
)
internal abstract class ActiveSessionDatabase : RoomDatabase() {
    abstract fun activeSessionDao(): ActiveSessionDao

    companion object {
        @Volatile
        private var instance: ActiveSessionDatabase? = null

        fun getInstance(context: Context): ActiveSessionDatabase = synchronized(this) {
            if (instance == null) {
                instance =
                    Room
                        .databaseBuilder(
                            context.applicationContext,
                            ActiveSessionDatabase::class.java,
                            "active_session.db"
                        ).fallbackToDestructiveMigration(dropAllTables = true)
                        .build()
            }
            instance!!
        }
    }
}
