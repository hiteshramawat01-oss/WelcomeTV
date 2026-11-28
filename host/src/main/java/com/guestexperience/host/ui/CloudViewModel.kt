package com.guestexperience.host.ui

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.guestexperience.host.HostContainer
import com.guestexperience.shared.cloud.CloudError
import com.guestexperience.shared.cloud.CloudResult
import com.guestexperience.shared.cloud.CloudTv
import com.guestexperience.shared.model.PropertyContent
import com.guestexperience.shared.validation.ContentValidator
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

enum class CloudStage { LOADING, SIGNED_OUT, CODE_SENT, READY }

data class CloudUiState(
    val configured: Boolean = false,
    val useLocal: Boolean = false,
    val stage: CloudStage = CloudStage.LOADING,
    val email: String = "",
    val tvs: List<CloudTv> = emptyList(),
    val tvsLoaded: Boolean = false,
    val selectedId: String? = null,
    val draft: PropertyContent? = null,
    /** Cloud version the draft is based on; a save is refused if the TV changed since. */
    val baseVersion: Long? = null,
    val dirty: Boolean = false,
    val busy: Boolean = false,
    val addingTv: Boolean = false,
    val conflict: Boolean = false,
    val message: String? = null,
    val messageIsError: Boolean = false,
) {
    val selected: CloudTv? get() = tvs.firstOrNull { it.id == selectedId }

    /** Claimed, but the TV hasn't uploaded what it shows yet. */
    val waitingForTv: Boolean get() = selected?.let { it.content == null } == true
}

fun CloudError.friendly(): String = when (this) {
    CloudError.NOT_CONFIGURED -> "Cloud isn't set up in this build of the app."
    CloudError.OFFLINE -> "No internet connection. Check your connection and try again."
    CloudError.SIGNED_OUT -> "Please sign in again."
    CloudError.WRONG_CODE -> "That code isn't right or has expired. Check it and try again."
    CloudError.TOO_MANY_ATTEMPTS -> "Too many wrong codes. Wait an hour, then try again."
    CloudError.RATE_LIMITED -> "Too many requests. Wait a few minutes, then try again."
    CloudError.CONFLICT -> "This TV's content was changed somewhere else (on the TV, or on another phone)."
    CloudError.NOT_FOUND -> "That TV is no longer in your account."
    CloudError.INVALID_CONTENT -> "Something in the form isn't accepted. Check it and try again."
    CloudError.SERVER -> "The cloud didn't respond as expected. Try again in a moment."
}

class CloudViewModel(private val c: HostContainer) : ViewModel() {
    private val _state = MutableStateFlow(CloudUiState(configured = c.cloud.isConfigured))
    val state: StateFlow<CloudUiState> = _state.asStateFlow()

    init {
        viewModelScope.launch { c.cloudPrefs.useLocal.collect { v -> _state.update { it.copy(useLocal = v) } } }
        viewModelScope.launch {
            val session = c.cloud.currentSession()
            _state.update {
                it.copy(stage = if (session == null) CloudStage.SIGNED_OUT else CloudStage.READY, email = session?.email.orEmpty())
            }
            if (session != null) refresh()
        }
    }

    fun useLocal(value: Boolean) {
        viewModelScope.launch { c.cloudPrefs.setUseLocal(value) }
    }

    fun onForeground() {
        val s = _state.value
        if (s.stage == CloudStage.READY && !s.busy) refresh()
    }

    // --- Sign-in -----------------------------------------------------------------------------

    fun requestCode(email: String) {
        val e = email.trim()
        if (!Regex("""^[^@\s]+@[^@\s]+\.[^@\s]+$""").matches(e)) return message("Enter your email address.", true)
        launchBusy {
            when (val r = c.cloud.requestCode(e)) {
                is CloudResult.Ok -> _state.update {
                    it.copy(stage = CloudStage.CODE_SENT, email = e, message = "We emailed a code to $e. It can take a minute.", messageIsError = false)
                }
                is CloudResult.Failed -> message(
                    if (r.error == CloudError.INVALID_CONTENT) "Check the email address." else r.error.friendly(), true,
                )
            }
        }
    }

