package dev.streamdroplet.data

import android.content.Context
import androidx.room.AutoMigration
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase

@Database(
    entities = [JobEntity::class, GroupEntity::class, SavedFileEntity::class, SiteSessionEntity::class],
    version = 2,
    autoMigrations = [AutoMigration(from = 1, to = 2)],
    exportSchema = true
)
internal abstract class AppDatabase : RoomDatabase() {
    abstract fun jobs(): JobDao
    abstract fun savedFiles(): SavedFileDao
    abstract fun sessions(): SessionDao

    companion object {
        @Volatile private var instance: AppDatabase? = null

        fun get(context: Context): AppDatabase = instance ?: synchronized(this) {
            instance ?: Room.databaseBuilder(context.applicationContext, AppDatabase::class.java, "streamdroplet.db").build()
                .also { instance = it }
        }
    }
}
