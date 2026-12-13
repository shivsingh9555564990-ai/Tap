package com.example.data

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase

@Database(
    entities = [
        ChatSessionEntity::class,
        ChatMessageEntity::class,
        AgentStepLogEntity::class,
        AgentCheckpointEntity::class,
        NormalMemoryEntity::class,
        LectureNoteEntity::class
    ],
    version = 5,
    exportSchema = false
)
abstract class TapMindDatabase : RoomDatabase() {
    abstract fun chatDao(): ChatDao

    companion object {
        @Volatile
        private var INSTANCE: TapMindDatabase? = null

        fun getInstance(context: Context): TapMindDatabase {
            return INSTANCE ?: synchronized(this) {
                val instance = Room.databaseBuilder(
                    context.applicationContext,
                    TapMindDatabase::class.java,
                    "tapmind_local.db"
                )
                    .fallbackToDestructiveMigration(dropAllTables = true)
                    .build()
                INSTANCE = instance
                instance
            }
        }
    }
}
