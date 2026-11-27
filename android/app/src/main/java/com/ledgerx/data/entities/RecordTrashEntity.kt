package com.ledgerx.data.entities

import androidx.room.Entity
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
@Entity(tableName = "record_trash", primaryKeys = ["userId", "entityType", "entityId"])
data class RecordTrashEntity(
    @SerialName("user_id") val userId: String,
    @SerialName("entity_type") val entityType: String,
    @SerialName("entity_id") val entityId: String,
    val payload: String,
    @SerialName("trashed_at") val trashedAt: Long,
    @SerialName("delete_after") val deleteAfter: Long
)
