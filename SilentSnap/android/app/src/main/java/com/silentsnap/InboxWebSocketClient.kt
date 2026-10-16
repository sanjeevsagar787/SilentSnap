package com.silentsnap

import android.content.Context
import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData

/**
 * Singleton client maintaining in-memory messages for UI observers.
 * Integrates with SmsInboxManager.
 */
object InboxWebSocketClient {

    private val _messages = mutableListOf<Message>()
    private val _liveData = MutableLiveData<List<Message>>(emptyList())
    val messagesLive: LiveData<List<Message>> = _liveData

    fun start(context: Context, serverUrl: String) {
        SmsInboxManager.init(context, serverUrl)
    }

    fun onMessageReceived(msg: Message) {
        synchronized(_messages) {
            if (_messages.size >= 100) _messages.removeAt(_messages.size - 1)
            _messages.add(0, msg)
            _liveData.postValue(_messages.toList())
        }
    }

    fun markRead(id: String) {
        synchronized(_messages) {
            _messages.find { it.id == id }?.let { it.isRead = true }
            _liveData.postValue(_messages.toList())
        }
    }

    fun getMessages(): List<Message> {
        synchronized(_messages) {
            return _messages.toList()
        }
    }
}
