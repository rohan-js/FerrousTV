package dev.ferroustv.app.bridge

import android.util.Log
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicLong

/**
 * Compact binary wire codec matching `ferroustv_core::wire`'s 20-byte little-endian header
 * and `postcard` payload encoding (`ferroustv-wire-v3:cmd59:evt32`).
 *
 * Frame layout:
 * - byte  0:      `version` (`u8`, [WIRE_VERSION])
 * - byte  1:      `flags` (`u8`: [FLAG_COMMAND] / [FLAG_EVENT] / [FLAG_EVENT_BATCH])
 * - bytes 2..4:   `opcode` (`u16` LE)
 * - bytes 4..8:   `account_slot` (`u32` LE)
 * - bytes 8..16:  `req_id` (`u64` LE)
 * - bytes 16..20: `schema_hash` (`u32` LE, must equal [NativeEngine.SCHEMA_HASH])
 */
object WireCodec {

    private const val TAG = "WireCodec"
    private const val MAX_BYTE_ARRAY_BYTES: Int = 16 * 1024 * 1024
    private const val MAX_STRING_BYTES: Int = 4 * 1024 * 1024
    private const val MAX_COLLECTION_COUNT: Int = 100_000

    const val WIRE_VERSION: Byte = 1
    const val HEADER_LEN: Int = 20

    const val FLAG_COMMAND: Byte = 0x01
    const val FLAG_EVENT: Byte = 0x02
    const val FLAG_EVENT_BATCH: Byte = 0x04

    // Command opcodes (matching `Command::opcode` in `wire.rs`).
    const val CMD_UNLOCK_ACCOUNT: Short = 2
    const val CMD_CREATE_ACCOUNT: Short = 3
    const val CMD_SWITCH_ACCOUNT: Short = 4
    const val CMD_REMOVE_ACCOUNT: Short = 5
    const val CMD_PAIR_WITH_PHONE: Short = 6
    const val CMD_START_QR_PAIRING: Short = 7
    const val CMD_SEND_TEXT: Short = 10
    const val CMD_SEND_QUICK_REPLY: Short = 11
    const val CMD_REACT: Short = 12
    const val CMD_EDIT_TEXT: Short = 13
    const val CMD_REVOKE: Short = 14
    const val CMD_DELETE_LOCAL: Short = 15
    const val CMD_DOWNLOAD_MEDIA: Short = 16
    const val CMD_CANCEL_MEDIA: Short = 17
    const val CMD_LOAD_CHATS: Short = 20
    const val CMD_LOAD_MESSAGES: Short = 21
    const val CMD_FETCH_OLDER: Short = 22
    const val CMD_SEARCH_FTS: Short = 23
    const val CMD_MARK_READ: Short = 30
    const val CMD_MARK_UNREAD: Short = 31
    const val CMD_SET_ARCHIVED: Short = 32
    const val CMD_SET_PINNED: Short = 33
    const val CMD_SET_FAVORITE: Short = 34
    const val CMD_SET_MUTED: Short = 35
    const val CMD_SET_LOCKED: Short = 36
    const val CMD_SAVE_DRAFT: Short = 37
    const val CMD_UPDATE_SETTINGS: Short = 40
    const val CMD_UNLOCK_APP_PIN: Short = 41
    const val CMD_SET_APP_PIN: Short = 42
    const val CMD_UNLOCK_CHAT_PIN: Short = 43
    const val CMD_DEMO_MODE: Short = 44
    const val CMD_ENTER_STANDBY: Short = 50
    const val CMD_FORCE_RECONNECT: Short = 51
    const val CMD_NETWORK_CHANGED: Short = 52
    const val CMD_TRIM_MEMORY: Short = 53
    const val CMD_START_CALL: Short = 60
    const val CMD_ANSWER_CALL: Short = 61
    const val CMD_DECLINE_CALL: Short = 62
    const val CMD_HANGUP_CALL: Short = 63
    const val CMD_SET_CALL_MUTED: Short = 64
    const val CMD_SET_CALL_CAMERA: Short = 65
    const val CMD_SHUTDOWN: Short = 99
    const val CMD_LOAD_CHANNELS: Short = 24
    const val CMD_LOAD_CHANNEL_MESSAGES: Short = 25
    const val CMD_CHANNEL_MUTE: Short = 26
    const val CMD_CHANNEL_LEAVE: Short = 27
    const val CMD_LOAD_STATUSES: Short = 28
    const val CMD_MARK_STATUS_VIEWED: Short = 29
    const val CMD_DOWNLOAD_STATUS_MEDIA: Short = 38
    const val CMD_LOAD_STARRED: Short = 39
    const val CMD_LOAD_CALL_HISTORY: Short = 45
    const val CMD_FETCH_THUMBNAIL: Short = 46
    const val CMD_FETCH_AVATAR: Short = 47
    const val CMD_SET_MESSAGE_STARRED: Short = 48
    const val CMD_SET_MESSAGE_PINNED: Short = 49
    const val CMD_DELETE_FOR_ME: Short = 54
    const val CMD_FORWARD_MESSAGE: Short = 55
    const val CMD_SEND_COMPOSING: Short = 56

    // Postcard 0-based enum variant discriminants (matching `enum Command` in `wire.rs` v3).
    private const val VARIANT_UNLOCK_ACCOUNT: Int = 1
    private const val VARIANT_CREATE_ACCOUNT: Int = 2
    private const val VARIANT_SWITCH_ACCOUNT: Int = 3
    private const val VARIANT_REMOVE_ACCOUNT: Int = 4
    private const val VARIANT_PAIR_WITH_PHONE: Int = 5
    private const val VARIANT_START_QR_PAIRING: Int = 6
    private const val VARIANT_SEND_TEXT: Int = 7
    private const val VARIANT_SEND_QUICK_REPLY: Int = 8
    private const val VARIANT_REACT: Int = 9
    private const val VARIANT_EDIT_TEXT: Int = 10
    private const val VARIANT_REVOKE: Int = 11
    private const val VARIANT_DELETE_LOCAL: Int = 12
    private const val VARIANT_DOWNLOAD_MEDIA: Int = 13
    private const val VARIANT_CANCEL_MEDIA: Int = 14
    private const val VARIANT_LOAD_CHATS: Int = 15
    private const val VARIANT_LOAD_MESSAGES: Int = 16
    private const val VARIANT_FETCH_OLDER: Int = 17
    private const val VARIANT_SEARCH_FTS: Int = 18
    private const val VARIANT_MARK_READ: Int = 19
    private const val VARIANT_MARK_UNREAD: Int = 20
    private const val VARIANT_SET_ARCHIVED: Int = 21
    private const val VARIANT_SET_PINNED: Int = 22
    private const val VARIANT_SET_FAVORITE: Int = 23
    private const val VARIANT_SET_MUTED: Int = 24
    private const val VARIANT_SET_LOCKED: Int = 25
    private const val VARIANT_SAVE_DRAFT: Int = 26
    private const val VARIANT_UPDATE_SETTINGS: Int = 27
    private const val VARIANT_UNLOCK_APP_PIN: Int = 28
    private const val VARIANT_SET_APP_PIN: Int = 29
    private const val VARIANT_UNLOCK_CHAT_PIN: Int = 30
    private const val VARIANT_DEMO_MODE: Int = 31
    private const val VARIANT_ENTER_STANDBY: Int = 32
    private const val VARIANT_FORCE_RECONNECT: Int = 33
    private const val VARIANT_NETWORK_CHANGED: Int = 34
    private const val VARIANT_TRIM_MEMORY: Int = 35
    private const val VARIANT_START_CALL: Int = 36
    private const val VARIANT_ANSWER_CALL: Int = 37
    private const val VARIANT_DECLINE_CALL: Int = 38
    private const val VARIANT_HANGUP_CALL: Int = 39
    private const val VARIANT_SET_CALL_MUTED: Int = 40
    private const val VARIANT_SET_CALL_CAMERA: Int = 41
    private const val VARIANT_SHUTDOWN: Int = 42
    private const val VARIANT_LOAD_CHANNELS: Int = 43
    private const val VARIANT_LOAD_CHANNEL_MESSAGES: Int = 44
    private const val VARIANT_CHANNEL_MUTE: Int = 45
    private const val VARIANT_CHANNEL_LEAVE: Int = 46
    private const val VARIANT_LOAD_STATUSES: Int = 47
    private const val VARIANT_MARK_STATUS_VIEWED: Int = 48
    private const val VARIANT_DOWNLOAD_STATUS_MEDIA: Int = 49
    private const val VARIANT_LOAD_STARRED: Int = 50
    private const val VARIANT_LOAD_CALL_HISTORY: Int = 51
    private const val VARIANT_FETCH_THUMBNAIL: Int = 52
    private const val VARIANT_FETCH_AVATAR: Int = 53
    private const val VARIANT_SET_MESSAGE_STARRED: Int = 54
    private const val VARIANT_SET_MESSAGE_PINNED: Int = 55
    private const val VARIANT_DELETE_FOR_ME: Int = 56
    private const val VARIANT_FORWARD_MESSAGE: Int = 57
    private const val VARIANT_SEND_COMPOSING: Int = 58

