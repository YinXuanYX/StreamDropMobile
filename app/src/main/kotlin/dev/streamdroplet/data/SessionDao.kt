package dev.streamdroplet.data

import androidx.room.Dao
import androidx.room.Query
import androidx.room.Upsert
import kotlinx.coroutines.flow.Flow

internal interface SessionRows {
    fun observe(siteKey: String, accountId: String): Flow<SiteSessionEntity?>
    suspend fun upsert(row: SiteSessionEntity)
}

@Dao
internal interface SessionDao : SessionRows {
    @Query("SELECT * FROM site_sessions WHERE site_key = :siteKey AND account_id = :accountId")
    override fun observe(siteKey: String, accountId: String): Flow<SiteSessionEntity?>

    @Upsert
    override suspend fun upsert(row: SiteSessionEntity)
}
