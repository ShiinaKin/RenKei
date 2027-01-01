package io.sakurasou.renkei.module

import android.content.Context
import androidx.room3.Database
import androidx.room3.Room
import androidx.room3.RoomDatabase
import androidx.room3.migration.Migration
import androidx.sqlite.SQLiteConnection
import androidx.sqlite.execSQL
import androidx.sqlite.driver.AndroidSQLiteDriver
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import io.sakurasou.renkei.module.dao.IncomingCallEventDAO
import io.sakurasou.renkei.module.dao.SMSEventDAO
import io.sakurasou.renkei.module.entity.IncomingCallEvent
import io.sakurasou.renkei.module.entity.SMSEvent
import javax.inject.Singleton

/**
 * @author Shiina Kin
 * 2026/8/18 22:59
 */

@Database(entities = [SMSEvent::class, IncomingCallEvent::class], version = 2)
abstract class AppDatabase : RoomDatabase() {
    abstract fun smsEventDAO(): SMSEventDAO
    abstract fun incomingCallEventDAO(): IncomingCallEventDAO
}

@Module
@InstallIn(SingletonComponent::class)
object DatabaseModule {
    @Provides
    @Singleton
    fun provideAppDatabase(
        @ApplicationContext context: Context,
    ): AppDatabase =
        Room.databaseBuilder<AppDatabase>(context, DATABASE_NAME)
            .addMigrations(EVENT_RETRY_MIGRATION)
            .setDriver(AndroidSQLiteDriver())
            .build()

    @Provides
    fun provideSmsEventDao(database: AppDatabase): SMSEventDAO = database.smsEventDAO()

    @Provides
    fun provideIncomingCallEventDao(database: AppDatabase): IncomingCallEventDAO =
        database.incomingCallEventDAO()

    private const val DATABASE_NAME = "renkei-db"
}

internal val EVENT_RETRY_MIGRATION = object : Migration(1, 2) {
    override suspend fun migrate(connection: SQLiteConnection) {
        for (table in listOf("sms_event", "incoming_call_event")) {
            connection.execSQL("ALTER TABLE $table ADD COLUMN event_id TEXT NOT NULL DEFAULT ''")
            connection.execSQL("UPDATE $table SET event_id = lower(hex(randomblob(16)))")
            connection.execSQL("ALTER TABLE $table ADD COLUMN retry_count INTEGER NOT NULL DEFAULT 0")
            connection.execSQL("ALTER TABLE $table ADD COLUMN next_retry_at INTEGER NOT NULL DEFAULT 0")
            connection.execSQL("ALTER TABLE $table ADD COLUMN last_error TEXT")
        }
    }
}