    fun verify(code: String) {
        val digits = code.filter(Char::isDigit)
        if (digits.length < 6) return message("Enter the code from the email.", true)
        launchBusy {
            when (val r = c.cloud.verifyCode(_state.value.email, digits)) {
                is CloudResult.Ok -> {
                    _state.update { it.copy(stage = CloudStage.READY, email = r.value.email.ifBlank { it.email }, message = null) }
                    refreshNow()
                }
                is CloudResult.Failed -> message(r.error.friendly(), true)
            }
        }
    }

    fun changeEmail() = _state.update { it.copy(stage = CloudStage.SIGNED_OUT, message = null) }

    fun signOut() {
        launchBusy {
            c.cloud.signOut()
            _state.value = CloudUiState(configured = true, useLocal = _state.value.useLocal, stage = CloudStage.SIGNED_OUT)
        }
    }

    fun deleteAccount() {
        launchBusy {
            when (val r = c.cloud.deleteAccount()) {
                is CloudResult.Ok -> _state.value = CloudUiState(
                    configured = true, useLocal = _state.value.useLocal, stage = CloudStage.SIGNED_OUT,
                    message = "Your account was deleted and your TVs were released.", messageIsError = false,
                )
                is CloudResult.Failed -> handle(r)
            }
        }
    }

    // --- TVs ---------------------------------------------------------------------------------

    fun refresh() = launchBusy { refreshNow() }

    private suspend fun refreshNow() {
        when (val r = c.cloud.listTvs()) {
            is CloudResult.Failed -> handle(r)
            is CloudResult.Ok -> {
                val tvs = r.value
                _state.update { s ->
                    val selected = tvs.firstOrNull { it.id == s.selectedId } ?: tvs.firstOrNull()
                    val base = s.copy(tvs = tvs, tvsLoaded = true, selectedId = selected?.id, addingTv = s.addingTv || tvs.isEmpty())
                    // Keep unsaved edits; otherwise show what the TV has now.
                    if (s.dirty && s.selectedId == selected?.id) base else base.withDraftFrom(selected)
                }
            }
        }
    }

    fun select(tvId: String) = _state.update { s ->
        if (s.selectedId == tvId) s
        else s.copy(selectedId = tvId, message = if (s.dirty) "Unsaved changes for the other TV were discarded." else null, messageIsError = false)
            .withDraftFrom(s.tvs.firstOrNull { it.id == tvId })
    }

    fun edit(change: (PropertyContent) -> PropertyContent) =
        _state.update { s -> s.draft?.let { s.copy(draft = change(it), dirty = true, message = null) } ?: s }

    fun nextGuest() = edit { it.copy(guestName = "", hostMessage = "", checkOut = null) }

    fun save() {
        val s = _state.value
        val tv = s.selected ?: return
        val draft = s.draft ?: return
        val cleaned = draft.copy(
            houseNotes = draft.houseNotes.map(String::trim).filter(String::isNotEmpty),
            places = draft.places.filter { it.name.isNotBlank() },
            updatedAt = System.currentTimeMillis(),
        )
        ContentValidator.validate(cleaned)?.let { p -> return message("Check ${fieldLabel(p.field)}.", true) }
        launchBusy {
            when (val r = c.cloud.saveContent(tv.id, cleaned, s.baseVersion)) {
                is CloudResult.Ok -> _state.update { st ->
                    st.copy(
                        tvs = st.tvs.map { if (it.id == r.value.id) r.value else it },
                        draft = cleaned,
                        baseVersion = r.value.version,
                        dirty = false,
                        conflict = false,
                        message = "Saved. The TV shows it within a minute (it needs to be on, with internet).",
                        messageIsError = false,
                    )
                }
                is CloudResult.Failed ->
                    if (r.error == CloudError.CONFLICT) {
                        _state.update { it.copy(conflict = true, message = CloudError.CONFLICT.friendly() + " Load the latest version, then make your change again.", messageIsError = true) }
                    } else {
                        handle(r)
                    }
            }
        }
    }

