package com.smssentry.ui.chat

import android.content.Context
import android.database.ContentObserver
import android.os.Handler
import android.os.Looper
import android.provider.Telephony
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.smssentry.data.model.SmsMessage
import com.smssentry.data.repository.SmsRepository
import com.smssentry.data.util.ContactResolver
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import android.util.Log
import com.smssentry.R
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject

@HiltViewModel
class ChatViewModel @Inject constructor(
    savedStateHandle: SavedStateHandle,
    private val smsRepository: SmsRepository,
    private val contactResolver: ContactResolver,
    @ApplicationContext private val context: Context,
) : ViewModel() {

    val threadId: Long = savedStateHandle.get<Long>("threadId") ?: -1L
    val address: String = savedStateHandle.get<String>("address") ?: ""

    private val _messages = MutableStateFlow<List<SmsMessage>>(emptyList())
    val messages: StateFlow<List<SmsMessage>> = _messages.asStateFlow()

    private val _contactName = MutableStateFlow(address)
    val contactName: StateFlow<String> = _contactName.asStateFlow()

    private val _contactPhotoUri = MutableStateFlow<String?>(null)
    val contactPhotoUri: StateFlow<String?> = _contactPhotoUri.asStateFlow()

    private val _isSending = MutableStateFlow(false)
    val isSending: StateFlow<Boolean> = _isSending.asStateFlow()

    private val _sendError = MutableStateFlow<String?>(null)
    val sendError: StateFlow<String?> = _sendError.asStateFlow()

    private val _isLoadingMessages = MutableStateFlow(true)
    val isLoadingMessages: StateFlow<Boolean> = _isLoadingMessages.asStateFlow()

    // Error event channel for surfacing errors via Snackbar (string resource ID)
    private val _errorEvent = MutableStateFlow<Int?>(null)
    val errorEvent: StateFlow<Int?> = _errorEvent.asStateFlow()

    fun clearError() { _errorEvent.value = null }

    fun clearSendError() { _sendError.value = null }

    // ── Pagination state ─────────────────────────────────────────────────
    private val pageSize = 50
    private val isLoadingMore = AtomicBoolean(false)

    private val _canLoadMore = MutableStateFlow(true)
    val canLoadMore: StateFlow<Boolean> = _canLoadMore.asStateFlow()

    private var smsObserver: ContentObserver? = null
    private var debounceJob: Job? = null

    init {
        resolveContact()
        loadMessages()
        markAsRead()
        registerSmsObserver()
        // Dismiss any notification for this sender when opening the chat
        if (address.isNotBlank()) {
            com.smssentry.sms.NotificationHelper.cancelNotification(context, address)
        }
    }

    private fun resolveContact() {
        viewModelScope.launch {
            try {
                val info = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    contactResolver.resolve(address)
                }
                _contactName.value = info.displayName
                _contactPhotoUri.value = info.photoUri
            } catch (e: Exception) {
                Log.e("ChatViewModel", "Failed to resolve contact", e)
            }
        }
    }

    private fun loadMessages() {
        viewModelScope.launch {
            _isLoadingMessages.value = true
            try {
                val msgs = smsRepository.getThreadMessages(threadId, limit = pageSize)
                _messages.value = msgs
                _canLoadMore.value = msgs.size >= pageSize
            } catch (e: Exception) {
                Log.e("ChatViewModel", "Failed to load messages", e)
                _errorEvent.value = R.string.error_load_messages
            } finally {
                _isLoadingMessages.value = false
            }
        }
    }

    /**
     * Load the next page of older messages and prepend them to the current list.
     */
    fun loadMoreMessages() {
        if (!isLoadingMore.compareAndSet(false, true)) return
        if (!_canLoadMore.value) { isLoadingMore.set(false); return }
        val currentMessages = _messages.value
        if (currentMessages.isEmpty()) { isLoadingMore.set(false); return }

        val oldestTimestamp = currentMessages.minOf { it.timestamp }

        viewModelScope.launch {
            try {
                val older = smsRepository.getThreadMessages(threadId, pageSize, oldestTimestamp)
                if (older.isEmpty()) {
                    _canLoadMore.value = false
                } else {
                    // Re-read current messages to avoid stale data
                    _messages.value = older + _messages.value
                    if (older.size < pageSize) {
                        _canLoadMore.value = false
                    }
                }
            } catch (e: Exception) {
                Log.e("ChatViewModel", "Failed to load more messages", e)
            } finally {
                isLoadingMore.set(false)
            }
        }
    }

    private fun markAsRead() {
        viewModelScope.launch {
            try {
                smsRepository.markThreadAsRead(threadId)
            } catch (e: Exception) {
                Log.e("ChatViewModel", "Failed to mark thread as read", e)
            }
        }
    }

    fun refreshMessages() {
        loadMessages()
    }

    fun sendMessage(text: String, image: android.net.Uri? = null) {
        if ((text.isBlank() && image == null) || address.isBlank()) return
        _isSending.value = true
        _sendError.value = null
        viewModelScope.launch {
            try {
                val success = if (image != null) smsRepository.sendMms(address, text, image)
                              else smsRepository.sendSms(address, text)
                if (success) {
                    loadMessages()
                } else {
                    _sendError.value = "Failed to send message. Check SMS permissions."
                }
            } catch (e: Exception) {
                _sendError.value = "Send failed: ${e.message?.take(80) ?: "Unknown error"}"
            } finally {
                _isSending.value = false
            }
        }
    }

    fun deleteMessage(messageId: String) {
        viewModelScope.launch {
            try {
                smsRepository.deleteMessage(messageId)
                loadMessages()
            } catch (e: Exception) {
                Log.e("ChatViewModel", "Failed to delete message", e)
                _errorEvent.value = R.string.error_delete_message
            }
        }
    }

    fun deleteConversation() {
        if (threadId <= 0) return
        viewModelScope.launch {
            try {
                smsRepository.deleteConversation(threadId)
            } catch (e: Exception) {
                Log.e("ChatViewModel", "Failed to delete conversation", e)
            }
        }
    }

    private fun registerSmsObserver() {
        val observer = object : ContentObserver(Handler(Looper.getMainLooper())) {
            override fun onChange(selfChange: Boolean) {
                debounceJob?.cancel()
                debounceJob = viewModelScope.launch {
                    try {
                        delay(200L)
                        loadMessages()
                        markAsRead()
                    } catch (e: Exception) {
                        Log.e("ChatViewModel", "SMS observer refresh failed", e)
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
        smsObserver?.let { context.contentResolver.unregisterContentObserver(it) }
    }
}
