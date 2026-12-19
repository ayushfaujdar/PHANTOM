package com.phantom.database

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Update

@Dao
interface DeviceDao {
    @Query("SELECT * FROM devices WHERE id = 1")
    suspend fun getDevice(): DeviceEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(device: DeviceEntity)

    @Update
    suspend fun update(device: DeviceEntity)
}

@Dao
interface SessionDao {
    @Insert
    suspend fun insert(session: SessionEntity): Long

    @Query("UPDATE sessions SET endedAt = :endedAt WHERE id = :id")
    suspend fun endSession(id: Long, endedAt: Long)

    @Query("SELECT * FROM sessions ORDER BY startedAt DESC LIMIT 1")
    suspend fun getLatest(): SessionEntity?

    @Query("SELECT * FROM sessions ORDER BY startedAt DESC LIMIT :limit")
    suspend fun getRecent(limit: Int): List<SessionEntity>

    // --- Client sessions (Phase 2 auth). Every query filters on
    // kind = 'client' so server-run rows are never touched. ---

    @Query("SELECT * FROM sessions WHERE kind = 'client' AND tokenHash = :tokenHash LIMIT 1")
    suspend fun findClientByTokenHash(tokenHash: String): SessionEntity?

    @Query("SELECT * FROM sessions WHERE kind = 'client' ORDER BY startedAt DESC")
    suspend fun listClientSessions(): List<SessionEntity>

    @Query("UPDATE sessions SET revokedAt = :at WHERE id = :id AND kind = 'client'")
    suspend fun revokeClientSession(id: Long, at: Long)

    @Query("UPDATE sessions SET revokedAt = :at WHERE kind = 'client' AND revokedAt IS NULL")
    suspend fun revokeAllClientSessions(at: Long): Int

    @Query("UPDATE sessions SET lastSeenAt = :at WHERE id = :id AND kind = 'client'")
    suspend fun touchClientSession(id: Long, at: Long)
}

@Dao
interface AuditLogDao {
    @Insert
    suspend fun insert(entry: AuditLogEntity): Long

    @Query("SELECT * FROM audit_logs ORDER BY timestamp DESC LIMIT :limit")
    suspend fun getRecent(limit: Int): List<AuditLogEntity>

    @Query("DELETE FROM audit_logs")
    suspend fun clearAll()
}

@Dao
interface FileRootDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(root: FileRootEntity): Long

    @Query("SELECT * FROM file_roots ORDER BY grantedAt ASC")
    suspend fun getAll(): List<FileRootEntity>

    @Query("SELECT * FROM file_roots WHERE id = :id LIMIT 1")
    suspend fun getById(id: Long): FileRootEntity?

    @Query("SELECT * FROM file_roots WHERE uri = :uri LIMIT 1")
    suspend fun getByUri(uri: String): FileRootEntity?

    @Query("DELETE FROM file_roots WHERE id = :id")
    suspend fun deleteById(id: Long)
}

/** DAO for the Smart Search embedding index (Phase 4). */
@Dao
interface MediaEmbeddingDao {

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(embedding: MediaEmbeddingEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAll(embeddings: List<MediaEmbeddingEntity>)

    @Query("SELECT * FROM media_embeddings WHERE mediaId = :mediaId LIMIT 1")
    suspend fun getByMediaId(mediaId: Long): MediaEmbeddingEntity?

    @Query("SELECT * FROM media_embeddings")
    suspend fun getAll(): List<MediaEmbeddingEntity>

    @Query("SELECT mediaId FROM media_embeddings")
    suspend fun getAllMediaIds(): List<Long>

    @Query("SELECT COUNT(*) FROM media_embeddings")
    suspend fun count(): Int

    @Query("DELETE FROM media_embeddings WHERE mediaId = :mediaId")
    suspend fun deleteByMediaId(mediaId: Long)

    @Query("DELETE FROM media_embeddings WHERE mediaId IN (:mediaIds)")
    suspend fun deleteByMediaIds(mediaIds: List<Long>)

    @Query("DELETE FROM media_embeddings WHERE modelVersion != :modelVersion")
    suspend fun deleteStaleModels(modelVersion: String)

    @Query("DELETE FROM media_embeddings")
    suspend fun deleteAll()
}

/** DAO for the remote-login credentials row (Phase 5, single row id = 1). */
@Dao
interface SecurityCredentialsDao {

    @Query("SELECT * FROM security_credentials WHERE id = 1")
    suspend fun get(): SecurityCredentialsEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(credentials: SecurityCredentialsEntity)
}

/** DAO for single-use backup codes (Phase 5). */
@Dao
interface BackupCodeDao {

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertAll(codes: List<BackupCodeEntity>)

    /**
     * Spends one backup code: sets usedAt only when the code exists and
     * is still unused. Returns 1 when the code was spent, 0 otherwise
     * (unknown code, or already used) — the atomic check-and-set is
     * what makes a code single-use even under concurrent logins.
     */
    @Query(
        "UPDATE backup_codes SET usedAt = :at " +
            "WHERE codeHash = :codeHash AND usedAt IS NULL",
    )
    suspend fun consume(codeHash: String, at: Long): Int

    @Query("SELECT COUNT(*) FROM backup_codes WHERE usedAt IS NULL")
    suspend fun countUnused(): Int

    @Query("DELETE FROM backup_codes")
    suspend fun clearAll()
}