    private val reqIdSeq = AtomicLong(1L)

    /** Decoded 20-byte little-endian wire header. */
    data class Header(
        val version: Byte,
        val flags: Byte,
        val opcode: Short,
        val accountSlot: Int,
        val reqId: Long,
        val schemaHash: Int
    )

    // -------------------------------------------------------------------------
    // Domain wire models matching `ferroustv_core::model` byte-for-byte
    // -------------------------------------------------------------------------

    enum class WireChatKind {
        DIRECT,
        GROUP,
        BROADCAST,
        NEWSLETTER;

        companion object {
            fun fromDiscriminant(d: Int): WireChatKind = entries.getOrNull(d) ?: DIRECT
        }
    }

    enum class WireDelivery {
        NONE,
        PENDING,
        SENT,
        DELIVERED,
        READ,
        PLAYED,
        FAILED;

        companion object {
            fun fromDiscriminant(d: Int): WireDelivery = entries.getOrNull(d) ?: NONE
        }
    }

    enum class WireCallStatus {
        RINGING,
        CONNECTING,
        ACTIVE,
        ENDED,
        MISSED,
        DECLINED,
        BUSY,
        FAILED;

        companion object {
            fun fromDiscriminant(d: Int): WireCallStatus = entries.getOrNull(d) ?: RINGING
        }
    }

    sealed class WireLinkStatus {
        data object Starting : WireLinkStatus()
        data class Unlinked(
            val qr: String?,
            val pairCode: String?,
            val pairingPhone: String?
        ) : WireLinkStatus()

        data object Connecting : WireLinkStatus()
        data object Connected : WireLinkStatus()
        data class Disconnected(val reason: String) : WireLinkStatus()
        data object LoggedOut : WireLinkStatus()
        data class Failed(val message: String) : WireLinkStatus()
    }

    data class WireChat(
        val id: String,
        val name: String,
        val kind: WireChatKind,
        val avatarHash: String?,
        val lastText: String,
        val lastSender: String?,
        val lastFromMe: Boolean,
        val lastStatus: WireDelivery,
        val lastTimestamp: Long,
        val unread: Int,
        val markedUnread: Boolean,
        val archived: Boolean,
        val pinned: Boolean,
        val pinnedAt: Long,
        val mutedUntil: Long,
        val favorite: Boolean,
        val locked: Boolean,
        val left: Boolean,
        val readOnly: Boolean,
        val unreadMention: Boolean,
        val voiceSpeed: Float,
        val draft: String?,
        val disappearingTimer: Int
    )

    data class WireQuoted(
        val id: String,
        val sender: String,
        val senderName: String,
        val preview: String
    )

    data class WireReaction(
        val emoji: String,
        val sender: String,
        val fromMe: Boolean,
        val timestamp: Long
    )

    data class WireMentionRef(
        val jid: String,
        val displayName: String
    )

    data class WireSearchHit(
        val chatId: String,
        val messageId: String,
        val senderName: String,
        val snippet: String,
        val timestamp: Long
    )

    sealed class WireContent {
        data class Text(val text: String) : WireContent()
        data class Image(
            val caption: String?,
            val mime: String,
            val size: Long,
            val width: Int,
            val height: Int,
            val localPath: String?,
            val viewOnce: Boolean
        ) : WireContent()

        data class Video(
            val caption: String?,
            val mime: String,
            val size: Long,
            val durationSecs: Int,
            val width: Int,
            val height: Int,
            val localPath: String?,
            val gif: Boolean,
            val viewOnce: Boolean
        ) : WireContent()

        data class Audio(
            val mime: String,
            val size: Long,
            val durationSecs: Int,
            val voiceNote: Boolean,
            val waveform: ByteArray,
            val localPath: String?,
            val played: Boolean
        ) : WireContent() {
            override fun equals(other: Any?): Boolean {
                if (this === other) return true
                if (other !is Audio) return false
                return mime == other.mime &&
                    size == other.size &&
                    durationSecs == other.durationSecs &&
                    voiceNote == other.voiceNote &&
                    waveform.contentEquals(other.waveform) &&
                    localPath == other.localPath &&
                    played == other.played
            }

            override fun hashCode(): Int {
                var result = mime.hashCode()
                result = 31 * result + size.hashCode()
                result = 31 * result + durationSecs
                result = 31 * result + voiceNote.hashCode()
                result = 31 * result + waveform.contentHashCode()
                result = 31 * result + (localPath?.hashCode() ?: 0)
                result = 31 * result + played.hashCode()
                return result
            }
        }

        data class Document(
            val fileName: String,
            val caption: String?,
            val mime: String,
            val size: Long,
            val pageCount: Int,
            val localPath: String?
        ) : WireContent()

        data class Sticker(
            val mime: String,
            val animated: Boolean,
            val localPath: String?
        ) : WireContent()

        data class Location(
            val latitude: Double,
            val longitude: Double,
            val name: String?,
            val address: String?,
            val live: Boolean
        ) : WireContent()

        data class Contact(
            val displayName: String,
            val vcard: String
        ) : WireContent()

        data class Poll(
            val question: String,
            val options: List<String>,
            val multiSelect: Boolean,
            val selected: List<Int>
        ) : WireContent()

        data class Call(
            val video: Boolean,
            val status: WireCallStatus,
            val durationSecs: Int
        ) : WireContent()

        data class DisappearingTimer(val seconds: Int) : WireContent()
        data class Revoked(val byAdmin: Boolean) : WireContent()
        data class Unsupported(val hint: String) : WireContent()
        data class PhoneOnly(val reason: String) : WireContent()
        data class Interactive(
            val title: String,
            val body: String,
            val footer: String?
        ) : WireContent()
    }

    data class WireMessage(
        val id: String,
        val chat: String,
        val sender: String,
        val senderName: String,
        val fromMe: Boolean,
        val timestamp: Long,
        val historyOrder: Long,
        val content: WireContent,
        val status: WireDelivery,
        val quoted: WireQuoted?,
        val reactions: List<WireReaction>,
        val edited: Boolean,
        val mentions: List<WireMentionRef>,
        val forwarded: Boolean,
        val starred: Boolean,
        val pinned: Boolean,
        val hasThumbnail: Boolean
    )

    data class WireCallSnapshot(
        val callId: String,
        val peerJid: String,
        val peerName: String,
        val video: Boolean,
        val incoming: Boolean,
        val status: WireCallStatus,
        val muted: Boolean,
        val cameraOn: Boolean,
        val durationSecs: Int
    )

    data class WireAccountSummary(
        val id: String,
        val slot: Int,
        val label: String,
        val phone: String?,
        val linkStatus: WireLinkStatus,
        val active: Boolean
    )

    data class WireStatusUpdate(
        val id: String,
        val sender: String,
        val senderName: String,
        val timestamp: Long,
        val fromMe: Boolean,
        val kind: String,
        val caption: String,
        val backgroundArgb: Int,
        val viewed: Boolean,
        val hasThumbnail: Boolean,
        val localPath: String?,
        val mime: String
    )

    data class WireCallLogEntry(
        val id: String,
        val peerJid: String,
        val peerName: String,
        val timestamp: Long,
        val video: Boolean,
        val incoming: Boolean,
        val status: WireCallStatus,
        val durationSecs: Int
    )

    data class WireProfileSummary(
        val name: String,
        val phone: String,
        val initials: String,
        val avatarPath: String?
    )

    sealed class WireEvent {
        data class Ready(val schemaHash: Int, val activeAccount: String) : WireEvent()
        data class LinkStatus(val status: WireLinkStatus) : WireEvent()
        data class AccountRoster(val accounts: List<WireAccountSummary>) : WireEvent()
        data class SyncProgress(
            val percent: Int,
            val label: String,
            val chatsDone: Int = 0,
            val chatsTotal: Int = 0
        ) : WireEvent()

