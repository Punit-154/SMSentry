package com.smssentry.ui.conversations

import android.Manifest
import android.content.ContentResolver
import android.content.Context
import android.content.pm.PackageManager
import android.database.ContentObserver
import com.smssentry.sms.canReadSms
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.Telephony
import android.util.Log
import androidx.core.content.ContextCompat
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.smssentry.data.model.Conversation
import com.smssentry.data.util.ContactResolver
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Job
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.smssentry.data.model.SmsMessage
import com.smssentry.data.repository.SmsRepository
import javax.inject.Inject

import androidx.annotation.StringRes
import com.smssentry.R

enum class ConversationFilter(val label: String, @StringRes val labelRes: Int) {
    ALL("All", R.string.filter_all),
    UNREAD("Unread", R.string.filter_unread),
    FLAGGED("Flagged", R.string.filter_flagged)
}

/**
 * ViewModel for the conversation list (inbox) screen.
 *
 * ## Reactive pipeline
 * The [conversations] StateFlow is built by `combine`-ing four source flows:
 * [_allConversations], [_searchQuery], [_selectedFilter], and [_pinnedThreadIds].
 * This means any change to search text, filter chip, pin state, or raw data
 * automatically recomputes the visible list without manual refresh.
 *
 * ## Key patterns
 * - **Deferred delete with undo**: [deleteConversation] removes the item from the
 *   UI instantly, then waits 5 seconds before actually deleting from the ContentProvider.
 *   [undoLastDelete] cancels the pending job and restores the conversation.
 * - **Debounced SMS observer**: A [ContentObserver] on [Telephony.Sms.CONTENT_URI]
 *   triggers a 300ms-debounced reload to avoid rapid-fire refreshes when multiple
 *   messages arrive simultaneously.
 * - **Duplicate-thread guard**: `.distinctBy { it.threadId }` prevents a LazyColumn
 *   key crash caused by some OEMs returning duplicate thread IDs.
 */
