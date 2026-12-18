package com.drivemount.app.data.transfer

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

@Dao
interface TransferDao {

    // ক্রম: চলমান → লাইনে (যেটা আগে হবে সেটা উপরে, কর্মীর বাছাইয়ের ক্রমেই) → pause করা → শেষ হওয়া (নতুনটা আগে)
    @Query(
        "SELECT * FROM transfers ORDER BY " +
            "CASE status WHEN 'RUNNING' THEN 0 WHEN 'PREPARING' THEN 0 WHEN 'QUEUED' THEN 1 WHEN 'PAUSED' THEN 2 ELSE 3 END, " +
            "CASE WHEN status IN ('DONE','FAILED','CANCELLED','SKIPPED') THEN -COALESCE(finishedAt, createdAt) ELSE createdAt END, id ASC"
    )
    fun observeAll(): Flow<List<TransferEntity>>

    @Query("SELECT COUNT(*) FROM transfers WHERE status IN ('QUEUED','PREPARING','RUNNING')")
    fun observeActiveCount(): Flow<Int>

    @Query("SELECT COUNT(*) FROM transfers WHERE status IN ('QUEUED','PREPARING','RUNNING')")
    suspend fun countPending(): Int

    @Query("SELECT * FROM transfers WHERE status = 'QUEUED' ORDER BY createdAt ASC, id ASC LIMIT 1")
    suspend fun nextQueued(): TransferEntity?

    /** একাধিক কর্মী একই কাজ না নিতে: QUEUED থাকলেই PREPARING করে নেয়; ১ = আমি পেয়েছি */
    @Query("UPDATE transfers SET status = 'PREPARING', error = NULL WHERE id = :id AND status = 'QUEUED'")
    suspend fun claim(id: Long): Int

    @Query("SELECT COUNT(*) FROM transfers WHERE profileId = :profileId AND status IN ('QUEUED','PREPARING','RUNNING')")
    suspend fun countActiveForProfile(profileId: Long): Int

    @Query("SELECT * FROM transfers WHERE status IN ('QUEUED','PREPARING','RUNNING')")
    suspend fun getActive(): List<TransferEntity>

    @Query("SELECT * FROM transfers WHERE status = 'PAUSED'")
    suspend fun getPaused(): List<TransferEntity>

    @Query("SELECT * FROM transfers WHERE id = :id")
    suspend fun getById(id: Long): TransferEntity?

    @Insert
    suspend fun insert(task: TransferEntity): Long

    /** হাজার ফাইল একসঙ্গে লাইনে দিতে: একটাই ট্রান্জ্যাকশন (আগে প্রতি ফাইলে আলাদা, তাই ধীর) */
    @Insert
    suspend fun insertAll(tasks: List<TransferEntity>)

    @Query("UPDATE transfers SET status = :status, error = :error, finishedAt = :finishedAt WHERE id = :id")
    suspend fun setStatus(id: Long, status: String, error: String?, finishedAt: Long?)

    @Query(
        "UPDATE transfers SET status = 'DONE', error = NULL, finishedAt = :at, " +
            "bytesDone = CASE WHEN bytesTotal > 0 THEN bytesTotal ELSE bytesDone END WHERE id = :id",
    )
    suspend fun setDone(id: Long, at: Long)

    @Query("UPDATE transfers SET bytesDone = :done, bytesTotal = :total, speed = :speed WHERE id = :id")
    suspend fun updateProgress(id: Long, done: Long, total: Long, speed: Long)

    /** অ্যাপ হঠাৎ বন্ধ হলে আটকে থাকা কাজ আবার লাইনে ফেরানো */
    @Query("UPDATE transfers SET status = 'QUEUED' WHERE status IN ('PREPARING','RUNNING')")
    suspend fun resetRunning()

    @Query("UPDATE transfers SET status = 'QUEUED', error = NULL, finishedAt = NULL, bytesDone = 0, speed = 0 WHERE id = :id")
    suspend fun requeue(id: Long)

    @Query("UPDATE transfers SET dstPath = :dstPath WHERE id = :id")
    suspend fun setDstPath(id: Long, dstPath: String)

    @Query("UPDATE transfers SET bytesTotal = :size, bytesDone = :size WHERE id = :id")
    suspend fun setSize(id: Long, size: Long)

    @Query("DELETE FROM transfers WHERE id = :id")
    suspend fun delete(id: Long)

    /** অপেক্ষমাণ কাজকে লাইনের সবার আগে আনে (কর্মী createdAt-এর ক্রমে বাছাই করে) */
    @Query("UPDATE transfers SET createdAt = (SELECT COALESCE(MIN(createdAt), 0) FROM transfers WHERE status = 'QUEUED') - 1 WHERE id = :id AND status = 'QUEUED'")
    suspend fun moveToTop(id: Long)

    @Query("DELETE FROM transfers WHERE status IN ('DONE','FAILED','CANCELLED','SKIPPED')")
    suspend fun deleteFinished()
}
