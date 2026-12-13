package dev.aiharness.core.data.repo

data class SessionDeletionPreview(
    val fingerprint: String = "",
    val originals: Int = 0,
    val shared: Int = 0,
    val meeting: Boolean = false,
)

/** App-level files may need durable backup before the database cascades chat events. */
fun interface SessionDeletionHandler {
    suspend fun delete(id:String):Boolean
    suspend fun preview(id:String):SessionDeletionPreview = SessionDeletionPreview()
    suspend fun deleteConfirmed(id:String,fingerprint:String):Boolean = delete(id)
}
