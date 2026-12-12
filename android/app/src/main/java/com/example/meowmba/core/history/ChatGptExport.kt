package com.example.meowmba.core.history

import android.util.JsonReader
import android.util.JsonToken
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.File
import java.io.FilterInputStream
import java.io.FilterReader
import java.io.InputStream
import java.io.Reader
import java.util.zip.ZipFile
import kotlin.math.roundToLong

internal data class ChatGptConversation(
    val id: String,
    val title: String,
    val createdAt: Long?,
    val updatedAt: Long?,
    val messages: List<ChatGptMessage>,
)

internal data class ChatGptMessage(val role: String, val text: String, val sentAt: Long?)

internal class ChatGptExportException(message: String) : Exception(message)

internal object ChatGptExport {
    private const val MAX_ZIP_BYTES = 2L * 1024 * 1024 * 1024
    private const val MAX_JSON_BYTES = 1024L * 1024 * 1024
    private const val MAX_CONVERSATION_CHARS = 12 * 1024 * 1024
    // Keep an individual message comfortably within Android's SQLite cursor window.
    private const val MAX_MESSAGE_CHARS = 256 * 1024
    private val conversationFile = Regex("conversations(?:[-_]?\\d+)?\\.json", RegexOption.IGNORE_CASE)

    suspend fun read(
        source: InputStream,
        cacheDir: File,
        accept: suspend (ChatGptConversation?) -> Unit,
    ) {
        val context = currentCoroutineContext()
        val input = source.buffered()
        input.mark(2)
        val isZip = input.read() == 'P'.code && input.read() == 'K'.code
        input.reset()
        val jsonBudget = ReadBudget(MAX_JSON_BYTES) {
            throw ChatGptExportException("This export is too large. Choose an individual conversation JSON file from the ZIP.")
        }
        if (!isZip) {
            readConversations(jsonBudget.wrap(input), accept)
            return
        }

        // ZIPs can include large attachments and other account data. Open only conversation entries.
        val zipPath = File.createTempFile("chatgpt-export-", ".zip", cacheDir)
        try {
            val zipBudget = ReadBudget(MAX_ZIP_BYTES) {
                throw ChatGptExportException("This ZIP is too large. Choose a conversation JSON file from the ZIP.")
            }
            zipPath.outputStream().use { output ->
                val buffer = ByteArray(64 * 1024)
                val boundedInput = zipBudget.wrap(input)
                while (true) {
                    context.ensureActive()
                    val count = boundedInput.read(buffer)
                    if (count == -1) break
                    output.write(buffer, 0, count)
                }
            }
            ZipFile(zipPath).use { zip ->
                val entries = zip.entries().asSequence().filter {
                    !it.isDirectory && conversationFile.matches(it.name.substringAfterLast('/'))
                }.toList().sortedBy { it.name }
                if (entries.isEmpty()) {
                    throw ChatGptExportException("This ZIP does not contain a ChatGPT conversations JSON file.")
                }
                for (entry in entries) {
                    context.ensureActive()
                    zip.getInputStream(entry).use { readConversations(jsonBudget.wrap(it), accept) }
                }
            }
        } finally {
            zipPath.delete()
        }
    }

    private suspend fun readConversations(
        input: InputStream,
        accept: suspend (ChatGptConversation?) -> Unit,
    ) {
        val context = currentCoroutineContext()
        val boundedReader = ConversationReader(input.reader(Charsets.UTF_8)) { context.ensureActive() }
        JsonReader(boundedReader).use { json ->
            if (json.peek() != JsonToken.BEGIN_ARRAY) {
                throw ChatGptExportException("Choose a ChatGPT export ZIP or a conversations JSON file.")
            }
            json.beginArray()
            while (json.hasNext()) {
                context.ensureActive()
                boundedReader.remaining = MAX_CONVERSATION_CHARS
                accept(json.readConversation())
            }
            json.endArray()
            if (json.peek() != JsonToken.END_DOCUMENT) {
                throw ChatGptExportException("The conversations JSON has unexpected data after the conversation list.")
            }
        }
    }

    private fun JsonReader.readConversation(): ChatGptConversation? {
        var conversationId: String? = null
        var id: String? = null
        var title: String? = null
        var createdAt: Long? = null
        var updatedAt: Long? = null
        var currentNode: String? = null
        var nodes = emptyMap<String, Node>()
        fields { name ->
            when (name) {
                "id" -> id = string()
                "conversation_id" -> conversationId = string()
                "title" -> title = string()
                "create_time" -> createdAt = timestamp()
                "update_time" -> updatedAt = timestamp()
                "current_node" -> currentNode = string()
                "mapping" -> nodes = buildMap { fields { key -> put(key, readNode()) } }
                else -> skipValue()
            }
        }
        val stableId = conversationId?.takeIf { it.isNotBlank() } ?: id?.takeIf { it.isNotBlank() } ?: return null
        val messages = selectedMessages(nodes, currentNode)
        if (messages.isEmpty()) return null
        if (stableId.length > 256 || (title?.length ?: 0) > 16_384) {
            throw ChatGptExportException("A conversation title or identifier is too long to store.")
        }
        if (messages.any { it.text.length > MAX_MESSAGE_CHARS }) {
            throw ChatGptExportException("A message is too long to store in the ChatGPT history archive.")
        }
        return ChatGptConversation(stableId, title?.takeIf { it.isNotBlank() } ?: "Untitled chat", createdAt, updatedAt, messages)
    }