        data class QrCode(val payload: String, val expiresInSec: Int) : WireEvent()
        data class PairCode(val code: String) : WireEvent()
        data class ChatsPage(
            val archived: Boolean,
            val offset: Int,
            val chats: List<WireChat>,
            val hasMore: Boolean
        ) : WireEvent()

        data class ChatUpsert(val chat: WireChat) : WireEvent()
        data class ChatRemoved(val chatId: String) : WireEvent()
        data class MessagesPage(
            val chatId: String,
            val messages: List<WireMessage>,
            val hasMore: Boolean
        ) : WireEvent()

        data class MessageUpsert(val message: WireMessage) : WireEvent()
        data class MessageDeleted(val chatId: String, val messageId: String) : WireEvent()
        data class SearchHits(val query: String, val hits: List<WireSearchHit>) : WireEvent()
        data class Receipts(
            val chatId: String,
            val messageIds: List<String>,
            val status: WireDelivery
        ) : WireEvent()

        data class Typing(
            val chatId: String,
            val sender: String,
            val composing: Boolean,
            val recordingAudio: Boolean
        ) : WireEvent()

        data class AppLockState(
            val enabled: Boolean,
            val locked: Boolean,
            val retryAfterSecs: Int
        ) : WireEvent()

        data class NotificationRaised(
            val chatId: String,
            val title: String,
            val preview: String?,
            val hidePreview: Boolean,
            val timestamp: Long
        ) : WireEvent()

        data class MediaProgress(val messageId: String, val percent: Int) : WireEvent()
        data class MediaReady(
            val messageId: String,
            val localPath: String,
            val mime: String
        ) : WireEvent()

        data class MediaFailed(val messageId: String, val reason: String) : WireEvent()
        data class ChatPinResult(val unlocked: Boolean) : WireEvent()
        data class DemoModeState(val enabled: Boolean) : WireEvent()
        data class CallState(val call: WireCallSnapshot?) : WireEvent()
        data class InfoToast(val message: String) : WireEvent()
        data class ErrorToast(val message: String) : WireEvent()
        data class ChannelsList(val channels: List<WireChat>) : WireEvent()
        data class StatusesUpdated(val statuses: List<WireStatusUpdate>) : WireEvent()
        data class StarredList(val messages: List<WireMessage>) : WireEvent()
        data class CallHistory(val entries: List<WireCallLogEntry>) : WireEvent()
        data class ThumbnailReady(
            val chatId: String,
            val messageId: String,
            val jpegBytes: ByteArray
        ) : WireEvent() {
            override fun equals(other: Any?): Boolean {
                if (this === other) return true
                if (other !is ThumbnailReady) return false
                return chatId == other.chatId &&
                    messageId == other.messageId &&
                    jpegBytes.contentEquals(other.jpegBytes)
            }

            override fun hashCode(): Int {
                var result = chatId.hashCode()
                result = 31 * result + messageId.hashCode()
                result = 31 * result + jpegBytes.contentHashCode()
                return result
            }
        }

        data class AvatarReady(val jid: String, val path: String?) : WireEvent()
        data class ProfileUpdated(val profile: WireProfileSummary) : WireEvent()
        data class Unknown(val discriminant: Int) : WireEvent()
    }

    // -------------------------------------------------------------------------
    // Header helpers
    // -------------------------------------------------------------------------

    /** Allocates the next monotonic request id. */
    fun nextReqId(): Long = reqIdSeq.getAndIncrement()

    /** Encodes a 20-byte little-endian frame header. */
    fun encodeHeader(
        flags: Byte,
        opcode: Short,
        accountSlot: Int = 0,
        reqId: Long = nextReqId(),
        schemaHash: Int = NativeEngine.SCHEMA_HASH
    ): ByteArray {
        val buf = ByteBuffer.allocate(HEADER_LEN).order(ByteOrder.LITTLE_ENDIAN)
        buf.put(WIRE_VERSION)
        buf.put(flags)
        buf.putShort(opcode)
        buf.putInt(accountSlot)
        buf.putLong(reqId)
        buf.putInt(schemaHash)
        return buf.array()
    }

    /**
     * Parses and validates the 20-byte frame header prefix.
     *
     * @return the decoded [Header], or `null` if truncated, version mismatch, or schema mismatch.
     */
    fun decodeHeader(bytes: ByteArray): Header? {
        if (bytes.size < HEADER_LEN) return null
        val buf = ByteBuffer.wrap(bytes, 0, HEADER_LEN).order(ByteOrder.LITTLE_ENDIAN)
        val version = buf.get()
        if (version != WIRE_VERSION) return null
        val flags = buf.get()
        val opcode = buf.short
        val accountSlot = buf.int
        val reqId = buf.long
        val schemaHash = buf.int
        if (schemaHash != NativeEngine.SCHEMA_HASH) return null
        return Header(version, flags, opcode, accountSlot, reqId, schemaHash)
    }

    // -------------------------------------------------------------------------
    // Command encoders
    // -------------------------------------------------------------------------

    /** Encodes `Command::UnlockAccount { account_id, db_key }` (`accountId`: positive ASCII digits). */
    fun encodeUnlockAccount(
        accountSlot: Int,
        dbKey: ByteArray,
        accountId: String = (accountSlot + 1).coerceAtLeast(1).toString()
    ): ByteArray = encodeCommandFrame(CMD_UNLOCK_ACCOUNT, accountSlot, VARIANT_UNLOCK_ACCOUNT) {
        writeString(it, accountId)
        writeVarUInt(it, dbKey.size.toLong())
        it.write(dbKey)
    }

    /** Encodes `Command::CreateAccount { label }`. */
    fun encodeCreateAccount(label: String): ByteArray =
        encodeCommandFrame(CMD_CREATE_ACCOUNT, 0, VARIANT_CREATE_ACCOUNT) {
            writeString(it, label)
        }

    /** Encodes `Command::SwitchAccount { account_id }`. */
    fun encodeSwitchAccount(accountId: String, accountSlot: Int = 0): ByteArray =
        encodeCommandFrame(CMD_SWITCH_ACCOUNT, accountSlot, VARIANT_SWITCH_ACCOUNT) {
            writeString(it, accountId)
        }

    /** Encodes `Command::RemoveAccount { account_id }`. */
    fun encodeRemoveAccount(accountId: String, accountSlot: Int = 0): ByteArray =
        encodeCommandFrame(CMD_REMOVE_ACCOUNT, accountSlot, VARIANT_REMOVE_ACCOUNT) {
            writeString(it, accountId)
        }

    /** Encodes `Command::PairWithPhone { phone_number }`. */
    fun encodePairWithPhone(phoneNumber: String, accountSlot: Int = 0): ByteArray =
        encodeCommandFrame(CMD_PAIR_WITH_PHONE, accountSlot, VARIANT_PAIR_WITH_PHONE) {
            writeString(it, phoneNumber)
        }

    /** Encodes `Command::StartQrPairing`. */
    fun encodeStartQrPairing(accountSlot: Int = 0): ByteArray =
        encodeCommandFrame(CMD_START_QR_PAIRING, accountSlot, VARIANT_START_QR_PAIRING) {}

    /** Encodes `Command::SendText { chat_id, text, quoted_id, mentions }`. */
    fun encodeSendText(
        chatId: String,
        text: String,
        quotedId: String? = null,
        mentions: List<String> = emptyList(),
        accountSlot: Int = 0
    ): ByteArray = encodeCommandFrame(CMD_SEND_TEXT, accountSlot, VARIANT_SEND_TEXT) {
        writeString(it, chatId)
        writeString(it, text)
        writeOptionString(it, quotedId)
        writeVarUInt(it, mentions.size.toLong())
        for (m in mentions) writeString(it, m)
    }

    /** Encodes `Command::SendQuickReply { chat_id, reply_index, text }`. */
    fun encodeSendQuickReply(
        chatId: String,
        replyIndex: Int,
        text: String,
        accountSlot: Int = 0
    ): ByteArray = encodeCommandFrame(CMD_SEND_QUICK_REPLY, accountSlot, VARIANT_SEND_QUICK_REPLY) {
        writeString(it, chatId)
        it.write(replyIndex.coerceIn(0, 0xFF))
        writeString(it, text)
    }

    /** Encodes `Command::React { chat_id, message_id, emoji }`. */
    fun encodeReact(
        chatId: String,
        messageId: String,
        emoji: String?,
        accountSlot: Int = 0
    ): ByteArray = encodeCommandFrame(CMD_REACT, accountSlot, VARIANT_REACT) {
        writeString(it, chatId)
        writeString(it, messageId)
        writeOptionString(it, emoji)
    }

