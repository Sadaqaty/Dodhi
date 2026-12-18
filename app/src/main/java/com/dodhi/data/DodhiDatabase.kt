package com.dodhi.data

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import com.dodhi.data.dao.DodhiDao
import com.dodhi.data.model.Customer
import com.dodhi.data.model.DeliveryRecord
import com.dodhi.data.model.Payment
import com.dodhi.data.model.MilkSource

import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

@Database(entities = [Customer::class, DeliveryRecord::class, Payment::class, MilkSource::class], version = 6, exportSchema = true)
abstract class DodhiDatabase : RoomDatabase() {
    abstract fun dodhiDao(): DodhiDao

    fun forceCheckpoint() {
        this.openHelper.writableDatabase.query("PRAGMA wal_checkpoint(FULL)").close()
    }

    companion object {
        @Volatile
        private var INSTANCE: DodhiDatabase? = null

        /**
         * v2 -> v3: customers gained locality / morningReq / eveningReq / customRate,
         * delivery_records gained shift / isExtra.
         *
         * Room only validates the schema *after* every migration has run, so these
         * intermediate steps only have to be valid SQLite; the final result must match
         * the current entity definitions exactly.
         */
        val MIGRATION_2_3 = object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE `customers` ADD COLUMN `locality` TEXT NOT NULL DEFAULT ''")
                db.execSQL("ALTER TABLE `customers` ADD COLUMN `morningReq` REAL NOT NULL DEFAULT 0.0")
                db.execSQL("ALTER TABLE `customers` ADD COLUMN `eveningReq` REAL NOT NULL DEFAULT 0.0")
                db.execSQL("ALTER TABLE `customers` ADD COLUMN `customRate` REAL")
                db.execSQL("ALTER TABLE `delivery_records` ADD COLUMN `shift` TEXT NOT NULL DEFAULT 'Morning'")
                db.execSQL("ALTER TABLE `delivery_records` ADD COLUMN `isExtra` INTEGER NOT NULL DEFAULT 0")
            }
        }

        /** v3 -> v4: customers gained isProvider (provider vs consumer). */
        val MIGRATION_3_4 = object : Migration(3, 4) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE `customers` ADD COLUMN `isProvider` INTEGER NOT NULL DEFAULT 0")
            }
        }

        /**
         * v4 -> v5: morningReq / eveningReq (customers) and shift (delivery_records) were
         * removed from the entities. SQLite on API 24 has no DROP COLUMN, so both tables are
         * rebuilt with the exact shape Room expects.
         */
        val MIGRATION_4_5 = object : Migration(4, 5) {
            override fun migrate(db: SupportSQLiteDatabase) {
                // --- customers without morningReq / eveningReq -----------------------
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `customers_new` (" +
                        "`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                        "`name` TEXT NOT NULL, `phone` TEXT NOT NULL, `address` TEXT NOT NULL, " +
                        "`defaultQuantity` REAL NOT NULL, `rate` REAL NOT NULL, `unit` TEXT NOT NULL, " +
                        "`locality` TEXT NOT NULL, `customRate` REAL, `peshgi` REAL NOT NULL, " +
                        "`udhaar` REAL NOT NULL, `isProvider` INTEGER NOT NULL)"
                )
                db.execSQL(
                    "INSERT INTO `customers_new` (`id`,`name`,`phone`,`address`,`defaultQuantity`,`rate`," +
                        "`unit`,`locality`,`customRate`,`peshgi`,`udhaar`,`isProvider`) " +
                        "SELECT `id`,`name`,`phone`,`address`,`defaultQuantity`,`rate`,`unit`,`locality`," +
                        "`customRate`,`peshgi`,`udhaar`,`isProvider` FROM `customers`"
                )
                db.execSQL("DROP TABLE `customers`")
                db.execSQL("ALTER TABLE `customers_new` RENAME TO `customers`")

                // --- delivery_records without shift ---------------------------------
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `delivery_records_new` (" +
                        "`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                        "`customerId` INTEGER NOT NULL, `date` INTEGER NOT NULL, " +
                        "`quantity` REAL NOT NULL, `type` TEXT NOT NULL, " +
                        "`isExtra` INTEGER NOT NULL, `amount` REAL NOT NULL)"
                )
                db.execSQL(
                    "INSERT INTO `delivery_records_new` (`id`,`customerId`,`date`,`quantity`,`type`,`isExtra`,`amount`) " +
                        "SELECT `id`,`customerId`,`date`,`quantity`,`type`,`isExtra`,`amount` FROM `delivery_records`"
                )
                db.execSQL("DROP TABLE `delivery_records`")
                db.execSQL("ALTER TABLE `delivery_records_new` RENAME TO `delivery_records`")
            }
        }

        /** v5 -> v6: delivery_records gained rate, back-filled from amount / quantity. */
        val MIGRATION_5_6 = object : Migration(5, 6) {
            override fun migrate(db: SupportSQLiteDatabase) {
                // Add the new 'rate' column with a default of 0.0
                db.execSQL("ALTER TABLE delivery_records ADD COLUMN rate REAL NOT NULL DEFAULT 0.0")
                // Backfill the rate for existing records where quantity > 0
                db.execSQL("UPDATE delivery_records SET rate = amount / quantity WHERE quantity > 0")
            }
        }

        private val ALL_MIGRATIONS = arrayOf(
            MIGRATION_2_3, MIGRATION_3_4, MIGRATION_4_5, MIGRATION_5_6
        )

        fun getDatabase(context: Context): DodhiDatabase {
            // Double-checked locking: without the second null check inside the lock two
            // threads (e.g. ReminderWorker vs the ViewModel on a cold start) could build
            // two independent RoomDatabase instances over the same file.
            return INSTANCE ?: synchronized(this) {
                INSTANCE ?: Room.databaseBuilder(
                    context.applicationContext,
                    DodhiDatabase::class.java,
                    "dodhi_database"
                )
                    .addMigrations(*ALL_MIGRATIONS)
                    // Data loss is only acceptable when the user deliberately downgrades the
                    // app; upgrading MUST go through the migrations above.
                    .fallbackToDestructiveMigrationOnDowngrade()
                    .build()
                    .also { INSTANCE = it }
            }
        }
    }
}
