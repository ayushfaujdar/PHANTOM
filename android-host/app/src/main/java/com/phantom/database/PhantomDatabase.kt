package com.phantom.database

import androidx.room.Database
import androidx.room.RoomDatabase

/**
 * PHANTOM's local Room database (SQLite, on the phone only).
 *
 * Phase 1 entities: [DeviceEntity], [SessionEntity], [AuditLogEntity].
 * Phase 2 extends [SessionEntity] with client-session columns (version 2).
 * Phase 3 adds [FileRootEntity] for File Manager granted folders
 * (version 3). Phase 4 adds [MediaEmbeddingEntity] for the Smart Search
 * embedding index (version 4). Phase 5 adds [SecurityCredentialsEntity]
 * and [BackupCodeEntity] for password + TOTP remote login, plus
 * `createdFromIp`/`createdVia` on [SessionEntity] (version 5). Later
 * phases add contacts/notifications/WhatsApp/call/SMS metadata tables,
 * each behind a migration in [Migrations].
 *
 * Schema exports are off for Phase 1 (`exportSchema = false`); turn them
 * on with a checked-in schema directory once the schema stabilises and
 * migration tests are added.
 */
@Database(
    entities = [
        DeviceEntity::class,
        SessionEntity::class,
        AuditLogEntity::class,
        FileRootEntity::class,
        MediaEmbeddingEntity::class,
        SecurityCredentialsEntity::class,
        BackupCodeEntity::class,
    ],
    version = 5,
    exportSchema = false,
)
abstract class PhantomDatabase : RoomDatabase() {
    companion object {
        const val NAME = "phantom.db"
    }

    abstract fun deviceDao(): DeviceDao
    abstract fun sessionDao(): SessionDao
    abstract fun auditLogDao(): AuditLogDao
    abstract fun fileRootDao(): FileRootDao
    abstract fun mediaEmbeddingDao(): MediaEmbeddingDao
    abstract fun securityCredentialsDao(): SecurityCredentialsDao
    abstract fun backupCodeDao(): BackupCodeDao
}
