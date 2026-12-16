package me.startupme.orbits

import me.startupme.orbits.db.Tables.MEMBERS
import me.startupme.orbits.db.Tables.UPLOADS
import me.startupme.orbits.db.tables.records.UploadsRecord
import me.startupme.orbits.proto.v1.Content
import me.startupme.orbits.proto.v1.CreateUpload
import me.startupme.orbits.proto.v1.FileUrl
import me.startupme.orbits.proto.v1.UploadTicket
import org.jooq.DSLContext
import java.time.Duration

/** Attachment uploads (D6). Bytes go client <-> storage directly; the server only signs and checks. */
class UploadService(private val db: Db, private val storage: Storage, private val maxBytes: Long) {

    suspend fun create(p: Principal, r: CreateUpload): UploadTicket {
        val name = r.name.trim()
        if (name.isEmpty() || name.length > 255) throw invalid("name must be 1 to 255 characters")
        val mime = r.mime.trim().lowercase().ifEmpty { "application/octet-stream" }
        if (!MIME.matches(mime)) throw invalid("mime is invalid")
        if (r.size <= 0 || r.size > maxBytes) throw invalid("size must be 1 to $maxBytes bytes")
        val key = Tokens.new()
        val id = db.tx { dsl ->
            dsl.insertInto(UPLOADS)
                .set(UPLOADS.OWNER_ID, p.userId)
                .set(UPLOADS.OBJECT_KEY, key)
                .set(UPLOADS.NAME, name)
                .set(UPLOADS.MIME, mime)
                .set(UPLOADS.SIZE, r.size)
                .set(UPLOADS.CREATED_AT, now())
                .returning(UPLOADS.ID).fetchOne()!!.id
        }
        val (url, headers) = storage.presignPut(key, mime, r.size, TTL)
        return UploadTicket.newBuilder()
            .setUploadId(id).setUrl(url).putAllHeaders(headers).setExpiresAt(now() + TTL.toMillis()).build()
    }

    /** A download URL for the uploader, or for members of the conversation the upload is attached to. */
    suspend fun url(p: Principal, id: Long): FileUrl {
        val upload = db.tx { dsl ->
            val u = dsl.selectFrom(UPLOADS).where(UPLOADS.ID.eq(id)).fetchOne()
            val allowed = u != null && (u.ownerId == p.userId ||
                (u.conversationId != null && dsl.fetchExists(MEMBERS, MEMBERS.CONVERSATION_ID.eq(u.conversationId), MEMBERS.USER_ID.eq(p.userId))) ||
                (u.avatar && sharedWorkspaceUsers(dsl, p.userId, setOf(u.ownerId)).isNotEmpty()))
            if (!allowed) throw notFound("upload not found")
            u!!
        }
        return FileUrl.newBuilder()
            .setUrl(storage.presignGet(upload.objectKey, upload.name, upload.mime, TTL))
            .setExpiresAt(now() + TTL.toMillis())
            .build()
    }

    /**
     * Checks a new message's attachments before its transaction: owned by the sender, unused or already in this
     * conversation, and fully uploaded. Returns the content with name/mime/size taken from the upload records.
     */
    suspend fun resolve(p: Principal, conversationId: Long, content: Content): Content {
        if (content.attachmentsCount == 0) return content
        if (content.attachmentsCount > MAX_ATTACHMENTS) throw invalid("too many attachments")
        val uploads = check(p, conversationId, ids(content))
        return content.toBuilder().clearAttachments().addAllAttachments(content.attachmentsList.map { a ->
            val u = uploads.getValue(a.uploadId)
            a.toBuilder().setName(u.name).setMime(u.mime).setSize(u.size).clearKey().build()
        }).build()
    }

    /** Before the send transaction: the uploads exist, belong to the sender, are not attached yet, and are complete. */
    suspend fun check(p: Principal, conversationId: Long, ids: Set<Long>): Map<Long, UploadsRecord> {
        if (ids.isEmpty()) return emptyMap()
        if (ids.size > MAX_ATTACHMENTS * 2) throw invalid("too many uploads")
        val uploads = db.tx { dsl -> dsl.selectFrom(UPLOADS).where(UPLOADS.ID.`in`(ids)).fetchMap(UPLOADS.ID) }
        for (id in ids) {
            val u = uploads[id]
            if (u == null || u.ownerId != p.userId || u.conversationId != null || u.avatar) throw invalid("upload $id cannot be attached here")
            if (storage.size(u.objectKey) != u.size) throw invalid("upload $id is not complete")
        }
        return uploads
    }

    /** Marks one of your complete, unattached image uploads as an avatar: readable by everyone sharing a workspace with you. */
    suspend fun makeAvatar(p: Principal, id: Long) {
        val u = db.tx { dsl -> dsl.selectFrom(UPLOADS).where(UPLOADS.ID.eq(id), UPLOADS.OWNER_ID.eq(p.userId)).fetchOne() }
        if (u == null || u.conversationId != null || !u.mime.startsWith("image/")) throw invalid("avatar must be one of your unattached image uploads")
        if (storage.size(u.objectKey) != u.size) throw invalid("upload $id is not complete")
        db.tx { dsl -> dsl.update(UPLOADS).set(UPLOADS.AVATAR, true).where(UPLOADS.ID.eq(id)).execute() }
    }

    /** Binds uploads to one event inside the send transaction; loses if another send took them first. */
    fun attach(dsl: DSLContext, p: Principal, conversationId: Long, ids: Set<Long>, seq: Long) {
        if (ids.isEmpty()) return
        val bound = dsl.update(UPLOADS).set(UPLOADS.CONVERSATION_ID, conversationId).set(UPLOADS.EVENT_SEQ, seq)
            .where(UPLOADS.ID.`in`(ids), UPLOADS.OWNER_ID.eq(p.userId), UPLOADS.CONVERSATION_ID.isNull)
            .execute()
        if (bound != ids.size) throw invalid("an upload was already attached")
    }

    /** Removes an event's upload records inside its transaction; returns object keys to delete after commit. */
    fun detach(dsl: DSLContext, conversationId: Long, seq: Long): List<String> =
        dsl.deleteFrom(UPLOADS).where(UPLOADS.CONVERSATION_ID.eq(conversationId), UPLOADS.EVENT_SEQ.eq(seq))
            .returning(UPLOADS.OBJECT_KEY).fetch(UPLOADS.OBJECT_KEY)

    suspend fun deleteObjects(keys: List<String>) {
        if (keys.isNotEmpty()) storage.delete(keys)
    }

    fun ids(content: Content) =
        content.attachmentsList.flatMap { listOf(it.uploadId, it.thumbnailUploadId) }.filter { it != 0L }.toSet()

    private companion object {
        val TTL: Duration = Duration.ofMinutes(10)
        val MIME = Regex("[a-z0-9][a-z0-9.+-]{0,62}/[a-z0-9][a-z0-9.+-]{0,62}")
        const val MAX_ATTACHMENTS = 10
    }
}
