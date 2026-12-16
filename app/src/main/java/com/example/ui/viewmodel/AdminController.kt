package com.example.ui.viewmodel

import com.example.data.model.FirebaseUserRecord
import com.example.data.model.IgSession
import com.example.data.model.LoginResult
import com.example.data.repository.InstagramRepository
import com.example.util.safeRunCatching
import com.example.util.toUserFriendlyMessage
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

class AdminController(
    private val repository: InstagramRepository,
    private val scope: CoroutineScope,
) {
    private val _state = MutableStateFlow(AdminUiState())
    val state: StateFlow<AdminUiState> = _state.asStateFlow()

    fun loadAll() {
        scope.launch {
            _state.update { it.copy(isLoading = true, errorMessage = null) }
            safeRunCatching {
                val stats = repository.fetchAdminStats()
                val users = repository.fetchAllFirebaseUsers()
                val accounts = repository.fetchAllPooledAccounts()
                Triple(stats, users, accounts)
            }.onSuccess { (stats, users, accounts) ->
                _state.update {
                    it.copy(
                        isLoading = false,
                        stats = stats,
                        users = users,
                        pooledAccounts = accounts,
                    )
                }
            }.onFailure { e ->
                _state.update {
                    it.copy(
                        isLoading = false,
                        errorMessage = e.toUserFriendlyMessage("Admin ma'lumotlarini yuklashda xatolik"),
                    )
                }
            }
        }
    }

    fun updateUserSearch(query: String) {
        _state.update { it.copy(userSearchQuery = query) }
    }

    fun clearBanner() {
        _state.update { it.copy(statusMessage = null, errorMessage = null) }
    }

    fun deleteUser(user: FirebaseUserRecord) {
        scope.launch {
            _state.update { it.copy(isSubmittingAction = true, errorMessage = null, statusMessage = null) }
            safeRunCatching {
                repository.deleteFirebaseUser(user.userId)
                safeRunCatching { repository.fetchAdminStats() }.getOrDefault(_state.value.stats)
            }.onSuccess { stats ->
                val displayName = user.username.ifBlank { user.userId }
                _state.update { cur ->
                    cur.copy(
                        isSubmittingAction = false,
                        users = cur.users.filterNot { it.userId == user.userId },
                        stats = stats,
                        statusMessage = "@$displayName butunlay o'chirildi",
                    )
                }
            }.onFailure { e ->
                _state.update {
                    it.copy(
                        isSubmittingAction = false,
                        errorMessage = e.toUserFriendlyMessage("Foydalanuvchini o'chirishda xatolik"),
                    )
                }
            }
        }
    }

    fun removePooledAccount(userId: String) {
        scope.launch {
            _state.update { it.copy(isSubmittingAction = true, errorMessage = null) }
            safeRunCatching {
                repository.removePooledAccount(userId)
                val accounts = repository.fetchAllPooledAccounts()
                val stats = repository.fetchAdminStats()
                accounts to stats
            }.onSuccess { (accounts, stats) ->
                _state.update {
                    it.copy(
                        isSubmittingAction = false,
                        pooledAccounts = accounts,
                        stats = stats,
                        statusMessage = "Instagram hisob o'chirildi",
                    )
                }
            }.onFailure { e ->
                _state.update {
                    it.copy(
                        isSubmittingAction = false,
                        errorMessage = e.toUserFriendlyMessage("Hisobni o'chirishda xatolik"),
                    )
                }
            }
        }
    }

    fun addAccountWithCredentials(
        username: String,
        password: String,
        onNeedWebVerification: (checkpointUrl: String, reason: String, usernameHint: String) -> Unit,
        onFinished: () -> Unit,
    ) {
        scope.launch {
            _state.update { it.copy(isSubmittingAction = true, errorMessage = null, statusMessage = null) }
            when (val res = repository.loginForPoolOnly(username, password)) {
                is LoginResult.Success -> {
                    val profile = safeRunCatching { repository.fetchOwnProfile(res.session) }.getOrNull()
                    repository.upsertPooledAccountDirectly(
                        session = res.session.copy(username = profile?.username?.ifBlank { res.session.username } ?: res.session.username),
                        fullName = profile?.fullName.orEmpty(),
                        profilePicUrl = profile?.profilePicUrl.orEmpty(),
                    )
                    repository.prepareForNewAccountLogin()
                    val accounts = safeRunCatching { repository.fetchAllPooledAccounts() }.getOrDefault(_state.value.pooledAccounts)
                    val stats = safeRunCatching { repository.fetchAdminStats() }.getOrDefault(_state.value.stats)
                    _state.update {
                        it.copy(
                            isSubmittingAction = false,
                            pooledAccounts = accounts,
                            stats = stats,
                            statusMessage = "@${res.session.username} hisobi umumiy bazaga ulandi!",
                        )
                    }
                    onFinished()
                }
                is LoginResult.WebVerificationRequired -> {
                    _state.update { it.copy(isSubmittingAction = false) }
                    onNeedWebVerification(
                        res.checkpointUrl,
                        res.reason,
                        username.trim().removePrefix("@"),
                    )
                }
                is LoginResult.Error -> {
                    _state.update {
                        it.copy(isSubmittingAction = false, errorMessage = res.message)
                    }
                }
            }
        }
    }

    fun onWebSessionCapturedForAdmin(rawSession: IgSession) {
        scope.launch {
            _state.update { it.copy(isSubmittingAction = true, errorMessage = null) }
            val profile = safeRunCatching { repository.fetchOwnProfile(rawSession) }.getOrNull()
            val finalSession = rawSession.copy(
                username = profile?.username?.ifBlank { rawSession.username } ?: rawSession.username,
            )
            safeRunCatching {
                repository.upsertPooledAccountDirectly(
                    session = finalSession,
                    fullName = profile?.fullName.orEmpty(),
                    profilePicUrl = profile?.profilePicUrl.orEmpty(),
                )
            }
            repository.prepareForNewAccountLogin()
            val accounts = safeRunCatching { repository.fetchAllPooledAccounts() }.getOrDefault(_state.value.pooledAccounts)
            val stats = safeRunCatching { repository.fetchAdminStats() }.getOrDefault(_state.value.stats)
            _state.update {
                it.copy(
                    isSubmittingAction = false,
                    pooledAccounts = accounts,
                    stats = stats,
                    statusMessage = "@${finalSession.username.ifBlank { finalSession.userId }} hisobi bazaga muvaffaqiyatli qo'shildi!",
                )
            }
        }
    }
}