    /** Encodes `Command::EditText { chat_id, message_id, new_text }`. */
    fun encodeEditText(
        chatId: String,
        messageId: String,
        newText: String,
        accountSlot: Int = 0
    ): ByteArray = encodeCommandFrame(CMD_EDIT_TEXT, accountSlot, VARIANT_EDIT_TEXT) {
        writeString(it, chatId)
        writeString(it, messageId)
        writeString(it, newText)
    }

    /** Encodes `Command::Revoke { chat_id, message_id }`. */
    fun encodeRevoke(
        chatId: String,
        messageId: String,
        accountSlot: Int = 0
    ): ByteArray = encodeCommandFrame(CMD_REVOKE, accountSlot, VARIANT_REVOKE) {
        writeString(it, chatId)
        writeString(it, messageId)
    }

    /** Encodes `Command::DeleteLocal { chat_id, message_id }`. */
    fun encodeDeleteLocal(
        chatId: String,
        messageId: String,
        accountSlot: Int = 0
    ): ByteArray = encodeCommandFrame(CMD_DELETE_LOCAL, accountSlot, VARIANT_DELETE_LOCAL) {
        writeString(it, chatId)
        writeString(it, messageId)
    }

    /** Encodes `Command::DownloadMedia { chat_id, message_id, manual }`. */
    fun encodeDownloadMedia(
        chatId: String,
        messageId: String,
        manual: Boolean = true,
        accountSlot: Int = 0
    ): ByteArray = encodeCommandFrame(CMD_DOWNLOAD_MEDIA, accountSlot, VARIANT_DOWNLOAD_MEDIA) {
        writeString(it, chatId)
        writeString(it, messageId)
        writeBool(it, manual)
    }

    /** Encodes `Command::CancelMedia { message_id }`. */
    fun encodeCancelMedia(
        messageId: String,
        accountSlot: Int = 0
    ): ByteArray = encodeCommandFrame(CMD_CANCEL_MEDIA, accountSlot, VARIANT_CANCEL_MEDIA) {
        writeString(it, messageId)
    }

    /** Encodes `Command::LoadChats { archived, favorites_only, offset, limit }`. */
    fun encodeLoadChats(
        archived: Boolean = false,
        favoritesOnly: Boolean = false,
        offset: Int = 0,
        limit: Int = 50,
        accountSlot: Int = 0
    ): ByteArray = encodeCommandFrame(CMD_LOAD_CHATS, accountSlot, VARIANT_LOAD_CHATS) {
        writeBool(it, archived)
        writeBool(it, favoritesOnly)
        writeVarUInt(it, offset.toLong() and 0xFFFF_FFFFL)
        writeVarUInt(it, limit.toLong() and 0xFFFF_FFFFL)
    }

    /** Encodes `Command::LoadMessages { chat_id, before_timestamp, before_id, limit }`. */
    fun encodeLoadMessages(
        chatId: String,
        beforeTimestamp: Long? = null,
        beforeId: String? = null,
        limit: Int = 50,
        accountSlot: Int = 0
    ): ByteArray = encodeCommandFrame(CMD_LOAD_MESSAGES, accountSlot, VARIANT_LOAD_MESSAGES) {
        writeString(it, chatId)
        if (beforeTimestamp == null) {
            it.write(0)
        } else {
            it.write(1)
            writeZigZag(it, beforeTimestamp)
        }
        writeOptionString(it, beforeId)
        writeVarUInt(it, limit.toLong() and 0xFFFF_FFFFL)
    }

    /** Encodes `Command::FetchOlder { chat_id, anchor_id, count }`. */
    fun encodeFetchOlder(
        chatId: String,
        anchorId: String,
        count: Int = 50,
        accountSlot: Int = 0
    ): ByteArray = encodeCommandFrame(CMD_FETCH_OLDER, accountSlot, VARIANT_FETCH_OLDER) {
        writeString(it, chatId)
        writeString(it, anchorId)
        writeVarUInt(it, count.toLong() and 0xFFFF_FFFFL)
    }

    /** Encodes `Command::SetArchived { chat_id, archived }`. */
    fun encodeSetArchived(
        chatId: String,
        archived: Boolean,
        accountSlot: Int = 0
    ): ByteArray = encodeCommandFrame(CMD_SET_ARCHIVED, accountSlot, VARIANT_SET_ARCHIVED) {
        writeString(it, chatId)
        writeBool(it, archived)
    }

    /** Encodes `Command::UnlockChatPin { chat_id, pin }`. */
    fun encodeUnlockChatPin(
        chatId: String,
        pin: String,
        accountSlot: Int = 0
    ): ByteArray = encodeCommandFrame(CMD_UNLOCK_CHAT_PIN, accountSlot, VARIANT_UNLOCK_CHAT_PIN) {
        writeString(it, chatId)
        writeString(it, pin)
    }

    /** Encodes `Command::StartCall { peer_jid, video }`. */
    fun encodeStartCall(
        peerJid: String,
        video: Boolean,
        accountSlot: Int = 0
    ): ByteArray = encodeCommandFrame(CMD_START_CALL, accountSlot, VARIANT_START_CALL) {
        writeString(it, peerJid)
        writeBool(it, video)
    }

    /** Encodes `Command::AnswerCall { call_id, video }`. */
    fun encodeAnswerCall(
        callId: String,
        video: Boolean,
        accountSlot: Int = 0
    ): ByteArray = encodeCommandFrame(CMD_ANSWER_CALL, accountSlot, VARIANT_ANSWER_CALL) {
        writeString(it, callId)
        writeBool(it, video)
    }

    /** Encodes `Command::DeclineCall { call_id }`. */
    fun encodeDeclineCall(
        callId: String,
        accountSlot: Int = 0
    ): ByteArray = encodeCommandFrame(CMD_DECLINE_CALL, accountSlot, VARIANT_DECLINE_CALL) {
        writeString(it, callId)
    }

    /**
     * Encodes `Command::UpdateSettings { settings }`.
     *
     * Field order matches `model::Settings`:
     * theme_mode, language_code, background_sync_enabled, notification_hide_preview,
     * experimental_group_calls, quick_replies, app_lock_hash, chat_lock_code_hash.
     */
    fun encodeUpdateSettings(
        lightTheme: Boolean,
        languageCode: String,
        backgroundSyncEnabled: Boolean,
        notificationHidePreview: Boolean,
        experimentalGroupCalls: Boolean,
        quickReplies: List<String>,
        appLockHash: String? = null,
        chatLockCodeHash: String? = null,
        accountSlot: Int = 0
    ): ByteArray = encodeCommandFrame(CMD_UPDATE_SETTINGS, accountSlot, VARIANT_UPDATE_SETTINGS) {
        // ThemeMode: Dark = 0, Light = 1
        writeVarUInt(it, if (lightTheme) 1L else 0L)
        writeString(it, languageCode)
        writeBool(it, backgroundSyncEnabled)
        writeBool(it, notificationHidePreview)
        writeBool(it, experimentalGroupCalls)
        writeVarUInt(it, quickReplies.size.toLong())
        for (reply in quickReplies) {
            writeString(it, reply)
        }
        writeOptionString(it, appLockHash)
        writeOptionString(it, chatLockCodeHash)
    }

    /** Encodes `Command::SearchFts { query, chat_id, limit }`. */
    fun encodeSearchFts(
        query: String,
        chatId: String? = null,
        limit: Int = 30,
        accountSlot: Int = 0
    ): ByteArray = encodeCommandFrame(CMD_SEARCH_FTS, accountSlot, VARIANT_SEARCH_FTS) {
        writeString(it, query)
        writeOptionString(it, chatId)
        writeVarUInt(it, limit.toLong() and 0xFFFF_FFFFL)
    }

    /** Encodes `Command::MarkRead { chat_id, up_to_id }`. */
    fun encodeMarkRead(
        chatId: String,
        upToId: String? = null,
        accountSlot: Int = 0
    ): ByteArray = encodeCommandFrame(CMD_MARK_READ, accountSlot, VARIANT_MARK_READ) {
        writeString(it, chatId)
        writeOptionString(it, upToId)
    }

    /** Encodes `Command::MarkUnread { chat_id }`. */
    fun encodeMarkUnread(
        chatId: String,
        accountSlot: Int = 0
    ): ByteArray = encodeCommandFrame(CMD_MARK_UNREAD, accountSlot, VARIANT_MARK_UNREAD) {
        writeString(it, chatId)
    }