@HiltViewModel
class ConversationListViewModel @Inject constructor(
    private val contactResolver: ContactResolver,
    private val smsRepository: SmsRepository,
    @ApplicationContext private val context: Context
) : ViewModel() {

    companion object {
        private const val KEY_LAST_SMS_ID = "last_sms_id"
        private const val KEY_FLAGGED = "flagged_threads"
        private val SAFE_PATTERNS = listOf(
            "otp is", "otp:", "verification code", "transaction of",
            "credited with", "debited from", "a/c", "account ****",
            "your order", "delivered to", "out for delivery",
            "balance is", "available balance", "payment received"
        )
        private val SCAM_PHRASES = listOf(
            "won a prize" to 3, "lottery winner" to 3,
            "claim your reward" to 3, "send money to" to 3,
            "selected as winner" to 3, "million dollars" to 3,
            "account suspended" to 2, "account will be closed" to 2,
            "click here now" to 2, "free gift" to 2,
            "limited time offer" to 2, "you have been selected" to 2,
            "click here" to 1, "congratulations" to 1,
            "winner" to 1, "prize" to 1,
            "urgent action" to 1, "immediate action" to 1,
        )

        private const val TAG = "ConversationListVM"
    }

    /** Raw unfiltered conversation list, refreshed from ContentProvider. */
    private val _allConversations = MutableStateFlow<List<Conversation>>(emptyList())

    private val _isLoading = MutableStateFlow(true)
    val isLoading: StateFlow<Boolean> = _isLoading.asStateFlow()

    private val _searchQuery = MutableStateFlow("")
    val searchQuery: StateFlow<String> = _searchQuery.asStateFlow()

    private val _selectedFilter = MutableStateFlow(ConversationFilter.ALL)
    val selectedFilter: StateFlow<ConversationFilter> = _selectedFilter.asStateFlow()

    // Global message search results
    private val _messageSearchResults = MutableStateFlow<List<SmsMessage>>(emptyList())
    val messageSearchResults: StateFlow<List<SmsMessage>> = _messageSearchResults.asStateFlow()
    private var searchJob: Job? = null

    // Permission state — true when READ_SMS is granted
    private val _hasSmsPermission = MutableStateFlow(context.canReadSms())
    val hasSmsPermission: StateFlow<Boolean> = _hasSmsPermission.asStateFlow()

    // Error event channel for surfacing user-facing errors via Snackbar
    private val _errorEvent = MutableStateFlow<Int?>(null)
    val errorEvent: StateFlow<Int?> = _errorEvent.asStateFlow()

    fun clearError() { _errorEvent.value = null }

    // Pinned conversations persisted in SharedPreferences
    private val pinPrefs = context.getSharedPreferences("pinned_conversations", Context.MODE_PRIVATE)
    private val _pinnedThreadIds = MutableStateFlow<Set<Long>>(loadPinnedIds())
    val pinnedThreadIds: StateFlow<Set<Long>> = _pinnedThreadIds.asStateFlow()

    // Deleted conversation for undo support
    private var lastDeletedConversation: Conversation? = null
    private var pendingDeleteJob: kotlinx.coroutines.Job? = null

    /**
     * Derived conversation list exposed to the UI. Automatically recomputes when
     * any source flow changes. Sort order: pinned first, then newest-first.
     * Uses WhileSubscribed(5000) to keep the flow alive during config changes.
     */
    val conversations: StateFlow<List<Conversation>> = combine(
        _allConversations, _searchQuery, _selectedFilter, _pinnedThreadIds
    ) { allConversations, query, filter, pinned ->
        allConversations
            // Guard against duplicate threadIds — prevents LazyColumn key crash
            .distinctBy { it.threadId }
            .filter { conversation ->
                val matchesSearch = query.isBlank() ||
                    conversation.displayName.contains(query, ignoreCase = true) ||
                    conversation.address.contains(query, ignoreCase = true) ||
                    conversation.lastMessage.contains(query, ignoreCase = true)
                val matchesFilter = when (filter) {
                    ConversationFilter.ALL -> true
                    ConversationFilter.UNREAD -> conversation.unreadCount > 0
                    ConversationFilter.FLAGGED -> conversation.isFlagged
                }
                matchesSearch && matchesFilter
            }.sortedWith(
                compareByDescending<Conversation> { it.threadId in pinned }
                    .thenByDescending { it.lastTimestamp }
            )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    private var smsObserver: ContentObserver? = null
    private var debounceJob: Job? = null

    init {
        loadConversations()
        registerSmsObserver()
    }

    fun onSearchQueryChanged(query: String) {
        _searchQuery.value = query
        // Trigger debounced global message search
        searchJob?.cancel()
        if (query.length >= 2) {
            searchJob = viewModelScope.launch {
                try {
                    delay(300L)
                    _messageSearchResults.value = smsRepository.searchMessages(query)
                } catch (e: Exception) {
                    Log.e(TAG, "Message search failed", e)
                    _errorEvent.value = R.string.error_search_messages
                }
            }
        } else {
            _messageSearchResults.value = emptyList()
        }
    }

    fun onFilterSelected(filter: ConversationFilter) {
        _selectedFilter.value = filter
    }

    fun togglePin(threadId: Long) {
        val current = _pinnedThreadIds.value.toMutableSet()
        if (threadId in current) {
            current.remove(threadId)
        } else {
            current.add(threadId)
        }
        _pinnedThreadIds.value = current
        savePinnedIds(current)
    }

    fun isPinned(threadId: Long): Boolean = threadId in _pinnedThreadIds.value

    private fun loadPinnedIds(): Set<Long> {
        return pinPrefs.getStringSet("pinned_ids", emptySet())
            ?.mapNotNull { it.toLongOrNull() }
            ?.toSet() ?: emptySet()
    }

    private fun savePinnedIds(ids: Set<Long>) {
        pinPrefs.edit()
            .putStringSet("pinned_ids", ids.map { it.toString() }.toSet())
            .apply()
    }

    /**
     * Soft-deletes a conversation: removes from UI immediately, then waits 5 seconds
     * before committing the delete to the ContentProvider. This enables undo via
     * [undoLastDelete]. Only one pending delete is tracked at a time.
     */
    fun deleteConversation(threadId: Long) {
        // Cancel any previous pending delete
        pendingDeleteJob?.cancel()

        val deleted = _allConversations.value.find { it.threadId == threadId }
        lastDeletedConversation = deleted
        // Remove from UI immediately
        _allConversations.value = _allConversations.value.filter { it.threadId != threadId }

        // Defer actual content provider deletion — gives user time to undo
        pendingDeleteJob = viewModelScope.launch {
            kotlinx.coroutines.delay(5000L)
            withContext(Dispatchers.IO) {
                try {
                    context.contentResolver.delete(
                        Telephony.Sms.CONTENT_URI,
                        "${Telephony.Sms.THREAD_ID} = ?",
                        arrayOf(threadId.toString())
                    )
                    Log.d(TAG, "Deleted conversation $threadId from provider")
                } catch (e: Exception) {
                    Log.e(TAG, "Failed to delete conversation $threadId", e)
                    _errorEvent.value = R.string.error_delete_conversation
                }
            }
            lastDeletedConversation = null
        }
    }

    fun undoLastDelete() {
        pendingDeleteJob?.cancel()
        pendingDeleteJob = null
        lastDeletedConversation?.let { conversation ->
            // Only re-add if the observer hasn't already refreshed it back
            val current = _allConversations.value
            if (current.none { it.threadId == conversation.threadId }) {
                _allConversations.value = (current + conversation)
                    .sortedByDescending { it.lastTimestamp }
            }
            lastDeletedConversation = null
        }
    }

    fun markAllAsRead() {
        viewModelScope.launch {
            withContext(Dispatchers.IO) {
                try {
                    val values = android.content.ContentValues()
                    values.put(Telephony.Sms.READ, 1)
                    context.contentResolver.update(
                        Telephony.Sms.CONTENT_URI,
                        values,
                        "${Telephony.Sms.READ} = 0",
                        null
                    )
                } catch (e: Exception) {
                    Log.e(TAG, "Failed to mark all as read", e)
                    _errorEvent.value = R.string.error_mark_all_read
                }
            }
            refresh()
        }
    }

    fun refresh() {
        recheckPermission()
        loadConversations()
    }

    /** Re-check permission (call after returning from Settings). */
    fun recheckPermission() {
        val canRead = context.canReadSms()
        val gained = canRead && !_hasSmsPermission.value
        _hasSmsPermission.value = canRead
        // Role/permission granted while the screen was open (e.g. the role prompt on first
        // launch): the initial load returned nothing, so load now.
        if (gained) loadConversations()
    }

    private fun loadConversations() {
        viewModelScope.launch {
            _isLoading.value = true
            try {
                // Phase 1: draw the list from the Threads table (~1s on 1.7k threads)
                val t0 = android.os.SystemClock.elapsedRealtime()
                val threads = readThreads()
                _allConversations.value = threads
                _isLoading.value = false
                val t1 = android.os.SystemClock.elapsedRealtime()
                // Phase 2: unread counts + scam flags need every SMS body (~4s on 11.7k msgs)
                _allConversations.value = applySmsStats(threads)
                Log.d(TAG, "inbox: threads=${t1 - t0}ms stats=${android.os.SystemClock.elapsedRealtime() - t1}ms n=${threads.size}")
            } catch (e: Exception) {
                Log.e(TAG, "Failed to load conversations", e)
                _errorEvent.value = R.string.error_load_conversations
            } finally {
                _isLoading.value = false
            }
        }
    }

    /**
     * List rows straight from the Threads table (covers SMS and MMS). Names come from the
     * bulk-loaded phone book; numbers are NOT formatted here (PhoneNumberUtils.formatNumber cost
     * ~1.8ms each = 0.9s for 516 unsaved numbers), the row formats only what is on screen.
     */
    private suspend fun readThreads(): List<Conversation> = withContext(Dispatchers.IO) {
        if (!context.canReadSms()) return@withContext emptyList()

        // recipient_ids reference canonical addresses: fetch them all in one query
        val addresses = HashMap<Long, String>()
        context.contentResolver.query(Uri.parse("content://mms-sms/canonical-addresses"), null, null, null, null)
            ?.use { c ->
                val id = c.getColumnIndexOrThrow("_id")
                val addr = c.getColumnIndexOrThrow("address")
                while (c.moveToNext()) addresses[c.getLong(id)] = c.getString(addr).orEmpty()
            }

        val conversations = mutableListOf<Conversation>()
        context.contentResolver.query(
            Uri.parse("content://mms-sms/conversations?simple=true"),
            arrayOf("_id", "message_count", "snippet", "date", "recipient_ids", "read"),
            "message_count > 0", null, "date DESC"
        )?.use { c ->
            while (c.moveToNext()) {
                val firstRecipient = c.getString(4).orEmpty().split(' ').firstOrNull { it.isNotBlank() }?.toLongOrNull()
                val address = firstRecipient?.let(addresses::get)?.takeIf { it.isNotBlank() } ?: continue
                val contact = contactResolver.resolveForList(address)
                conversations += Conversation(
                    threadId = c.getLong(0),
                    address = address,
                    displayName = contact.displayName,
                    photoUri = contact.photoUri,
                    lastMessage = c.getString(2).orEmpty().ifBlank { context.getString(R.string.mms_snippet) },
                    lastTimestamp = c.getLong(3),
                    unreadCount = if (c.getInt(5) == 0) 1 else 0,
                    messageCount = c.getInt(1),
                )
            }
        }
        conversations
    }

    /**
     * Exact unread counts and inbox scam flags. Never reads every SMS body: unread comes from
     * two read=0 queries (thread_id only), flags from an incremental scan of SMS newer than the
     * last scanned _id. Reading all 11.7k bodies took ~2.6s on a Galaxy F41.
     */
    private suspend fun applySmsStats(threads: List<Conversation>): List<Conversation> = withContext(Dispatchers.IO) {
        if (!context.canReadSms()) return@withContext threads
        val unread = HashMap<Long, Int>()
        fun countUnread(uri: Uri, selection: String) {
            context.contentResolver.query(uri, arrayOf("thread_id"), selection, null, null)?.use { c ->
                while (c.moveToNext()) unread.merge(c.getLong(0), 1, Int::plus)
            }
        }
        countUnread(Telephony.Sms.CONTENT_URI,
            "${Telephony.Sms.READ} = 0 AND ${Telephony.Sms.TYPE} = ${Telephony.Sms.MESSAGE_TYPE_INBOX}")
        countUnread(Telephony.Mms.CONTENT_URI,
            "${Telephony.Mms.READ} = 0 AND ${Telephony.Mms.MESSAGE_BOX} = ${Telephony.Mms.MESSAGE_BOX_INBOX}")
        val flagged = scanNewMessagesForScams()
        threads.map {
            it.copy(unreadCount = unread[it.threadId] ?: 0, isFlagged = it.threadId in flagged)
        }
    }

    private val scanPrefs = context.getSharedPreferences("inbox_scam_scan", Context.MODE_PRIVATE)

    /**
     * Scores only SMS with _id above the stored watermark and remembers flagged threads.
     * First run scans everything once; later loads touch just the new messages.
     * ponytail: SMS _id is assumed monotonic (true for new inserts); a reused _id after deleting
     * the newest row would be skipped. Switch to a date watermark if that ever matters.
     */
    @Synchronized
    private fun scanNewMessagesForScams(): Set<Long> {
        val lastId = scanPrefs.getLong(KEY_LAST_SMS_ID, 0L)
        val flagged = scanPrefs.getStringSet(KEY_FLAGGED, emptySet()).orEmpty()
            .mapNotNullTo(HashSet()) { it.toLongOrNull() }
        var maxId = lastId
        context.contentResolver.query(
            Telephony.Sms.CONTENT_URI,
            arrayOf(Telephony.Sms._ID, Telephony.Sms.THREAD_ID, Telephony.Sms.ADDRESS, Telephony.Sms.BODY),
            "${Telephony.Sms._ID} > ?", arrayOf(lastId.toString()), null
        )?.use { c ->
            while (c.moveToNext()) {
                maxId = maxOf(maxId, c.getLong(0))
                val threadId = c.getLong(1)
                if (threadId !in flagged && looksLikeScam(c.getString(3).orEmpty(), c.getString(2).orEmpty())) {
                    flagged += threadId
                }
            }
        }
        if (maxId != lastId) {
            scanPrefs.edit()
                .putLong(KEY_LAST_SMS_ID, maxId)
                .putStringSet(KEY_FLAGGED, flagged.mapTo(HashSet()) { it.toString() })
                .apply()
        }
        return flagged
    }

    /**
     * Inbox badge scoring (weighted phrases, halved for alphanumeric business senders,
     * skipped when a business sender's text has OTP/transaction patterns).
     */
    private fun looksLikeScam(body: String, address: String): Boolean {
        val text = body.lowercase()
        val isBusinessSender = address.isNotBlank() &&
            !address.all { it.isDigit() || it == '+' } && address.any { it.isLetter() }
        if (isBusinessSender && SAFE_PATTERNS.any { text.contains(it) }) return false
        val score = SCAM_PHRASES.sumOf { (phrase, weight) -> if (text.contains(phrase)) weight else 0 }
        return (if (isBusinessSender) score / 2 else score) >= 4
    }

    /**
     * Registers a [ContentObserver] on the SMS provider to auto-refresh when new
     * messages arrive. Uses 300ms debounce to batch rapid-fire changes (e.g. bulk SMS).
     */
    private fun registerSmsObserver() {
        val observer = object : ContentObserver(Handler(Looper.getMainLooper())) {
            override fun onChange(selfChange: Boolean) {
                debounceJob?.cancel()
                debounceJob = viewModelScope.launch {
                    try {
                        delay(300L)
                        loadConversations()
                    } catch (e: Exception) {
                        Log.e(TAG, "SMS observer refresh failed", e)
                    }
                }
            }
        }
        smsObserver = observer
        // Same observer on both providers so new MMS refresh the screen too
        context.contentResolver.registerContentObserver(Telephony.Sms.CONTENT_URI, true, observer)
        context.contentResolver.registerContentObserver(Telephony.Mms.CONTENT_URI, true, observer)
    }

    override fun onCleared() {
        super.onCleared()
        debounceJob?.cancel()
        pendingDeleteJob?.cancel()
        smsObserver?.let { context.contentResolver.unregisterContentObserver(it) }
    }
}
