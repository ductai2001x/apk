package com.autumatic.autopass

import com.mongodb.client.MongoClient
import com.mongodb.client.MongoClients
import com.mongodb.client.MongoCollection
import com.mongodb.client.model.Filters
import com.mongodb.client.model.Sorts
import com.mongodb.client.model.Updates
import org.bson.Document
import org.bson.types.ObjectId
import java.util.Date

data class AccountTask(
    val id: ObjectId,
    val toolType: String,
    val username: String,
    val currentPassword: String,
    val displayOrder: Int
)

class MongoRepository(private val rawUri: String) {
    companion object {
        private const val DB_NAME = "thuetooll"
        private const val COLLECTION_NAME = "accounts"
    }

    private fun withCollection(block: (MongoCollection<Document>) -> Unit) {
        val resolvedUri = SrvResolver.resolveIfNeeded(rawUri)
        val client: MongoClient = MongoClients.create(resolvedUri)
        client.use {
            val collection = it.getDatabase(DB_NAME).getCollection(COLLECTION_NAME)
            block(collection)
        }
    }

    fun fetchAndLockAccounts(toolTypes: List<String>): List<AccountTask> {
        val tasks = mutableListOf<AccountTask>()
        withCollection { collection ->
            val filter = Filters.and(
                Filters.`in`("toolType", toolTypes),
                Filters.eq("status", "waiting")
            )
            val docs = collection.find(filter)
                .sort(Sorts.ascending("displayOrder"))
                .toList()

            if (docs.isEmpty()) return@withCollection

            val ids = docs.mapNotNull { it.getObjectId("_id") }
            if (ids.isNotEmpty()) {
                collection.updateMany(
                    Filters.and(
                        Filters.`in`("_id", ids),
                        Filters.eq("status", "waiting")
                    ),
                    Updates.combine(
                        Updates.set("status", "updating"),
                        Updates.set("updatedAt", Date()),
                        Updates.unset("available_at")
                    )
                )
            }

            val lockedDocs = collection.find(
                Filters.and(
                    Filters.`in`("_id", ids),
                    Filters.eq("status", "updating")
                )
            ).sort(Sorts.ascending("displayOrder")).toList()

            for (doc in lockedDocs) {
                val id = doc.getObjectId("_id") ?: continue
                val toolType = doc.getString("toolType") ?: continue
                val username = doc.getString("username") ?: continue
                val password = doc.getString("password") ?: continue
                val order = (doc.get("displayOrder") as? Number)?.toInt() ?: 0
                tasks.add(AccountTask(id, toolType, username, password, order))
            }
        }
        return tasks
    }

    fun markSuccess(id: ObjectId, newPassword: String) {
        withCollection { collection ->
            val result = collection.updateOne(
                Filters.eq("_id", id),
                Updates.combine(
                    Updates.set("password", newPassword),
                    Updates.set("status", "available"),
                    Updates.set("updatedAt", Date()),
                    Updates.unset("available_at")
                )
            )
            if (result.matchedCount == 0L) {
                throw IllegalStateException("Không tìm thấy tài khoản $id để cập nhật.")
            }
        }
    }

    fun rollbackFailure(id: ObjectId) {
        withCollection { collection ->
            collection.updateOne(
                Filters.and(
                    Filters.eq("_id", id),
                    Filters.eq("status", "updating")
                ),
                Updates.combine(
                    Updates.set("status", "waiting"),
                    Updates.set("updatedAt", Date())
                )
            )
        }
    }
}