    /** Encodes `Command::SetPinned { chat_id, pinned }`. */
    fun encodeSetPinned(
        chatId: String,
        pinned: Boolean,
        accountSlot: Int = 0
    ): ByteArray = encodeCommandFrame(CMD_SET_PINNED, accountSlot, VARIANT_SET_PINNED) {
        writeString(it, chatId)
        writeBool(it, pinned)
    }

    /** Encodes `Command::SetFavorite { chat_id, favorite }`. */
    fun encodeSetFavorite(
        chatId: String,
        favorite: Boolean,
        accountSlot: Int = 0
    ): ByteArray = encodeCommandFrame(CMD_SET_FAVORITE, accountSlot, VARIANT_SET_FAVORITE) {
        writeString(it, chatId)
        writeBool(it, favorite)
    }

    /** Encodes `Command::SetMuted { chat_id, muted_until }`. */
    fun encodeSetMuted(
        chatId: String,
        mutedUntil: Long,
        accountSlot: Int = 0
    ): ByteArray = encodeCommandFrame(CMD_SET_MUTED, accountSlot, VARIANT_SET_MUTED) {
        writeString(it, chatId)
        writeZigZag(it, mutedUntil)
    }

    /** Encodes `Command::SetLocked { chat_id, locked }`. */
    fun encodeSetLocked(
        chatId: String,
        locked: Boolean,
        accountSlot: Int = 0
    ): ByteArray = encodeCommandFrame(CMD_SET_LOCKED, accountSlot, VARIANT_SET_LOCKED) {
        writeString(it, chatId)
        writeBool(it, locked)
    }

    /** Encodes `Command::SaveDraft { chat_id, draft }`. */
    fun encodeSaveDraft(
        chatId: String,
        draft: String?,
        accountSlot: Int = 0
    ): ByteArray = encodeCommandFrame(CMD_SAVE_DRAFT, accountSlot, VARIANT_SAVE_DRAFT) {
        writeString(it, chatId)
        writeOptionString(it, draft)
    }

    /** Encodes `Command::UnlockAppPin { pin }`. */
    fun encodeUnlockAppPin(
        pin: String,
        accountSlot: Int = 0
    ): ByteArray = encodeCommandFrame(CMD_UNLOCK_APP_PIN, accountSlot, VARIANT_UNLOCK_APP_PIN) {
        writeString(it, pin)
    }

    /** Encodes `Command::SetAppPin { current_pin, new_pin }`. */
    fun encodeSetAppPin(
        currentPin: String?,
        newPin: String?,
        accountSlot: Int = 0
    ): ByteArray = encodeCommandFrame(CMD_SET_APP_PIN, accountSlot, VARIANT_SET_APP_PIN) {
        writeOptionString(it, currentPin)
        writeOptionString(it, newPin)
    }

    /** Encodes `Command::SetDemoMode { enabled }`. */
    fun encodeDemoMode(enabled: Boolean, accountSlot: Int = 0): ByteArray =
        encodeCommandFrame(CMD_DEMO_MODE, accountSlot, VARIANT_DEMO_MODE) {
            writeBool(it, enabled)
        }

    /** Encodes `Command::EnterStandby`. */
    fun encodeEnterStandby(accountSlot: Int = 0): ByteArray =
        encodeCommandFrame(CMD_ENTER_STANDBY, accountSlot, VARIANT_ENTER_STANDBY) {}

    /** Encodes `Command::ForceReconnect`. */
    fun encodeForceReconnect(accountSlot: Int = 0): ByteArray =
        encodeCommandFrame(CMD_FORCE_RECONNECT, accountSlot, VARIANT_FORCE_RECONNECT) {}

    /** Encodes `Command::NetworkChanged { online, metered }`. */
    fun encodeNetworkChanged(online: Boolean, metered: Boolean, accountSlot: Int = 0): ByteArray =
        encodeCommandFrame(CMD_NETWORK_CHANGED, accountSlot, VARIANT_NETWORK_CHANGED) {
            writeBool(it, online)
            writeBool(it, metered)
        }

    /** Encodes `Command::TrimMemory { level }`. */
    fun encodeTrimMemory(level: Int, accountSlot: Int = 0): ByteArray =
        encodeCommandFrame(CMD_TRIM_MEMORY, accountSlot, VARIANT_TRIM_MEMORY) {
            it.write(level.coerceIn(0, 0xFF))
        }

    /** Encodes `Command::HangupCall { call_id }`. */
    fun encodeHangupCall(
        callId: String,
        accountSlot: Int = 0
    ): ByteArray = encodeCommandFrame(CMD_HANGUP_CALL, accountSlot, VARIANT_HANGUP_CALL) {
        writeString(it, callId)
    }

    /** Encodes `Command::SetCallMuted { call_id, muted }`. */
    fun encodeSetCallMuted(
        callId: String,
        muted: Boolean,
        accountSlot: Int = 0
    ): ByteArray = encodeCommandFrame(CMD_SET_CALL_MUTED, accountSlot, VARIANT_SET_CALL_MUTED) {
        writeString(it, callId)
        writeBool(it, muted)
    }

    /** Encodes `Command::SetCallCamera { call_id, enabled }`. */
    fun encodeSetCallCamera(
        callId: String,
        enabled: Boolean,
        accountSlot: Int = 0
    ): ByteArray = encodeCommandFrame(CMD_SET_CALL_CAMERA, accountSlot, VARIANT_SET_CALL_CAMERA) {
        writeString(it, callId)
        writeBool(it, enabled)
    }

    /** Encodes `Command::Shutdown`. */
    fun encodeShutdown(): ByteArray =
        encodeCommandFrame(CMD_SHUTDOWN, 0, VARIANT_SHUTDOWN) {}

    /** Encodes `Command::LoadChannels`. */
    fun encodeLoadChannels(accountSlot: Int = 0): ByteArray =
        encodeCommandFrame(CMD_LOAD_CHANNELS, accountSlot, VARIANT_LOAD_CHANNELS) {}

    /** Encodes `Command::LoadChannelMessages { jid, count, before_server_id }`. */
    fun encodeLoadChannelMessages(
        jid: String,
        count: Int = 50,
        beforeServerId: Long? = null,
        accountSlot: Int = 0
    ): ByteArray =
        encodeCommandFrame(CMD_LOAD_CHANNEL_MESSAGES, accountSlot, VARIANT_LOAD_CHANNEL_MESSAGES) {
            writeString(it, jid)
            writeVarUInt(it, count.toLong() and 0xFFFF_FFFFL)
            if (beforeServerId == null) {
                it.write(0)
            } else {
                it.write(1)
                writeVarUInt(it, beforeServerId)
            }
        }

    /** Encodes `Command::ChannelMute { jid, muted }`. */
    fun encodeChannelMute(
        jid: String,
        muted: Boolean,
        accountSlot: Int = 0
    ): ByteArray = encodeCommandFrame(CMD_CHANNEL_MUTE, accountSlot, VARIANT_CHANNEL_MUTE) {
        writeString(it, jid)
        writeBool(it, muted)
    }

    /** Encodes `Command::ChannelLeave { jid }`. */
    fun encodeChannelLeave(
        jid: String,
        accountSlot: Int = 0
    ): ByteArray = encodeCommandFrame(CMD_CHANNEL_LEAVE, accountSlot, VARIANT_CHANNEL_LEAVE) {
        writeString(it, jid)
    }

    /** Encodes `Command::LoadStatuses`. */
    fun encodeLoadStatuses(accountSlot: Int = 0): ByteArray =
        encodeCommandFrame(CMD_LOAD_STATUSES, accountSlot, VARIANT_LOAD_STATUSES) {}

    /** Encodes `Command::MarkStatusViewed { sender, message_ids }`. */
    fun encodeMarkStatusViewed(
        sender: String,
        messageIds: List<String>,
        accountSlot: Int = 0
    ): ByteArray =
        encodeCommandFrame(CMD_MARK_STATUS_VIEWED, accountSlot, VARIANT_MARK_STATUS_VIEWED) {
            writeString(it, sender)
            writeVarUInt(it, messageIds.size.toLong())
            for (id in messageIds) writeString(it, id)
        }

    /** Encodes `Command::DownloadStatusMedia { message_id }`. */
    fun encodeDownloadStatusMedia(
        messageId: String,
        accountSlot: Int = 0
    ): ByteArray =
        encodeCommandFrame(CMD_DOWNLOAD_STATUS_MEDIA, accountSlot, VARIANT_DOWNLOAD_STATUS_MEDIA) {
            writeString(it, messageId)
        }

