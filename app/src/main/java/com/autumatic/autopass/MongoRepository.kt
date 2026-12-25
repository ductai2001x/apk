package com.autumatic.autopass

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

    fun fetchAndLockAccounts(toolTypes: List<String>): List<AccountTask> {
        MongoWireClient(rawUri).use { client ->
            val findResp = client.runCommand(
                DB_NAME,
                Document("find", COLLECTION_NAME)
                    .append(
                        "filter",
                        Document("toolType", Document("\$in", toolTypes))
                            .append("status", "waiting")
                    )
                    .append("sort", Document("displayOrder", 1))
            )
            checkOk(findResp, "find waiting")

            val cursor = findResp["cursor"] as? Document
            val docs = cursor?.getList("firstBatch", Document::class.java) ?: emptyList()
            if (docs.isEmpty()) return emptyList()

            val ids = docs.mapNotNull { it.getObjectId("_id") }
            if (ids.isEmpty()) return emptyList()

            val updateResp = client.runCommand(
                DB_NAME,
                Document("update", COLLECTION_NAME).append(
                    "updates",
                    listOf(
                        Document("q", Document("_id", Document("\$in", ids)).append("status", "waiting"))
                            .append(
                                "u",
                                Document("\$set", Document("status", "updating").append("updatedAt", Date()))
                                    .append("\$unset", Document("available_at", ""))
                            )
                            .append("multi", true)
                    )
                )
            )
            checkOk(updateResp, "lock updating")

            val lockedResp = client.runCommand(
                DB_NAME,
                Document("find", COLLECTION_NAME)
                    .append(
                        "filter",
                        Document("_id", Document("\$in", ids)).append("status", "updating")
                    )
                    .append("sort", Document("displayOrder", 1))
            )
            checkOk(lockedResp, "find locked")

            val lockedCursor = lockedResp["cursor"] as? Document
            val lockedDocs = lockedCursor?.getList("firstBatch", Document::class.java) ?: emptyList()

            return lockedDocs.mapNotNull { doc ->
                val id = doc.getObjectId("_id") ?: return@mapNotNull null
                val toolType = doc.getString("toolType") ?: return@mapNotNull null
                val username = doc.getString("username") ?: return@mapNotNull null
                val password = doc.getString("password") ?: return@mapNotNull null
                val order = (doc["displayOrder"] as? Number)?.toInt() ?: 0
                AccountTask(id, toolType, username, password, order)
            }
        }
    }

    fun markSuccess(id: ObjectId, newPassword: String) {
        MongoWireClient(rawUri).use { client ->
            val resp = client.runCommand(
                DB_NAME,
                Document("update", COLLECTION_NAME).append(
                    "updates",
                    listOf(
                        Document("q", Document("_id", id))
                            .append(
                                "u",
                                Document(
                                    "\$set",
                                    Document("password", newPassword)
                                        .append("status", "available")
                                        .append("updatedAt", Date())
                                ).append("\$unset", Document("available_at", ""))
                            )
                            .append("multi", false)
                    )
                )
            )
            checkOk(resp, "markSuccess")
            val matched = (resp["n"] as? Number)?.toInt() ?: 0
            if (matched == 0) {
                throw IllegalStateException("Không tìm thấy tài khoản $id để cập nhật.")
            }
        }
    }

    fun rollbackFailure(id: ObjectId) {
        MongoWireClient(rawUri).use { client ->
            client.runCommand(
                DB_NAME,
                Document("update", COLLECTION_NAME).append(
                    "updates",
                    listOf(
                        Document("q", Document("_id", id).append("status", "updating"))
                            .append(
                                "u",
                                Document("\$set", Document("status", "waiting").append("updatedAt", Date()))
                            )
                            .append("multi", false)
                    )
                )
            )
        }
    }

    private fun checkOk(doc: Document, op: String) {
        val ok = (doc["ok"] as? Number)?.toDouble() ?: 0.0
        if (ok != 1.0) {
            throw IllegalStateException("Lỗi MongoDB ($op): ${doc.getString("errmsg") ?: doc.toJson()}")
        }
    }
}
