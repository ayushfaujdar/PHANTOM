package com.phantom.database

import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

/**
 * Database migration strategy.
 *
 * Rules (see docs/architecture.md):
 * 1. Every schema change ships a [Migration] and bumps [PhantomDatabase]
 *    `version` by exactly one. No `fallbackToDestructiveMigration()` —
 *    the audit log is append-only by design and must survive upgrades.
 * 2. Migrations are additive where possible (new tables/columns) so old
 *    data is preserved; destructive changes need a data-preserving plan
 *    in the migration's KDoc.
 * 3. Each migration is covered by a Room migration test before release
 *    (test phase, after the schema stabilises).
 */
object Migrations {
    /**
     * 1 → 2 (Phase 2): extend `sessions` with client-session columns.
     * All new columns are nullable except `kind`, which defaults to
     * 'server_run' so every Phase 1 row keeps its meaning. No data is
     * lost; the index speeds up token-hash lookups on every API call.
     */
    val MIGRATION_1_2 = object : Migration(1, 2) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL(
                "ALTER TABLE sessions ADD COLUMN kind TEXT NOT NULL DEFAULT 'server_run'",
            )
            db.execSQL("ALTER TABLE sessions ADD COLUMN tokenHash TEXT")
            db.execSQL("ALTER TABLE sessions ADD COLUMN clientLabel TEXT")
            db.execSQL("ALTER TABLE sessions ADD COLUMN expiresAt INTEGER")
            db.execSQL("ALTER TABLE sessions ADD COLUMN lastSeenAt INTEGER")
            db.execSQL("ALTER TABLE sessions ADD COLUMN revokedAt INTEGER")
            db.execSQL(
                "CREATE INDEX IF NOT EXISTS index_sessions_tokenHash " +
                    "ON sessions(tokenHash)",
            )
        }
    }

    /**
     * 2 → 3 (Phase 3): add the `file_roots` table for File Manager
     * granted folders. Brand-new table, so no existing data is touched.
     * The SQL must match the Room-generated schema for [FileRootEntity]
     * exactly (column order, NOT NULL, unique index), or Room's schema
     * validation rejects the migrated database on open.
     */
    val MIGRATION_2_3 = object : Migration(2, 3) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL(
                "CREATE TABLE IF NOT EXISTS `file_roots` (" +
                    "`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                    "`uri` TEXT NOT NULL, " +
                    "`displayName` TEXT NOT NULL, " +
                    "`grantedAt` INTEGER NOT NULL)",
            )
            db.execSQL(
                "CREATE UNIQUE INDEX IF NOT EXISTS `index_file_roots_uri` " +
                    "ON `file_roots` (`uri`)",
            )
        }
    }

    /**
     * 3 → 4 (Phase 4): add the `media_embeddings` table for Smart Search.
     * Brand-new table, so no existing data is touched. The SQL must match
     * the Room-generated schema for [MediaEmbeddingEntity] exactly
     * (column order, types, NOT NULL, primary key), or Room's schema
     * validation rejects the migrated database on open.
     */
    val MIGRATION_3_4 = object : Migration(3, 4) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL(
                "CREATE TABLE IF NOT EXISTS `media_embeddings` (" +
                    "`mediaId` INTEGER NOT NULL, " +
                    "`embedding` BLOB NOT NULL, " +
                    "`modelVersion` TEXT NOT NULL, " +
                    "`indexedAt` INTEGER NOT NULL, " +
                    "`dateMs` INTEGER NOT NULL, " +
                    "`type` TEXT NOT NULL, " +
                    "PRIMARY KEY(`mediaId`))",
            )
        }
    }

    /**
     * 4 → 5 (Phase 5): add the `security_credentials` and `backup_codes`
     * tables for password + TOTP remote login, and add `createdFromIp`
     * and `createdVia` to `sessions`. The new tables are brand-new, so
     * no existing data is touched; the session columns are nullable, so
     * every existing session row keeps its meaning (pre-Phase 5 rows
     * read as pairing sessions with an unknown origin). The SQL must
     * match the Room-generated schema for [SecurityCredentialsEntity]
     * and [BackupCodeEntity] exactly (column order, types, NOT NULL,
     * primary keys), or Room's schema validation rejects the migrated
     * database on open.
     */
    val MIGRATION_4_5 = object : Migration(4, 5) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL(
                "CREATE TABLE IF NOT EXISTS `security_credentials` (" +
                    "`id` INTEGER NOT NULL, " +
                    "`passwordHash` TEXT, " +
                    "`passwordChangedAt` INTEGER, " +
                    "`totpSecretCiphertext` TEXT, " +
                    "`totpEnabled` INTEGER NOT NULL, " +
                    "`totpEnabledAt` INTEGER, " +
                    "`lastLoginAt` INTEGER, " +
                    "`lastLoginIp` TEXT, " +
                    "PRIMARY KEY(`id`))",
            )
            db.execSQL(
                "CREATE TABLE IF NOT EXISTS `backup_codes` (" +
                    "`codeHash` TEXT NOT NULL, " +
                    "`createdAt` INTEGER NOT NULL, " +
                    "`usedAt` INTEGER, " +
                    "PRIMARY KEY(`codeHash`))",
            )
            db.execSQL("ALTER TABLE sessions ADD COLUMN createdFromIp TEXT")
            db.execSQL("ALTER TABLE sessions ADD COLUMN createdVia TEXT")
        }
    }

    /** All migrations, in version order. */
    val ALL: Array<Migration> = arrayOf(MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4, MIGRATION_4_5)
}
