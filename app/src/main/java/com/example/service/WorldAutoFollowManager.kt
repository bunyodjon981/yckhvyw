package com.example.service

import com.example.data.model.AutomationLogItem
import com.example.data.model.AutomationStatus
import com.example.data.model.IgSession
import com.example.data.model.IgUserItem
import com.example.data.remote.InstagramApiException
import com.example.data.remote.UzbekistanProfileFilter
import com.example.data.repository.InstagramRepository
import com.example.util.safeRunCatching
import com.example.util.toUserFriendlyMessage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

data class WorldFollowedProfile(
    val userId: String,
    val username: String,
    val fullName: String,
    val avatarUrl: String,
    val followersCount: Int,
    val followingCount: Int,
    val uzbekReason: String,
    val followBackSummary: String,
    val isPrivateRequested: Boolean,
    val timestampMillis: Long = System.currentTimeMillis(),
)

data class WorldAutoFollowUiState(
    val isEnabled: Boolean = false,
    val status: AutomationStatus = AutomationStatus.IDLE,
    val statusMessage: String = "",
    val currentCheckingUsername: String? = null,
    val countdownSeconds: Int = 0,
    val followedCount: Int = 0,
    val checkedCount: Int = 0,
    val skippedCount: Int = 0,
    val errorCount: Int = 0,
    val lastFollowedUsername: String? = null,
    val needsReauth: Boolean = false,
    val challengeUrl: String? = null,
    val gateBlocked: Boolean = false,
    val followedProfiles: List<WorldFollowedProfile> = emptyList(),
    val logs: List<AutomationLogItem> = emptyList(),
)

