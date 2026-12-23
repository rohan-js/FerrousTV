package dev.ferroustv.app.ui

import android.Manifest
import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognizerIntent
import android.text.Editable
import android.text.TextWatcher
import android.util.Log
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.inputmethod.EditorInfo
import android.webkit.MimeTypeMap
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.core.os.LocaleListCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import dev.ferroustv.app.FerrousTvApp
import dev.ferroustv.app.R
import dev.ferroustv.app.bridge.NativeEngine
import dev.ferroustv.app.bridge.WireCodec
import dev.ferroustv.app.service.FerrousTvCallService
import dev.ferroustv.app.service.FerrousTvSyncService
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import kotlin.math.abs

/**
 * Primary 10-foot Android TV activity for **FerrousTV** — blending Google Stitch's
 * 10-screen TV layouts with `zapfast`'s exact official WhatsApp color system,
 * line-less shaded navigation rail, asymmetric bubble tails + raised top edge,
 * tiled vector doodle wallpaper, voice mini-bar, and crisp 24dp VectorDrawables.
 *
 * Canvas: `960×540dp` logical grid with `5%` overscan safe area (`48dp` H / `27dp` V).
 * RAM budget: pure Kotlin Views + vector drawables (zero bundled PNGs, zero Compose/Leanback).
 */
class TvMainActivity : AppCompatActivity() {

    private val focusMemory = FocusMemoryController()
    private val prefs by lazy { getSharedPreferences(PREFS_NAME, MODE_PRIVATE) }

    // Theme palette (resolved cleanly for Dark OLED & Light mode)
    private var bgWallpaper = 0
    private var bgPanel = 0
    private var bgRail = 0
    private var surface = 0
    private var surfaceHover = 0
    private var surfaceActive = 0
    private var surfaceBanner = 0
    private var textPrimary = 0
    private var textSecondary = 0
    private var accent = 0
    private var accentFocus = 0
    private var accentSoft = 0
    private var divider = 0

    // Root & overlays
    private lateinit var rootFrame: FrameLayout
    private lateinit var workspaceRow: LinearLayout
    private lateinit var chatsContentRow: LinearLayout
    private lateinit var callsPanel: CallsPanelView
    private lateinit var updatesPanel: UpdatesPanelView
    private lateinit var pairingView: PairingView
    private lateinit var settingsPanel: SettingsPanel
    private lateinit var dpadKeyboard: DpadKeyboardView
    private lateinit var emojiDrawer: EmojiStickerDrawer
    private lateinit var actionOverlay: MessageActionOverlay

    // Pane 1: Line-less Shaded Nav Rail
    private lateinit var navRail: LinearLayout
    private data class NavSlot(val id: Long, val plate: FrameLayout, val indicator: View, val icon: ImageView)
    private val navSlots = mutableListOf<NavSlot>()
    private var activeNavTab: Long = NAV_CHATS

    // Pane 2: Chat List & Filter Chips
    private lateinit var chatPane: LinearLayout
    private lateinit var filterRow: LinearLayout
    private val filterChips = mutableMapOf<String, TextView>()
    private lateinit var searchInput: EditText
    private lateinit var chatRecycler: RecyclerView
    private lateinit var chatAdapter: ChatListAdapter
    private var activeFilter: String = "All"

    // Pane 3: Conversation Workspace
    private lateinit var headerAvatar: TextView
    private lateinit var messageHeaderTitle: TextView
    private lateinit var messageHeaderSubtitle: TextView
    private lateinit var headerCallActions: LinearLayout
    private lateinit var voiceMiniBar: VoiceMiniBar
    private lateinit var timelineRecycler: RecyclerView
    private lateinit var timelineAdapter: MessageTimelineAdapter
    private lateinit var replyBanner: LinearLayout
    private lateinit var replyBannerSender: TextView
    private lateinit var replyBannerText: TextView
    private lateinit var quickReplyBar: QuickReplyBar
    private lateinit var composerInput: EditText
    private lateinit var composerActionIcon: ImageView

    // App State
    private var isLightTheme = false
    private var demoMode = false
    private var isWhatsAppLinked = false
    private var activeLanguage = "system"
    private var backgroundSyncEnabled = false
    private var hideNotificationPreview = true
    private var experimentalGroupCalls = false
    private var pinLockEnabled = false
    private var activeAccountSlot = 0
    private var activeChatId: String? = null
    private var replyingTo: MessageTimelineAdapter.MessageItem? = null
    private var editingMessageId: String? = null
    private var actionTargetMessage: MessageTimelineAdapter.MessageItem? = null
    private var reactingTargetMessage: MessageTimelineAdapter.MessageItem? = null
    private var appLockDialog: PinLockDialog? = null
    private var pendingCallTarget: Pair<String, Boolean>? = null
    private var pendingMediaOpenId: String? = null
    private var pendingVoicePlayId: String? = null
    private var activeVoiceMsgId: String? = null
    private var hasActiveQr = false
    private val realStatuses = mutableListOf<UpdatesPanelView.StatusEntry>()
    private val draftsByChat = mutableMapOf<String, String>()
    private val chatLastTimestamp = mutableMapOf<String, Long>()
    private val msgSortOrder = mutableMapOf<String, Pair<Long, Long>>()
    private var lastSearchHits: List<String> = emptyList()
    private var lastSearchHitChatIds: Set<String> = emptySet()
    private val searchHandler = Handler(Looper.getMainLooper())
    private var pendingSearchRunnable: Runnable? = null
    private var suppressDraftSave = false
    private var connectionStatusLabel: String = "Connecting…"
    private var cachedCacheSizeLabel: String = "0.0 MB used"
    private var cacheSizeCalcInFlight: Boolean = false

    // Voice note playback (ExoPlayer + AudioFocusBridge + 500ms ticker)
    private var voicePlayer: ExoPlayer? = null
    private val voiceHandler = Handler(Looper.getMainLooper())
    private var activeVoiceDurationMs: Long = 0L
    private var activeVoiceHasMedia: Boolean = false
    private var activeVoiceSpeedIndex: Int = 0
    private var voiceFallbackElapsedMs: Long = 0L
    private var voiceFallbackPlaying: Boolean = false
    private val voiceProgressRunnable = object : Runnable {
        override fun run() {
            if (!::voiceMiniBar.isInitialized || voiceMiniBar.visibility != View.VISIBLE) return
            if (activeVoiceHasMedia) {
                val player = voicePlayer ?: return
                val posMs = player.currentPosition.coerceAtLeast(0L)
                val totalMs = player.duration.takeIf { it > 0L } ?: activeVoiceDurationMs
                val fraction = if (totalMs > 0L) (posMs.toFloat() / totalMs.toFloat()) else 0f
                voiceMiniBar.updateProgress(
                    "${formatDurationMs(posMs)} / ${formatDurationMs(totalMs)}",
                    fraction,
                    player.isPlaying
                )
                if (player.isPlaying) {
                    voiceHandler.postDelayed(this, VOICE_PROGRESS_INTERVAL_MS)
                }
            } else {
                val stepMs = (VOICE_PROGRESS_INTERVAL_MS * VOICE_SPEEDS[activeVoiceSpeedIndex]).toLong()
                voiceFallbackElapsedMs = (voiceFallbackElapsedMs + stepMs).coerceAtMost(activeVoiceDurationMs)
                val fraction = if (activeVoiceDurationMs > 0L) {
                    voiceFallbackElapsedMs.toFloat() / activeVoiceDurationMs.toFloat()
                } else 0f
                if (voiceFallbackElapsedMs >= activeVoiceDurationMs) {
                    voiceFallbackPlaying = false
                    (application as? FerrousTvApp)?.audioFocusBridge?.abandonFocus()
                    voiceMiniBar.updateProgress(
                        "${formatDurationMs(activeVoiceDurationMs)} / ${formatDurationMs(activeVoiceDurationMs)}",
                        1f,
                        false
                    )
                } else {
                    voiceMiniBar.updateProgress(
                        "${formatDurationMs(voiceFallbackElapsedMs)} / ${formatDurationMs(activeVoiceDurationMs)}",
                        fraction,
                        voiceFallbackPlaying
                    )
                    if (voiceFallbackPlaying) {
                        voiceHandler.postDelayed(this, VOICE_PROGRESS_INTERVAL_MS)
                    }
                }
            }
        }
    }

    private val sampleChats = mutableListOf<ChatListAdapter.ChatItem>()
    private val messagesByChat = mutableMapOf<String, MutableList<MessageTimelineAdapter.MessageItem>>()

    private val callPermissionsLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { grants ->
        val target = pendingCallTarget
        pendingCallTarget = null
        if (target == null) return@registerForActivityResult
        val audioGranted = grants[Manifest.permission.RECORD_AUDIO] == true ||
            ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        if (audioGranted) {
            launchCallServiceAndActivity(target.first, target.second)
        } else {
            Toast.makeText(this, "Microphone permission is required for calls", Toast.LENGTH_SHORT).show()
        }
    }