    /** Encodes `Command::LoadStarred { limit }`. */
    fun encodeLoadStarred(
        limit: Int = 50,
        accountSlot: Int = 0
    ): ByteArray = encodeCommandFrame(CMD_LOAD_STARRED, accountSlot, VARIANT_LOAD_STARRED) {
        writeVarUInt(it, limit.toLong() and 0xFFFF_FFFFL)
    }

    /** Encodes `Command::LoadCallHistory { missed_only, limit }`. */
    fun encodeLoadCallHistory(
        missedOnly: Boolean = false,
        limit: Int = 50,
        accountSlot: Int = 0
    ): ByteArray =
        encodeCommandFrame(CMD_LOAD_CALL_HISTORY, accountSlot, VARIANT_LOAD_CALL_HISTORY) {
            writeBool(it, missedOnly)
            writeVarUInt(it, limit.toLong() and 0xFFFF_FFFFL)
        }

    /** Encodes `Command::FetchThumbnail { chat_id, message_id }`. */
    fun encodeFetchThumbnail(
        chatId: String,
        messageId: String,
        accountSlot: Int = 0
    ): ByteArray = encodeCommandFrame(CMD_FETCH_THUMBNAIL, accountSlot, VARIANT_FETCH_THUMBNAIL) {
        writeString(it, chatId)
        writeString(it, messageId)
    }

    /** Encodes `Command::FetchAvatar { jid, full }`. */
    fun encodeFetchAvatar(
        jid: String,
        full: Boolean = false,
        accountSlot: Int = 0
    ): ByteArray = encodeCommandFrame(CMD_FETCH_AVATAR, accountSlot, VARIANT_FETCH_AVATAR) {
        writeString(it, jid)
        writeBool(it, full)
    }

    /** Encodes `Command::SetMessageStarred { chat_id, message_id, starred }`. */
    fun encodeSetMessageStarred(
        chatId: String,
        messageId: String,
        starred: Boolean,
        accountSlot: Int = 0
    ): ByteArray =
        encodeCommandFrame(CMD_SET_MESSAGE_STARRED, accountSlot, VARIANT_SET_MESSAGE_STARRED) {
            writeString(it, chatId)
            writeString(it, messageId)
            writeBool(it, starred)
        }

    /** Encodes `Command::SetMessagePinned { chat_id, message_id, pinned, duration_secs }`. */
    fun encodeSetMessagePinned(
        chatId: String,
        messageId: String,
        pinned: Boolean,
        durationSecs: Int = 604800,
        accountSlot: Int = 0
    ): ByteArray =
        encodeCommandFrame(CMD_SET_MESSAGE_PINNED, accountSlot, VARIANT_SET_MESSAGE_PINNED) {
            writeString(it, chatId)
            writeString(it, messageId)
            writeBool(it, pinned)
            writeVarUInt(it, durationSecs.toLong() and 0xFFFF_FFFFL)
        }

    /** Encodes `Command::DeleteForMe { chat_id, message_id }`. */
    fun encodeDeleteForMe(
        chatId: String,
        messageId: String,
        accountSlot: Int = 0
    ): ByteArray = encodeCommandFrame(CMD_DELETE_FOR_ME, accountSlot, VARIANT_DELETE_FOR_ME) {
        writeString(it, chatId)
        writeString(it, messageId)
    }

    /** Encodes `Command::ForwardMessage { src_chat, message_id, dest_chat }`. */
    fun encodeForwardMessage(
        srcChat: String,
        messageId: String,
        destChat: String,
        accountSlot: Int = 0
    ): ByteArray = encodeCommandFrame(CMD_FORWARD_MESSAGE, accountSlot, VARIANT_FORWARD_MESSAGE) {
        writeString(it, srcChat)
        writeString(it, messageId)
        writeString(it, destChat)
    }

    /** Encodes `Command::SendComposing { chat_id, composing }`. */
    fun encodeSendComposing(
        chatId: String,
        composing: Boolean,
        accountSlot: Int = 0
    ): ByteArray = encodeCommandFrame(CMD_SEND_COMPOSING, accountSlot, VARIANT_SEND_COMPOSING) {
        writeString(it, chatId)
        writeBool(it, composing)
    }

    // -------------------------------------------------------------------------
    // Event decoding
    // -------------------------------------------------------------------------

    /**
     * Decodes a single-event ([FLAG_EVENT]) or batched ([FLAG_EVENT_BATCH]) frame.
     * On a per-event decode error inside a batch, logs a warning and returns all
     * events successfully decoded before the error instead of discarding the batch.
     */
    fun decodeEvents(bytes: ByteArray): List<WireEvent> {
        val header = decodeHeader(bytes) ?: return emptyList()
        val reader = Reader(bytes, HEADER_LEN)
        return when (header.flags) {
            FLAG_EVENT -> {
                try {
                    val event = readEvent(reader) ?: return emptyList()
                    listOf(event)
                } catch (e: Exception) {
                    Log.w(TAG, "Failed to decode single event frame (opcode=${header.opcode})", e)
                    emptyList()
                }
            }

            FLAG_EVENT_BATCH -> {
                val out = ArrayList<WireEvent>()
                try {
                    val count = readCount(reader)
                    out.ensureCapacity(count.coerceAtMost(64))
                    for (i in 0 until count) {
                        val evt = readEvent(reader) ?: break
                        out.add(evt)
                        if (evt is WireEvent.Unknown) {
                            Log.w(TAG, "Unknown event discriminant ${evt.discriminant} at $i/$count")
                            break
                        }
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "Event batch decode error after ${out.size} events", e)
                }
                out
            }

            else -> emptyList()
        }
    }