class WorldAutoFollowManager(
    private val repository: InstagramRepository,
) {
    private companion object {
        const val CREATOR_USERNAME = "7075_pro"
        const val FREE_ACTION_LIMIT = 10

        val FALLBACK_UZBEK_QUERIES = listOf(
            "toshkent", "samarqand", "buxoro", "andijon", "namangan",
            "fargona", "xorazm", "qarshi", "navoiy", "jizzax",
            "azizbek", "dilnoza", "sardor", "madina", "jasur",
            "sevara", "umidjon", "behruz", "doston", "otabek",
            "uzbek", "tashkent", "_uz",
        )
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var workerJob: Job? = null

    private val _state = MutableStateFlow(WorldAutoFollowUiState())
    val state: StateFlow<WorldAutoFollowUiState> = _state.asStateFlow()

    fun start(sessionOverride: IgSession? = null) {
        if (workerJob?.isActive == true) return

        workerJob = scope.launch {
            val session = sessionOverride ?: repository.getCurrentSession()
            if (session == null || !session.isValid) {
                _state.update {
                    it.copy(
                        isEnabled = false,
                        status = AutomationStatus.ERROR,
                        statusMessage = "Avval Instagram hisobingizni ulang.",
                        countdownSeconds = 0,
                    )
                }
                return@launch
            }

            repository.restoreSessionCookies(session)

            if (!verifyActionGate(session)) {
                _state.update {
                    it.copy(
                        isEnabled = false,
                        status = AutomationStatus.STOPPED,
                        statusMessage = "10 ta bepul limit tugadi. Davom etish uchun @$CREATOR_USERNAME hisobiga obuna bo'ling.",
                        countdownSeconds = 0,
                        gateBlocked = true,
                    )
                }
                return@launch
            }

            _state.update {
                WorldAutoFollowUiState(
                    isEnabled = true,
                    status = AutomationStatus.RUNNING,
                    statusMessage = "O'zbekiston profillari izlanmoqda...",
                )
            }

            try {
                val seenCandidateIds = HashSet<String>().apply { add(session.userId) }
                val visitedSeedIds = HashSet<String>().apply { add(session.userId) }
                val myFollowingIds = HashSet<String>()
                val myFollowerIds = HashSet<String>()

                val candidateQueue = ArrayDeque<IgUserItem>()
                val backupSeeds = ArrayList<IgUserItem>()
                val localDiscoveredSeeds = ArrayList<IgUserItem>()

                val fallbackQueries = FALLBACK_UZBEK_QUERIES.shuffled()
                var fallbackQueryIndex = 0

                // Silently load user's own connections (up to 3 pages each) and pick one at random
                var followingCursor: String? = null
                repeat(3) {
                    val res = safeRunCatching {
                        repository.fetchFollowingPage(session.userId, followingCursor, session)
                    }
                    res.exceptionOrNull()?.let { err ->
                        if (err is InstagramApiException && (err.isRateLimited || err.code == 401 || !err.checkpointUrl.isNullOrBlank())) {
                            throw err
                        }
                    }
                    val page = res.getOrNull() ?: return@repeat
                    page.users.forEach { u ->
                        myFollowingIds.add(u.userId)
                        if (!u.isPrivate && u.userId !in visitedSeedIds) {
                            backupSeeds.add(u)
                        }
                    }
                    followingCursor = page.nextMaxId
                    if (followingCursor.isNullOrBlank()) return@repeat
                }

                var followersCursor: String? = null
                repeat(3) {
                    val res = safeRunCatching {
                        repository.fetchFollowersPage(session.userId, followersCursor, session)
                    }
                    res.exceptionOrNull()?.let { err ->
                        if (err is InstagramApiException && (err.isRateLimited || err.code == 401 || !err.checkpointUrl.isNullOrBlank())) {
                            throw err
                        }
                    }
                    val page = res.getOrNull() ?: return@repeat
                    page.users.forEach { u ->
                        myFollowerIds.add(u.userId)
                        if (!u.isPrivate && u.userId !in visitedSeedIds) {
                            backupSeeds.add(u)
                        }
                    }
                    followersCursor = page.nextMaxId
                    if (followersCursor.isNullOrBlank()) return@repeat
                }

                backupSeeds.shuffle()

                var activeSeed: IgUserItem? = if (backupSeeds.isNotEmpty()) {
                    backupSeeds.removeAt(0).also { visitedSeedIds.add(it.userId) }
                } else {
                    null
                }
                var activeSeedCursor: String? = null
                var activeSeedHasMore = activeSeed != null

                while (isActive) {
                    // Load next page of activeSeed's followers, or pick next account when ALL followers of activeSeed are done
                    if (candidateQueue.isEmpty()) {
                        if (activeSeed != null && activeSeedHasMore) {
                            val currentSeed = activeSeed
                            _state.update {
                                it.copy(
                                    currentCheckingUsername = currentSeed.username,
                                    countdownSeconds = 0,
                                    statusMessage = "@${currentSeed.username} obunachilari ko'rilmoqda...",
                                )
                            }

                            val prevCursor = activeSeedCursor
                            val pageRes = safeRunCatching {
                                repository.fetchFollowersPage(currentSeed.userId, prevCursor, session)
                            }
                            pageRes.exceptionOrNull()?.let { err ->
                                if (err is InstagramApiException && (err.isRateLimited || err.code == 401 || !err.checkpointUrl.isNullOrBlank())) {
                                    throw err
                                }
                            }
                            val page = pageRes.getOrNull()
                            if (page == null) {
                                // Current seed couldn't be expanded further (e.g. turned private/unavailable); move to next seed
                                activeSeedHasMore = false
                            } else {
                                page.users.forEach { user ->
                                    if (user.userId == session.userId) return@forEach
                                    if (user.followedByMe || user.outgoingRequest) myFollowingIds.add(user.userId)
                                    if (user.followsMe) myFollowerIds.add(user.userId)

                                    if (!user.isPrivate && user.userId !in visitedSeedIds && backupSeeds.size < 300) {
                                        backupSeeds.add(user)
                                    }
                                    if (user.userId !in seenCandidateIds &&
                                        user.userId !in myFollowingIds &&
                                        user.userId !in myFollowerIds &&
                                        !user.followedByMe &&
                                        !user.outgoingRequest &&
                                        !user.followsMe
                                    ) {
                                        candidateQueue.addLast(user)
                                    }
                                }
                                activeSeedCursor = page.nextMaxId
                                if (activeSeedCursor.isNullOrBlank() || activeSeedCursor == prevCursor || page.users.isEmpty()) {
                                    activeSeedHasMore = false
                                }
                            }
                        } else {
                            // Finished all followers of activeSeed! Pick another account right from inside it (or backup pool)
                            val nextPool = if (localDiscoveredSeeds.isNotEmpty()) {
                                localDiscoveredSeeds
                            } else {
                                backupSeeds
                            }
                            var picked: IgUserItem? = null
                            while (nextPool.isNotEmpty() && picked == null) {
                                val randomIdx = (0 until nextPool.size).random()
                                val candidateSeed = nextPool.removeAt(randomIdx)
                                if (visitedSeedIds.add(candidateSeed.userId)) {
                                    picked = candidateSeed
                                }
                            }

                            if (picked != null) {
                                localDiscoveredSeeds.clear()
                                activeSeed = picked
                                activeSeedCursor = null
                                activeSeedHasMore = true
                                continue
                            }

                            // Backup search only if both pools are empty
                            var searchTries = 0
                            while (backupSeeds.isEmpty() && searchTries < 4 && isActive) {
                                searchTries++
                                val q = fallbackQueries[fallbackQueryIndex % fallbackQueries.size]
                                fallbackQueryIndex++
                                val searchRes = safeRunCatching { repository.searchUsers(q, session) }
                                searchRes.exceptionOrNull()?.let { err ->
                                    if (err is InstagramApiException && (err.isRateLimited || err.code == 401 || !err.checkpointUrl.isNullOrBlank())) {
                                        throw err
                                    }
                                }
                                searchRes.getOrNull().orEmpty().shuffled().forEach { u ->
                                    if (!u.isPrivate && u.userId !in visitedSeedIds) {
                                        backupSeeds.add(u)
                                    }
                                }
                            }

                            if (backupSeeds.isNotEmpty()) {
                                val firstBackup = backupSeeds.removeAt(0)
                                if (visitedSeedIds.add(firstBackup.userId)) {
                                    activeSeed = firstBackup
                                    activeSeedCursor = null
                                    activeSeedHasMore = true
                                }
                            } else {
                                delay(2_000)
                            }
                        }

                        if (candidateQueue.isEmpty()) continue
                    }

                    val candidate = candidateQueue.removeFirst()
                    if (!seenCandidateIds.add(candidate.userId)) continue

                    if (candidate.userId in myFollowingIds ||
                        candidate.userId in myFollowerIds ||
                        candidate.followedByMe ||
                        candidate.outgoingRequest ||
                        candidate.followsMe
                    ) {
                        continue
                    }

                    if (UzbekistanProfileFilter.hasQuickForeignMarker(candidate.username, candidate.fullName)) {
                        _state.update {
                            it.copy(
                                checkedCount = it.checkedCount + 1,
                                skippedCount = it.skippedCount + 1,
                            )
                        }
                        continue
                    }

                    _state.update {
                        it.copy(
                            currentCheckingUsername = candidate.username,
                            statusMessage = "@${candidate.username} profili tekshirilmoqda...",
                        )
                    }

                    val profileResult = safeRunCatching {
                        repository.fetchProfileFast(candidate.userId, candidate.username, session)
                    }
                    val profileErr = profileResult.exceptionOrNull()
                    if (profileErr is InstagramApiException &&
                        (profileErr.isRateLimited || profileErr.code == 401 || !profileErr.checkpointUrl.isNullOrBlank())
                    ) {
                        throw profileErr
                    }
                    val profile = profileResult.getOrNull()
                    if (profile == null) {
                        // Never stop the whole loop just because one candidate profile wasn't reachable
                        _state.update { it.copy(checkedCount = it.checkedCount + 1, errorCount = it.errorCount + 1) }
                        continue
                    }

                    _state.update { it.copy(checkedCount = it.checkedCount + 1) }

                    val eval = UzbekistanProfileFilter.evaluate(profile)
                    if (!profile.isPrivate && profile.userId !in visitedSeedIds) {
                        val seedCandidate = candidate.copy(
                            userId = profile.userId.ifBlank { candidate.userId },
                            username = profile.username.ifBlank { candidate.username },
                            fullName = profile.fullName.ifBlank { candidate.fullName },
                            profilePicUrl = profile.profilePicUrl.ifBlank { candidate.profilePicUrl },
                            isPrivate = profile.isPrivate,
                            isVerified = profile.isVerified,
                        )
                        if (eval.isUzbekistan && localDiscoveredSeeds.size < 150) {
                            localDiscoveredSeeds.add(seedCandidate)
                        } else if (profile.followersCount >= 20 && backupSeeds.size < 300) {
                            backupSeeds.add(seedCandidate)
                        }
                    }

                    if (!eval.shouldFollow) {
                        val reason = eval.skipReason ?: "O'tkazib yuborildi"
                        appendLog(
                            session.userId,
                            candidate,
                            actionType = "WORLD_SKIP",
                            label = reason,
                            isSuccess = false,
                            isSkipped = true,
                        )
                        _state.update { it.copy(skippedCount = it.skippedCount + 1) }
                        continue
                    }

                    val fs = safeRunCatching {
                        repository.fetchFriendshipStatus(profile.userId, session)
                    }.also { res ->
                        res.exceptionOrNull()?.let { err ->
                            if (err is InstagramApiException && (err.isRateLimited || err.code == 401 || !err.checkpointUrl.isNullOrBlank())) {
                                throw err
                            }
                        }
                    }.getOrNull()

                    if (fs != null && (fs.following || fs.outgoingRequest || fs.followedBy)) {
                        if (fs.following || fs.outgoingRequest) myFollowingIds.add(profile.userId)
                        if (fs.followedBy) myFollowerIds.add(profile.userId)
                        val reason = if (fs.followedBy) {
                            "Sizga obuna bo'lgan — o'tkazildi"
                        } else {
                            "Allaqachon obuna bo'lgansiz — o'tkazildi"
                        }
                        appendLog(
                            session.userId,
                            candidate,
                            actionType = "WORLD_SKIP",
                            label = reason,
                            isSuccess = false,
                            isSkipped = true,
                        )
                        _state.update { it.copy(skippedCount = it.skippedCount + 1) }
                        continue
                    }

                    if (!verifyActionGate(session)) {
                        _state.update {
                            it.copy(
                                isEnabled = false,
                                status = AutomationStatus.STOPPED,
                                statusMessage = "10 ta bepul limit tugadi. Davom etish uchun @$CREATOR_USERNAME hisobiga obuna bo'ling.",
                                countdownSeconds = 0,
                                currentCheckingUsername = null,
                                gateBlocked = true,
                            )
                        }
                        return@launch
                    }

                    // Steady, natural 5-second interval per follow
                    for (sec in 5 downTo 1) {
                        if (!isActive) break
                        _state.update {
                            it.copy(
                                countdownSeconds = sec,
                                statusMessage = "@${profile.username} (${eval.uzbekReason}) • ${sec}s dan keyin obuna",
                            )
                        }
                        repeat(5) {
                            if (!isActive) return@repeat
                            delay(200)
                        }
                    }
                    if (!isActive) break
                    _state.update {
                        it.copy(
                            countdownSeconds = 0,
                            statusMessage = "@${profile.username} ga obuna bo'linmoqda...",
                        )
                    }

                    try {
                        val followRes = repository.followUser(
                            targetUserId = profile.userId,
                            session = session,
                            targetUsername = profile.username,
                        )
                        if (!followRes.following && !followRes.outgoingRequest) {
                            throw InstagramApiException(400, "Instagram obunani tasdiqlamadi")
                        }

                        myFollowingIds.add(profile.userId)

                        if (followRes.alreadyFollowingBefore) {
                            appendLog(
                                session.userId,
                                candidate,
                                actionType = "WORLD_SKIP",
                                label = "Allaqachon obuna bo'lgansiz — o'tkazildi",
                                isSuccess = false,
                                isSkipped = true,
                            )
                            _state.update { it.copy(skippedCount = it.skippedCount + 1) }
                        } else {
                            val record = WorldFollowedProfile(
                                userId = profile.userId,
                                username = profile.username,
                                fullName = profile.fullName,
                                avatarUrl = profile.profilePicUrl,
                                followersCount = profile.followersCount,
                                followingCount = profile.followingCount,
                                uzbekReason = eval.uzbekReason,
                                followBackSummary = eval.followBackSummary,
                                isPrivateRequested = followRes.outgoingRequest,
                            )
                            val logNote = if (followRes.outgoingRequest) {
                                "So'rov yuborildi • ${eval.followBackSummary}"
                            } else {
                                "Obuna bo'lindi • ${eval.followBackSummary}"
                            }
                            appendLog(
                                session.userId,
                                candidate,
                                actionType = "WORLD_FOLLOW",
                                label = logNote,
                                isSuccess = true,
                                isSkipped = false,
                            )
                            _state.update { cur ->
                                val nextFollowed = (listOf(record) + cur.followedProfiles)
                                    .distinctBy { it.userId }
                                    .take(200)
                                cur.copy(
                                    followedCount = cur.followedCount + 1,
                                    lastFollowedUsername = profile.username,
                                    statusMessage = "Obuna bo'lindi: @${profile.username} (${eval.uzbekReason})",
                                    followedProfiles = nextFollowed,
                                )
                            }
                        }
                    } catch (e: InstagramApiException) {
                        appendLog(
                            session.userId,
                            candidate,
                            actionType = "WORLD_ERROR",
                            label = e.message,
                            isSuccess = false,
                            isSkipped = false,
                        )
                        _state.update { it.copy(errorCount = it.errorCount + 1) }
                        if (e.isRateLimited || e.code == 401 || !e.checkpointUrl.isNullOrBlank()) {
                            throw e
                        }
                    }
                }
            } catch (_: CancellationException) {
                _state.update {
                    it.copy(
                        isEnabled = false,
                        status = AutomationStatus.STOPPED,
                        statusMessage = "Ochiq dunyo — O'zbekiston avtomatik obunasi o'chirildi.",
                        countdownSeconds = 0,
                        currentCheckingUsername = null,
                    )
                }
            } catch (e: InstagramApiException) {
                _state.update {
                    it.copy(
                        isEnabled = false,
                        status = if (e.isRateLimited) AutomationStatus.RATE_LIMITED else AutomationStatus.ERROR,
                        statusMessage = e.message,
                        countdownSeconds = 0,
                        currentCheckingUsername = null,
                        needsReauth = e.isChallengeOrExpired || e.code == 401 || !e.checkpointUrl.isNullOrBlank(),
                        challengeUrl = e.checkpointUrl,
                    )
                }
            } catch (e: Exception) {
                _state.update {
                    it.copy(
                        isEnabled = false,
                        status = AutomationStatus.ERROR,
                        statusMessage = e.toUserFriendlyMessage("Ochiq dunyo jarayonida xatolik"),
                        countdownSeconds = 0,
                        currentCheckingUsername = null,
                    )
                }
            }
        }
    }

    fun stop(userMessage: String = "Ochiq dunyo — O'zbekiston avtomatik obunasi o'chirildi.") {
        workerJob?.cancel()
        workerJob = null
        _state.update {
            it.copy(
                isEnabled = false,
                status = if (it.status == AutomationStatus.IDLE) AutomationStatus.IDLE else AutomationStatus.STOPPED,
                statusMessage = userMessage,
                countdownSeconds = 0,
                currentCheckingUsername = null,
            )
        }
    }

    private suspend fun verifyActionGate(session: IgSession): Boolean {
        if (session.username.equals(CREATOR_USERNAME, ignoreCase = true)) {
            return true
        }
        val count = repository.getCompletedActionCount(session.userId)
        if (count < FREE_ACTION_LIMIT) return true
        return safeRunCatching {
            repository.checkFollowsTargetAccount(CREATOR_USERNAME, session)
        }.getOrDefault(false)
    }

    private suspend fun appendLog(
        ownerUserId: String,
        user: IgUserItem,
        actionType: String,
        label: String,
        isSuccess: Boolean,
        isSkipped: Boolean,
    ) {
        val logItem = AutomationLogItem(
            id = "world_${user.userId}_${System.currentTimeMillis()}",
            username = user.username,
            avatarUrl = user.profilePicUrl,
            statusLabel = label,
            isSuccess = isSuccess,
            isSkipped = isSkipped,
        )
        _state.update { it.copy(logs = (listOf(logItem) + it.logs).take(120)) }
        repository.logAction(
            ownerUserId = ownerUserId,
            targetUserId = user.userId,
            targetUsername = user.username,
            targetAvatarUrl = user.profilePicUrl,
            actionType = actionType,
            note = label,
        )
    }
}