    /** After a conflict: drop the local edits and load what the TV has now. */
    fun reloadLatest() {
        _state.update { it.copy(dirty = false, conflict = false) }
        refresh()
    }

    fun showAddTv(show: Boolean) = _state.update { it.copy(addingTv = show, message = null) }

    fun claim(code: String, name: String) {
        if (code.filter(Char::isDigit).length != 6) return message("Enter the 6-digit code shown on the TV.", true)
        launchBusy {
            when (val r = c.cloud.claimTv(code.filter(Char::isDigit), name)) {
                is CloudResult.Ok -> {
                    _state.update { s ->
                        s.copy(
                            tvs = s.tvs.filterNot { it.id == r.value.id } + r.value,
                            selectedId = r.value.id,
                            addingTv = false,
                            dirty = false,
                            message = "TV added. It's uploading what it shows now…",
                            messageIsError = false,
                        ).withDraftFrom(r.value)
                    }
                    // The TV checks in every few seconds while it shows the code, then uploads its content.
                    viewModelScope.launch {
                        for (wait in listOf(6_000L, 10_000L, 20_000L)) {
                            delay(wait)
                            if (!_state.value.waitingForTv || _state.value.dirty) break
                            if (!_state.value.busy) refreshNow()
                        }
                        if (_state.value.selected?.id == r.value.id && !_state.value.waitingForTv && !_state.value.dirty) {
                            message("TV added. Edit below and tap Save.", false)
                        }
                    }
                }
                is CloudResult.Failed -> handle(r)
            }
        }
    }

    fun rename(tvId: String, name: String) = launchBusy {
        when (val r = c.cloud.renameTv(tvId, name)) {
            is CloudResult.Ok -> _state.update { s -> s.copy(tvs = s.tvs.map { if (it.id == tvId) it.copy(name = r.value.name) else it }) }
            is CloudResult.Failed -> handle(r)
        }
    }

    fun remove(tvId: String) = launchBusy {
        when (val r = c.cloud.removeTv(tvId)) {
            is CloudResult.Ok -> {
                _state.update { s ->
                    val left = s.tvs.filterNot { it.id == tvId }
                    val next = if (s.selectedId == tvId) left.firstOrNull() else s.selected
                    s.copy(tvs = left, selectedId = next?.id, addingTv = left.isEmpty(), message = "TV removed from your account.", messageIsError = false)
                        .let { if (s.selectedId == tvId) it.withDraftFrom(next) else it }
                }
            }
            is CloudResult.Failed -> handle(r)
        }
    }

    // --- Helpers -----------------------------------------------------------------------------

    /** Runs [block] with the busy flag set, ignoring taps while a request is in flight. */
    private fun launchBusy(block: suspend () -> Unit) {
        if (_state.value.busy) return
        _state.update { it.copy(busy = true) }
        viewModelScope.launch {
            try {
                block()
            } finally {
                _state.update { it.copy(busy = false) }
            }
        }
    }

    private fun handle(r: CloudResult.Failed) {
        if (r.error == CloudError.SIGNED_OUT) {
            _state.update { CloudUiState(configured = true, useLocal = it.useLocal, stage = CloudStage.SIGNED_OUT, email = it.email, message = r.error.friendly(), messageIsError = true) }
        } else {
            message(r.error.friendly(), true)
        }
    }

    private fun message(text: String, error: Boolean) = _state.update { it.copy(message = text, messageIsError = error) }

    private fun CloudUiState.withDraftFrom(tv: CloudTv?): CloudUiState = copy(
        draft = tv?.let { it.decodedContent() ?: PropertyContent() },
        baseVersion = tv?.version,
        dirty = false,
        conflict = false,
    )

    private fun fieldLabel(field: String): String = when (field) {
        "propertyName" -> "the property name"
        "guestName" -> "the guest name"
        "hostMessage" -> "the welcome message"
        "wifi.ssid" -> "the Wi-Fi network name"
        "wifi.password" -> "the Wi-Fi password"
        "checkOut.date", "checkOut.time" -> "the check-out time"
        "houseNotes" -> "the house notes"
        "places" -> "the nearby places"
        else -> "the host contact"
    }
}