    private fun readEvent(r: Reader): WireEvent? {
        val disc = readVarUInt(r).toInt()
        return when (disc) {
            0 -> { // Ready { schema_hash: u32, active_account: AccountId }
                val hash = readVarUInt(r).toInt()
                val active = readString(r)
                WireEvent.Ready(hash, active)
            }

            1 -> { // LinkStatus { status }
                WireEvent.LinkStatus(readLinkStatus(r))
            }

            2 -> { // AccountRoster { accounts: Vec<AccountSummary> }
                val count = readCount(r)
                val accounts = ArrayList<WireAccountSummary>(count.coerceAtMost(64))
                for (i in 0 until count) {
                    accounts.add(
                        WireAccountSummary(
                            id = readString(r),
                            slot = readVarUInt(r).toInt(),
                            label = readString(r),
                            phone = readOptionString(r),
                            linkStatus = readLinkStatus(r),
                            active = readBool(r)
                        )
                    )
                }
                WireEvent.AccountRoster(accounts)
            }

            3 -> { // SyncProgress { percent: u8, chats_done: u32, chats_total: u32, stage: String }
                val percent = r.readU8()
                val chatsDone = readVarUInt(r).toInt()
                val chatsTotal = readVarUInt(r).toInt()
                val stage = readString(r)
                WireEvent.SyncProgress(percent, stage, chatsDone, chatsTotal)
            }

            4 -> { // QrCode { payload: String, expires_in_sec: u32 }
                WireEvent.QrCode(readString(r), readVarUInt(r).toInt())
            }

            5 -> { // PairCode { code: String }
                WireEvent.PairCode(readString(r))
            }

            6 -> { // ChatsPage { archived: bool, offset: u32, chats: Vec<Chat>, has_more: bool }
                val archived = readBool(r)
                val offset = readVarUInt(r).toInt()
                val count = readCount(r)
                val chats = ArrayList<WireChat>(count.coerceAtMost(256))
                for (i in 0 until count) chats.add(readChat(r))
                val hasMore = readBool(r)
                WireEvent.ChatsPage(archived, offset, chats, hasMore)
            }

            7 -> { // ChatUpsert { chat: Chat }
                WireEvent.ChatUpsert(readChat(r))
            }

            8 -> { // ChatRemoved { chat_id: ChatId }
                WireEvent.ChatRemoved(readString(r))
            }

            9 -> { // MessagesPage { chat_id: ChatId, messages: Vec<Message>, has_more: bool }
                val chatId = readString(r)
                val count = readCount(r)
                val messages = ArrayList<WireMessage>(count.coerceAtMost(256))
                for (i in 0 until count) messages.add(readMessage(r))
                val hasMore = readBool(r)
                WireEvent.MessagesPage(chatId, messages, hasMore)
            }

            10 -> { // MessageUpsert { message: Message }
                WireEvent.MessageUpsert(readMessage(r))
            }

            11 -> { // MessageDeleted { chat_id: ChatId, message_id: String }
                WireEvent.MessageDeleted(readString(r), readString(r))
            }

            12 -> { // SearchHits { query: String, hits: Vec<SearchHit> }
                val query = readString(r)
                val count = readCount(r)
                val hits = ArrayList<WireSearchHit>(count.coerceAtMost(256))
                for (i in 0 until count) {
                    hits.add(
                        WireSearchHit(
                            chatId = readString(r),
                            messageId = readString(r),
                            senderName = readString(r),
                            snippet = readString(r),
                            timestamp = readZigZag(r)
                        )
                    )
                }
                WireEvent.SearchHits(query, hits)
            }

            13 -> { // Receipts { chat_id, message_ids, status }
                val chatId = readString(r)
                val count = readCount(r)
                val messageIds = ArrayList<String>(count.coerceAtMost(256))
                for (i in 0 until count) messageIds.add(readString(r))
                val status = WireDelivery.fromDiscriminant(readVarUInt(r).toInt())
                WireEvent.Receipts(chatId, messageIds, status)
            }

            14 -> { // Typing { chat_id, sender, composing, recording_audio }
                WireEvent.Typing(
                    chatId = readString(r),
                    sender = readString(r),
                    composing = readBool(r),
                    recordingAudio = readBool(r)
                )
            }

            15 -> { // AppLockState { enabled, locked, retry_after_secs }
                WireEvent.AppLockState(
                    enabled = readBool(r),
                    locked = readBool(r),
                    retryAfterSecs = readVarUInt(r).toInt()
                )
            }

            16 -> { // NotificationRaised { chat_id, title, preview, hide_preview, timestamp }
                WireEvent.NotificationRaised(
                    chatId = readString(r),
                    title = readString(r),
                    preview = readOptionString(r),
                    hidePreview = readBool(r),
                    timestamp = readZigZag(r)
                )
            }

            17 -> { // MediaProgress { message_id, percent }
                WireEvent.MediaProgress(readString(r), r.readU8())
            }

            18 -> { // MediaReady { message_id, local_path, mime }
                WireEvent.MediaReady(readString(r), readString(r), readString(r))
            }

            19 -> { // MediaFailed { message_id, reason }
                WireEvent.MediaFailed(readString(r), readString(r))
            }

            20 -> { // ChatPinResult { unlocked }
                WireEvent.ChatPinResult(readBool(r))
            }

            21 -> { // DemoModeState { enabled }
                WireEvent.DemoModeState(readBool(r))
            }

            22 -> { // CallState { call: Option<CallSnapshot> }
                val call = if (readBool(r)) {
                    WireCallSnapshot(
                        callId = readString(r),
                        peerJid = readString(r),
                        peerName = readString(r),
                        video = readBool(r),
                        incoming = readBool(r),
                        status = WireCallStatus.fromDiscriminant(readVarUInt(r).toInt()),
                        muted = readBool(r),
                        cameraOn = readBool(r),
                        durationSecs = readVarUInt(r).toInt()
                    )
                } else {
                    null
                }
                WireEvent.CallState(call)
            }

            23 -> { // InfoToast { message }
                WireEvent.InfoToast(readString(r))
            }

            24 -> { // ErrorToast { message }
                WireEvent.ErrorToast(readString(r))
            }

            25 -> { // ChannelsList { channels: Vec<Chat> }
                val count = readCount(r)
                val channels = ArrayList<WireChat>(count.coerceAtMost(256))
                for (i in 0 until count) channels.add(readChat(r))
                WireEvent.ChannelsList(channels)
            }

            26 -> { // StatusesUpdated { statuses: Vec<StatusUpdate> }
                val count = readCount(r)
                val statuses = ArrayList<WireStatusUpdate>(count.coerceAtMost(256))
                for (i in 0 until count) statuses.add(readStatusUpdate(r))
                WireEvent.StatusesUpdated(statuses)
            }

            27 -> { // StarredList { messages: Vec<Message> }
                val count = readCount(r)
                val messages = ArrayList<WireMessage>(count.coerceAtMost(256))
                for (i in 0 until count) messages.add(readMessage(r))
                WireEvent.StarredList(messages)
            }

            28 -> { // CallHistory { entries: Vec<CallLogEntry> }
                val count = readCount(r)
                val entries = ArrayList<WireCallLogEntry>(count.coerceAtMost(256))
                for (i in 0 until count) entries.add(readCallLogEntry(r))
                WireEvent.CallHistory(entries)
            }

            29 -> { // ThumbnailReady { chat_id, message_id, jpeg_bytes }
                val chatId = readString(r)
                val messageId = readString(r)
                val len = readVarUIntCheckedInt(r, MAX_BYTE_ARRAY_BYTES)
                WireEvent.ThumbnailReady(chatId, messageId, r.readBytes(len))
            }

            30 -> { // AvatarReady { jid, path }
                WireEvent.AvatarReady(readString(r), readOptionString(r))
            }

            31 -> { // ProfileUpdated { profile }
                WireEvent.ProfileUpdated(readProfileSummary(r))
            }

            else -> WireEvent.Unknown(disc)
        }
    }

    private fun readLinkStatus(r: Reader): WireLinkStatus = when (readVarUInt(r).toInt()) {
        0 -> WireLinkStatus.Starting
        1 -> WireLinkStatus.Unlinked(
            qr = readOptionString(r),
            pairCode = readOptionString(r),
            pairingPhone = readOptionString(r)
        )

        2 -> WireLinkStatus.Connecting
        3 -> WireLinkStatus.Connected
        4 -> WireLinkStatus.Disconnected(readString(r))
        5 -> WireLinkStatus.LoggedOut
        6 -> WireLinkStatus.Failed(readString(r))
        else -> throw IllegalStateException("Unknown LinkStatus discriminant")
    }

    private fun readStatusUpdate(r: Reader): WireStatusUpdate = WireStatusUpdate(
        id = readString(r),
        sender = readString(r),
        senderName = readString(r),
        timestamp = readZigZag(r),
        fromMe = readBool(r),
        kind = readString(r),
        caption = readString(r),
        backgroundArgb = readVarUInt(r).toInt(),
        viewed = readBool(r),
        hasThumbnail = readBool(r),
        localPath = readOptionString(r),
        mime = readString(r)
    )

    private fun readCallLogEntry(r: Reader): WireCallLogEntry = WireCallLogEntry(
        id = readString(r),
        peerJid = readString(r),
        peerName = readString(r),
        timestamp = readZigZag(r),
        video = readBool(r),
        incoming = readBool(r),
        status = WireCallStatus.fromDiscriminant(readVarUInt(r).toInt()),
        durationSecs = readVarUInt(r).toInt()
    )

    private fun readProfileSummary(r: Reader): WireProfileSummary = WireProfileSummary(
        name = readString(r),
        phone = readString(r),
        initials = readString(r),
        avatarPath = readOptionString(r)
    )

    private fun readChat(r: Reader): WireChat = WireChat(
        id = readString(r),
        name = readString(r),
        kind = WireChatKind.fromDiscriminant(readVarUInt(r).toInt()),
        avatarHash = readOptionString(r),
        lastText = readString(r),
        lastSender = readOptionString(r),
        lastFromMe = readBool(r),
        lastStatus = WireDelivery.fromDiscriminant(readVarUInt(r).toInt()),
        lastTimestamp = readZigZag(r),
        unread = readVarUInt(r).toInt(),
        markedUnread = readBool(r),
        archived = readBool(r),
        pinned = readBool(r),
        pinnedAt = readZigZag(r),
        mutedUntil = readZigZag(r),
        favorite = readBool(r),
        locked = readBool(r),
        left = readBool(r),
        readOnly = readBool(r),
        unreadMention = readBool(r),
        voiceSpeed = readF32LE(r),
        draft = readOptionString(r),
        disappearingTimer = readVarUInt(r).toInt()
    )

