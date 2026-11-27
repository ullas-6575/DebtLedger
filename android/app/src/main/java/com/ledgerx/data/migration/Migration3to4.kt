package com.ledgerx.data.migration

import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

object Migration3to4 : Migration(3, 4) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE monthly_summaries ADD COLUMN transferInMinor INTEGER NOT NULL DEFAULT 0")
        db.execSQL("ALTER TABLE monthly_summaries ADD COLUMN transferOutMinor INTEGER NOT NULL DEFAULT 0")
        db.execSQL("CREATE TABLE record_trash (userId TEXT NOT NULL, entityType TEXT NOT NULL, entityId TEXT NOT NULL, payload TEXT NOT NULL, trashedAt INTEGER NOT NULL, deleteAfter INTEGER NOT NULL, PRIMARY KEY(userId, entityType, entityId))")
    }
}