    private val notifPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            enableBackgroundSyncService()
        } else {
            backgroundSyncEnabled = false
            prefs.edit().putBoolean(KEY_BG_SYNC, false).apply()
            refreshSettings()
            Toast.makeText(this, "Notification permission is required for background sync", Toast.LENGTH_SHORT).show()
        }
    }

    private val voiceDictationLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == RESULT_OK) {
            val spoken = result.data
                ?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)
                ?.firstOrNull()
            if (!spoken.isNullOrBlank()) {
                val existing = composerInput.text?.toString().orEmpty()
                composerInput.setText(if (existing.isEmpty()) spoken else "$existing $spoken")
                composerInput.setSelection(composerInput.text.length)
                composerInput.requestFocus()
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        loadPreferences()
        setTheme(if (isLightTheme) R.style.Theme_FerrousTV_Light else R.style.Theme_FerrousTV_Dark)
        resolvePalette()
        super.onCreate(savedInstanceState)

        if (demoMode) {
            seedInitialData()
        }
        buildUi()
        installBackDispatcher()
        syncDemoModeToEngine(demoMode)
        observeNativeEvents()
        handleDeepLinkIntent(intent)

        if (!demoMode && !isWhatsAppLinked) {
            openPairingView(requestRefresh = false)
        } else {
            if (!demoMode && NativeEngine.isInitialized) {
                NativeEngine.sendCommand(WireCodec.encodeLoadChats())
            }
            restoreChatFocus()
        }
    }

    private fun observeNativeEvents() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch(start = CoroutineStart.UNDISPATCHED) {
                    NativeEngine.events.collect { bytes ->
                        handleNativeEvent(bytes)
                    }
                }
                // Drain the pre-subscription queue, then re-check: a frame can land
                // between the collector attaching and this loop finishing.
                while (true) {
                    val pending = NativeEngine.drainPendingEvents()
                    if (pending.isEmpty()) break
                    pending.forEach { bytes -> handleNativeEvent(bytes) }
                }
            }
        }
    }

    private fun handleNativeEvent(bytes: ByteArray) {
        val events = runCatching { WireCodec.decodeEvents(bytes) }.getOrElse { err ->
            Log.w(TAG, "Failed to decode native event frame (${bytes.size} bytes)", err)
            return
        }
        for (evt in events) {
            when (evt) {
                is WireCodec.WireEvent.Ready -> {
                    if (!demoMode) {
                        NativeEngine.sendCommand(WireCodec.encodeLoadChats())
                    }
                }
                is WireCodec.WireEvent.DemoModeState -> {
                    if (demoMode != evt.enabled) {
                        demoMode = evt.enabled
                        prefs.edit().putBoolean(KEY_DEMO_MODE, demoMode).apply()
                        if (demoMode) {
                            seedInitialData()
                            sampleChats.firstOrNull()?.let { selectChat(it) }
                        } else {
                            clearSessionState()
                            if (!isWhatsAppLinked) {
                                openPairingView()
                            } else if (NativeEngine.isInitialized) {
                                NativeEngine.sendCommand(WireCodec.encodeLoadChats())
                            }
                        }
                        refreshSettings()
                    }
                }
                is WireCodec.WireEvent.InfoToast -> {
                    Toast.makeText(this, evt.message, Toast.LENGTH_SHORT).show()
                }
                is WireCodec.WireEvent.ErrorToast -> {
                    Toast.makeText(this, evt.message, Toast.LENGTH_LONG).show()
                    if (pairingView.visibility == View.VISIBLE) {
                        pairingView.setPhoneStatus(evt.message)
                    }
                }
                is WireCodec.WireEvent.AppLockState -> {
                    pinLockEnabled = evt.enabled
                    if (evt.locked) {
                        if (appLockDialog?.isShowing != true) {
                            appLockDialog = PinLockDialog(
                                context = this,
                                title = "App Locked",
                                subtitle = if (evt.retryAfterSecs > 0) {
                                    "Wait ${evt.retryAfterSecs}s before retrying"
                                } else {
                                    "Enter your 4-digit PIN"
                                },
                                isLightTheme = isLightTheme,
                                initialLockoutSeconds = evt.retryAfterSecs.toLong(),
                                allowCancel = false,
                                verifyPin = { entered ->
                                    if (NativeEngine.isInitialized) {
                                        NativeEngine.sendCommand(WireCodec.encodeUnlockAppPin(entered))
                                    }
                                    false
                                },
                                onSuccess = { /* dismissed by AppLockState(locked = false) */ }
                            ).apply {
                                setCancelable(false)
                                show()
                            }
                        } else if (evt.retryAfterSecs > 0) {
                            appLockDialog?.applyServerLockout(evt.retryAfterSecs)
                        }
                    } else {
                        appLockDialog?.dismiss()
                        appLockDialog = null
                    }
                    refreshSettings()
                }
                is WireCodec.WireEvent.QrCode -> {
                    if (!demoMode) {
                        if (!isWhatsAppLinked && pairingView.visibility != View.VISIBLE) {
                            pairingView.visibility = View.VISIBLE
                            pairingView.requestInitialFocus()
                        }
                        if (evt.payload.isNotBlank()) {
                            hasActiveQr = true
                        }
                        pairingView.updateQrCode(evt.payload, evt.expiresInSec)
                    }
                }
                is WireCodec.WireEvent.PairCode -> {
                    if (!demoMode) {
                        if (pairingView.visibility != View.VISIBLE) {
                            pairingView.visibility = View.VISIBLE
                            pairingView.requestInitialFocus()
                        }
                        pairingView.showPairCode(evt.code)
                    }
                }
                is WireCodec.WireEvent.LinkStatus -> {
                    when (val status = evt.status) {
                        is WireCodec.WireLinkStatus.Connected -> {
                            isWhatsAppLinked = true
                            hasActiveQr = false
                            prefs.edit().putBoolean(KEY_WA_LINKED, true).apply()
                            connectionStatusLabel = "Connected"
                            if (!demoMode) {
                                val wasPairingVisible = pairingView.visibility == View.VISIBLE
                                if (wasPairingVisible) {
                                    pairingView.visibility = View.GONE
                                }
                                if (NativeEngine.isInitialized) {
                                    NativeEngine.sendCommand(WireCodec.encodeLoadChats())
                                    NativeEngine.sendCommand(WireCodec.encodeLoadMessages("status@broadcast", null, 30))
                                }
                                if (wasPairingVisible) {
                                    restoreChatFocus()
                                }
                            }
                        }
                        is WireCodec.WireLinkStatus.LoggedOut -> {
                            isWhatsAppLinked = false
                            hasActiveQr = false
                            prefs.edit().putBoolean(KEY_WA_LINKED, false).apply()
                            connectionStatusLabel = "Logged out"
                            if (!demoMode) {
                                clearSessionState()
                                pairingView.clearQrCode()
                                if (pairingView.visibility != View.VISIBLE) {
                                    Toast.makeText(this, "WhatsApp session logged out", Toast.LENGTH_LONG).show()
                                }
                                openPairingView(requestRefresh = false)
                            }
                        }
                        is WireCodec.WireLinkStatus.Unlinked -> {
                            isWhatsAppLinked = false
                            prefs.edit().putBoolean(KEY_WA_LINKED, false).apply()
                            connectionStatusLabel = "Not linked"
                            if (!demoMode) {
                                if (!(pairingView.visibility == View.VISIBLE && hasActiveQr)) {
                                    clearSessionState()
                                }
                                openPairingView(requestRefresh = false)
                                val qr = status.qr?.takeIf { it.isNotBlank() }
                                if (qr != null) {
                                    hasActiveQr = true
                                    pairingView.updateQrCode(qr)
                                } else {
                                    hasActiveQr = false
                                    pairingView.clearQrCode()
                                }
                                status.pairCode?.takeIf { it.isNotBlank() }?.let {
                                    pairingView.showPairCode(it)
                                }
                            }
                        }
                        is WireCodec.WireLinkStatus.Disconnected -> {
                            connectionStatusLabel = status.reason.ifBlank { "Disconnected" }
                            if (pairingView.visibility == View.VISIBLE) {
                                pairingView.setPhoneStatus(connectionStatusLabel)
                            }
                        }
                        is WireCodec.WireLinkStatus.Failed -> {
                            val msg = status.message.ifBlank { "Connection failed" }
                            connectionStatusLabel = msg
                            if (pairingView.visibility == View.VISIBLE) {
                                pairingView.setPhoneStatus(msg)
                            } else {
                                Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
                            }
                        }
                        is WireCodec.WireLinkStatus.Starting,
                        is WireCodec.WireLinkStatus.Connecting -> {
                            connectionStatusLabel = "Connecting…"
                        }
                    }
                    refreshSettings()
                }
                is WireCodec.WireEvent.ChatsPage -> {
                    if (!demoMode) {
                        if (evt.offset == 0 && !evt.archived) {
                            val incomingIds = evt.chats.map { it.id }.toSet()
                            sampleChats.removeAll { it.chatId !in incomingIds && !it.chatId.endsWith("@newsletter") }
                        }
                        for (rawChat in evt.chats) {
                            if (isHiddenInternalChat(rawChat)) {
                                sampleChats.removeAll { it.chatId == rawChat.id }
                                chatLastTimestamp.remove(rawChat.id)
                                continue
                            }
                            val item = mapWireChat(rawChat)
                            val existingIdx = sampleChats.indexOfFirst { it.chatId == item.chatId }
                            if (existingIdx >= 0) sampleChats[existingIdx] = item
                            else sampleChats.add(item)
                        }
                        val shouldPickInitial = activeChatId == null &&
                            chatsContentRow.visibility == View.VISIBLE &&
                            pairingView.visibility != View.VISIBLE
                        applyChatFilter {
                            if (shouldPickInitial &&
                                activeChatId == null &&
                                chatsContentRow.visibility == View.VISIBLE &&
                                pairingView.visibility != View.VISIBLE
                            ) {
                                chatAdapter.currentList.firstOrNull()?.let { selectChat(it) }
                            }
                        }
                    }
                }
                is WireCodec.WireEvent.ChatUpsert -> {
                    if (!demoMode) {
                        if (isHiddenInternalChat(evt.chat)) {
                            sampleChats.removeAll { it.chatId == evt.chat.id }
                            chatLastTimestamp.remove(evt.chat.id)
                        } else {
                            val item = mapWireChat(evt.chat)
                            val idx = sampleChats.indexOfFirst { it.chatId == item.chatId }
                            if (idx >= 0) sampleChats[idx] = item else sampleChats.add(0, item)
                        }
                        applyChatFilter()
                    }
                }
                is WireCodec.WireEvent.ChatRemoved -> {
                    if (!demoMode) {
                        sampleChats.removeAll { it.chatId == evt.chatId }
                        chatLastTimestamp.remove(evt.chatId)
                        messagesByChat.remove(evt.chatId)?.forEach { msgSortOrder.remove(it.msgId) }
                        if (activeChatId == evt.chatId) {
                            activeChatId = null
                            timelineAdapter.submitList(emptyList())
                        }
                        applyChatFilter()
                    }
                }
                is WireCodec.WireEvent.MessagesPage -> {
                    if (!demoMode) {
                        if (evt.chatId == "status@broadcast") {
                            evt.messages.forEach { upsertRealStatus(it) }
                            applyChatFilter()
                        } else {
                            val list = messagesByChat.getOrPut(evt.chatId) { mutableListOf() }
                            for (rawMsg in evt.messages) {
                                val item = mapWireMessage(rawMsg)
                                msgSortOrder[item.msgId] = rawMsg.timestamp to rawMsg.historyOrder
                                val idx = list.indexOfFirst { it.msgId == item.msgId }
                                if (idx >= 0) list[idx] = item else list.add(item)
                            }
                            sortMessagesInPlace(list)
                            if (evt.chatId == activeChatId) {
                                val snapshot = list.toList()
                                timelineAdapter.submitList(snapshot) {
                                    if (snapshot.isNotEmpty()) timelineRecycler.scrollToPosition(snapshot.lastIndex)
                                }
                            }
                        }
                    }
                }
                is WireCodec.WireEvent.MessageUpsert -> {
                    if (!demoMode) {
                        val chatId = evt.message.chat.ifBlank { activeChatId ?: "" }.ifEmpty { null }
                        if (chatId == "status@broadcast") {
                            upsertRealStatus(evt.message)
                            applyChatFilter()
                        } else if (chatId != null) {
                            val msgItem = mapWireMessage(evt.message)
                            msgSortOrder[msgItem.msgId] = evt.message.timestamp to evt.message.historyOrder
                            val list = messagesByChat.getOrPut(chatId) { mutableListOf() }
                            val existingIdx = list.indexOfFirst { it.msgId == msgItem.msgId }
                            val optimisticIdx = if (existingIdx < 0 && msgItem.isOutgoing) {
                                val incomingTs = evt.message.timestamp
                                list.withIndex()
                                    .filter { (_, item) ->
                                        item.isOutgoing &&
                                            item.deliveryStatus == MessageTimelineAdapter.DeliveryStatus.SENDING &&
                                            item.msgId.startsWith("m_") &&
                                            item.text == msgItem.text
                                    }
                                    .minByOrNull { (_, item) ->
                                        val optTs = msgSortOrder[item.msgId]?.first ?: Long.MAX_VALUE
                                        if (incomingTs > 0L && optTs != Long.MAX_VALUE) {
                                            abs(optTs - incomingTs)
                                        } else {
                                            optTs
                                        }
                                    }?.index ?: -1
                            } else -1
                            val wasAppended: Boolean
                            when {
                                existingIdx >= 0 -> {
                                    list[existingIdx] = msgItem
                                    wasAppended = false
                                }
                                optimisticIdx >= 0 -> {
                                    msgSortOrder.remove(list[optimisticIdx].msgId)
                                    list[optimisticIdx] = msgItem
                                    wasAppended = false
                                }
                                else -> {
                                    list.add(msgItem)
                                    wasAppended = true
                                }
                            }
                            sortMessagesInPlace(list)
                            if (chatId == activeChatId) {
                                val snapshot = list.toList()
                                timelineAdapter.submitList(snapshot) {
                                    if (wasAppended && snapshot.isNotEmpty()) {
                                        timelineRecycler.scrollToPosition(snapshot.lastIndex)
                                    }
                                }
                            }
                        }
                    }
                }
                is WireCodec.WireEvent.MessageDeleted -> {
                    if (!demoMode) {
                        msgSortOrder.remove(evt.messageId)
                        if (replyingTo?.msgId == evt.messageId || editingMessageId == evt.messageId) {
                            clearReplyBanner()
                        }
                        if (actionTargetMessage?.msgId == evt.messageId) {
                            actionTargetMessage = null
                        }
                        if (reactingTargetMessage?.msgId == evt.messageId) {
                            reactingTargetMessage = null
                        }
                        if (evt.messageId == pendingMediaOpenId) pendingMediaOpenId = null
                        if (evt.messageId == pendingVoicePlayId) pendingVoicePlayId = null
                        if (evt.messageId == activeVoiceMsgId) {
                            stopVoicePlayback()
                        }
                        val list = messagesByChat[evt.chatId]
                        if (list != null) {
                            list.removeAll { it.msgId == evt.messageId }
                            if (evt.chatId == activeChatId) {
                                timelineAdapter.submitList(list.toList())
                            }
                        }
                    }
                }
                is WireCodec.WireEvent.SearchHits -> {
                    if (!demoMode) {
                        val currentQuery = searchInput.text?.toString()?.trim().orEmpty()
                        if (evt.query.equals(currentQuery, ignoreCase = true) && currentQuery.isNotEmpty()) {
                            lastSearchHits = evt.hits.map { mapWireSearchHit(it) }
                            lastSearchHitChatIds = evt.hits.map { it.chatId }.toSet()
                            applyChatFilter()
                        }
                    }
                }
                is WireCodec.WireEvent.MediaReady -> {
                    if (!demoMode) {
                        var matchedMsg: MessageTimelineAdapter.MessageItem? = null
                        for ((chatId, list) in messagesByChat) {
                            val idx = list.indexOfFirst { it.msgId == evt.messageId }
                            if (idx >= 0) {
                                val updatedMsg = list[idx].copy(mediaPath = evt.localPath)
                                list[idx] = updatedMsg
                                matchedMsg = updatedMsg
                                if (chatId == activeChatId) {
                                    timelineAdapter.submitList(list.toList())
                                }
                                break
                            }
                        }
                        if (evt.messageId == pendingMediaOpenId) {
                            pendingMediaOpenId = null
                            matchedMsg?.let { openMediaIfPresent(it) }
                        }
                        if (evt.messageId == pendingVoicePlayId) {
                            pendingVoicePlayId = null
                            matchedMsg?.let { playVoiceNote(it) }
                        }
                    }
                }
                is WireCodec.WireEvent.MediaFailed -> {
                    Log.w(TAG, "Media failed: $evt")
                    val detail = evt.reason.takeIf { it.isNotBlank() }?.let { ": $it" }.orEmpty()
                    if (evt.messageId == pendingMediaOpenId) {
                        pendingMediaOpenId = null
                        Toast.makeText(this, "Download failed$detail", Toast.LENGTH_LONG).show()
                    }
                    if (evt.messageId == pendingVoicePlayId) {
                        pendingVoicePlayId = null
                        Toast.makeText(this, "Voice download failed$detail", Toast.LENGTH_LONG).show()
                    }
                }
                is WireCodec.WireEvent.Receipts -> {
                    if (!demoMode) {
                        val list = messagesByChat[evt.chatId]
                        val delivery = when (evt.status) {
                            WireCodec.WireDelivery.PENDING -> MessageTimelineAdapter.DeliveryStatus.SENDING
                            WireCodec.WireDelivery.SENT -> MessageTimelineAdapter.DeliveryStatus.SENT
                            WireCodec.WireDelivery.DELIVERED -> MessageTimelineAdapter.DeliveryStatus.DELIVERED
                            WireCodec.WireDelivery.READ,
                            WireCodec.WireDelivery.PLAYED -> MessageTimelineAdapter.DeliveryStatus.READ
                            WireCodec.WireDelivery.FAILED -> MessageTimelineAdapter.DeliveryStatus.FAILED
                            WireCodec.WireDelivery.NONE -> null
                        }
                        if (list != null && delivery != null) {
                            val ids = evt.messageIds.toSet()
                            var changed = false
                            for (i in list.indices) {
                                val item = list[i]
                                if (item.msgId in ids && item.deliveryStatus != delivery) {
                                    list[i] = item.copy(deliveryStatus = delivery)
                                    changed = true
                                }
                            }
                            if (changed && evt.chatId == activeChatId) {
                                timelineAdapter.submitList(list.toList())
                            }
                        }
                    }
                }
                is WireCodec.WireEvent.Typing -> {
                    if (!demoMode && evt.chatId == activeChatId && ::messageHeaderSubtitle.isInitialized) {
                        messageHeaderSubtitle.text = when {
                            evt.recordingAudio -> "recording audio…"
                            evt.composing -> "typing…"
                            else -> {
                                val chat = sampleChats.firstOrNull { it.chatId == evt.chatId }
                                when {
                                    chat?.isOnline == true -> "online"
                                    chat?.isMuted == true -> "Muted • End-to-end encrypted"
                                    else -> "End-to-end encrypted"
                                }
                            }
                        }
                    }
                }
                is WireCodec.WireEvent.ChatPinResult -> {
                    if (!evt.unlocked) {
                        Toast.makeText(this, "Incorrect chat PIN", Toast.LENGTH_SHORT).show()
                    }
                }
                is WireCodec.WireEvent.AccountRoster,
                is WireCodec.WireEvent.NotificationRaised,
                is WireCodec.WireEvent.CallState,
                is WireCodec.WireEvent.SyncProgress,
                is WireCodec.WireEvent.MediaProgress,
                is WireCodec.WireEvent.Unknown -> {
                    Log.d(TAG, "Native event: $evt")
                }
                else -> Unit
            }
        }
    }

    private fun isHiddenInternalChat(chat: WireCodec.WireChat): Boolean {
        val rawName = chat.name.ifBlank { chat.id.substringBefore("@") }.trim()
        val isPureDigits = rawName.isNotEmpty() && rawName.all { it.isDigit() }
        return !demoMode && chat.lastText == "Unsupported message" && isPureDigits
    }

    private fun formatNumericIdentity(raw: String): String {
        val trimmed = raw.trim()
        return if (trimmed.length in 10..15 && trimmed.all { it.isDigit() }) "+$trimmed" else trimmed
    }

    /**
     * Display name for a chat. A `@lid` is an internal identifier, not a phone number:
     * when it could not be resolved to a real number, show "Unknown" instead of
     * dressing its digits as `+<lid>`.
     */
    private fun displayNameForChat(chatId: String, raw: String): String {
        val trimmed = raw.trim()
        if (chatId.endsWith("@lid") && trimmed.isNotEmpty() && trimmed.all { it.isDigit() }) {
            return "Unknown"
        }
        return formatNumericIdentity(trimmed)
    }

    /** Sender label for a message; same LID guard as [displayNameForChat]. */
    private fun displayNameForSender(senderJid: String, raw: String): String {
        val trimmed = raw.trim()
        if (senderJid.endsWith("@lid") && trimmed.isNotEmpty() && trimmed.all { it.isDigit() }) {
            return "Unknown"
        }
        return formatNumericIdentity(trimmed)
    }

    private fun upsertRealStatus(msg: WireCodec.WireMessage) {
        val nowSecs = System.currentTimeMillis() / 1000L
        if (msg.timestamp > 0L && (nowSecs - msg.timestamp) > 86_400L) {
            realStatuses.removeAll { it.id == msg.id }
            return
        }
        val rawAuthor = msg.senderName.ifBlank { msg.sender.substringBefore("@").ifBlank { "Status" } }
        val author = displayNameForSender(msg.sender, rawAuthor)
        val initials = author.trim().split(Regex("\\s+"))
            .mapNotNull { token -> token.firstOrNull { it.isLetterOrDigit() }?.uppercaseChar() }
            .take(2)
            .joinToString("")
            .ifEmpty { "ST" }
        val caption = when (val content = msg.content) {
            is WireCodec.WireContent.Text -> content.text
            is WireCodec.WireContent.Image -> content.caption?.takeIf { it.isNotBlank() } ?: "Photo status"
            is WireCodec.WireContent.Video -> content.caption?.takeIf { it.isNotBlank() } ?: "Video status"
            is WireCodec.WireContent.Document -> content.caption?.takeIf { it.isNotBlank() } ?: content.fileName.ifBlank { "Document status" }
            is WireCodec.WireContent.Audio -> "Voice status"
            else -> ""
        }
        val gradientPairs = listOf(
            Color.parseColor("#0B3B32") to Color.parseColor("#0F1E26"),
            Color.parseColor("#1B365D") to Color.parseColor("#111B21"),
            Color.parseColor("#2E1D3B") to Color.parseColor("#0B141A"),
            Color.parseColor("#3B2810") to Color.parseColor("#0F181E")
        )
        val grad = gradientPairs[(author.hashCode() and 0x7FFFFFFF) % gradientPairs.size]
        val entry = UpdatesPanelView.StatusEntry(
            id = msg.id,
            author = author,
            initials = initials,
            avatarColor = pickAvatarColor(msg.sender.ifBlank { author }),
            timestamp = formatEpochTimestamp(msg.timestamp),
            isViewed = false,
            caption = caption,
            headline = author,
            gradientStart = grad.first,
            gradientEnd = grad.second,
            activeSegment = 0
        )
        val idx = realStatuses.indexOfFirst { it.id == entry.id }
        if (idx >= 0) realStatuses[idx] = entry else realStatuses.add(0, entry)
    }

    private fun mapWireChat(chat: WireCodec.WireChat): ChatListAdapter.ChatItem {
        val chatId = chat.id
        val rawDisplayName = chat.name.ifBlank {
            chatId.substringBefore("@").ifBlank { "WhatsApp" }
        }
        val displayName = displayNameForChat(chatId, rawDisplayName)
        val initials = displayName.trim().split(Regex("\\s+"))
            .mapNotNull { token -> token.firstOrNull { it.isLetterOrDigit() }?.uppercaseChar() }
            .take(2)
            .joinToString("")
            .ifEmpty { "WA" }
        val cleanSnippet = if (chat.lastText == "Unsupported message") "" else chat.lastText.replace("*", "")
        val nowSecs = System.currentTimeMillis() / 1000L
        chatLastTimestamp[chatId] = chat.lastTimestamp
        return ChatListAdapter.ChatItem(
            stableId = fnv1a64(chatId),
            chatId = chatId,
            displayName = displayName,
            initials = initials,
            avatarColor = pickAvatarColor(chatId),
            snippet = cleanSnippet,
            timestampLabel = formatEpochTimestamp(chat.lastTimestamp),
            unreadCount = chat.unread,
            isPinned = chat.pinned,
            isMuted = chat.mutedUntil > nowSecs,
            isFavorite = chat.favorite,
            isLocked = chat.locked,
            draftText = chat.draft,
            isOutgoingLast = chat.lastFromMe,
            isReadLast = chat.lastStatus == WireCodec.WireDelivery.READ ||
                chat.lastStatus == WireCodec.WireDelivery.PLAYED
        )
    }

    private fun mapWireMessage(msg: WireCodec.WireMessage): MessageTimelineAdapter.MessageItem {
        val msgId = msg.id
        val sender = if (msg.fromMe) {
            "You"
        } else if (msg.sender.endsWith("@newsletter")) {
            // Channel posts are authored by the channel itself; the wire sender is
            // its numeric JID, which is not something to show on the TV.
            sampleChats.firstOrNull { it.chatId == msg.chat }?.displayName
                ?.takeIf { it.isNotBlank() } ?: "Channel"
        } else {
            msg.senderName.ifBlank { msg.sender.substringBefore("@").ifBlank { null } }
                ?.let { displayNameForSender(msg.sender, it) }
        }
        val delivery = when (msg.status) {
            WireCodec.WireDelivery.PENDING -> MessageTimelineAdapter.DeliveryStatus.SENDING
            WireCodec.WireDelivery.SENT -> MessageTimelineAdapter.DeliveryStatus.SENT
            WireCodec.WireDelivery.DELIVERED -> MessageTimelineAdapter.DeliveryStatus.DELIVERED
            WireCodec.WireDelivery.READ,
            WireCodec.WireDelivery.PLAYED -> MessageTimelineAdapter.DeliveryStatus.READ
            WireCodec.WireDelivery.FAILED -> MessageTimelineAdapter.DeliveryStatus.FAILED
            WireCodec.WireDelivery.NONE -> MessageTimelineAdapter.DeliveryStatus.SENT
        }

        var body = ""
        var mediaKind = MessageTimelineAdapter.MediaKind.NONE
        var mediaLabel: String? = null
        var mediaDurationLabel: String? = null
        var mediaPath: String? = null

        when (val content = msg.content) {
            is WireCodec.WireContent.Text -> {
                body = content.text
            }
            is WireCodec.WireContent.Image -> {
                mediaKind = MessageTimelineAdapter.MediaKind.IMAGE
                mediaLabel = if (content.viewOnce) "View-once photo" else "Photo"
                body = content.caption.orEmpty()
                mediaPath = content.localPath
            }
            is WireCodec.WireContent.Video -> {
                mediaKind = MessageTimelineAdapter.MediaKind.VIDEO
                mediaLabel = when {
                    content.viewOnce -> "View-once video"
                    content.gif -> "GIF"
                    else -> "Video"
                }
                mediaDurationLabel = if (content.durationSecs > 0) formatDurationSecs(content.durationSecs) else null
                body = content.caption.orEmpty()
                mediaPath = content.localPath
            }
            is WireCodec.WireContent.Audio -> {
                mediaKind = MessageTimelineAdapter.MediaKind.VOICE_NOTE
                mediaLabel = if (content.voiceNote) "Voice message" else "Audio"
                mediaDurationLabel = if (content.durationSecs > 0) formatDurationSecs(content.durationSecs) else null
                mediaPath = content.localPath
            }
            is WireCodec.WireContent.Document -> {
                mediaKind = MessageTimelineAdapter.MediaKind.DOCUMENT
                mediaLabel = content.fileName.ifBlank { "Document" }
                body = content.caption.orEmpty()
                mediaPath = content.localPath
            }
            is WireCodec.WireContent.Sticker -> {
                mediaKind = MessageTimelineAdapter.MediaKind.STICKER
                mediaLabel = if (content.animated) "Animated sticker" else "Sticker"
                mediaPath = content.localPath
            }
            is WireCodec.WireContent.Location -> {
                val prefix = if (content.live) "Live location" else "Location"
                val detail = listOfNotNull(
                    content.name?.takeIf { it.isNotBlank() },
                    content.address?.takeIf { it.isNotBlank() }
                ).joinToString(", ").ifBlank {
                    String.format(Locale.US, "%.5f, %.5f", content.latitude, content.longitude)
                }
                body = "$prefix: $detail"
            }
            is WireCodec.WireContent.Contact -> {
                body = "Contact: ${content.displayName.ifBlank { "vCard" }}"
            }
            is WireCodec.WireContent.Poll -> {
                body = if (content.options.isEmpty()) {
                    "Poll: ${content.question}"
                } else {
                    "Poll: ${content.question}\n${content.options.joinToString(" • ")}"
                }
            }
            is WireCodec.WireContent.Call -> {
                val kind = if (content.video) "Video call" else "Voice call"
                val statusLabel = content.status.name.lowercase().replaceFirstChar { it.uppercase() }
                body = if (content.durationSecs > 0) {
                    "$kind • $statusLabel (${formatDurationSecs(content.durationSecs)})"
                } else {
                    "$kind • $statusLabel"
                }
            }
            is WireCodec.WireContent.DisappearingTimer -> {
                body = if (content.seconds <= 0) {
                    "Disappearing messages turned off"
                } else {
                    "Disappearing messages: ${formatTimerSecs(content.seconds)}"
                }
            }
            is WireCodec.WireContent.Revoked -> {
                body = if (content.byAdmin) "Deleted by an admin" else "This message was deleted"
            }
            is WireCodec.WireContent.Unsupported -> {
                body = if (content.hint == "Unsupported message") "" else content.hint
            }
            is WireCodec.WireContent.PhoneOnly -> {
                body = content.reason.ifBlank { "Check your phone to view this message" }
            }
            is WireCodec.WireContent.Interactive -> {
                body = listOfNotNull(
                    content.title.takeIf { it.isNotBlank() },
                    content.body.takeIf { it.isNotBlank() },
                    content.footer?.takeIf { it.isNotBlank() }
                ).joinToString("\n")
            }
        }

        val quotedSender = msg.quoted?.let { q ->
            q.senderName.ifBlank { q.sender.substringBefore("@").ifBlank { null } }
                ?.let { displayNameForSender(q.sender, it) }
        }
        val quotedText = msg.quoted?.preview

        return MessageTimelineAdapter.MessageItem(
            stableId = fnv1a64(msgId),
            msgId = msgId,
            senderName = sender,
            text = body,
            timestampLabel = formatEpochTimestamp(msg.timestamp),
            isOutgoing = msg.fromMe,
            deliveryStatus = delivery,
            quotedSender = quotedSender,
            quotedText = quotedText,
            mediaKind = mediaKind,
            mediaLabel = mediaLabel,
            mediaDurationLabel = mediaDurationLabel,
            mediaPath = mediaPath,
            reactions = msg.reactions.map { it.emoji },
            isStarred = msg.starred,
            dateHeader = formatDateHeader(msg.timestamp)
        )
    }

    private fun mapWireSearchHit(hit: WireCodec.WireSearchHit): String =
        "${hit.chatId}|${hit.messageId}|${hit.senderName}: ${hit.snippet}"

    private fun formatEpochTimestamp(epochSecs: Long): String {
        if (epochSecs <= 0L) return ""
        val msgCal = Calendar.getInstance().apply { timeInMillis = epochSecs * 1000L }
        val nowCal = Calendar.getInstance()
        if (isSameDay(msgCal, nowCal)) {
            return SimpleDateFormat("h:mm a", Locale.getDefault()).format(Date(epochSecs * 1000L))
        }
        val yesterdayCal = Calendar.getInstance().apply { add(Calendar.DAY_OF_YEAR, -1) }
        if (isSameDay(msgCal, yesterdayCal)) {
            return "Yesterday"
        }
        return SimpleDateFormat("MMM d", Locale.getDefault()).format(Date(epochSecs * 1000L))
    }

    private fun formatDateHeader(epochSecs: Long): String? {
        if (epochSecs <= 0L) return null
        val msgCal = Calendar.getInstance().apply { timeInMillis = epochSecs * 1000L }
        val nowCal = Calendar.getInstance()
        if (isSameDay(msgCal, nowCal)) return "TODAY"
        val yesterdayCal = Calendar.getInstance().apply { add(Calendar.DAY_OF_YEAR, -1) }
        if (isSameDay(msgCal, yesterdayCal)) return "YESTERDAY"
        return SimpleDateFormat("MMM d", Locale.getDefault()).format(Date(epochSecs * 1000L)).uppercase(Locale.getDefault())
    }

    private fun isSameDay(a: Calendar, b: Calendar): Boolean =
        a.get(Calendar.YEAR) == b.get(Calendar.YEAR) &&
            a.get(Calendar.DAY_OF_YEAR) == b.get(Calendar.DAY_OF_YEAR)

    private fun formatDurationSecs(secs: Int): String {
        val total = secs.coerceAtLeast(0)
        return String.format(Locale.US, "%d:%02d", total / 60, total % 60)
    }

    private fun formatTimerSecs(secs: Int): String = when {
        secs % 86400 == 0 -> "${secs / 86400}d"
        secs % 3600 == 0 -> "${secs / 3600}h"
        secs % 60 == 0 -> "${secs / 60}m"
        else -> "${secs}s"
    }

    private fun pickAvatarColor(seed: String): Int {
        val palette = intArrayOf(
            Color.parseColor("#005C4B"),
            Color.parseColor("#1D4ED8"),
            Color.parseColor("#6D28D9"),
            Color.parseColor("#B45309"),
            Color.parseColor("#0F766E"),
            Color.parseColor("#BE123C")
        )
        val idx = (seed.hashCode() and 0x7FFFFFFF) % palette.size
        return palette[idx]
    }

    private fun clearSessionState() {
        pendingSearchRunnable?.let { searchHandler.removeCallbacks(it) }
        pendingSearchRunnable = null
        hasActiveQr = false
        sampleChats.clear()
        chatLastTimestamp.clear()
        messagesByChat.clear()
        msgSortOrder.clear()
        realStatuses.clear()
        draftsByChat.clear()
        lastSearchHits = emptyList()
        lastSearchHitChatIds = emptySet()
        activeChatId = null
        replyingTo = null
        editingMessageId = null
        actionTargetMessage = null
        reactingTargetMessage = null
        pendingMediaOpenId = null
        pendingVoicePlayId = null
        if (::composerInput.isInitialized) {
            suppressDraftSave = true
            composerInput.text?.clear()
            suppressDraftSave = false
        }
        if (::replyBanner.isInitialized) {
            replyBanner.visibility = View.GONE
        }
        if (::headerAvatar.isInitialized) {
            headerAvatar.text = ""
            (headerAvatar.background as? GradientDrawable)?.setColor(surfaceHover)
        }
        if (::messageHeaderTitle.isInitialized) {
            messageHeaderTitle.text = ""
        }
        if (::messageHeaderSubtitle.isInitialized) {
            messageHeaderSubtitle.text = ""
        }
        stopVoicePlayback()
        if (::chatAdapter.isInitialized) {
            chatAdapter.selectedChatId = null
        }
        applyChatFilter()
        if (::timelineAdapter.isInitialized) {
            timelineAdapter.submitList(emptyList())
        }
        if (::callsPanel.isInitialized) {
            callsPanel.setCalls(emptyList())
        }
        if (::updatesPanel.isInitialized) {
            updatesPanel.setUpdates(emptyList(), emptyList())
        }
    }

    private fun sortMessagesInPlace(list: MutableList<MessageTimelineAdapter.MessageItem>) {
        list.sortWith(
            compareBy<MessageTimelineAdapter.MessageItem>(
                { msgSortOrder[it.msgId]?.first ?: Long.MAX_VALUE },
                { msgSortOrder[it.msgId]?.second ?: Long.MAX_VALUE },
                { it.msgId }
            )
        )
    }

    private fun enableBackgroundSyncService() {
        backgroundSyncEnabled = true
        prefs.edit().putBoolean(KEY_BG_SYNC, true).apply()
        ContextCompat.startForegroundService(
            this,
            Intent(this, FerrousTvSyncService::class.java)
        )
        refreshSettings()
    }

    private fun setDemoMode(enabled: Boolean) {
        demoMode = enabled
        prefs.edit().putBoolean(KEY_DEMO_MODE, enabled).apply()
        syncDemoModeToEngine(enabled)
        if (enabled) {
            seedInitialData()
            sampleChats.firstOrNull()?.let { selectChat(it) }
        } else {
            clearSessionState()
            if (!isWhatsAppLinked) {
                openPairingView()
            } else if (NativeEngine.isInitialized) {
                NativeEngine.sendCommand(WireCodec.encodeLoadChats())
            }
        }
        refreshSettings()
    }

    private fun syncDemoModeToEngine(enabled: Boolean) {
        if (NativeEngine.isInitialized) {
            NativeEngine.sendCommand(WireCodec.encodeDemoMode(enabled))
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleDeepLinkIntent(intent)
    }

    private fun loadPreferences() {
        isLightTheme = prefs.getBoolean(KEY_LIGHT_THEME, false)
        demoMode = prefs.getBoolean(KEY_DEMO_MODE, false)
        isWhatsAppLinked = prefs.getBoolean(KEY_WA_LINKED, false)
        activeLanguage = prefs.getString(KEY_LANGUAGE, "system") ?: "system"
        backgroundSyncEnabled = prefs.getBoolean(KEY_BG_SYNC, false)
        hideNotificationPreview = prefs.getBoolean(KEY_HIDE_PREVIEW, true)
        experimentalGroupCalls = prefs.getBoolean(KEY_EXP_GROUP_CALLS, false)
        activeAccountSlot = prefs.getInt(KEY_ACTIVE_SLOT, 0)
        // Remove any legacy plaintext PIN if present
        if (prefs.contains("pin_code")) {
            prefs.edit().remove("pin_code").apply()
        }
    }

    private fun resolvePalette() {
        if (isLightTheme) {
            bgWallpaper = Color.parseColor("#EFEAE2")
            bgPanel = Color.parseColor("#FFFFFF")
            bgRail = Color.parseColor("#F0F2F5")
            surface = Color.parseColor("#FFFFFF")
            surfaceHover = Color.parseColor("#E6E9EC")
            surfaceActive = Color.parseColor("#D9DDE1")
            surfaceBanner = Color.parseColor("#F0F2F5")
            textPrimary = Color.parseColor("#111B21")
            textSecondary = Color.parseColor("#515F67")
            accent = Color.parseColor("#008069")
            accentFocus = Color.parseColor("#008069")
            accentSoft = Color.parseColor("#2E008069")
            divider = Color.parseColor("#D1D7DB")
        } else {
            bgWallpaper = Color.parseColor("#0B141A")
            bgPanel = Color.parseColor("#111B21")
            bgRail = Color.parseColor("#0D151A")
            surface = Color.parseColor("#202C33")
            surfaceHover = Color.parseColor("#2A3942")
            surfaceActive = Color.parseColor("#35444D")
            surfaceBanner = Color.parseColor("#182229")
            textPrimary = Color.parseColor("#E9EDEF")
            textSecondary = Color.parseColor("#97A5AE")
            accent = Color.parseColor("#00A884")
            accentFocus = Color.parseColor("#25D366")
            accentSoft = Color.parseColor("#2E00A884")
            divider = Color.parseColor("#222D34")
        }
    }

    private fun buildUi() {
        rootFrame = FrameLayout(this).apply {
            setBackgroundColor(bgRail)
            clipChildren = false
            clipToPadding = false
        }

        // True edge-to-edge full-screen TV layout (zero outer border around screen)
        workspaceRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, 0, 0, 0)
            clipChildren = false
            clipToPadding = false
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        }

        buildNavRail()
        buildChatsContentRow()

        // Screen 5: Calls Panel (swapped seamlessly inside workspace)
        callsPanel = CallsPanelView(
            context = this,
            onStartCall = { name, isVideo -> launchCallWithTarget(name, isVideo) },
            onCreateCallLink = {
                // Call links are not implemented in the core yet. Do not fake success.
                Toast.makeText(this, "Call links are not available yet", Toast.LENGTH_SHORT).show()
            }
        ).apply {
            applyTheme(isLightTheme)
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f)
        }

        // Screen 6: Updates / Status & Channels Panel
        updatesPanel = UpdatesPanelView(
            context = this,
            onSendReply = { _, _ ->
                // Status replies are not wired to the core yet. Do not fake success.
                Toast.makeText(this, "Status replies are not available yet", Toast.LENGTH_SHORT).show()
            },
            onChannelClick = { channel -> openChannel(channel) }
        ).apply {
            applyTheme(isLightTheme)
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f)
        }

        workspaceRow.addView(navRail)
        workspaceRow.addView(chatsContentRow)
        workspaceRow.addView(callsPanel)
        workspaceRow.addView(updatesPanel)
        rootFrame.addView(workspaceRow)

        if (!demoMode) {
            callsPanel.setCalls(emptyList())
            updatesPanel.setUpdates(emptyList(), emptyList())
        }

        // Screen 9: Docked D-Pad Keyboard & Emoji/Sticker Drawer
        dpadKeyboard = DpadKeyboardView(
            context = this,
            onKeyInput = { ch -> insertComposerText(ch) },
            onBackspace = {
                val editable = composerInput.text ?: return@DpadKeyboardView
                val start = composerInput.selectionStart
                val end = composerInput.selectionEnd
                if (start >= 0 && end >= 0 && start != end) {
                    val lo = minOf(start, end)
                    val hi = maxOf(start, end)
                    editable.delete(lo, hi)
                } else if (start > 0) {
                    editable.delete(start - 1, start)
                } else if (start < 0 && editable.isNotEmpty()) {
                    editable.delete(editable.length - 1, editable.length)
                }
            },
            onSend = {
                toggleDpadKeyboard(false)
                sendComposerText()
            },
            onOpenEmoji = {
                toggleDpadKeyboard(false)
                toggleEmojiDrawer(true)
            },
            onDismiss = { toggleDpadKeyboard(false) }
        ).apply {
            applyTheme(isLightTheme)
            visibility = View.GONE
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM
            ).apply {
                setMargins(dp(OVERSCAN_H_DP + 64f), 0, dp(OVERSCAN_H_DP), dp(OVERSCAN_V_DP))
            }
        }
        rootFrame.addView(dpadKeyboard)

        emojiDrawer = EmojiStickerDrawer(
            context = this,
            onEmojiSelected = { emoji ->
                val target = reactingTargetMessage
                if (target != null) {
                    reactingTargetMessage = null
                    addReaction(target, emoji)
                    toggleEmojiDrawer(false)
                } else {
                    insertComposerText(emoji)
                    composerInput.requestFocus()
                }
            },
            onStickerPlaceholderSelected = { label ->
                reactingTargetMessage = null
                toggleEmojiDrawer(false)
                sendMessage("[$label]")
            },
            onClose = {
                reactingTargetMessage = null
                toggleEmojiDrawer(false)
            }
        ).apply {
            applyTheme(isLightTheme)
            visibility = View.GONE
            layoutParams = FrameLayout.LayoutParams(
                dp(460f),
                dp(320f),
                Gravity.BOTTOM or Gravity.END
            ).apply {
                setMargins(0, 0, dp(OVERSCAN_H_DP), dp(OVERSCAN_V_DP + 56f))
            }
        }
        rootFrame.addView(emojiDrawer)

        // Screen 4: Message Action Menu & Quick Reaction Overlay
        actionOverlay = MessageActionOverlay(this).apply {
            applyTheme(isLightTheme)
            visibility = View.GONE
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
            onReaction = { emoji ->
                val target = actionTargetMessage
                hide()
                if (emoji == "+") {
                    if (target != null) {
                        reactingTargetMessage = target
                        toggleEmojiDrawer(true)
                    }
                } else if (target != null) {
                    addReaction(target, emoji)
                }
            }
            onAction = { actionId ->
                val target = actionTargetMessage
                hide()
                if (target != null) handleMessageOverlayAction(target, actionId)
            }
            onDismiss = { actionTargetMessage = null }
        }
        rootFrame.addView(actionOverlay)

        // Screen 10: Settings Panel Overlay
        settingsPanel = SettingsPanel(this, focusMemory, object : SettingsPanel.Callbacks {
            override fun onSwitchAccount() = showAccountSwitcher()
            override fun onToggleTheme(lightTheme: Boolean) {
                isLightTheme = lightTheme
                prefs.edit().putBoolean(KEY_LIGHT_THEME, lightTheme).apply()
                syncDemoModeToEngine(demoMode)
                recreate()
            }
            override fun onSelectLanguage(code: String) {
                activeLanguage = code
                prefs.edit().putString(KEY_LANGUAGE, code).apply()
                val locales = if (code == "system") {
                    LocaleListCompat.getEmptyLocaleList()
                } else {
                    LocaleListCompat.forLanguageTags(code)
                }
                AppCompatDelegate.setApplicationLocales(locales)
            }
            override fun onToggleBackgroundSync(enabled: Boolean) {
                if (enabled) {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                        ContextCompat.checkSelfPermission(
                            this@TvMainActivity,
                            Manifest.permission.POST_NOTIFICATIONS
                        ) != PackageManager.PERMISSION_GRANTED
                    ) {
                        notifPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                        return
                    }
                    enableBackgroundSyncService()
                } else {
                    backgroundSyncEnabled = false
                    prefs.edit().putBoolean(KEY_BG_SYNC, false).apply()
                    stopService(Intent(this@TvMainActivity, FerrousTvSyncService::class.java))
                    refreshSettings()
                }
            }
            override fun onToggleHidePreview(hide: Boolean) {
                hideNotificationPreview = hide
                prefs.edit().putBoolean(KEY_HIDE_PREVIEW, hide).apply()
                refreshSettings()
            }
            override fun onConfigurePinLock() = openPinSetupDialog()
            override fun onEditQuickReplies() {
                settingsPanel.visibility = View.GONE
                QuickReplyBar.QuickReplyEditorDialog.show(
                    this@TvMainActivity,
                    quickReplyBar.getReplies(),
                    isLightTheme = isLightTheme
                ) { updated ->
                    quickReplyBar.setReplies(updated)
                }
            }
            override fun onToggleExperimentalGroupCalls(enabled: Boolean) {
                experimentalGroupCalls = enabled
                prefs.edit().putBoolean(KEY_EXP_GROUP_CALLS, enabled).apply()
                refreshSettings()
            }
            override fun onClearCache() {
                AlertDialog.Builder(this@TvMainActivity)
                    .setTitle("Clear Media Cache")
                    .setMessage("Delete all cached media files from this TV?")
                    .setPositiveButton("Clear") { _, _ ->
                        lifecycleScope.launch(Dispatchers.IO) {
                            runCatching {
                                cacheDir.listFiles()?.forEach { it.deleteRecursively() }
                            }
                            withContext(Dispatchers.Main) {
                                if (isFinishing || isDestroyed) return@withContext
                                cachedCacheSizeLabel = "0.0 MB used"
                                Toast.makeText(this@TvMainActivity, "Cache cleared", Toast.LENGTH_SHORT).show()
                                refreshSettings()
                            }
                        }
                    }
                    .setNegativeButton("Cancel", null)
                    .show()
            }
            override fun onClose() {
                settingsPanel.visibility = View.GONE
                restoreChatFocus()
            }
        }).apply {
            onToggleDemoMode = { setDemoMode(!demoMode) }
            onUnlinkAccount = {
                AlertDialog.Builder(this@TvMainActivity)
                    .setTitle("Unlink Account")
                    .setMessage("Sign out and remove this WhatsApp account from FerrousTV?")
                    .setPositiveButton("Unlink") { _, _ ->
                        if (NativeEngine.isInitialized) {
                            NativeEngine.sendCommand(WireCodec.encodeRemoveAccount((activeAccountSlot + 1).toString()))
                        }
                        isWhatsAppLinked = false
                        prefs.edit().putBoolean(KEY_WA_LINKED, false).apply()
                        settingsPanel.visibility = View.GONE
                        clearSessionState()
                        Toast.makeText(this@TvMainActivity, "Account unlinked", Toast.LENGTH_SHORT).show()
                        if (!demoMode) openPairingView()
                    }
                    .setNegativeButton("Cancel", null)
                    .show()
            }
            applyTheme(isLightTheme)
            visibility = View.GONE
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        }
        rootFrame.addView(settingsPanel)

        // Screen 3: Link Device / Pairing Overlay
        pairingView = PairingView(
            context = this,
            onRequestPairCode = { countryCode, phoneDigits ->
                if (demoMode) {
                    pairingView.showPairCode("W7K94P2M")
                } else if (NativeEngine.isInitialized) {
                    val fullPhone = "$countryCode$phoneDigits"
                    NativeEngine.sendCommand(WireCodec.encodePairWithPhone(fullPhone))
                } else {
                    pairingView.setPhoneStatus("Engine not ready")
                }
            },
            onRefreshQr = {
                if (demoMode) {
                    pairingView.updateQrCode("https://wa.me/settings/linked_devices#ferroustv-${System.currentTimeMillis()}")
                } else if (NativeEngine.isInitialized) {
                    NativeEngine.sendCommand(WireCodec.encodeStartQrPairing())
                }
            },
            onClose = {
                if (!demoMode && !isWhatsAppLinked) {
                    moveTaskToBack(true)
                } else {
                    pairingView.visibility = View.GONE
                    restoreChatFocus()
                }
            }
        ).apply {
            applyTheme(isLightTheme)
            visibility = View.GONE
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        }
        rootFrame.addView(pairingView)

        setContentView(rootFrame)
        updateFilterChipStyles()
        updateNavSelection(NAV_CHATS)
        applyChatFilter()
        sampleChats.firstOrNull()?.let { selectChat(it) }
    }

    private fun buildNavRail() {
        navRail = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setBackgroundColor(bgRail)
            clipChildren = false
            clipToPadding = false
            setPadding(0, dp(12f), 0, dp(12f))
            layoutParams = LinearLayout.LayoutParams(dp(NAV_WIDTH_DP), LinearLayout.LayoutParams.MATCH_PARENT)
        }

        val topItems = listOf(
            Triple(NAV_CHATS, R.drawable.ic_nav_chat, true),
            Triple(NAV_CALLS, R.drawable.ic_nav_call, false),
            Triple(NAV_UPDATES, R.drawable.ic_nav_updates, true),
            Triple(NAV_COMMUNITIES, R.drawable.ic_nav_communities, false)
        )
        val bottomItems = listOf(
            Triple(NAV_STARRED, R.drawable.ic_nav_star, false),
            Triple(NAV_LOCKED, R.drawable.ic_nav_lock, false),
            Triple(NAV_SETTINGS, R.drawable.ic_nav_settings, false),
            Triple(NAV_LINK, R.drawable.ic_nav_link, false)
        )

        topItems.forEach { (id, iconRes, showDot) ->
            navRail.addView(createNavRailButton(id, iconRes, showDot))
        }
        navRail.addView(View(this).apply {
            layoutParams = LinearLayout.LayoutParams(1, 0, 1f)
        })
        bottomItems.forEach { (id, iconRes, showDot) ->
            navRail.addView(createNavRailButton(id, iconRes, showDot))
        }

        // Circular user avatar (Multi-account switcher) at bottom foot
        val avatarBtn = FrameLayout(this).apply {
            isFocusable = true
            isFocusableInTouchMode = false
            isClickable = true
            layoutParams = LinearLayout.LayoutParams(dp(42f), dp(42f)).apply {
                topMargin = dp(8f)
            }
            background = FocusMemoryController.createPillBackground(
                this@TvMainActivity, Color.parseColor("#005C4B"), Color.TRANSPARENT, 0f, accentFocus
            )
            setOnFocusChangeListener { v, focused ->
                FocusMemoryController.applyFocusAnimation(v, focused, accentColor = accentFocus)
                if (focused) focusMemory.remember(FocusMemoryController.PaneId.NAV_RAIL, NAV_ACCOUNTS)
            }
            setOnClickListener { showAccountSwitcher() }
        }
        avatarBtn.addView(TextView(this).apply {
            text = "S"
            textSize = 16f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT
            )
        })
        // Secondary account unread dot
        avatarBtn.addView(View(this).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(accentFocus)
                setStroke(dp(2f), bgRail)
            }
            layoutParams = FrameLayout.LayoutParams(dp(11f), dp(11f), Gravity.TOP or Gravity.END)
        })
        navRail.addView(avatarBtn)
    }

    private fun createNavRailButton(id: Long, iconRes: Int, showUnreadDot: Boolean): FrameLayout {
        val wrapper = FrameLayout(this).apply {
            clipChildren = false
            clipToPadding = false
            layoutParams = LinearLayout.LayoutParams(dp(NAV_WIDTH_DP), dp(44f)).apply {
                bottomMargin = dp(4f)
            }
        }

        // Left active emerald bar (zapfast/Stitch signature indicator)
        val indicator = View(this).apply {
            visibility = View.INVISIBLE
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadii = floatArrayOf(0f, 0f, dp(3f).toFloat(), dp(3f).toFloat(), dp(3f).toFloat(), dp(3f).toFloat(), 0f, 0f)
                setColor(accent)
            }
            layoutParams = FrameLayout.LayoutParams(dp(3.5f), dp(22f), Gravity.START or Gravity.CENTER_VERTICAL)
        }

        val plate = FrameLayout(this).apply {
            isFocusable = true
            isFocusableInTouchMode = false
            isClickable = true
            layoutParams = FrameLayout.LayoutParams(dp(42f), dp(40f), Gravity.CENTER)
            background = createNavPlateBackground(false)
            setOnFocusChangeListener { v, focused ->
                val isActive = id == activeNavTab
                v.background = createNavPlateBackground(isActive)
                val iv = (v as? FrameLayout)?.getChildAt(0) as? ImageView
                iv?.setColorFilter(
                    when {
                        focused -> accentFocus
                        isActive -> accent
                        else -> textSecondary
                    }
                )
                FocusMemoryController.applyFocusAnimation(v, focused, accentColor = accentFocus)
                if (focused) focusMemory.remember(FocusMemoryController.PaneId.NAV_RAIL, id)
            }
            setOnClickListener { handleNavAction(id) }
        }

        val icon = ImageView(this).apply {
            setImageResource(iconRes)
            setColorFilter(textSecondary)
            scaleType = ImageView.ScaleType.FIT_CENTER
            layoutParams = FrameLayout.LayoutParams(dp(22f), dp(22f), Gravity.CENTER)
        }
        plate.addView(icon)

        if (showUnreadDot) {
            plate.addView(View(this).apply {
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(accent)
                    setStroke(dp(1.5f), bgRail)
                }
                layoutParams = FrameLayout.LayoutParams(dp(9f), dp(9f), Gravity.TOP or Gravity.END).apply {
                    topMargin = dp(5f)
                    marginEnd = dp(5f)
                }
            })
        }

        wrapper.addView(indicator)
        wrapper.addView(plate)
        navSlots.add(NavSlot(id, plate, indicator, icon))
        return wrapper
    }

    private fun createNavPlateBackground(active: Boolean): android.graphics.drawable.StateListDrawable {
        val radiusPx = dp(12f).toFloat()
        val strokePx = dp(2f)
        val normal = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = radiusPx
            setColor(if (active) surfaceActive else Color.TRANSPARENT)
        }
        val focused = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = radiusPx
            setColor(if (active) surfaceActive else surfaceHover)
            setStroke(strokePx, accentFocus)
        }
        val insetPx = (strokePx / 2).coerceAtLeast(1)
        val focusedInset = android.graphics.drawable.LayerDrawable(arrayOf(focused)).apply {
            setLayerInset(0, insetPx, insetPx, insetPx, insetPx)
        }
        return android.graphics.drawable.StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_focused), focusedInset)
            addState(intArrayOf(android.R.attr.state_selected), focusedInset)
            addState(intArrayOf(), normal)
        }
    }

    private fun updateNavSelection(activeId: Long) {
        activeNavTab = activeId
        for (slot in navSlots) {
            val active = slot.id == activeId
            slot.indicator.visibility = if (active) View.VISIBLE else View.INVISIBLE
            slot.icon.setColorFilter(
                when {
                    slot.plate.isFocused -> accentFocus
                    active -> accent
                    else -> textSecondary
                }
            )
            slot.plate.background = createNavPlateBackground(active)
        }
    }

    private fun buildChatsContentRow() {
        chatsContentRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f)
        }

        // ---- Pane 2: Chat List Column (296dp, #111B21 dark / #FFFFFF light) ----
        chatPane = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            clipChildren = true
            clipToPadding = true
            setBackgroundColor(bgPanel)
            layoutParams = LinearLayout.LayoutParams(dp(CHAT_LIST_DP), LinearLayout.LayoutParams.MATCH_PARENT)
        }

        // Elevated top controls wrapper so scrolled chat rows never bleed over header/search/chips
        val topControls = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            clipChildren = false
            clipToPadding = false
            setBackgroundColor(surface)
            elevation = dp(6f).toFloat()
            translationZ = dp(6f).toFloat()
        }

        // Chats Header
        val listHeader = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            clipChildren = false
            clipToPadding = false
            setPadding(dp(16f), dp(14f), dp(14f), dp(10f))
        }
        listHeader.addView(TextView(this).apply {
            text = "Chats"
            textSize = 21f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(textPrimary)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        })
        listHeader.addView(createCircleIconButton(R.drawable.ic_add, Color.TRANSPARENT, textSecondary, 34f) {
            openPairingView()
        })
        listHeader.addView(createCircleIconButton(R.drawable.ic_more_vert, Color.TRANSPARENT, textSecondary, 34f) {
            openSettings()
        })
        topControls.addView(listHeader)

        // Rounded Search Pill
        val searchBox = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12f), 0, dp(12f), 0)
            background = FocusMemoryController.createPillBackground(this@TvMainActivity, surface, Color.TRANSPARENT, 0f, accentFocus)
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(36f)).apply {
                setMargins(dp(12f), 0, dp(12f), dp(8f))
            }
        }
        searchBox.addView(ImageView(this).apply {
            setImageResource(R.drawable.ic_search)
            setColorFilter(textSecondary)
            layoutParams = LinearLayout.LayoutParams(dp(18f), dp(18f)).apply { marginEnd = dp(8f) }
        })
        searchInput = EditText(this).apply {
            hint = "Search or start a new chat"
            textSize = 13.5f
            setTextColor(textPrimary)
            setHintTextColor(textSecondary)
            background = null
            isSingleLine = true
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                    pendingSearchRunnable?.let { searchHandler.removeCallbacks(it) }
                    pendingSearchRunnable = null
                    val q = s?.toString()?.trim().orEmpty()
                    if (!demoMode && q.length >= 2 && NativeEngine.isInitialized) {
                        val runnable = Runnable {
                            pendingSearchRunnable = null
                            if (!demoMode && NativeEngine.isInitialized) {
                                NativeEngine.sendCommand(WireCodec.encodeSearchFts(q, null, 50))
                            }
                        }
                        pendingSearchRunnable = runnable
                        searchHandler.postDelayed(runnable, SEARCH_DEBOUNCE_MS)
                    } else {
                        lastSearchHits = emptyList()
                        lastSearchHitChatIds = emptySet()
                    }
                    applyChatFilter()
                }
                override fun afterTextChanged(s: Editable?) = Unit
            })
        }
        searchBox.addView(searchInput)
        topControls.addView(searchBox)

        // Filter Chips Row (All, Unread, Fav, Groups)
        filterRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            clipChildren = false
            clipToPadding = false
            setPadding(dp(14f), dp(4f), dp(14f), dp(10f))
        }
        listOf("All", "Unread", "Fav", "Groups").forEachIndexed { idx, label ->
            val chip = TextView(this).apply {
                text = label
                textSize = 12.5f
                setTypeface(typeface, Typeface.BOLD)
                setPadding(dp(13f), dp(5f), dp(13f), dp(5f))
                isFocusable = true
                isFocusableInTouchMode = false
                isClickable = true
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { marginEnd = dp(6f) }
                setOnFocusChangeListener { v, focused ->
                    FocusMemoryController.applyFocusAnimation(v, focused, accentColor = accentFocus)
                    if (focused) focusMemory.remember(FocusMemoryController.PaneId.FILTER_CHIPS, idx.toLong())
                }
                setOnClickListener {
                    activeFilter = label
                    updateFilterChipStyles()
                    applyChatFilter()
                }
            }
            filterChips[label] = chip
            filterRow.addView(chip)
        }
        topControls.addView(filterRow)
        chatPane.addView(topControls)

        // Chat List RecyclerView
        chatAdapter = ChatListAdapter(
            focusMemory = focusMemory,
            onChatSelected = { chat -> selectChat(chat) },
            onChatLongPressed = { chat -> showChatContextMenu(chat) }
        ).apply {
            isLightTheme = this@TvMainActivity.isLightTheme
        }
        chatRecycler = RecyclerView(this).apply {
            layoutManager = LinearLayoutManager(this@TvMainActivity).apply {
                initialPrefetchItemCount = 6
            }
            setHasFixedSize(true)
            setItemViewCacheSize(8)
            clipChildren = true
            clipToPadding = true
            setPadding(dp(8f), dp(4f), dp(8f), dp(10f))
            adapter = chatAdapter
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f).apply {
                topMargin = dp(4f)
            }
            addOnScrollListener(object : RecyclerView.OnScrollListener() {
                override fun onScrollStateChanged(recyclerView: RecyclerView, newState: Int) {
                    chatAdapter.deferHeavyRendering = newState != RecyclerView.SCROLL_STATE_IDLE
                }
            })
        }
        chatPane.addView(chatRecycler)

        // Subtle 1dp vertical separator between chat list and conversation workspace
        val listDivider = View(this).apply {
            setBackgroundColor(divider)
            layoutParams = LinearLayout.LayoutParams(dp(1f), LinearLayout.LayoutParams.MATCH_PARENT)
        }

        // ---- Pane 3: Conversation Workspace (with tiled doodle wallpaper!) ----
        val messagePane = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            clipChildren = false
            clipToPadding = false
            background = FocusMemoryController.createDoodleBackground(this@TvMainActivity, isLightTheme)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f)
        }

        // Conversation Header (#202C33 dark / #FFFFFF light)
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(surface)
            elevation = dp(6f).toFloat()
            translationZ = dp(6f).toFloat()
            setPadding(dp(14f), dp(9f), dp(12f), dp(9f))
        }
        headerAvatar = TextView(this).apply {
            text = "FL"
            textSize = 14f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.parseColor("#005C4B"))
            }
            layoutParams = LinearLayout.LayoutParams(dp(38f), dp(38f)).apply {
                marginEnd = dp(10f)
            }
        }
        header.addView(headerAvatar)

        val headerTextCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        messageHeaderTitle = TextView(this).apply {
            textSize = 17f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(textPrimary)
            isSingleLine = true
        }
        messageHeaderSubtitle = TextView(this).apply {
            textSize = 11.5f
            setTextColor(accent)
            isSingleLine = true
        }
        headerTextCol.addView(messageHeaderTitle)
        headerTextCol.addView(messageHeaderSubtitle)
        header.addView(headerTextCol)

        headerCallActions = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(createHeaderPillButton(R.drawable.ic_video, "Video") { launchCall(true) })
            addView(createHeaderPillButton(R.drawable.ic_nav_call, "Call") { launchCall(false) })
        }
        header.addView(headerCallActions)
        header.addView(createCircleIconButton(R.drawable.ic_search, Color.TRANSPARENT, textSecondary, 34f) {
            searchInput.requestFocus()
        })
        messagePane.addView(header)

        // Hairline under header
        messagePane.addView(View(this).apply {
            setBackgroundColor(divider)
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(1f))
        })

        // Voice Mini-Bar (zapfast voice_bar.rs)
        voiceMiniBar = VoiceMiniBar(this).apply {
            applyTheme(isLightTheme)
            visibility = View.GONE
            elevation = dp(6f).toFloat()
            translationZ = dp(6f).toFloat()
            setSpeedLabel(VOICE_SPEED_LABELS[activeVoiceSpeedIndex])
            onPlayPauseClick = { toggleVoicePlayPause() }
            onSpeedClick = { cycleVoiceSpeed() }
            onStopClick = { stopVoicePlayback() }
        }
        messagePane.addView(voiceMiniBar)

        // Message Timeline RecyclerView
        timelineAdapter = MessageTimelineAdapter(
            focusMemory = focusMemory,
            onMessageClicked = { msg -> handleMessageClick(msg) },
            onMessageLongPressed = { msg, _ -> openMessageActionOverlay(msg) }
        ).apply {
            isLightTheme = this@TvMainActivity.isLightTheme
        }
        timelineRecycler = RecyclerView(this).apply {
            layoutManager = LinearLayoutManager(this@TvMainActivity).apply {
                stackFromEnd = true
                initialPrefetchItemCount = 6
            }
            setHasFixedSize(true)
            setItemViewCacheSize(8)
            clipChildren = true
            clipToPadding = true
            setPadding(dp(16f), dp(12f), dp(16f), dp(12f))
            adapter = timelineAdapter
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f)
            addOnScrollListener(object : RecyclerView.OnScrollListener() {
                override fun onScrollStateChanged(recyclerView: RecyclerView, newState: Int) {
                    timelineAdapter.deferMediaPreviews = newState != RecyclerView.SCROLL_STATE_IDLE
                }
            })
        }
        messagePane.addView(timelineRecycler)

        // Dismissible Quoted-Reply Banner
        replyBanner = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
            setBackgroundColor(surfaceBanner)
            setPadding(dp(12f), dp(6f), dp(8f), dp(6f))
        }
        replyBanner.addView(View(this).apply {
            setBackgroundColor(accent)
            layoutParams = LinearLayout.LayoutParams(dp(3f), dp(28f)).apply { marginEnd = dp(10f) }
        })
        val replyCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        replyBannerSender = TextView(this).apply {
            textSize = 11.5f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(accent)
        }
        replyBannerText = TextView(this).apply {
            textSize = 12.5f
            setTextColor(textSecondary)
            isSingleLine = true
        }
        replyCol.addView(replyBannerSender)
        replyCol.addView(replyBannerText)
        replyBanner.addView(replyCol)
        replyBanner.addView(createCircleIconButton(R.drawable.ic_close, Color.TRANSPARENT, textSecondary, 28f) {
            clearReplyBanner()
        })
        messagePane.addView(replyBanner)

        // Quick-Reply Bar (Stitch Screen 1)
        quickReplyBar = QuickReplyBar(
            context = this,
            focusMemory = focusMemory,
            onReplySelected = { text -> sendMessage(text) }
        ).apply {
            applyTheme(isLightTheme)
            setBackgroundColor(surface)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        messagePane.addView(quickReplyBar)

        // Pill Composer Bar (#202C33 dark / #FFFFFF light)
        val composerRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(surface)
            setPadding(dp(10f), dp(8f), dp(10f), dp(8f))
        }
        composerRow.addView(createCircleIconButton(R.drawable.ic_emoji, Color.TRANSPARENT, textSecondary, 36f) {
            toggleEmojiDrawer(emojiDrawer.visibility != View.VISIBLE)
        })
        composerRow.addView(createCircleIconButton(R.drawable.ic_keyboard, Color.TRANSPARENT, textSecondary, 36f) {
            toggleDpadKeyboard(dpadKeyboard.visibility != View.VISIBLE)
        })

        composerInput = EditText(this).apply {
            hint = "Type a message"
            textSize = 14.5f
            setTextColor(textPrimary)
            setHintTextColor(textSecondary)
            privateImeOptions = "horizontalAlignment=right"
            imeOptions = EditorInfo.IME_ACTION_SEND or EditorInfo.IME_FLAG_NO_EXTRACT_UI
            isSingleLine = true
            setPadding(dp(16f), dp(8f), dp(16f), dp(8f))
            background = FocusMemoryController.createPillBackground(this@TvMainActivity, surfaceHover, Color.TRANSPARENT, 0f, accentFocus)
            layoutParams = LinearLayout.LayoutParams(0, dp(38f), 1f).apply {
                marginStart = dp(6f)
                marginEnd = dp(8f)
            }
            setOnEditorActionListener { _, actionId, _ ->
                if (actionId == EditorInfo.IME_ACTION_SEND) {
                    sendComposerText()
                    true
                } else false
            }
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                    val hasText = !s.isNullOrBlank()
                    composerActionIcon.setImageResource(if (hasText) R.drawable.ic_send else R.drawable.ic_mic)
                    if (!suppressDraftSave) {
                        val cid = activeChatId
                        if (cid != null) {
                            val draft = s?.toString().orEmpty()
                            if (draft.isEmpty()) draftsByChat.remove(cid)
                            else draftsByChat[cid] = draft
                        }
                    }
                }
                override fun afterTextChanged(s: Editable?) = Unit
            })
        }
        composerRow.addView(composerInput)

        // Circular Emerald Mic / Send CTA Button
        val actionBtn = FrameLayout(this).apply {
            isFocusable = true
            isFocusableInTouchMode = false
            isClickable = true
            background = FocusMemoryController.createPillBackground(
                this@TvMainActivity, accent, Color.TRANSPARENT, 0f, accentFocus
            )
            layoutParams = LinearLayout.LayoutParams(dp(38f), dp(38f))
            setOnFocusChangeListener { v, focused ->
                FocusMemoryController.applyFocusAnimation(v, focused, accentColor = accentFocus)
            }
            setOnClickListener {
                if (composerInput.text.isNullOrBlank()) launchVoiceDictation()
                else sendComposerText()
            }
        }
        composerActionIcon = ImageView(this).apply {
            setImageResource(R.drawable.ic_mic)
            setColorFilter(if (isLightTheme) Color.WHITE else Color.parseColor("#111B21"))
            layoutParams = FrameLayout.LayoutParams(dp(20f), dp(20f), Gravity.CENTER)
        }
        actionBtn.addView(composerActionIcon)
        composerRow.addView(actionBtn)

        messagePane.addView(composerRow)

        chatsContentRow.addView(chatPane)
        chatsContentRow.addView(listDivider)
        chatsContentRow.addView(messagePane)
    }

    private fun createCircleIconButton(
        iconRes: Int,
        fillColor: Int,
        tintColor: Int,
        sizeDp: Float,
        onClick: () -> Unit
    ): FrameLayout {
        val btn = FrameLayout(this).apply {
            isFocusable = true
            isFocusableInTouchMode = false
            isClickable = true
            background = FocusMemoryController.createPillBackground(
                this@TvMainActivity, fillColor, Color.TRANSPARENT, 0f, accentFocus
            )
            layoutParams = LinearLayout.LayoutParams(dp(sizeDp), dp(sizeDp)).apply {
                marginStart = dp(2f)
            }
            setOnFocusChangeListener { v, focused ->
                FocusMemoryController.applyFocusAnimation(v, focused, accentColor = accentFocus)
            }
            setOnClickListener { onClick() }
        }
        btn.addView(ImageView(this).apply {
            setImageResource(iconRes)
            setColorFilter(tintColor)
            scaleType = ImageView.ScaleType.FIT_CENTER
            layoutParams = FrameLayout.LayoutParams(dp(20f), dp(20f), Gravity.CENTER)
        })
        return btn
    }

    private fun createHeaderPillButton(iconRes: Int, label: String, onClick: () -> Unit): LinearLayout {
        return LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            isFocusable = true
            isFocusableInTouchMode = false
            isClickable = true
            setPadding(dp(12f), dp(6f), dp(12f), dp(6f))
            background = FocusMemoryController.createPillBackground(
                this@TvMainActivity, surfaceHover, divider, 1f, accentFocus
            )
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                marginStart = dp(6f)
            }
            addView(ImageView(this@TvMainActivity).apply {
                setImageResource(iconRes)
                setColorFilter(accent)
                layoutParams = LinearLayout.LayoutParams(dp(17f), dp(17f)).apply { marginEnd = dp(5f) }
            })
            addView(TextView(this@TvMainActivity).apply {
                text = label
                textSize = 12.5f
                setTypeface(typeface, Typeface.BOLD)
                setTextColor(textPrimary)
            })
            setOnFocusChangeListener { v, focused ->
                FocusMemoryController.applyFocusAnimation(v, focused, accentColor = accentFocus)
            }
            setOnClickListener { onClick() }
        }
    }

    private fun updateFilterChipStyles() {
        for ((label, chip) in filterChips) {
            val active = label == activeFilter
            chip.setTextColor(if (active) accent else textSecondary)
            chip.background = FocusMemoryController.createPillBackground(
                this,
                if (active) accentSoft else surface,
                if (active) Color.TRANSPARENT else divider,
                1f,
                accentFocus
            )
        }
    }

    private fun handleNavAction(id: Long) {
        when (id) {
            NAV_CHATS -> {
                updateNavSelection(NAV_CHATS)
                chatsContentRow.visibility = View.VISIBLE
                callsPanel.visibility = View.GONE
                updatesPanel.visibility = View.GONE
                activeFilter = "All"
                updateFilterChipStyles()
                applyChatFilter()
                restoreChatFocus()
            }
            NAV_CALLS -> {
                updateNavSelection(NAV_CALLS)
                chatsContentRow.visibility = View.GONE
                updatesPanel.visibility = View.GONE
                callsPanel.visibility = View.VISIBLE
                callsPanel.requestFocus()
            }
            NAV_UPDATES -> {
                updateNavSelection(NAV_UPDATES)
                chatsContentRow.visibility = View.GONE
                callsPanel.visibility = View.GONE
                updatesPanel.visibility = View.VISIBLE
                if (!demoMode && NativeEngine.isInitialized) {
                    NativeEngine.sendCommand(WireCodec.encodeLoadMessages("status@broadcast", null, 30))
                }
                updatesPanel.requestFocus()
            }
            NAV_COMMUNITIES -> {
                updateNavSelection(NAV_CHATS)
                chatsContentRow.visibility = View.VISIBLE
                callsPanel.visibility = View.GONE
                updatesPanel.visibility = View.GONE
                activeFilter = "Groups"
                updateFilterChipStyles()
                applyChatFilter()
            }
            NAV_STARRED -> {
                // Starred-messages view is not implemented yet.
                Toast.makeText(this, "Starred messages are not available yet", Toast.LENGTH_SHORT).show()
            }
            NAV_LOCKED -> openLockedChatsWithPin()
            NAV_SETTINGS -> openSettings()
            NAV_LINK -> openPairingView()
        }
    }

    private fun openSettings() {
        refreshSettings()
        settingsPanel.visibility = View.VISIBLE
        settingsPanel.requestInitialFocus()
    }

    private fun refreshSettings() {
        renderSettingsState()
        refreshCacheSizeAsync()
    }

    private fun renderSettingsState() {
        if (!::settingsPanel.isInitialized) return
        settingsPanel.render(
            SettingsPanel.State(
                activeAccountLabel = "Account ${activeAccountSlot + 1} • ${if (demoMode) "Demo Mode" else connectionStatusLabel}",
                isLightTheme = isLightTheme,
                languageCode = activeLanguage,
                backgroundSyncEnabled = backgroundSyncEnabled,
                hideNotificationPreview = hideNotificationPreview,
                pinLockEnabled = pinLockEnabled,
                experimentalGroupCalls = experimentalGroupCalls,
                demoMode = demoMode,
                cacheSizeLabel = cachedCacheSizeLabel
            )
        )
    }

    private fun refreshCacheSizeAsync() {
        if (cacheSizeCalcInFlight) return
        cacheSizeCalcInFlight = true
        val dir = cacheDir
        lifecycleScope.launch(Dispatchers.IO) {
            val cacheMb = runCatching {
                dir.walkTopDown().filter { it.isFile }.sumOf { it.length() } / (1024.0 * 1024.0)
            }.getOrDefault(0.0)
            val label = String.format(Locale.US, "%.1f MB used", cacheMb)
            withContext(Dispatchers.Main) {
                cacheSizeCalcInFlight = false
                if (isFinishing || isDestroyed) return@withContext
                if (label != cachedCacheSizeLabel) {
                    cachedCacheSizeLabel = label
                    renderSettingsState()
                }
            }
        }
    }

    private fun openPairingView(requestRefresh: Boolean = true) {
        val wasVisible = pairingView.visibility == View.VISIBLE
        pairingView.visibility = View.VISIBLE
        if (demoMode) {
            pairingView.updateQrCode("https://wa.me/settings/linked_devices#ferroustv-session")
        } else if (requestRefresh && NativeEngine.isInitialized) {
            NativeEngine.sendCommand(WireCodec.encodeStartQrPairing())
        }
        if (!wasVisible) {
            pairingView.requestInitialFocus()
        }
    }

    private fun showAccountSwitcher() {
        val accounts = listOf(
            AccountSwitcherDialog.AccountEntry(0, "Personal", "+1 ••• 0142", "P", 3),
            AccountSwitcherDialog.AccountEntry(1, "Family TV", "+1 ••• 0198", "F", 1)
        )
        AccountSwitcherDialog(
            context = this,
            accounts = accounts,
            activeSlot = activeAccountSlot,
            onSwitchAccount = { slot ->
                activeAccountSlot = slot
                prefs.edit().putInt(KEY_ACTIVE_SLOT, activeAccountSlot).apply()
                val name = accounts.firstOrNull { it.slot == slot }?.displayName ?: "Account"
                Toast.makeText(this, "Switched to $name", Toast.LENGTH_SHORT).show()
            },
            onLinkAnotherAccount = { openPairingView() },
            isLightTheme = isLightTheme
        ).show()
    }

    private fun openLockedChatsWithPin() {
        if (!pinLockEnabled) {
            Toast.makeText(this, "Set a 4-digit PIN in Settings first", Toast.LENGTH_SHORT).show()
            return
        }
        // The core verifies the PIN; the dialog must not dismiss on its own.
        // AppLockState(locked = false) is the only proof of a correct PIN.
        PinLockDialog(
            context = this,
            title = "Locked Chats",
            isLightTheme = isLightTheme,
            verifyPin = { entered ->
                if (NativeEngine.isInitialized) {
                    NativeEngine.sendCommand(WireCodec.encodeUnlockAppPin(entered))
                }
                false
            },
            onSuccess = { /* dismissed by AppLockState(locked = false) */ }
        ).show()
    }

    private fun openPinSetupDialog() {
        val isChange = pinLockEnabled
        if (isChange) {
            // Collects the current PIN only. The core verifies it in
            // handle_set_app_pin_with_current and emits ErrorToast on mismatch.
            PinLockDialog(
                context = this,
                title = "Current 4-Digit PIN",
                subtitle = "Enter your current PIN to change it",
                isLightTheme = isLightTheme,
                verifyPin = { true },
                onSuccess = { currentPin -> promptNewPinWithConfirmation(currentPin) }
            ).show()
        } else {
            promptNewPinWithConfirmation("")
        }
    }

    private fun promptNewPinWithConfirmation(currentPin: String) {
        PinLockDialog(
            context = this,
            title = "Set 4-Digit PIN",
            subtitle = "Enter a new 4-digit PIN",
            isLightTheme = isLightTheme,
            verifyPin = { true },
            onSuccess = { firstEntry ->
                PinLockDialog(
                    context = this,
                    title = "Confirm 4-Digit PIN",
                    subtitle = "Re-enter the new PIN to confirm",
                    isLightTheme = isLightTheme,
                    verifyPin = { confirmEntry -> confirmEntry == firstEntry },
                    onSuccess = { confirmedPin ->
                        if (NativeEngine.isInitialized) {
                            NativeEngine.sendCommand(
                                WireCodec.encodeSetAppPin(
                                    currentPin.ifEmpty { null },
                                    confirmedPin.ifEmpty { null }
                                )
                            )
                        }
                        Toast.makeText(this, "Checking PIN…", Toast.LENGTH_SHORT).show()
                    }
                ).show()
            }
        ).show()
    }

    private fun toggleDpadKeyboard(show: Boolean) {
        dpadKeyboard.visibility = if (show) View.VISIBLE else View.GONE
        if (show) {
            emojiDrawer.visibility = View.GONE
            dpadKeyboard.focusFirstKey()
        } else {
            composerInput.requestFocus()
        }
    }

    private fun toggleEmojiDrawer(show: Boolean) {
        emojiDrawer.visibility = if (show) View.VISIBLE else View.GONE
        if (show) {
            dpadKeyboard.visibility = View.GONE
            emojiDrawer.post {
                if (!emojiDrawer.requestFocus(View.FOCUS_DOWN)) {
                    emojiDrawer.requestFocus()
                }
            }
        } else {
            reactingTargetMessage = null
            composerInput.requestFocus()
        }
    }

    private fun launchVoiceDictation() {
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_PROMPT, "Speak your message")
        }
        try {
            voiceDictationLauncher.launch(intent)
        } catch (_: Exception) {
            Toast.makeText(this, "Voice dictation not available on this TV", Toast.LENGTH_SHORT).show()
        }
    }

    private fun launchCall(video: Boolean) {
        val caller = sampleChats.firstOrNull { it.chatId == activeChatId }?.displayName ?: "Contact"
        launchCallWithTarget(caller, video)
    }

    private fun launchCallWithTarget(caller: String, video: Boolean) {
        val needed = mutableListOf<String>()
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            needed.add(Manifest.permission.RECORD_AUDIO)
        }
        if (video && ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            needed.add(Manifest.permission.CAMERA)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED
        ) {
            needed.add(Manifest.permission.BLUETOOTH_CONNECT)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            needed.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        if (needed.isNotEmpty()) {
            pendingCallTarget = caller to video
            callPermissionsLauncher.launch(needed.toTypedArray())
            return
        }
        launchCallServiceAndActivity(caller, video)
    }

    private fun launchCallServiceAndActivity(caller: String, video: Boolean) {
        ContextCompat.startForegroundService(
            this,
            Intent(this, FerrousTvCallService::class.java).apply {
                putExtra(CallActivity.EXTRA_CALLER_NAME, caller)
                putExtra(FerrousTvCallService.EXTRA_VIDEO_CALL, video)
            }
        )
        startActivity(Intent(this, CallActivity::class.java).apply {
            putExtra(CallActivity.EXTRA_CALLER_NAME, caller)
            putExtra(CallActivity.EXTRA_CALL_STATE, if (video) "Video call" else "Voice call")
        })
    }

    private fun handleMessageClick(msg: MessageTimelineAdapter.MessageItem) {
        when (msg.mediaKind) {
            MessageTimelineAdapter.MediaKind.VOICE_NOTE -> {
                if (msg.mediaPath.isNullOrBlank() && !demoMode && NativeEngine.isInitialized) {
                    val chatId = activeChatId ?: return
                    pendingVoicePlayId = msg.msgId
                    NativeEngine.sendCommand(WireCodec.encodeDownloadMedia(chatId, msg.msgId, manual = true))
                    Toast.makeText(this, "Downloading…", Toast.LENGTH_SHORT).show()
                } else {
                    playVoiceNote(msg)
                }
            }
            MessageTimelineAdapter.MediaKind.IMAGE,
            MessageTimelineAdapter.MediaKind.VIDEO,
            MessageTimelineAdapter.MediaKind.STICKER,
            MessageTimelineAdapter.MediaKind.DOCUMENT -> {
                if (msg.mediaPath.isNullOrBlank() && !demoMode && NativeEngine.isInitialized) {
                    val chatId = activeChatId ?: return
                    pendingMediaOpenId = msg.msgId
                    NativeEngine.sendCommand(WireCodec.encodeDownloadMedia(chatId, msg.msgId, manual = true))
                    Toast.makeText(this, "Downloading…", Toast.LENGTH_SHORT).show()
                } else {
                    openMediaIfPresent(msg)
                }
            }
            else -> openMessageActionOverlay(msg)
        }
    }

    private fun ensureVoicePlayer(): ExoPlayer {
        voicePlayer?.let { return it }
        return ExoPlayer.Builder(this).build().also { player ->
            player.addListener(object : Player.Listener {
                override fun onPlaybackStateChanged(playbackState: Int) {
                    if (!activeVoiceHasMedia) return
                    when (playbackState) {
                        Player.STATE_READY -> {
                            val totalMs = player.duration.takeIf { it > 0L } ?: activeVoiceDurationMs
                            val posMs = player.currentPosition.coerceAtLeast(0L)
                            val fraction = if (totalMs > 0L) posMs.toFloat() / totalMs.toFloat() else 0f
                            voiceMiniBar.updateProgress(
                                "${formatDurationMs(posMs)} / ${formatDurationMs(totalMs)}",
                                fraction,
                                player.isPlaying
                            )
                        }
                        Player.STATE_ENDED -> {
                            voiceHandler.removeCallbacks(voiceProgressRunnable)
                            (application as? FerrousTvApp)?.audioFocusBridge?.abandonFocus()
                            val totalMs = player.duration.takeIf { it > 0L } ?: activeVoiceDurationMs
                            voiceMiniBar.updateProgress(
                                "${formatDurationMs(totalMs)} / ${formatDurationMs(totalMs)}",
                                1f,
                                false
                            )
                        }
                        else -> Unit
                    }
                }

                override fun onIsPlayingChanged(isPlaying: Boolean) {
                    if (!activeVoiceHasMedia) return
                    voiceHandler.removeCallbacks(voiceProgressRunnable)
                    val totalMs = player.duration.takeIf { it > 0L } ?: activeVoiceDurationMs
                    val posMs = player.currentPosition.coerceAtLeast(0L)
                    val fraction = if (totalMs > 0L) posMs.toFloat() / totalMs.toFloat() else 0f
                    voiceMiniBar.updateProgress(
                        "${formatDurationMs(posMs)} / ${formatDurationMs(totalMs)}",
                        fraction,
                        isPlaying
                    )
                    if (isPlaying) {
                        voiceHandler.postDelayed(voiceProgressRunnable, VOICE_PROGRESS_INTERVAL_MS)
                    }
                }

                override fun onPlayerError(error: PlaybackException) {
                    Log.w(TAG, "Voice note playback error: ${error.errorCodeName}", error)
                    stopVoicePlayback()
                    Toast.makeText(
                        this@TvMainActivity,
                        "Unable to play voice note (${error.errorCodeName})",
                        Toast.LENGTH_SHORT
                    ).show()
                }
            })
            voicePlayer = player
        }
    }

    private fun playVoiceNote(msg: MessageTimelineAdapter.MessageItem) {
        val rawPath = msg.mediaPath
        if (!rawPath.isNullOrBlank() && !rawPath.contains("://") && !File(rawPath).exists()) {
            val chatId = activeChatId
            if (!demoMode && NativeEngine.isInitialized && chatId != null) {
                pendingVoicePlayId = msg.msgId
                NativeEngine.sendCommand(WireCodec.encodeDownloadMedia(chatId, msg.msgId, manual = true))
                Toast.makeText(this, "File missing — re-downloading…", Toast.LENGTH_SHORT).show()
            } else {
                Toast.makeText(this, "Voice note file is not available locally", Toast.LENGTH_SHORT).show()
            }
            return
        }

        voiceHandler.removeCallbacks(voiceProgressRunnable)
        activeVoiceMsgId = msg.msgId
        activeVoiceDurationMs = parseDurationMs(msg.mediaDurationLabel ?: msg.mediaLabel)
        val durationLabel = msg.mediaDurationLabel ?: msg.mediaLabel ?: formatDurationMs(activeVoiceDurationMs)
        val title = "${msg.senderName ?: "Voice message"} • $durationLabel"

        (application as? FerrousTvApp)?.audioFocusBridge?.requestSpeechFocus()
        voiceFallbackElapsedMs = 0L

        if (!rawPath.isNullOrBlank()) {
            activeVoiceHasMedia = true
            voiceFallbackPlaying = false
            val player = ensureVoicePlayer()
            val uri = if (rawPath.contains("://")) Uri.parse(rawPath) else Uri.fromFile(File(rawPath))
            player.setMediaItem(MediaItem.fromUri(uri))
            player.setPlaybackSpeed(VOICE_SPEEDS[activeVoiceSpeedIndex])
            player.playWhenReady = true
            player.prepare()
        } else {
            voicePlayer?.stop()
            voicePlayer?.clearMediaItems()
            activeVoiceHasMedia = false
            voiceFallbackPlaying = true
        }

        voiceMiniBar.setSpeedLabel(VOICE_SPEED_LABELS[activeVoiceSpeedIndex])
        voiceMiniBar.show(
            title = title,
            elapsedText = "0:00 / ${formatDurationMs(activeVoiceDurationMs)}",
            progressFraction = 0f,
            isPlaying = true
        )
        voiceHandler.postDelayed(voiceProgressRunnable, VOICE_PROGRESS_INTERVAL_MS)
    }

    private fun toggleVoicePlayPause() {
        if (voiceMiniBar.visibility != View.VISIBLE) return
        if (activeVoiceHasMedia) {
            val player = voicePlayer ?: return
            if (player.isPlaying) {
                player.pause()
                (application as? FerrousTvApp)?.audioFocusBridge?.abandonFocus()
                voiceHandler.removeCallbacks(voiceProgressRunnable)
            } else {
                if (player.playbackState == Player.STATE_ENDED) {
                    player.seekTo(0L)
                }
                (application as? FerrousTvApp)?.audioFocusBridge?.requestSpeechFocus()
                player.play()
                voiceHandler.removeCallbacks(voiceProgressRunnable)
                voiceHandler.postDelayed(voiceProgressRunnable, VOICE_PROGRESS_INTERVAL_MS)
            }
        } else {
            if (voiceFallbackPlaying) {
                voiceFallbackPlaying = false
                (application as? FerrousTvApp)?.audioFocusBridge?.abandonFocus()
                voiceHandler.removeCallbacks(voiceProgressRunnable)
            } else {
                if (voiceFallbackElapsedMs >= activeVoiceDurationMs) {
                    voiceFallbackElapsedMs = 0L
                }
                (application as? FerrousTvApp)?.audioFocusBridge?.requestSpeechFocus()
                voiceFallbackPlaying = true
                voiceHandler.removeCallbacks(voiceProgressRunnable)
                voiceHandler.postDelayed(voiceProgressRunnable, VOICE_PROGRESS_INTERVAL_MS)
            }
            val fraction = if (activeVoiceDurationMs > 0L) {
                voiceFallbackElapsedMs.toFloat() / activeVoiceDurationMs.toFloat()
            } else 0f
            voiceMiniBar.updateProgress(
                "${formatDurationMs(voiceFallbackElapsedMs)} / ${formatDurationMs(activeVoiceDurationMs)}",
                fraction,
                voiceFallbackPlaying
            )
        }
    }

    private fun cycleVoiceSpeed() {
        activeVoiceSpeedIndex = (activeVoiceSpeedIndex + 1) % VOICE_SPEEDS.size
        voicePlayer?.setPlaybackSpeed(VOICE_SPEEDS[activeVoiceSpeedIndex])
        voiceMiniBar.setSpeedLabel(VOICE_SPEED_LABELS[activeVoiceSpeedIndex])
    }

    private fun stopVoicePlayback() {
        voiceHandler.removeCallbacks(voiceProgressRunnable)
        voicePlayer?.stop()
        voicePlayer?.clearMediaItems()
        activeVoiceMsgId = null
        activeVoiceHasMedia = false
        voiceFallbackPlaying = false
        voiceFallbackElapsedMs = 0L
        (application as? FerrousTvApp)?.audioFocusBridge?.abandonFocus()
        if (::voiceMiniBar.isInitialized) {
            voiceMiniBar.hide()
        }
    }

    private fun parseDurationMs(label: String?): Long {
        if (label.isNullOrBlank()) return DEFAULT_VOICE_DURATION_MS
        val parts = label.trim().split(":").mapNotNull { it.toLongOrNull() }
        return when (parts.size) {
            2 -> ((parts[0] * 60L) + parts[1]).coerceAtLeast(1L) * 1000L
            3 -> ((parts[0] * 3600L) + (parts[1] * 60L) + parts[2]).coerceAtLeast(1L) * 1000L
            else -> DEFAULT_VOICE_DURATION_MS
        }
    }

    private fun formatDurationMs(ms: Long): String {
        val totalSec = (ms.coerceAtLeast(0L) / 1000L)
        val minutes = totalSec / 60L
        val seconds = totalSec % 60L
        return String.format("%d:%02d", minutes, seconds)
    }

    private fun openMediaIfPresent(msg: MessageTimelineAdapter.MessageItem) {
        val rawPath = msg.mediaPath?.takeIf { it.isNotBlank() }
        if (rawPath != null && !rawPath.contains("://") && !File(rawPath).exists()) {
            val chatId = activeChatId
            if (!demoMode && NativeEngine.isInitialized && chatId != null) {
                pendingMediaOpenId = msg.msgId
                NativeEngine.sendCommand(WireCodec.encodeDownloadMedia(chatId, msg.msgId, manual = true))
                Toast.makeText(this, "File missing — re-downloading…", Toast.LENGTH_SHORT).show()
            } else {
                Toast.makeText(this, "Media file is not available locally", Toast.LENGTH_SHORT).show()
            }
            return
        }
        if (msg.mediaKind == MessageTimelineAdapter.MediaKind.DOCUMENT) {
            val file = rawPath?.takeIf { !it.contains("://") }?.let { File(it) }
            val contentUri = when {
                file != null -> FileProvider.getUriForFile(this, "${packageName}.fileprovider", file)
                rawPath != null -> Uri.parse(rawPath)
                else -> null
            }
            if (contentUri == null) {
                Toast.makeText(this, "Document is not available locally", Toast.LENGTH_SHORT).show()
                return
            }
            val ext = (file?.extension?.takeIf { it.isNotBlank() }
                ?: msg.mediaLabel?.substringAfterLast('.', ""))
                ?.lowercase(Locale.ROOT)
                .orEmpty()
            val mime = if (ext.isNotEmpty()) {
                MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "*/*"
            } else {
                "*/*"
            }
            val viewIntent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(contentUri, mime)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            try {
                startActivity(viewIntent)
            } catch (_: ActivityNotFoundException) {
                Toast.makeText(this, "No app installed to open this document", Toast.LENGTH_SHORT).show()
            }
            return
        }
        val uriString = rawPath?.let { path ->
            if (path.contains("://")) path else Uri.fromFile(File(path)).toString()
        }
        startActivity(Intent(this, MediaViewerActivity::class.java).apply {
            putExtra(MediaViewerActivity.EXTRA_SENDER_NAME, msg.senderName ?: messageHeaderTitle.text.toString())
            putExtra(MediaViewerActivity.EXTRA_CAPTION, msg.text)
            putExtra(MediaViewerActivity.EXTRA_IS_VIDEO, msg.mediaKind == MessageTimelineAdapter.MediaKind.VIDEO)
            if (uriString != null) {
                putExtra(MediaViewerActivity.EXTRA_MEDIA_URI, uriString)
            }
            if (rawPath != null &&
                msg.mediaKind != MessageTimelineAdapter.MediaKind.VIDEO &&
                msg.mediaKind != MessageTimelineAdapter.MediaKind.DOCUMENT
            ) {
                putExtra(MediaViewerActivity.EXTRA_POSTER_PATH, rawPath)
            }
        })
    }

    private fun openMessageActionOverlay(msg: MessageTimelineAdapter.MessageItem) {
        actionTargetMessage = msg
        actionOverlay.show(
            messageText = msg.text,
            senderLabel = if (msg.isOutgoing) "You" else msg.senderName,
            timeText = msg.timestampLabel,
            isOutgoing = msg.isOutgoing,
            isStarred = msg.isStarred,
            isPinned = false,
            canEdit = msg.isOutgoing
        )
    }

    private fun handleMessageOverlayAction(msg: MessageTimelineAdapter.MessageItem, actionId: String) {
        when (actionId) {
            MessageActionOverlay.ACTION_REPLY -> {
                replyingTo = msg
                replyBannerSender.text = if (msg.isOutgoing) "Replying to You" else "Replying to ${msg.senderName ?: "Contact"}"
                replyBannerText.text = SpanFormatter.format(
                    this,
                    msg.text,
                    msg.spans,
                    accentColor = accent,
                    quoteColor = accent
                )
                replyBanner.visibility = View.VISIBLE
                composerInput.requestFocus()
            }
            MessageActionOverlay.ACTION_FORWARD ->
                Toast.makeText(this, "Forwarding is not available yet", Toast.LENGTH_SHORT).show()
            MessageActionOverlay.ACTION_STAR -> toggleStar(msg)
            MessageActionOverlay.ACTION_PIN ->
                Toast.makeText(this, "Message pinning is not available yet", Toast.LENGTH_SHORT).show()
            MessageActionOverlay.ACTION_EDIT -> {
                editingMessageId = msg.msgId
                replyingTo = null
                replyBannerSender.text = "Editing message"
                replyBannerText.text = msg.text
                replyBanner.visibility = View.VISIBLE
                composerInput.setText(msg.text)
                composerInput.setSelection(composerInput.text?.length ?: 0)
                composerInput.requestFocus()
            }
            MessageActionOverlay.ACTION_INFO -> Toast.makeText(this, "Sent ${msg.timestampLabel} • ${msg.deliveryStatus}", Toast.LENGTH_SHORT).show()
            MessageActionOverlay.ACTION_DELETE -> deleteMessage(msg)
        }
    }

    private fun clearReplyBanner() {
        replyingTo = null
        editingMessageId = null
        replyBanner.visibility = View.GONE
    }

    private fun showChatContextMenu(chat: ChatListAdapter.ChatItem) {
        val options = arrayOf(
            if (chat.isPinned) "Unpin chat" else "Pin chat",
            if (chat.isMuted) "Unmute chat" else "Mute chat",
            if (chat.isFavorite) "Remove favorite" else "Add to favorites",
            "Mark as read"
        )
        AlertDialog.Builder(this)
            .setTitle(chat.displayName)
            .setItems(options) { _, which ->
                val idx = sampleChats.indexOfFirst { it.chatId == chat.chatId }
                if (idx < 0) return@setItems
                val current = sampleChats[idx]
                val updated = when (which) {
                    0 -> current.copy(isPinned = !current.isPinned)
                    1 -> current.copy(isMuted = !current.isMuted)
                    2 -> current.copy(isFavorite = !current.isFavorite)
                    else -> current.copy(unreadCount = 0)
                }
                sampleChats[idx] = updated
                if (!demoMode && NativeEngine.isInitialized) {
                    when (which) {
                        0 -> NativeEngine.sendCommand(WireCodec.encodeSetPinned(chat.chatId, updated.isPinned))
                        1 -> NativeEngine.sendCommand(
                            WireCodec.encodeSetMuted(chat.chatId, if (updated.isMuted) Long.MAX_VALUE else 0L)
                        )
                        2 -> NativeEngine.sendCommand(WireCodec.encodeSetFavorite(chat.chatId, updated.isFavorite))
                        else -> NativeEngine.sendCommand(WireCodec.encodeMarkRead(chat.chatId, null))
                    }
                }
                applyChatFilter()
            }
            .show()
    }

    private fun addReaction(target: MessageTimelineAdapter.MessageItem, emoji: String) {
        val chatId = activeChatId ?: return
        val list = messagesByChat[chatId] ?: return
        val idx = list.indexOfFirst { it.stableId == target.stableId }
        if (idx < 0) return
        val current = list[idx]
        list[idx] = current.copy(reactions = (current.reactions + emoji).distinct())
        timelineAdapter.submitList(list.toList())
        if (!demoMode && NativeEngine.isInitialized) {
            NativeEngine.sendCommand(WireCodec.encodeReact(chatId, target.msgId, emoji))
        }
    }

    private fun toggleStar(target: MessageTimelineAdapter.MessageItem) {
        val list = messagesByChat[activeChatId] ?: return
        val idx = list.indexOfFirst { it.stableId == target.stableId }
        if (idx < 0) return
        val current = list[idx]
        list[idx] = current.copy(isStarred = !current.isStarred)
        timelineAdapter.submitList(list.toList())
    }

    private fun deleteMessage(target: MessageTimelineAdapter.MessageItem) {
        val chatId = activeChatId ?: return
        val list = messagesByChat[chatId] ?: return
        msgSortOrder.remove(target.msgId)
        if (replyingTo?.msgId == target.msgId || editingMessageId == target.msgId) {
            clearReplyBanner()
        }
        if (target.msgId == pendingMediaOpenId) pendingMediaOpenId = null
        if (target.msgId == pendingVoicePlayId) pendingVoicePlayId = null
        if (target.msgId == activeVoiceMsgId) {
            stopVoicePlayback()
        }
        list.removeAll { it.stableId == target.stableId }
        timelineAdapter.submitList(list.toList())
        if (!demoMode && NativeEngine.isInitialized) {
            NativeEngine.sendCommand(WireCodec.encodeDeleteLocal(chatId, target.msgId))
        }
    }

    private fun insertComposerText(text: CharSequence) {
        val editable = composerInput.text ?: return
        val start = composerInput.selectionStart
        val end = composerInput.selectionEnd
        if (start < 0 || end < 0) {
            editable.append(text)
        } else {
            val lo = minOf(start, end)
            val hi = maxOf(start, end)
            editable.replace(lo, hi, text)
        }
    }

    private fun fnv1a64(input: String): Long {
        var hash = -3750763034362895579L // 0xcbf29ce484222325
        val prime = 1099511628211L       // 0x100000001b3
        for (i in input.indices) {
            hash = hash xor input[i].code.toLong()
            hash *= prime
        }
        return hash
    }

    private fun sendComposerText() {
        val cid = activeChatId ?: return
        val text = composerInput.text?.toString()?.trim().orEmpty()
        if (text.isEmpty()) return
        composerInput.text?.clear()
        draftsByChat.remove(cid)
        if (!demoMode && NativeEngine.isInitialized) {
            NativeEngine.sendCommand(WireCodec.encodeSaveDraft(cid, null))
        }
        sendMessage(text)
    }

    private fun sendMessage(text: String) {
        val chatId = activeChatId ?: return
        if (chatId.endsWith("@newsletter")) {
            Toast.makeText(this, "Channels are read-only", Toast.LENGTH_SHORT).show()
            return
        }
        val list = messagesByChat.getOrPut(chatId) { mutableListOf() }
        val editId = editingMessageId
        if (editId != null) {
            editingMessageId = null
            val idx = list.indexOfFirst { it.msgId == editId }
            if (idx >= 0) {
                list[idx] = list[idx].copy(text = text)
                timelineAdapter.submitList(list.toList())
            }
            clearReplyBanner()
            if (!demoMode && NativeEngine.isInitialized) {
                NativeEngine.sendCommand(WireCodec.encodeEditText(chatId, editId, text))
            }
            return
        }
        val quoted = replyingTo
        val nowId = System.nanoTime()
        val lastSort = list.lastOrNull()?.let { msgSortOrder[it.msgId] }
        val nowSecs = System.currentTimeMillis() / 1000L
        val optTs = maxOf(nowSecs, lastSort?.first ?: 0L)
        val optOrder = if (optTs == lastSort?.first) (lastSort.second + 1L) else 0L
        val newMsg = MessageTimelineAdapter.MessageItem(
            stableId = nowId,
            msgId = "m_$nowId",
            senderName = "You",
            text = text,
            timestampLabel = "Now",
            isOutgoing = true,
            deliveryStatus = if (demoMode) {
                MessageTimelineAdapter.DeliveryStatus.SENT
            } else {
                MessageTimelineAdapter.DeliveryStatus.SENDING
            },
            quotedSender = quoted?.let { if (it.isOutgoing) "You" else it.senderName },
            quotedText = quoted?.text
        )
        msgSortOrder[newMsg.msgId] = optTs to optOrder
        clearReplyBanner()
        list.add(newMsg)
        val snapshot = list.toList()
        timelineAdapter.submitList(snapshot) {
            if (snapshot.isNotEmpty()) timelineRecycler.scrollToPosition(snapshot.lastIndex)
        }
        if (!demoMode && NativeEngine.isInitialized) {
            NativeEngine.sendCommand(WireCodec.encodeSendText(chatId, text, quoted?.msgId, emptyList()))
        }
    }

    private fun selectChat(chat: ChatListAdapter.ChatItem) {
        val previousChatId = activeChatId
        if (previousChatId != null && ::composerInput.isInitialized) {
            val curDraft = composerInput.text?.toString().orEmpty()
            if (curDraft.isEmpty()) draftsByChat.remove(previousChatId)
            else draftsByChat[previousChatId] = curDraft
            if (!demoMode && NativeEngine.isInitialized) {
                NativeEngine.sendCommand(WireCodec.encodeSaveDraft(previousChatId, curDraft.ifEmpty { null }))
            }
        }
        if (previousChatId != chat.chatId) {
            pendingMediaOpenId = null
            pendingVoicePlayId = null
        }
        activeChatId = chat.chatId
        chatAdapter.selectedChatId = chat.chatId
        focusMemory.rememberFocus(FocusMemoryController.PaneId.CHAT_LIST, chat.stableId)
        headerAvatar.text = chat.initials
        (headerAvatar.background as? GradientDrawable)?.setColor(chat.avatarColor)
        messageHeaderTitle.text = chat.displayName
        val isChannel = chat.chatId.endsWith("@newsletter")
        messageHeaderSubtitle.text = when {
            isChannel -> "Channel"
            chat.isOnline -> "online"
            chat.isMuted -> "Muted • End-to-end encrypted"
            else -> "End-to-end encrypted"
        }
        // Channels are broadcast-only: the composer is disabled so the TV never
        // tries to send a message a channel cannot receive.
        if (::composerInput.isInitialized) {
            composerInput.isEnabled = !isChannel
            composerInput.hint = if (isChannel) "Channel updates are read-only" else "Type a message"
        }
        if (::quickReplyBar.isInitialized) {
            quickReplyBar.visibility = if (isChannel) View.GONE else View.VISIBLE
        }
        if (::headerCallActions.isInitialized) {
            headerCallActions.visibility = if (isChannel) View.GONE else View.VISIBLE
        }
        if (::composerInput.isInitialized) {
            suppressDraftSave = true
            val restored = draftsByChat[chat.chatId] ?: chat.draftText.orEmpty()
            composerInput.setText(restored)
            composerInput.setSelection(restored.length)
            suppressDraftSave = false
        }
        val snapshot = messagesByChat[chat.chatId].orEmpty().toList()
        timelineAdapter.submitList(snapshot) {
            if (snapshot.isNotEmpty()) timelineRecycler.scrollToPosition(snapshot.lastIndex)
        }
        if (!demoMode && NativeEngine.isInitialized) {
            NativeEngine.sendCommand(WireCodec.encodeLoadMessages(chat.chatId, null, 50))
            if (chat.unreadCount > 0) {
                NativeEngine.sendCommand(WireCodec.encodeMarkRead(chat.chatId, null))
            }
        }
    }

    /** Opens a channel from the Updates panel in the conversation pane. */
    private fun openChannel(channel: UpdatesPanelView.ChannelEntry) {
        val item = sampleChats.firstOrNull { it.chatId == channel.id } ?: ChatListAdapter.ChatItem(
            stableId = fnv1a64(channel.id),
            chatId = channel.id,
            displayName = channel.name,
            initials = channel.name.trim().split(Regex("\\s+"))
                .mapNotNull { tok -> tok.firstOrNull { it.isLetterOrDigit() }?.uppercaseChar() }
                .take(2).joinToString("").ifEmpty { "CH" },
            avatarColor = pickAvatarColor(channel.id),
            snippet = channel.snippet,
            timestampLabel = "",
            unreadCount = channel.unreadCount
        )
        updateNavSelection(NAV_CHATS)
        chatsContentRow.visibility = View.VISIBLE
        callsPanel.visibility = View.GONE
        updatesPanel.visibility = View.GONE
        selectChat(item)
        if (!demoMode && NativeEngine.isInitialized) {
            NativeEngine.sendCommand(WireCodec.encodeLoadMessages(channel.id, null, 50))
        }
        if (::timelineRecycler.isInitialized) timelineRecycler.requestFocus()
    }

    private fun stepChatSelection(delta: Int) {
        val items = chatAdapter.currentList
        if (items.isEmpty()) return
        val cur = items.indexOfFirst { it.chatId == activeChatId }.coerceAtLeast(0)
        val next = (cur + delta).coerceIn(0, items.lastIndex)
        selectChat(items[next])
    }

    private fun applyChatFilter(onCommitted: (() -> Unit)? = null) {
        if (!::chatAdapter.isInitialized) return
        val query = if (::searchInput.isInitialized) {
            searchInput.text?.toString()?.trim().orEmpty().lowercase()
        } else {
            ""
        }
        val realChannels = if (!demoMode && ::updatesPanel.isInitialized) {
            sampleChats.filter { it.chatId.endsWith("@newsletter") }.map { ch ->
                UpdatesPanelView.ChannelEntry(
                    id = ch.chatId,
                    name = ch.displayName,
                    snippet = ch.snippet.ifBlank { "Channel update" },
                    unreadCount = ch.unreadCount
                )
            }
        } else {
            null
        }
        if (realChannels != null) {
            updatesPanel.setUpdates(realStatuses.toList(), realChannels)
        }

        val filtered = sampleChats.filter { chat ->
            if (!demoMode && (chat.chatId.endsWith("@newsletter") || chat.chatId == "status@broadcast")) {
                return@filter false
            }
            val matchesFilter = when (activeFilter) {
                "Unread" -> chat.unreadCount > 0
                "Fav" -> chat.isFavorite
                "Groups" -> chat.chatId.endsWith("@g.us")
                else -> true
            }
            val matchesQuery = query.isEmpty() ||
                chat.displayName.lowercase().contains(query) ||
                chat.snippet.lowercase().contains(query) ||
                lastSearchHitChatIds.contains(chat.chatId)
            matchesFilter && matchesQuery
        }.sortedWith(
            compareByDescending<ChatListAdapter.ChatItem> { it.isPinned }
                .thenByDescending { chatLastTimestamp[it.chatId] ?: 0L }
        )
        chatAdapter.submitList(filtered, onCommitted)
    }

    private fun restoreChatFocus() {
        chatRecycler.post {
            val lastId = focusMemory.getLastItemId(FocusMemoryController.PaneId.CHAT_LIST)
            val targetPos = if (lastId != null) {
                chatAdapter.currentList.indexOfFirst { it.stableId == lastId }.coerceAtLeast(0)
            } else {
                0
            }
            val holder = chatRecycler.findViewHolderForAdapterPosition(targetPos)
                ?: chatRecycler.findViewHolderForAdapterPosition(0)
            holder?.itemView?.requestFocus()
        }
    }

    private fun installBackDispatcher() {
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                when {
                    actionOverlay.visibility == View.VISIBLE -> actionOverlay.dismiss()
                    pairingView.visibility == View.VISIBLE -> {
                        if (!demoMode && !isWhatsAppLinked) {
                            moveTaskToBack(true)
                        } else {
                            pairingView.visibility = View.GONE
                            restoreChatFocus()
                        }
                    }
                    settingsPanel.visibility == View.VISIBLE -> {
                        settingsPanel.visibility = View.GONE
                        restoreChatFocus()
                    }
                    emojiDrawer.visibility == View.VISIBLE -> toggleEmojiDrawer(false)
                    dpadKeyboard.visibility == View.VISIBLE -> toggleDpadKeyboard(false)
                    replyingTo != null || editingMessageId != null -> clearReplyBanner()
                    activeNavTab != NAV_CHATS -> handleNavAction(NAV_CHATS)
                    else -> moveTaskToBack(true)
                }
            }
        })
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN) {
            if (event.isCtrlPressed && event.keyCode == KeyEvent.KEYCODE_K) {
                searchInput.requestFocus()
                return true
            }
            if (event.isAltPressed) {
                when (event.keyCode) {
                    KeyEvent.KEYCODE_DPAD_UP -> { stepChatSelection(-1); return true }
                    KeyEvent.KEYCODE_DPAD_DOWN -> { stepChatSelection(1); return true }
                }
            }
            when (event.keyCode) {
                KeyEvent.KEYCODE_CHANNEL_UP -> { chatRecycler.smoothScrollBy(0, -dp(260f)); return true }
                KeyEvent.KEYCODE_CHANNEL_DOWN -> { chatRecycler.smoothScrollBy(0, dp(260f)); return true }
                KeyEvent.KEYCODE_MENU, KeyEvent.KEYCODE_INFO -> {
                    sampleChats.firstOrNull { it.chatId == activeChatId }?.let { showChatContextMenu(it) }
                    return true
                }
                KeyEvent.KEYCODE_SEARCH, KeyEvent.KEYCODE_ASSIST -> {
                    launchVoiceDictation()
                    return true
                }
                KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> {
                    if (voiceMiniBar.visibility == View.VISIBLE) toggleVoicePlayPause()
                    else {
                        val vn = messagesByChat[activeChatId]?.lastOrNull {
                            it.mediaKind == MessageTimelineAdapter.MediaKind.VOICE_NOTE
                        }
                        if (vn != null) handleMessageClick(vn)
                    }
                    return true
                }
            }
        }
        return super.dispatchKeyEvent(event)
    }

    private fun handleDeepLinkIntent(intent: Intent?) {
        intent ?: return
        val slot = intent.getIntExtra(FerrousTvSyncService.EXTRA_ACCOUNT_SLOT, activeAccountSlot)
        val chatId = intent.getStringExtra(FerrousTvSyncService.EXTRA_CHAT_ID)
        activeAccountSlot = slot
        if (!chatId.isNullOrBlank()) {
            sampleChats.firstOrNull { it.chatId == chatId }?.let { selectChat(it) }
        }
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= TRIM_MEMORY_RUNNING_LOW) {
            if (::chatRecycler.isInitialized) chatRecycler.recycledViewPool.clear()
            if (::timelineRecycler.isInitialized) timelineRecycler.recycledViewPool.clear()
            FocusMemoryController.trimMemory()
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
    }

    override fun onStop() {
        voiceHandler.removeCallbacks(voiceProgressRunnable)
        voicePlayer?.pause()
        voiceFallbackPlaying = false
        (application as? FerrousTvApp)?.audioFocusBridge?.abandonFocus()
        if (::voiceMiniBar.isInitialized && voiceMiniBar.visibility == View.VISIBLE) {
            val totalMs = if (activeVoiceHasMedia) {
                voicePlayer?.duration?.takeIf { it > 0L } ?: activeVoiceDurationMs
            } else {
                activeVoiceDurationMs
            }
            val posMs = if (activeVoiceHasMedia) {
                voicePlayer?.currentPosition?.coerceAtLeast(0L) ?: 0L
            } else {
                voiceFallbackElapsedMs
            }
            val fraction = if (totalMs > 0L) posMs.toFloat() / totalMs.toFloat() else 0f
            voiceMiniBar.updateProgress(
                "${formatDurationMs(posMs)} / ${formatDurationMs(totalMs)}",
                fraction,
                false
            )
        }
        super.onStop()
    }

    override fun onDestroy() {
        appLockDialog?.dismiss()
        appLockDialog = null
        pendingSearchRunnable?.let { searchHandler.removeCallbacks(it) }
        pendingSearchRunnable = null
        voiceHandler.removeCallbacks(voiceProgressRunnable)
        voicePlayer?.release()
        voicePlayer = null
        (application as? FerrousTvApp)?.audioFocusBridge?.abandonFocus()
        super.onDestroy()
    }

    private fun seedInitialData() {
        sampleChats.clear()
        sampleChats.addAll(
            listOf(
                ChatListAdapter.ChatItem(
                    stableId = 1L,
                    chatId = "family@g.us",
                    displayName = "Family Living Room",
                    initials = "FL",
                    avatarColor = Color.parseColor("#005C4B"),
                    snippet = "Alex: Movie night starts at 8 PM!",
                    timestampLabel = "7:42 PM",
                    unreadCount = 3,
                    isPinned = true,
                    isFavorite = true,
                    isOnline = true
                ),
                ChatListAdapter.ChatItem(
                    stableId = 2L,
                    chatId = "maya@s.whatsapp.net",
                    displayName = "Maya Chen",
                    initials = "MC",
                    avatarColor = Color.parseColor("#1D4ED8"),
                    snippet = "Sent the vacation clips!",
                    timestampLabel = "6:15 PM",
                    unreadCount = 1,
                    isFavorite = true,
                    isOnline = true,
                    isOutgoingLast = true,
                    isReadLast = true
                ),
                ChatListAdapter.ChatItem(
                    stableId = 3L,
                    chatId = "dev@g.us",
                    displayName = "FerrousTV Dev",
                    initials = "FT",
                    avatarColor = Color.parseColor("#6D28D9"),
                    snippet = "Build green on arm64-v8a & armv7",
                    timestampLabel = "Yesterday",
                    isMuted = true
                ),
                ChatListAdapter.ChatItem(
                    stableId = 4L,
                    chatId = "dad@s.whatsapp.net",
                    displayName = "Dad",
                    initials = "D",
                    avatarColor = Color.parseColor("#B45309"),
                    snippet = "Voice message (0:24)",
                    timestampLabel = "5:08 PM",
                    unreadCount = 0,
                    isOutgoingLast = false
                )
            )
        )

        messagesByChat["family@g.us"] = mutableListOf(
            MessageTimelineAdapter.MessageItem(
                stableId = 101L,
                msgId = "m_101",
                senderName = "Alex",
                text = "Movie night starts at 8 PM! Who is bringing the popcorn?",
                timestampLabel = "7:40 PM",
                isOutgoing = false,
                reactions = listOf("👍", "🍿"),
                dateHeader = "TODAY"
            ),
            MessageTimelineAdapter.MessageItem(
                stableId = 102L,
                msgId = "m_102",
                senderName = "Dad",
                text = "Voice message",
                timestampLabel = "7:41 PM",
                isOutgoing = false,
                mediaKind = MessageTimelineAdapter.MediaKind.VOICE_NOTE,
                mediaLabel = "0:24",
                mediaDurationLabel = "0:24"
            ),
            MessageTimelineAdapter.MessageItem(
                stableId = 103L,
                msgId = "m_103",
                senderName = "You",
                text = "On my way! Putting the TV on HDMI 2 now.",
                timestampLabel = "7:42 PM",
                isOutgoing = true,
                deliveryStatus = MessageTimelineAdapter.DeliveryStatus.READ,
                quotedSender = "Alex",
                quotedText = "Movie night starts at 8 PM!"
            )
        )
        messagesByChat["maya@s.whatsapp.net"] = mutableListOf(
            MessageTimelineAdapter.MessageItem(
                stableId = 201L,
                msgId = "m_201",
                senderName = "Maya Chen",
                text = "Sunset hike from the ridge — open in full screen on the TV!",
                timestampLabel = "6:15 PM",
                isOutgoing = false,
                mediaKind = MessageTimelineAdapter.MediaKind.IMAGE,
                mediaLabel = "IMG_2041.jpg • HD",
                reactions = listOf("❤️"),
                dateHeader = "TODAY"
            )
        )
        messagesByChat["dev@g.us"] = mutableListOf(
            MessageTimelineAdapter.MessageItem(
                stableId = 301L,
                msgId = "m_301",
                senderName = "Sam",
                text = "Ran cargo test -p ferroustv-core — 50/50 green on Rust 1.100.1!",
                timestampLabel = "Yesterday",
                isOutgoing = false,
                dateHeader = "YESTERDAY"
            )
        )
        messagesByChat["dad@s.whatsapp.net"] = mutableListOf(
            MessageTimelineAdapter.MessageItem(
                stableId = 401L,
                msgId = "m_401",
                senderName = "Dad",
                text = "Call me when you're free tonight.",
                timestampLabel = "5:08 PM",
                isOutgoing = false,
                mediaKind = MessageTimelineAdapter.MediaKind.VOICE_NOTE,
                mediaLabel = "0:24",
                mediaDurationLabel = "0:24",
                dateHeader = "TODAY"
            )
        )

        applyChatFilter()
    }

    private fun dp(dp: Float): Int = FocusMemoryController.dpToPx(this, dp).toInt()

    companion object {
        private const val TAG = "TvMainActivity"
        private const val PREFS_NAME = "ferroustv_prefs"
        private const val KEY_LIGHT_THEME = "light_theme"
        private const val KEY_DEMO_MODE = "demo_mode"
        private const val KEY_WA_LINKED = "wa_linked"
        private const val KEY_LANGUAGE = "language_code"
        private const val KEY_BG_SYNC = "background_sync"
        private const val KEY_HIDE_PREVIEW = "hide_notification_preview"
        private const val KEY_EXP_GROUP_CALLS = "experimental_group_calls"
        private const val KEY_ACTIVE_SLOT = "active_account_slot"

        private const val SEARCH_DEBOUNCE_MS = 250L
        private const val VOICE_PROGRESS_INTERVAL_MS = 500L
        private const val DEFAULT_VOICE_DURATION_MS = 24_000L
        private val VOICE_SPEEDS = floatArrayOf(1.0f, 1.5f, 2.0f)
        private val VOICE_SPEED_LABELS = arrayOf("1×", "1.5×", "2×")

        private const val OVERSCAN_H_DP = 16f
        private const val OVERSCAN_V_DP = 10f
        private const val NAV_WIDTH_DP = 64f
        private const val CHAT_LIST_DP = 296f

        private const val NAV_CHATS = 1L
        private const val NAV_CALLS = 2L
        private const val NAV_UPDATES = 3L
        private const val NAV_COMMUNITIES = 4L
        private const val NAV_STARRED = 5L
        private const val NAV_LOCKED = 6L
        private const val NAV_SETTINGS = 7L
        private const val NAV_LINK = 8L
        private const val NAV_ACCOUNTS = 9L
    }
}