    private fun readMessage(r: Reader): WireMessage {
        val id = readString(r)
        val chat = readString(r)
        val sender = readString(r)
        val senderName = readString(r)
        val fromMe = readBool(r)
        val timestamp = readZigZag(r)
        val historyOrder = readZigZag(r)
        val content = readContent(r)
        val status = WireDelivery.fromDiscriminant(readVarUInt(r).toInt())
        val quoted = if (readBool(r)) {
            WireQuoted(
                id = readString(r),
                sender = readString(r),
                senderName = readString(r),
                preview = readString(r)
            )
        } else {
            null
        }
        val reactionCount = readCount(r)
        val reactions = ArrayList<WireReaction>(reactionCount.coerceAtMost(256))
        for (i in 0 until reactionCount) {
            reactions.add(
                WireReaction(
                    emoji = readString(r),
                    sender = readString(r),
                    fromMe = readBool(r),
                    timestamp = readZigZag(r)
                )
            )
        }
        val edited = readBool(r)
        val mentionCount = readCount(r)
        val mentions = ArrayList<WireMentionRef>(mentionCount.coerceAtMost(256))
        for (i in 0 until mentionCount) {
            mentions.add(
                WireMentionRef(
                    jid = readString(r),
                    displayName = readString(r)
                )
            )
        }
        val forwarded = readBool(r)
        val starred = readBool(r)
        val pinned = readBool(r)
        val hasThumbnail = readBool(r)
        return WireMessage(
            id = id,
            chat = chat,
            sender = sender,
            senderName = senderName,
            fromMe = fromMe,
            timestamp = timestamp,
            historyOrder = historyOrder,
            content = content,
            status = status,
            quoted = quoted,
            reactions = reactions,
            edited = edited,
            mentions = mentions,
            forwarded = forwarded,
            starred = starred,
            pinned = pinned,
            hasThumbnail = hasThumbnail
        )
    }

    private fun readContent(r: Reader): WireContent = when (readVarUInt(r).toInt()) {
        0 -> WireContent.Text(text = readString(r))
        1 -> WireContent.Image(
            caption = readOptionString(r),
            mime = readString(r),
            size = readVarUInt(r),
            width = readVarUInt(r).toInt(),
            height = readVarUInt(r).toInt(),
            localPath = readOptionString(r),
            viewOnce = readBool(r)
        )

        2 -> WireContent.Video(
            caption = readOptionString(r),
            mime = readString(r),
            size = readVarUInt(r),
            durationSecs = readVarUInt(r).toInt(),
            width = readVarUInt(r).toInt(),
            height = readVarUInt(r).toInt(),
            localPath = readOptionString(r),
            gif = readBool(r),
            viewOnce = readBool(r)
        )

        3 -> WireContent.Audio(
            mime = readString(r),
            size = readVarUInt(r),
            durationSecs = readVarUInt(r).toInt(),
            voiceNote = readBool(r),
            waveform = r.readBytes(readVarUIntCheckedInt(r, MAX_BYTE_ARRAY_BYTES)),
            localPath = readOptionString(r),
            played = readBool(r)
        )

        4 -> WireContent.Document(
            fileName = readString(r),
            caption = readOptionString(r),
            mime = readString(r),
            size = readVarUInt(r),
            pageCount = readVarUInt(r).toInt(),
            localPath = readOptionString(r)
        )

        5 -> WireContent.Sticker(
            mime = readString(r),
            animated = readBool(r),
            localPath = readOptionString(r)
        )

        6 -> WireContent.Location(
            latitude = readF64LE(r),
            longitude = readF64LE(r),
            name = readOptionString(r),
            address = readOptionString(r),
            live = readBool(r)
        )

        7 -> WireContent.Contact(
            displayName = readString(r),
            vcard = readString(r)
        )

        8 -> {
            val question = readString(r)
            val optCount = readCount(r)
            val options = ArrayList<String>(optCount.coerceAtMost(256))
            for (i in 0 until optCount) options.add(readString(r))
            val multiSelect = readBool(r)
            val selCount = readCount(r)
            val selected = ArrayList<Int>(selCount.coerceAtMost(256))
            for (i in 0 until selCount) selected.add(readVarUInt(r).toInt())
            WireContent.Poll(question, options, multiSelect, selected)
        }

        9 -> WireContent.Call(
            video = readBool(r),
            status = WireCallStatus.fromDiscriminant(readVarUInt(r).toInt()),
            durationSecs = readVarUInt(r).toInt()
        )

        10 -> WireContent.DisappearingTimer(seconds = readVarUInt(r).toInt())
        11 -> WireContent.Revoked(byAdmin = readBool(r))
        12 -> WireContent.Unsupported(hint = readString(r))
        13 -> WireContent.PhoneOnly(reason = readString(r))
        14 -> WireContent.Interactive(
            title = readString(r),
            body = readString(r),
            footer = readOptionString(r)
        )

        else -> throw IllegalStateException("Unknown Content discriminant")
    }

    // -------------------------------------------------------------------------
    // Postcard primitive encoders & decoders
    // -------------------------------------------------------------------------

    class Reader(private val data: ByteArray, var pos: Int = 0) {
        fun readU8(): Int {
            if (pos >= data.size) throw IndexOutOfBoundsException("Unexpected EOF at $pos")
            return data[pos++].toInt() and 0xFF
        }

        fun readBytes(len: Int): ByteArray {
            if (len < 0 || len > data.size - pos) {
                throw IndexOutOfBoundsException("Unexpected EOF reading $len bytes at $pos")
            }
            val slice = data.copyOfRange(pos, pos + len)
            pos += len
            return slice
        }
    }

    private fun readCount(r: Reader): Int =
        readVarUIntCheckedInt(r, MAX_COLLECTION_COUNT)

    fun readVarUIntCheckedInt(r: Reader, max: Int = Int.MAX_VALUE): Int {
        val raw = readVarUInt(r)
        if (raw < 0L || raw > max.toLong()) {
            throw IllegalStateException("VarUInt out of bounds: $raw (max=$max)")
        }
        return raw.toInt()
    }

    fun writeVarUInt(out: ByteArrayOutputStream, value: Long) {
        var v = value
        while (v and 0x7FL.inv() != 0L) {
            out.write(((v and 0x7FL) or 0x80L).toInt())
            v = v ushr 7
        }
        out.write(v.toInt())
    }

    fun readVarUInt(r: Reader): Long {
        var result = 0L
        var shift = 0
        while (shift < 70) {
            val b = r.readU8()
            if (shift == 63 && b > 1) {
                throw IllegalStateException("VarUInt overflow on 10th byte: $b")
            }
            result = result or ((b.toLong() and 0x7FL) shl shift)
            if (b and 0x80 == 0) return result
            shift += 7
        }
        throw IllegalStateException("VarUInt overflow")
    }

    fun writeZigZag(out: ByteArrayOutputStream, value: Long) {
        val encoded = (value shl 1) xor (value shr 63)
        writeVarUInt(out, encoded)
    }

    fun readZigZag(r: Reader): Long {
        val raw = readVarUInt(r)
        return (raw ushr 1) xor -(raw and 1L)
    }

    fun writeBool(out: ByteArrayOutputStream, value: Boolean) {
        out.write(if (value) 1 else 0)
    }

    fun readBool(r: Reader): Boolean = when (r.readU8()) {
        0 -> false
        1 -> true
        else -> throw IllegalStateException("Invalid boolean byte")
    }

    fun writeString(out: ByteArrayOutputStream, value: String) {
        val bytes = value.toByteArray(Charsets.UTF_8)
        writeVarUInt(out, bytes.size.toLong())
        out.write(bytes)
    }

    fun readString(r: Reader): String {
        val len = readVarUIntCheckedInt(r, MAX_STRING_BYTES)
        return String(r.readBytes(len), Charsets.UTF_8)
    }

    fun writeOptionString(out: ByteArrayOutputStream, value: String?) {
        if (value == null) {
            out.write(0)
        } else {
            out.write(1)
            writeString(out, value)
        }
    }

    private fun readOptionString(r: Reader): String? =
        if (readBool(r)) readString(r) else null

    fun readF32LE(r: Reader): Float {
        val b0 = r.readU8()
        val b1 = r.readU8()
        val b2 = r.readU8()
        val b3 = r.readU8()
        val bits = b0 or (b1 shl 8) or (b2 shl 16) or (b3 shl 24)
        return Float.fromBits(bits)
    }

    fun readF64LE(r: Reader): Double {
        var bits = 0L
        for (i in 0 until 8) {
            bits = bits or (r.readU8().toLong() shl (i * 8))
        }
        return Double.fromBits(bits)
    }

    private inline fun encodeCommandFrame(
        opcode: Short,
        accountSlot: Int,
        variant: Int,
        writePayload: (ByteArrayOutputStream) -> Unit
    ): ByteArray {
        val out = ByteArrayOutputStream(64)
        out.write(encodeHeader(FLAG_COMMAND, opcode, accountSlot, nextReqId()))
        writeVarUInt(out, variant.toLong())
        writePayload(out)
        return out.toByteArray()
    }
}
