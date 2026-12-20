package com.skyvpn.app.data.local

import androidx.room.Database
import androidx.room.migration.Migration
import androidx.room.RoomDatabase
import androidx.sqlite.db.SupportSQLiteDatabase

@Database(
    entities = [VPNConfigEntity::class, VPNLogEntity::class],
    version = 4,
    exportSchema = false
)
abstract class SkyVPNDatabase : RoomDatabase() {
    abstract fun vpnConfigDao(): VPNConfigDao
    abstract fun vpnLogDao(): VPNLogDao

    companion object {
        val Migration1To2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE vpn_configs ADD COLUMN source TEXT NOT NULL DEFAULT 'MANUAL'")
                db.execSQL("ALTER TABLE vpn_configs ADD COLUMN freeAccountId TEXT NOT NULL DEFAULT ''")
            }
        }

        val Migration2To3 = object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE vpn_configs ADD COLUMN slowdnsNs TEXT NOT NULL DEFAULT ''")
                db.execSQL("ALTER TABLE vpn_configs ADD COLUMN slowdnsKey TEXT NOT NULL DEFAULT ''")
            }
        }

        val Migration3To4 = object : Migration(3, 4) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE vpn_configs ADD COLUMN payload TEXT NOT NULL DEFAULT ''")
            }
        }
    }
}