    private data class Node(val parent: String?, val message: ChatGptMessage?)

    private fun JsonReader.readNode(): Node {
        var parent: String? = null
        var message: ChatGptMessage? = null
        fields { name ->
            when (name) {
                "parent" -> parent = string()
                "message" -> message = readMessage()
                else -> skipValue()
            }
        }
        return Node(parent, message)
    }

    private fun selectedMessages(nodes: Map<String, Node>, selected: String?): List<ChatGptMessage> {
        var key = selected
        if (key == null || key !in nodes) {
            key = nodes.entries.asSequence().filter { it.value.message != null }.withIndex()
                .maxWithOrNull(compareBy({ it.value.value.message?.sentAt ?: Long.MIN_VALUE }, { it.index }))?.value?.key
        }
        val seen = HashSet<String>()
        val messages = mutableListOf<ChatGptMessage>()
        while (key != null) {
            if (!seen.add(key)) return emptyList()
            val node = nodes[key] ?: break
            node.message?.let(messages::add)
            key = node.parent
        }
        messages.reverse()
        return messages
    }

    private fun JsonReader.readMessage(): ChatGptMessage? {
        var role: String? = null
        var text: String? = null
        var sentAt: Long? = null
        var recipient: String? = null
        var channel: String? = null
        var hidden = false
        fields { name ->
            when (name) {
                "author" -> fields { if (it == "role") role = string() else skipValue() }
                "content" -> text = readContent()
                "create_time" -> sentAt = timestamp()
                "recipient" -> recipient = string()
                "channel" -> channel = string()
                "metadata" -> fields {
                    if (it in HIDDEN_FLAGS && peek() == JsonToken.BOOLEAN) {
                        if (nextBoolean()) hidden = true
                    } else skipValue()
                }
                else -> skipValue()
            }
        }
        val messageRole = role ?: return null
        val messageText = text ?: return null
        if (hidden || channel == "analysis" || (recipient != null && recipient != "all") ||
            messageRole !in VISIBLE_ROLES || messageText.isBlank()
        ) return null
        return ChatGptMessage(messageRole, messageText, sentAt)
    }

    private fun JsonReader.readContent(): String? {
        var type: String? = null
        var text: String? = null
        fields { name ->
            when {
                name == "content_type" -> type = string()
                name == "parts" && peek() == JsonToken.BEGIN_ARRAY -> {
                    beginArray()
                    text = buildString {
                        while (hasNext()) {
                            val part = string()
                            if (!part.isNullOrBlank()) {
                                if (isNotEmpty()) append('\n')
                                append(part)
                            }
                        }
                    }
                    endArray()
                }
                else -> skipValue()
            }
        }
        return if (type in TEXT_TYPES) text else null
    }

    private inline fun JsonReader.fields(read: (String) -> Unit) {
        if (peek() != JsonToken.BEGIN_OBJECT) {
            skipValue()
            return
        }
        beginObject()
        while (hasNext()) read(nextName())
        endObject()
    }

    private fun JsonReader.string(): String? = if (peek() == JsonToken.STRING) nextString() else {
        skipValue()
        null
    }

    private fun JsonReader.timestamp(): Long? {
        val seconds = when (peek()) {
            JsonToken.NUMBER, JsonToken.STRING -> nextString().toDoubleOrNull()
            else -> { skipValue(); null }
        }
        return seconds?.takeIf { it.isFinite() && it in 0.0..32_503_680_000.0 }?.let { (it * 1000).roundToLong() }
    }

    private class ReadBudget(private var remaining: Long, private val tooLarge: () -> Nothing) {
        fun wrap(input: InputStream): InputStream = object : FilterInputStream(input) {
            override fun read(): Int = super.read().also { if (it != -1) consume(1) }
            override fun read(buffer: ByteArray, offset: Int, length: Int): Int =
                super.read(buffer, offset, length).also { if (it > 0) consume(it) }
        }

        private fun consume(count: Int) {
            remaining -= count
            if (remaining < 0) tooLarge()
        }
    }

    private class ConversationReader(reader: Reader, private val checkActive: () -> Unit) : FilterReader(reader) {
        var remaining = MAX_CONVERSATION_CHARS

        override fun read(buffer: CharArray, offset: Int, length: Int): Int {
            checkActive()
            return super.read(buffer, offset, length).also { count ->
                if (count > 0) remaining -= count
                if (remaining < 0) throw ChatGptExportException("A conversation is too large to import on this device.")
            }
        }
    }

    private val HIDDEN_FLAGS = setOf("is_visually_hidden_from_conversation", "is_user_system_message")
    private val VISIBLE_ROLES = setOf("user", "assistant")
    private val TEXT_TYPES = setOf("text", "multimodal_text")
}
