package com.tera.app.di

import android.content.Context
import androidx.room.Room
import androidx.room.RoomDatabase
import com.tera.app.data.ContactDao
import com.tera.app.data.MessageDao
import com.tera.app.data.OutboxDao
import com.tera.app.data.TeraDatabase
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
object AppModule {

    @Provides
    @Singleton
    fun provideDatabase(@ApplicationContext ctx: Context): TeraDatabase =
        Room.databaseBuilder(ctx, TeraDatabase::class.java, "tera.db")
            .setJournalMode(RoomDatabase.JournalMode.WRITE_AHEAD_LOGGING)
            .addMigrations(TeraDatabase.MIGRATION_2_3)
            .fallbackToDestructiveMigration(dropAllTables = true)
            .build()

    @Provides fun provideContactDao(db: TeraDatabase): ContactDao = db.contactDao()
    @Provides fun provideMessageDao(db: TeraDatabase): MessageDao = db.messageDao()
    @Provides fun provideOutboxDao(db: TeraDatabase): OutboxDao = db.outboxDao()
}
