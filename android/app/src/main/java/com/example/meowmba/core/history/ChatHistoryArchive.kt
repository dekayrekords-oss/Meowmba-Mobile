package com.example.meowmba.core.history

import android.content.Context
import android.net.Uri
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Insert
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.Upsert
import androidx.room.withTransaction
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException

@Entity(tableName = "imported_chats")
internal data class ArchivedChat(
    @PrimaryKey val id: String,
    val title: String,
    val createdAt: Long?,
    val updatedAt: Long?,
    val messageCount: Int,
)

@Entity(
    tableName = "imported_messages",
    primaryKeys = ["chatId", "position"],
    foreignKeys = [ForeignKey(
        entity = ArchivedChat::class,
        parentColumns = ["id"],
        childColumns = ["chatId"],
        onDelete = ForeignKey.CASCADE,
    )],
)
internal data class ArchivedMessage(
    val chatId: String,
    val position: Int,
    val role: String,
    val text: String,
    val sentAt: Long?,
)

@Dao
internal interface ChatHistoryDao {
    @Query("""
        SELECT * FROM imported_chats AS chat
        WHERE :query = '' OR instr(lower(chat.title), lower(:query)) > 0 OR EXISTS (
            SELECT 1 FROM imported_messages AS message WHERE message.chatId = chat.id
                AND instr(lower(message.text), lower(:query)) > 0
        )
        ORDER BY coalesce(chat.updatedAt, chat.createdAt) DESC, chat.id
        LIMIT :limit
    """)
    fun observeSearch(query: String, limit: Int): Flow<List<ArchivedChat>>

    @Query("SELECT * FROM imported_chats WHERE id = :id")
    suspend fun chat(id: String): ArchivedChat?

    @Query("SELECT * FROM imported_messages WHERE chatId = :id ORDER BY position")
    suspend fun messages(id: String): List<ArchivedMessage>

    @Upsert
    suspend fun putChat(chat: ArchivedChat)

    @Insert
    suspend fun insertMessages(messages: List<ArchivedMessage>)

    @Query("DELETE FROM imported_messages WHERE chatId = :id")
    suspend fun deleteMessages(id: String)

    @Query("DELETE FROM imported_chats WHERE id = :id")
    suspend fun deleteChat(id: String)
}

@Database(entities = [ArchivedChat::class, ArchivedMessage::class], version = 1)
internal abstract class ChatHistoryDatabase : RoomDatabase() {
    abstract fun history(): ChatHistoryDao

    companion object {
        fun open(context: Context, name: String = "chatgpt-history.db"): ChatHistoryDatabase =
            Room.databaseBuilder(context, ChatHistoryDatabase::class.java, File(context.noBackupFilesDir, name).path)
                .build()
    }
}

internal data class HistoryImportResult(val added: Int, val updated: Int, val unchanged: Int, val skipped: Int)

/** An on-device archive, with its own database outside Android Backup and Meow's recall stores. */
internal class ChatHistoryArchive(private val context: Context, private val database: ChatHistoryDatabase) {
    private val dao = database.history()
    private val importLock = Mutex()

    fun observeSearch(query: String, limit: Int) = dao.observeSearch(query.trim(), limit)
    suspend fun messages(id: String) = dao.messages(id)
    suspend fun delete(id: String) = dao.deleteChat(id)

    suspend fun importChatGpt(uri: Uri): HistoryImportResult = withContext(Dispatchers.IO) {
        importLock.withLock {
            val cache = File(context.cacheDir, "chatgpt-history-import")
            if (!cache.isDirectory && !cache.mkdirs()) throw IOException("Cannot create import cache")
            // Clear staging files left if Android stopped the app during a previous import.
            cache.listFiles()?.filter { it.name.startsWith("chatgpt-export-") }?.forEach { it.delete() }
            val input = context.contentResolver.openInputStream(uri) ?: throw IOException("Cannot read selected file")
            input.use { stream ->
                database.withTransaction {
                    var added = 0
                    var updated = 0
                    var unchanged = 0
                    var skipped = 0
                    ChatGptExport.read(stream, cache) { chat ->
                        if (chat == null) {
                            skipped++
                        } else {
                            when (store(chat)) {
                                Change.ADDED -> added++
                                Change.UPDATED -> updated++
                                Change.UNCHANGED -> unchanged++
                            }
                        }
                    }
                    HistoryImportResult(added, updated, unchanged, skipped)
                }
            }
        }
    }

    private enum class Change { ADDED, UPDATED, UNCHANGED }

    private suspend fun store(chat: ChatGptConversation): Change {
        val existing = dao.chat(chat.id)
        val lastUpdate = existing?.updatedAt
        if (lastUpdate != null && (chat.updatedAt == null || chat.updatedAt < lastUpdate)) return Change.UNCHANGED

        val messages = chat.messages.mapIndexed { index, message ->
            ArchivedMessage(chat.id, index, message.role, message.text, message.sentAt)
        }
        val record = ArchivedChat(chat.id, chat.title, chat.createdAt ?: existing?.createdAt, chat.updatedAt, messages.size)
        if (record == existing && messages == dao.messages(chat.id)) return Change.UNCHANGED
        dao.putChat(record)
        if (existing != null) dao.deleteMessages(chat.id)
        dao.insertMessages(messages)
        return if (existing == null) Change.ADDED else Change.UPDATED
    }

    companion object {
        private var instance: ChatHistoryArchive? = null

        @Synchronized
        fun get(context: Context): ChatHistoryArchive = instance ?: context.applicationContext.let { app ->
            ChatHistoryArchive(app, ChatHistoryDatabase.open(app)).also { instance = it }
        }
    }
}
