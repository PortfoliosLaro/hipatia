package com.uncamporojo.hipatia.ui.session

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.uncamporojo.hipatia.data.catalog.InstanceView
import com.uncamporojo.hipatia.data.catalog.MirrorService
import com.uncamporojo.hipatia.data.catalog.SearchProviderId
import com.uncamporojo.hipatia.data.catalog.SearchQuery
import com.uncamporojo.hipatia.data.catalog.ShadowCatalogRepository
import com.uncamporojo.hipatia.data.catalog.SlumCatalogueManager
import com.uncamporojo.hipatia.data.catalog.WebVerificationRequiredException
import com.uncamporojo.hipatia.data.catalog.ZLibraryEapiClient
import com.uncamporojo.hipatia.data.catalog.ZLibrarySession
import com.uncamporojo.hipatia.data.local.HipatiaPreferencesManager
import com.uncamporojo.hipatia.data.model.ClubDocument
import com.uncamporojo.hipatia.data.model.ClubMemberDocument
import com.uncamporojo.hipatia.data.model.UserDocument
import com.uncamporojo.hipatia.data.repository.BetaAccessObservation
import com.uncamporojo.hipatia.data.repository.HipatiaAuthRepository
import com.uncamporojo.hipatia.data.repository.HipatiaSyncRepository
import com.uncamporojo.hipatia.data.update.GitHubAppUpdateManager
import com.uncamporojo.hipatia.domain.auth.BetaAccessRules
import com.uncamporojo.hipatia.domain.auth.BetaAccessStatus
import com.uncamporojo.hipatia.domain.library.BookRatingKey
import com.uncamporojo.hipatia.domain.library.LibrarySanitizer
import com.uncamporojo.hipatia.domain.library.ManualReadingProgressRules
import com.uncamporojo.hipatia.domain.update.AppReleaseInfo
import java.io.File
import kotlin.math.roundToInt
import com.uncamporojo.hipatia.domain.profile.ProfileBadgeSpec
import com.uncamporojo.hipatia.domain.profile.ProfileBadgesEngine
import com.uncamporojo.hipatia.ui.mock.HipatiaMockData
import com.uncamporojo.hipatia.ui.model.BookChapterContent
import com.uncamporojo.hipatia.ui.model.BookUiModel
import com.uncamporojo.hipatia.ui.model.ClubEventUiModel
import com.uncamporojo.hipatia.ui.model.ClubRole
import com.uncamporojo.hipatia.ui.model.ClubUiActions
import com.uncamporojo.hipatia.ui.model.KindleHighlightQuote
import com.uncamporojo.hipatia.ui.model.PollUiModel
import com.uncamporojo.hipatia.ui.model.ProgressDisplayMode
import com.uncamporojo.hipatia.ui.model.PublicProfileUiModel
import com.uncamporojo.hipatia.ui.model.ReaderBookState
import com.uncamporojo.hipatia.ui.model.ThoughtCommentUiModel
import com.uncamporojo.hipatia.ui.model.ThoughtPostUiModel
import com.uncamporojo.hipatia.ui.model.UserBookListUiModel
import com.uncamporojo.hipatia.ui.model.UserBookRatingUiModel
import com.uncamporojo.hipatia.ui.model.UserClubMembershipUiModel
import com.uncamporojo.hipatia.ui.model.UserProfileUiModel
import com.uncamporojo.hipatia.ui.model.filterCatalogBooks
import com.uncamporojo.hipatia.ui.theme.ThemeMode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

enum class SessionStage {
    LOADING,
    UNAUTHENTICATED,
    NEEDS_BETA_ACCESS,
    NEEDS_GOOGLE_HANDLE,
    NEEDS_CLUB_ONBOARDING,
    AUTHENTICATED_READY
}

/**
 * Acción pendiente de reanudar automáticamente tras superar una verificación web manual.
 */
sealed interface PendingChallengeAction {
    data object CatalogSearch : PendingChallengeAction
    data object ZLibraryBrowserLogin : PendingChallengeAction
    data class PollProposalSearch(val query: String) : PendingChallengeAction
    data class BookDownload(
        val book: BookUiModel,
        val openReaderAfter: Boolean,
        val openExternallyAfter: Boolean = false,
        val forceInternalReader: Boolean = false
    ) : PendingChallengeAction
}

/**
 * Estado del flujo opcional de actualización de la aplicación desde GitHub Releases.
 */
sealed interface AppUpdateDialogState {
    data object Hidden : AppUpdateDialogState
    data class Available(val release: AppReleaseInfo) : AppUpdateDialogState
    data class Downloading(val release: AppReleaseInfo, val progress: Float?) : AppUpdateDialogState
    data class ReadyToInstall(
        val release: AppReleaseInfo,
        val apkFile: File,
        val needsPermission: Boolean,
        val permissionDeniedOnce: Boolean = false
    ) : AppUpdateDialogState
    data class Error(val release: AppReleaseInfo, val message: String) : AppUpdateDialogState
}

/**
 * Solicitud activa de verificación web visible para desbloquear una búsqueda o descarga.
 */
data class PendingWebVerification(
    val targetUrl: String,
    val providerName: String,
    val action: PendingChallengeAction,
    val fallbackUrls: List<String> = emptyList(),
    val requireExplicitLogin: Boolean = false
)

data class HipatiaSessionUiState(
    val stage: SessionStage = SessionStage.LOADING,
    val isBusy: Boolean = false,
    val errorMessage: String? = null,
    val infoMessage: String? = null,
    val userProfile: UserProfileUiModel = HipatiaMockData.currentUser.copy(
        activeClubId = null,
        clubName = null,
        clubInviteCode = null,
        clubRole = null
    ),
    val rawUserDocument: UserDocument? = null,
    val pendingGoogleDisplayName: String = "",
    val pendingGoogleEmail: String = "",
    val clubMemberships: List<UserClubMembershipUiModel> = emptyList(),
    val userBookRatings: List<UserBookRatingUiModel> = emptyList(),
    val userBookLists: List<UserBookListUiModel> = emptyList(),
    val activeClubDocument: ClubDocument? = null,
    val bookOfTheMonth: BookUiModel? = null,
    val activePoll: PollUiModel? = null,
    val thoughts: List<ThoughtPostUiModel> = emptyList(),
    val events: List<ClubEventUiModel> = emptyList(),
    val readBooks: List<BookUiModel> = emptyList(),
    val downloadedBooks: List<BookUiModel> = emptyList(),
    val catalogBooks: List<BookUiModel> = emptyList(),
    val clubMembers: List<ClubMemberDocument> = emptyList(),
    val activeThoughtIdForComments: String? = null,
    val activeThoughtComments: List<ThoughtCommentUiModel> = emptyList(),
    val isSavingClubAction: Boolean = false,
    val pollProposalSearchQuery: String = "",
    val pollProposalSearchResults: List<BookUiModel> = emptyList(),
    val isSearchingPollProposal: Boolean = false,
    val isClubOnboardingDialogRequested: Boolean = false,
    val isCatalogSearching: Boolean = false,
    val catalogSearchQuery: String = "",
    val catalogSuggestions: List<String> = emptyList(),
    val isLoadingSuggestions: Boolean = false,
    val searchSource: SearchProviderId = SearchProviderId.AUTO,
    val searchLanguage: String = "Todos",
    val searchFileType: String = "Todos",
    val searchYear: String = "Todos",
    val searchSort: String = "Relevancia",
    val searchAuthor: String = "",
    val searchPublisher: String = "",
    val catalogPage: Int = 1,
    val hasMoreCatalogPages: Boolean = false,
    val isLoadingNextCatalogPage: Boolean = false,
    val catalogSearchStatusLabel: String = "Tendencias del catálogo",
    val selectedDiscoveryCategory: String = ShadowCatalogRepository.DISCOVERY_CATEGORIES.first().first,
    val discoveryCategories: List<String> = ShadowCatalogRepository.DISCOVERY_CATEGORIES.map { it.first },
    val trendingItems: List<ShadowCatalogRepository.TrendingCoverItem> = emptyList(),
    val isTrendingLoading: Boolean = false,
    val progressDisplayMode: ProgressDisplayMode = ProgressDisplayMode.PERCENTAGE,
    val preferredExportFormat: String = "EPUB",
    val readerPreferenceEpub: String = HipatiaPreferencesManager.READER_PREF_INTERNAL,
    val readerPreferencePdf: String = HipatiaPreferencesManager.READER_PREF_INTERNAL,
    val syncedThemeMode: ThemeMode? = null,
    val notifyNewPolls: Boolean = true,
    val notifyClubSessions: Boolean = true,
    val notifyThoughtReplies: Boolean = true,
    val activeReaderBook: BookUiModel? = null,
    val readerStatesByBookId: Map<String, ReaderBookState> = emptyMap(),
    val localDownloadedIds: Set<String> = emptySet(),
    val downloadingBookIds: Set<String> = emptySet(),
    val openingReaderBookId: String? = null,
    val isExportingBook: Boolean = false,
    val isPublishingThought: Boolean = false,
    val isVotingPoll: Boolean = false,
    val zLibEmail: String? = null,
    val zLibConnected: Boolean = false,
    val zLibDownloadsInfo: String? = null,
    val zLibErrorMessage: String? = null,
    val isZLibAuthenticating: Boolean = false,
    val mirrorAutoMode: Boolean = true,
    val mirrorsByService: Map<MirrorService, List<InstanceView>> = emptyMap(),
    val isRefreshingMirrors: Boolean = false,
    val backgroundVerification: Boolean = true,
    val readerBlueLightFilter: Boolean = true,
    val pendingWebVerification: PendingWebVerification? = null,
    val activePublicProfile: PublicProfileUiModel? = null,
    val isLoadingPublicProfile: Boolean = false,
    val isUploadingAvatar: Boolean = false,
    val profileBadges: List<ProfileBadgeSpec> = emptyList(),
    val betaAccessStatus: BetaAccessStatus = BetaAccessStatus.LOADING,
    val betaAccessEmail: String = "",
    val betaAccessDisplayName: String = "",
    val isRequestingBetaAccess: Boolean = false,
    val appUpdateState: AppUpdateDialogState = AppUpdateDialogState.Hidden
)

class HipatiaSessionViewModel(
    private val authRepository: HipatiaAuthRepository = HipatiaAuthRepository(),
    private val syncRepository: HipatiaSyncRepository = HipatiaSyncRepository(),
    private val shadowCatalogRepository: ShadowCatalogRepository = ShadowCatalogRepository()
) : ViewModel() {

    private val _uiState = MutableStateFlow(HipatiaSessionUiState())
    val uiState: StateFlow<HipatiaSessionUiState> = _uiState.asStateFlow()

    private var activeZLibSession: ZLibrarySession? = null
    private var preferencesManagerRef: HipatiaPreferencesManager? = null

    private val clubController = ClubOperationsController(
        syncRepository = syncRepository,
        shadowCatalogRepository = shadowCatalogRepository,
        scope = viewModelScope,
        stateReader = { _uiState.value },
        stateUpdater = { transform -> _uiState.update(transform) },
        zLibSessionProvider = { activeZLibSession },
        authRepository = authRepository
    )

    private var betaAccessJob: Job? = null
    private var userProfileJob: Job? = null
    private var userReadingStatesJob: Job? = null
    private var userClubMembershipsJob: Job? = null
    private var userBookRatingsJob: Job? = null
    private var userBookListsJob: Job? = null
    private var clubSyncJob: Job? = null
    private var hasCheckedAppUpdate: Boolean = false
    private var appUpdateDownloadJob: Job? = null
    private var activeAuthUid: String? = null
    private var approvedBetaUid: String? = null
    private var observedClubId: String? = null
    private var hasLoadedClubMemberships: Boolean = false
    private val legacyMigrationAttemptedKeys = mutableSetOf<String>()
    private var handlingRemovedClubId: String? = null
    private var lastSyncedMembershipSnapshotKey: String? = null
    private var lastSyncedPublicProfileKey: String? = null
    private var catalogSearchJob: Job? = null
    private var catalogCardEnrichmentJob: Job? = null
    private var suggestionsJob: Job? = null
    private var nextPageJob: Job? = null
    private var trendingLoadJob: Job? = null
    private val readerSyncJobsByBookId = mutableMapOf<String, Job>()
    private var baseClubCatalog: List<BookUiModel> = emptyList()
    private var discoverySeedOffset: Int = (System.currentTimeMillis() % 6).toInt()

    init {
        observeAuthChanges()
    }

    private fun cancelAuthenticatedDataJobs() {
        userProfileJob?.cancel()
        userReadingStatesJob?.cancel()
        userClubMembershipsJob?.cancel()
        userBookRatingsJob?.cancel()
        userBookListsJob?.cancel()
        clubSyncJob?.cancel()
        readerSyncJobsByBookId.values.forEach { it.cancel() }
        readerSyncJobsByBookId.clear()
        observedClubId = null
        hasLoadedClubMemberships = false
        legacyMigrationAttemptedKeys.clear()
        handlingRemovedClubId = null
        lastSyncedMembershipSnapshotKey = null
        lastSyncedPublicProfileKey = null
    }

    private fun observeAuthChanges() {
        viewModelScope.launch {
            authRepository.observeAuthUser().collectLatest { firebaseUser ->
                betaAccessJob?.cancel()
                cancelAuthenticatedDataJobs()
                approvedBetaUid = null
                activeAuthUid = firebaseUser?.uid

                if (firebaseUser == null) {
                    clubController.closeThoughtComments()
                    clubController.clearPollProposalSearch()
                    clubController.closePublicProfile()
                    _uiState.update {
                        it.copy(
                            stage = SessionStage.UNAUTHENTICATED,
                            isBusy = false,
                            rawUserDocument = null,
                            isClubOnboardingDialogRequested = false,
                            clubMemberships = emptyList(),
                            userBookRatings = emptyList(),
                            userBookLists = emptyList(),
                            activeClubDocument = null,
                            bookOfTheMonth = null,
                            activePoll = null,
                            thoughts = emptyList(),
                            events = emptyList(),
                            clubMembers = emptyList(),
                            readBooks = emptyList(),
                            downloadedBooks = emptyList(),
                            localDownloadedIds = emptySet(),
                            readerStatesByBookId = emptyMap(),
                            activeReaderBook = null,
                            activePublicProfile = null,
                            isLoadingPublicProfile = false,
                            isUploadingAvatar = false,
                            profileBadges = emptyList(),
                            betaAccessStatus = BetaAccessStatus.LOADING,
                            betaAccessEmail = "",
                            betaAccessDisplayName = "",
                            isRequestingBetaAccess = false
                        )
                    }
                } else {
                    startObservingBetaAccess(
                        uid = firebaseUser.uid,
                        fallbackName = firebaseUser.displayName ?: "Lector",
                        fallbackEmail = firebaseUser.email ?: ""
                    )
                }
            }
        }
    }

    private fun startObservingBetaAccess(
        uid: String,
        fallbackName: String,
        fallbackEmail: String
    ) {
        betaAccessJob?.cancel()
        _uiState.update {
            it.copy(
                betaAccessStatus = BetaAccessStatus.LOADING,
                betaAccessEmail = fallbackEmail,
                betaAccessDisplayName = fallbackName,
                errorMessage = null
            )
        }
        betaAccessJob = viewModelScope.launch {
            syncRepository.observeBetaAccess(uid).collectLatest { observation ->
                when (observation) {
                    is BetaAccessObservation.Error -> {
                        cancelAuthenticatedDataJobs()
                        approvedBetaUid = null
                        _uiState.update {
                            it.copy(
                                stage = SessionStage.NEEDS_BETA_ACCESS,
                                betaAccessStatus = BetaAccessStatus.ERROR,
                                isBusy = false
                            )
                        }
                    }
                    is BetaAccessObservation.Loaded -> {
                        val doc = observation.document
                        val status = BetaAccessRules.resolveBetaAccessStatus(
                            rawStatus = doc?.status,
                            hasDocument = doc != null
                        )
                        if (status == BetaAccessStatus.APPROVED) {
                            _uiState.update {
                                it.copy(
                                    betaAccessStatus = BetaAccessStatus.APPROVED,
                                    isRequestingBetaAccess = false,
                                    errorMessage = null
                                )
                            }
                            if (approvedBetaUid != uid) {
                                approvedBetaUid = uid
                                startObservingUserProfile(
                                    uid = uid,
                                    fallbackName = fallbackName,
                                    fallbackEmail = fallbackEmail
                                )
                                startObservingUserReadingStates(uid = uid)
                                startObservingUserClubMemberships(uid = uid)
                                startObservingUserBookRatings(uid = uid)
                                startObservingUserBookLists(uid = uid)
                            }
                        } else {
                            cancelAuthenticatedDataJobs()
                            approvedBetaUid = null
                            _uiState.update {
                                it.copy(
                                    stage = SessionStage.NEEDS_BETA_ACCESS,
                                    betaAccessStatus = status,
                                    isBusy = false
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    fun requestBetaAccess() {
        val current = _uiState.value
        if (current.isRequestingBetaAccess) return
        val uid = activeAuthUid ?: return

        viewModelScope.launch {
            _uiState.update { it.copy(isRequestingBetaAccess = true, errorMessage = null) }
            val result = syncRepository.requestBetaAccess(
                uid = uid,
                email = current.betaAccessEmail,
                displayName = current.betaAccessDisplayName
            )
            result.fold(
                onSuccess = {
                    _uiState.update { it.copy(isRequestingBetaAccess = false) }
                },
                onFailure = {
                    _uiState.update {
                        it.copy(
                            isRequestingBetaAccess = false,
                            errorMessage = "No se pudo enviar la solicitud. Comprueba tu conexión e inténtalo de nuevo."
                        )
                    }
                }
            )
        }
    }

    fun retryBetaAccessCheck() {
        val uid = activeAuthUid ?: return
        val current = _uiState.value
        startObservingBetaAccess(
            uid = uid,
            fallbackName = current.betaAccessDisplayName.ifBlank { "Lector" },
            fallbackEmail = current.betaAccessEmail
        )
    }

    private fun startObservingUserProfile(
        uid: String,
        fallbackName: String,
        fallbackEmail: String
    ) {
        userProfileJob?.cancel()
        userProfileJob = viewModelScope.launch {
            syncRepository.observeUserDocument(uid).collectLatest { userDoc ->
                if (userDoc == null || userDoc.handle.isBlank()) {
                    _uiState.update {
                        it.copy(
                            stage = SessionStage.NEEDS_GOOGLE_HANDLE,
                            pendingGoogleDisplayName = fallbackName,
                            pendingGoogleEmail = fallbackEmail,
                            isBusy = false
                        )
                    }
                    return@collectLatest
                }

                val uiProfile = userDoc.toUiModel()
                val nextStage = if (!userDoc.hasCompletedClubOnboarding && userDoc.activeClubId.isNullOrBlank()) {
                    SessionStage.NEEDS_CLUB_ONBOARDING
                } else {
                    SessionStage.AUTHENTICATED_READY
                }

                val remoteProgressMode = ProgressDisplayMode.fromWireName(userDoc.progressDisplayMode)
                val remoteExportFormat = userDoc.preferredExportFormat
                    .trim()
                    .uppercase()
                    .takeIf { it == "EPUB" || it == "PDF" }
                val remoteThemeMode = ThemeMode.entries.firstOrNull {
                    it.name.equals(userDoc.themeMode, ignoreCase = true)
                }

                val currentState = _uiState.value
                if (currentState.notifyNewPolls != userDoc.notifyNewPolls ||
                    currentState.notifyClubSessions != userDoc.notifyClubSessions ||
                    currentState.notifyThoughtReplies != userDoc.notifyThoughtReplies
                ) {
                    preferencesManagerRef?.saveNotificationSettings(
                        notifyNewPolls = userDoc.notifyNewPolls,
                        notifyClubSessions = userDoc.notifyClubSessions,
                        notifyThoughtReplies = userDoc.notifyThoughtReplies
                    )
                }

                _uiState.update {
                    it.copy(
                        stage = nextStage,
                        rawUserDocument = userDoc,
                        userProfile = uiProfile,
                        progressDisplayMode = remoteProgressMode,
                        preferredExportFormat = remoteExportFormat ?: it.preferredExportFormat,
                        syncedThemeMode = remoteThemeMode ?: it.syncedThemeMode,
                        notifyNewPolls = userDoc.notifyNewPolls,
                        notifyClubSessions = userDoc.notifyClubSessions,
                        notifyThoughtReplies = userDoc.notifyThoughtReplies,
                        isBusy = false
                    )
                }
                refreshProfileBadgesAndSyncPublicProfile()

                maybeMigrateLegacyMembership(
                    uid = uid,
                    userDoc = userDoc,
                    memberships = _uiState.value.clubMemberships
                )

                val clubId = userDoc.activeClubId
                if (!clubId.isNullOrBlank()) {
                    if (observedClubId != clubId || clubSyncJob?.isActive != true) {
                        if (observedClubId != null && observedClubId != clubId) {
                            clubController.closeThoughtComments()
                            clubController.clearPollProposalSearch()
                        }
                        observedClubId = clubId
                        lastSyncedMembershipSnapshotKey = null
                        startObservingClubRealtime(clubId = clubId, currentUid = uid)
                    }
                } else {
                    clubSyncJob?.cancel()
                    observedClubId = null
                    lastSyncedMembershipSnapshotKey = null
                    clubController.closeThoughtComments()
                    clubController.clearPollProposalSearch()
                    _uiState.update {
                        it.copy(
                            activeClubDocument = null,
                            bookOfTheMonth = null,
                            activePoll = null,
                            thoughts = emptyList(),
                            events = emptyList(),
                            clubMembers = emptyList()
                        )
                    }
                }
            }
        }
    }

    private fun startObservingUserClubMemberships(uid: String) {
        userClubMembershipsJob?.cancel()
        userClubMembershipsJob = viewModelScope.launch {
            syncRepository.observeUserClubMemberships(uid).collectLatest { docs ->
                val uiMemberships = docs.map { it.toUiModel() }
                hasLoadedClubMemberships = true
                _uiState.update { it.copy(clubMemberships = uiMemberships) }
                refreshProfileBadgesAndSyncPublicProfile()
                maybeMigrateLegacyMembership(
                    uid = uid,
                    userDoc = _uiState.value.rawUserDocument,
                    memberships = uiMemberships
                )
            }
        }
    }

    private fun startObservingUserBookRatings(uid: String) {
        userBookRatingsJob?.cancel()
        userBookRatingsJob = viewModelScope.launch {
            syncRepository.observeUserBookRatings(uid).collectLatest { docs ->
                val uiRatings = docs.map { it.toUiModel() }
                val ratingsByKey = uiRatings.associateBy { it.ratingKey }

                fun applyUserRating(book: BookUiModel): BookUiModel {
                    val key = BookRatingKey.from(book.md5Hash, book.title, book.author)
                    val matched = ratingsByKey[key]
                    if (matched != null) {
                        return if (book.userRating == matched.rating && book.userReviewNote == matched.reviewNote) {
                            book
                        } else {
                            book.copy(
                                userRating = matched.rating,
                                userReviewNote = matched.reviewNote
                            )
                        }
                    }
                    return if (book.clubStatus == null && (book.userRating != null || book.userReviewNote.isNotEmpty())) {
                        book.copy(userRating = null, userReviewNote = "")
                    } else {
                        book
                    }
                }

                _uiState.update { state ->
                    state.copy(
                        userBookRatings = uiRatings,
                        bookOfTheMonth = state.bookOfTheMonth?.let(::applyUserRating),
                        catalogBooks = state.catalogBooks.map(::applyUserRating),
                        downloadedBooks = state.downloadedBooks.map(::applyUserRating),
                        readBooks = state.readBooks.map(::applyUserRating),
                        activeReaderBook = state.activeReaderBook?.let(::applyUserRating)
                    )
                }
                refreshProfileBadgesAndSyncPublicProfile()
            }
        }
    }

    private fun startObservingUserBookLists(uid: String) {
        userBookListsJob?.cancel()
        userBookListsJob = viewModelScope.launch {
            launch {
                syncRepository.ensureDefaultFutureReadsList(uid)
            }
            syncRepository.observeUserBookLists(uid).collectLatest { docs ->
                val uiLists = docs.map { it.toUiModel() }
                _uiState.update { it.copy(userBookLists = uiLists) }
                refreshProfileBadgesAndSyncPublicProfile()
            }
        }
    }

    private fun refreshProfileBadgesAndSyncPublicProfile() {
        val state = _uiState.value
        val userDoc = state.rawUserDocument ?: return
        val isClubAdminInAny = state.clubMemberships.any { it.role == ClubRole.ADMIN } ||
            ClubRole.fromWireName(userDoc.activeClubRole) == ClubRole.ADMIN
        val badges = ProfileBadgesEngine.evaluate(
            booksReadCount = userDoc.booksReadCount,
            ratingsCount = state.userBookRatings.size,
            thoughtsSharedCount = userDoc.thoughtsSharedCount,
            listsCount = state.userBookLists.count { !it.isDefaultFutureReads },
            isClubAdminInAny = isClubAdminInAny,
            writtenReviewsCount = state.userBookRatings.count { it.reviewNote.isNotBlank() },
            clubsCount = state.clubMemberships.size,
            showcaseCount = state.userProfile.showcaseBooks.size,
            totalListedBooksCount = state.userBookLists.sumOf { it.items.size },
            hasCustomProfile = userDoc.bio.isNotBlank() && !userDoc.photoUrl.isNullOrBlank()
        )
        if (state.profileBadges != badges) {
            _uiState.update { it.copy(profileBadges = badges) }
        }

        if (userDoc.uid.isBlank() || userDoc.handle.isBlank()) return
        val unlockedIds = badges.filter { it.unlocked }.map { it.id.name }
        val snapshotKey = buildString {
            append(userDoc.uid)
            append('|').append(userDoc.displayName.trim())
            append('|').append(userDoc.handle.trim())
            append('|').append(userDoc.initials.trim())
            append('|').append(userDoc.photoUrl.orEmpty().trim())
            append('|').append(userDoc.bio.trim())
            append('|').append(userDoc.showcaseBooks.joinToString(",") { "${it.ratingKey}:${it.bookId}:${it.title}" })
            append('|').append(unlockedIds.joinToString(","))
        }
        if (snapshotKey != lastSyncedPublicProfileKey) {
            lastSyncedPublicProfileKey = snapshotKey
            viewModelScope.launch {
                syncRepository.syncPublicProfile(
                    uid = userDoc.uid,
                    userDoc = userDoc,
                    unlockedBadgeIds = unlockedIds
                ).onFailure {
                    if (lastSyncedPublicProfileKey == snapshotKey) {
                        lastSyncedPublicProfileKey = null
                    }
                }
            }
        }
    }

    private fun maybeMigrateLegacyMembership(
        uid: String,
        userDoc: UserDocument?,
        memberships: List<UserClubMembershipUiModel>
    ) {
        if (!hasLoadedClubMemberships || userDoc == null) return
        val activeClubId = userDoc.activeClubId?.takeIf { it.isNotBlank() } ?: return
        if (memberships.any { it.clubId == activeClubId }) return
        val attemptKey = "$uid:$activeClubId"
        if (!legacyMigrationAttemptedKeys.add(attemptKey)) return

        viewModelScope.launch {
            syncRepository.ensureLegacyMembershipMigrated(uid = uid, userDoc = userDoc)
                .onFailure { legacyMigrationAttemptedKeys.remove(attemptKey) }
        }
    }

    /**
     * Sincroniza en tiempo real los estados de lectura personales del usuario (`users/{uid}/reading_states`)
     * fusionándolos con los datos locales y subiendo a Firestore cualquier progreso/cita local que aún
     * no estuviera respaldado en la nube, garantizando que nunca se pierdan datos locales.
     */
    private fun startObservingUserReadingStates(uid: String) {
        userReadingStatesJob?.cancel()
        userReadingStatesJob = viewModelScope.launch {
            syncRepository.observeUserReadingStates(uid).collectLatest { remoteStates ->
                val localOnlyOrNewerToPush = mutableListOf<ReaderBookState>()

                _uiState.update { state ->
                    val merged = state.readerStatesByBookId.toMutableMap()

                    state.readerStatesByBookId.forEach { (bookId, localState) ->
                        val remoteState = remoteStates[bookId]
                        if (remoteState == null) {
                            if (localState.personalProgressFraction > 0f ||
                                localState.highlights.isNotEmpty() ||
                                localState.bookmarks.isNotEmpty()
                            ) {
                                localOnlyOrNewerToPush.add(localState)
                            }
                        } else {
                            val combined = mergeReaderStates(local = localState, remote = remoteState)
                            merged[bookId] = combined
                            val localProgressChanged = localState.updatedAtMs > remoteState.updatedAtMs &&
                                localState.personalProgressFraction != remoteState.personalProgressFraction
                            val hasLocalAdvances = localProgressChanged ||
                                localState.personalProgressFraction > remoteState.personalProgressFraction + 0.005f ||
                                combined.highlights.size > remoteState.highlights.size ||
                                combined.bookmarks.size > remoteState.bookmarks.size
                            if (hasLocalAdvances) {
                                localOnlyOrNewerToPush.add(combined)
                            }
                        }
                    }

                    remoteStates.forEach { (bookId, remote) ->
                        val existing = merged[bookId]
                        merged[bookId] = if (existing == null) {
                            remote
                        } else {
                            mergeReaderStates(local = existing, remote = remote)
                        }
                    }

                    fun applyMerged(book: BookUiModel): BookUiModel {
                        val st = merged[book.id] ?: return book
                        val bestProgress = resolveBookProgressFraction(book.personalProgressFraction, st)
                        return book.copy(
                            personalProgressFraction = bestProgress,
                            pages = if (book.pages > 0) book.pages else st.totalPages.takeIf { it > 1 } ?: 0
                        )
                    }

                    val completedFromStates = merged.values
                        .filter { it.personalProgressFraction >= 0.98f && it.bookTitle.isNotBlank() }
                        .map { st ->
                            BookUiModel(
                                id = st.bookId,
                                title = st.bookTitle,
                                author = st.bookAuthor.ifBlank { "Autor no especificado" },
                                genre = st.bookGenre.ifBlank { "Biblioteca General" },
                                synopsis = st.bookSynopsis,
                                pages = st.totalPages,
                                coverUrl = st.bookCoverUrl,
                                sourceLabel = st.bookSourceLabel,
                                mirrorUrls = st.bookMirrorUrls,
                                isDownloaded = state.localDownloadedIds.contains(st.bookId),
                                personalProgressFraction = st.personalProgressFraction,
                                readMonthLabel = "Completado"
                            )
                        }

                    val updatedReadBooks = (state.readBooks.map(::applyMerged) + completedFromStates)
                        .distinctBy { it.id }

                    state.copy(
                        readerStatesByBookId = merged,
                        bookOfTheMonth = state.bookOfTheMonth?.let(::applyMerged),
                        catalogBooks = state.catalogBooks.map(::applyMerged),
                        downloadedBooks = state.downloadedBooks.map(::applyMerged),
                        readBooks = updatedReadBooks,
                        activeReaderBook = state.activeReaderBook?.let(::applyMerged)
                    )
                }

                if (localOnlyOrNewerToPush.isNotEmpty()) {
                    viewModelScope.launch {
                        localOnlyOrNewerToPush.forEach { stateToPush ->
                            syncRepository.upsertUserReadingState(uid = uid, state = stateToPush)
                        }
                    }
                }
            }
        }
    }

    private fun resolveBookProgressFraction(
        bookFraction: Float,
        readerState: ReaderBookState?
    ): Float = when {
        readerState == null -> bookFraction
        readerState.updatedAtMs > 0L -> readerState.personalProgressFraction.coerceIn(0f, 1f)
        else -> maxOf(bookFraction, readerState.personalProgressFraction).coerceIn(0f, 1f)
    }

    private fun mergeReaderStates(local: ReaderBookState, remote: ReaderBookState): ReaderBookState {
        val mergedBookmarks = (local.bookmarks + remote.bookmarks).distinctBy { it.id }
        val mergedHighlights = (local.highlights + remote.highlights).distinctBy { it.id }
        val useRemotePosition = ManualReadingProgressRules.isRemoteStateNewer(
            localUpdatedAtMs = local.updatedAtMs,
            localFraction = local.personalProgressFraction,
            remoteUpdatedAtMs = remote.updatedAtMs,
            remoteFraction = remote.personalProgressFraction
        )
        val hasExplicitTimestamp = local.updatedAtMs > 0L || remote.updatedAtMs > 0L
        val resolvedLocator = if (useRemotePosition) {
            val remoteLoc = remote.readiumLocatorJson?.takeIf { it.isNotBlank() }
            if (hasExplicitTimestamp) remoteLoc else (remoteLoc ?: local.readiumLocatorJson?.takeIf { it.isNotBlank() })
        } else {
            val localLoc = local.readiumLocatorJson?.takeIf { it.isNotBlank() }
            if (hasExplicitTimestamp) localLoc else (localLoc ?: remote.readiumLocatorJson?.takeIf { it.isNotBlank() })
        }
        return local.copy(
            lastPageIndex = if (useRemotePosition) remote.lastPageIndex else local.lastPageIndex,
            totalPages = maxOf(local.totalPages, remote.totalPages),
            personalProgressFraction = if (useRemotePosition) {
                remote.personalProgressFraction.coerceIn(0f, 1f)
            } else {
                local.personalProgressFraction.coerceIn(0f, 1f)
            },
            readiumLocatorJson = resolvedLocator,
            updatedAtMs = maxOf(local.updatedAtMs, remote.updatedAtMs),
            bookmarks = mergedBookmarks,
            highlights = mergedHighlights,
            bookTitle = local.bookTitle.ifBlank { remote.bookTitle },
            bookAuthor = local.bookAuthor.ifBlank { remote.bookAuthor },
            bookGenre = local.bookGenre.ifBlank { remote.bookGenre },
            bookSynopsis = local.bookSynopsis.ifBlank { remote.bookSynopsis },
            bookCoverUrl = local.bookCoverUrl ?: remote.bookCoverUrl,
            bookSourceLabel = local.bookSourceLabel.ifBlank { remote.bookSourceLabel },
            bookMirrorUrls = local.bookMirrorUrls.ifEmpty { remote.bookMirrorUrls }
        )
    }

    private fun startObservingClubRealtime(clubId: String, currentUid: String) {
        clubSyncJob?.cancel()
        clubSyncJob = viewModelScope.launch {
            syncRepository.observeClubRealtimeState(clubId, currentUid).collectLatest { bundle ->
                if (bundle.isCurrentUserRemoved) {
                    if (handlingRemovedClubId != clubId) {
                        handlingRemovedClubId = clubId
                        val result = syncRepository.handleRemovedFromClub(currentUid, clubId)
                        result.onSuccess { nextClubId ->
                            clubController.closeThoughtComments()
                            clubController.clearPollProposalSearch()
                            _uiState.update { state ->
                                val msg = if (nextClubId != null) {
                                    "Ya no perteneces al club anterior. Se cambió a tu siguiente club disponible."
                                } else {
                                    "Ya no perteneces al club."
                                }
                                if (nextClubId == null) {
                                    state.copy(
                                        activeClubDocument = null,
                                        bookOfTheMonth = null,
                                        activePoll = null,
                                        thoughts = emptyList(),
                                        events = emptyList(),
                                        clubMembers = emptyList(),
                                        infoMessage = msg
                                    )
                                } else {
                                    state.copy(infoMessage = msg)
                                }
                            }
                        }.onFailure { err ->
                            handlingRemovedClubId = null
                            _uiState.update {
                                it.copy(errorMessage = err.message ?: "No se pudo actualizar tu salida del club.")
                            }
                        }
                    }
                    return@collectLatest
                }

                handlingRemovedClubId = null
                val clubDoc = bundle.club
                val myMember = bundle.members.firstOrNull { it.uid == currentUid }
                val resolvedRole = ClubRole.fromWireName(myMember?.role)
                if (clubDoc != null && resolvedRole != null && hasLoadedClubMemberships) {
                    val currentState = _uiState.value
                    val savedMembership = currentState.clubMemberships.firstOrNull { it.clubId == clubId }
                    val userDoc = currentState.rawUserDocument
                    val differsFromMembership = savedMembership == null ||
                        savedMembership.clubName != clubDoc.name ||
                        savedMembership.inviteCode != clubDoc.inviteCode ||
                        savedMembership.role != resolvedRole
                    val differsFromUserDoc = userDoc?.activeClubId == clubId && (
                        userDoc.activeClubName != clubDoc.name ||
                            userDoc.activeClubInviteCode != clubDoc.inviteCode ||
                            userDoc.activeClubRole != resolvedRole.name
                        )
                    if (differsFromMembership || differsFromUserDoc) {
                        val syncKey = "${clubDoc.id}|${clubDoc.name}|${clubDoc.inviteCode}|${resolvedRole.name}"
                        if (lastSyncedMembershipSnapshotKey != syncKey) {
                            lastSyncedMembershipSnapshotKey = syncKey
                            viewModelScope.launch {
                                syncRepository.syncMembershipSnapshotIfChanged(currentUid, clubDoc, resolvedRole)
                                    .onFailure { lastSyncedMembershipSnapshotKey = null }
                            }
                        }
                    }
                }

                baseClubCatalog = bundle.catalogBooks
                _uiState.update { state ->
                    val downloadedIds = state.localDownloadedIds
                    val readerStates = state.readerStatesByBookId
                    val ratingsByKey = state.userBookRatings.associateBy { it.ratingKey }

                    fun enrichWithLocalState(book: BookUiModel): BookUiModel {
                        val localReaderState = readerStates[book.id]
                        val isDownloaded = book.isDownloaded || downloadedIds.contains(book.id)
                        val personalFraction = resolveBookProgressFraction(
                            bookFraction = book.personalProgressFraction,
                            readerState = localReaderState
                        )
                        val resolvedPages = if (book.pages > 0) {
                            book.pages
                        } else {
                            localReaderState?.totalPages?.takeIf { it > 1 } ?: 0
                        }
                        val matchedRating = ratingsByKey[
                            BookRatingKey.from(book.md5Hash, book.title, book.author)
                        ]
                        val userRating = book.userRating ?: matchedRating?.rating
                        val userReviewNote = book.userReviewNote.ifBlank { matchedRating?.reviewNote.orEmpty() }
                        return book.copy(
                            pages = resolvedPages,
                            isDownloaded = isDownloaded,
                            personalProgressFraction = personalFraction,
                            userRating = userRating,
                            userReviewNote = userReviewNote
                        )
                    }

                    val updatedCatalog = bundle.catalogBooks
                        .distinctBy { it.id }
                        .map(::enrichWithLocalState)
                    val updatedDownloaded = (state.downloadedBooks + bundle.downloadedBooks + updatedCatalog.filter { it.isDownloaded })
                        .filter { downloadedIds.contains(it.id) || it.isDownloaded }
                        .distinctBy { it.id }
                        .map(::enrichWithLocalState)

                    state.copy(
                        activeClubDocument = clubDoc,
                        bookOfTheMonth = bundle.bookOfTheMonth?.let(::enrichWithLocalState),
                        activePoll = bundle.activePoll,
                        thoughts = bundle.thoughts,
                        events = bundle.events,
                        readBooks = (bundle.readBooks + state.readBooks.filter { it.personalProgressFraction >= 0.98f })
                            .distinctBy { it.id }
                            .map(::enrichWithLocalState),
                        downloadedBooks = updatedDownloaded,
                        catalogBooks = if (state.catalogSearchQuery.isBlank()) {
                            updatedCatalog
                        } else {
                            state.catalogBooks.map(::enrichWithLocalState)
                        },
                        clubMembers = bundle.members
                    )
                }
            }
        }
    }

    /**
     * Inicializa el gestor dinámico de espejos de `open-slum.org` y carga la vista actual de instancias.
     */
    fun hydrateSlumCatalogue(preferencesManager: HipatiaPreferencesManager) {
        preferencesManagerRef = preferencesManager
        viewModelScope.launch {
            val (autoMode, viewsMap) = withContext(Dispatchers.IO) {
                SlumCatalogueManager.init(preferencesManager)
                SlumCatalogueManager.fetchAll(force = false)
                SlumCatalogueManager.isAutoMode() to loadAllMirrorViews()
            }
            _uiState.update {
                it.copy(
                    mirrorAutoMode = autoMode,
                    mirrorsByService = viewsMap
                )
            }
        }
    }

    /**
     * Fuerza una actualización de espejos desde `open-slum.org`.
     */
    fun refreshSlumMirrors() {
        if (_uiState.value.isRefreshingMirrors) return
        _uiState.update { it.copy(isRefreshingMirrors = true) }
        viewModelScope.launch {
            val (result, viewsMap) = withContext(Dispatchers.IO) {
                val res = SlumCatalogueManager.refresh()
                res to loadAllMirrorViews()
            }
            val msg = when {
                !result.hasMirrorList -> "No se pudo contactar con open-slum.org."
                result.changes.isEmpty() -> "Lista de espejos actualizada."
                else -> "Espejos actualizados (${result.changes.size} cambios)."
            }
            _uiState.update {
                it.copy(
                    isRefreshingMirrors = false,
                    mirrorsByService = viewsMap,
                    infoMessage = msg
                )
            }
        }
    }

    fun setMirrorAutoMode(auto: Boolean) {
        viewModelScope.launch {
            val viewsMap = withContext(Dispatchers.IO) {
                SlumCatalogueManager.setAutoMode(auto)
                loadAllMirrorViews()
            }
            _uiState.update {
                it.copy(
                    mirrorAutoMode = auto,
                    mirrorsByService = viewsMap
                )
            }
        }
    }

    fun setMirrorEnabled(service: MirrorService, host: String, enabled: Boolean) {
        viewModelScope.launch {
            val viewsMap = withContext(Dispatchers.IO) {
                SlumCatalogueManager.setEnabled(service, host, enabled)
                loadAllMirrorViews()
            }
            _uiState.update { it.copy(mirrorsByService = viewsMap) }
        }
    }

    fun moveMirror(service: MirrorService, host: String, delta: Int) {
        viewModelScope.launch {
            val viewsMap = withContext(Dispatchers.IO) {
                SlumCatalogueManager.move(service, host, delta)
                loadAllMirrorViews()
            }
            _uiState.update { it.copy(mirrorsByService = viewsMap) }
        }
    }

    private fun loadAllMirrorViews(): Map<MirrorService, List<InstanceView>> {
        return MirrorService.entries.associateWith { service ->
            SlumCatalogueManager.instances(service, force = false)
        }
    }

    /**
     * Carga la selección variada por defecto para la portada del catálogo cuando no hay búsqueda escrita,
     * ordenada por popularidad y relevancia.
     */
    /**
     * Carga perezosa de Tendencias únicamente cuando el usuario entra en la pestaña Catálogo.
     */
    fun ensureDiscoveryLoaded() {
        val state = _uiState.value
        if (state.trendingItems.isEmpty() && !state.isTrendingLoading && state.catalogSearchQuery.isBlank()) {
            loadDefaultCatalogDiscovery(state.selectedDiscoveryCategory)
        }
    }

    /**
     * Carga portadas ligeras para Tendencias / Categorías sin sobrecargar los motores de búsqueda.
     */
    private fun loadDefaultCatalogDiscovery(
        categoryLabel: String,
        forceRefresh: Boolean = false
    ) {
        _uiState.update {
            it.copy(
                selectedDiscoveryCategory = categoryLabel,
                isTrendingLoading = true,
                catalogPage = 1,
                hasMoreCatalogPages = false,
                catalogSearchStatusLabel = "Tendencias · $categoryLabel"
            )
        }

        trendingLoadJob?.cancel()
        trendingLoadJob = viewModelScope.launch {
            val fetchedCovers = runCatching {
                shadowCatalogRepository.fetchTrendingCovers(
                    categoryLabel = categoryLabel,
                    seedOffset = discoverySeedOffset,
                    forceRefresh = forceRefresh
                )
            }.getOrDefault(emptyList())

            _uiState.update { state ->
                if (state.catalogSearchQuery.isNotBlank()) {
                    return@update state.copy(
                        isTrendingLoading = false,
                        trendingItems = fetchedCovers
                    )
                }
                state.copy(
                    isTrendingLoading = false,
                    trendingItems = fetchedCovers,
                    catalogBooks = baseClubCatalog,
                    catalogSearchStatusLabel = "Tendencias · $categoryLabel (${fetchedCovers.size} obras destacadas)"
                )
            }
        }
    }

    fun onSelectDiscoveryCategory(categoryLabel: String) {
        val sameCategory = categoryLabel == _uiState.value.selectedDiscoveryCategory
        if (sameCategory && _uiState.value.trendingItems.isNotEmpty()) {
            discoverySeedOffset += 1
        }
        loadDefaultCatalogDiscovery(categoryLabel, forceRefresh = sameCategory)
    }

    fun onRefreshDiscoveryCatalog() {
        discoverySeedOffset += 1
        loadDefaultCatalogDiscovery(_uiState.value.selectedDiscoveryCategory, forceRefresh = true)
    }

    /**
     * Lanza una búsqueda directa al pulsar cualquier portada de Tendencias / Categorías.
     */
    fun onTrendingBookClick(title: String) {
        val cleanTitle = title.trim()
        if (cleanTitle.isEmpty()) return
        suggestionsJob?.cancel()
        _uiState.update {
            it.copy(
                catalogSearchQuery = cleanTitle,
                catalogSuggestions = emptyList(),
                isLoadingSuggestions = false
            )
        }
        executeCatalogSearch(page = 1, debounceMs = 0L)
    }

    fun hydrateLocalPreferences(preferencesManager: HipatiaPreferencesManager) {
        val prefs = preferencesManager.loadPreferences()
        hydrateLocalPreferences(
            progressDisplayMode = prefs.progressDisplayMode,
            preferredExportFormat = prefs.preferredExportFormat,
            readerPreferenceEpub = prefs.readerPreferenceEpub,
            readerPreferencePdf = prefs.readerPreferencePdf,
            backgroundVerification = prefs.backgroundVerification,
            readerBlueLightFilter = prefs.readerBlueLightFilter,
            notifyNewPolls = prefs.notifyNewPolls,
            notifyClubSessions = prefs.notifyClubSessions,
            notifyThoughtReplies = prefs.notifyThoughtReplies,
            preferencesManager = preferencesManager
        )
    }

    fun hydrateLocalPreferences(
        progressDisplayMode: ProgressDisplayMode,
        preferredExportFormat: String,
        readerPreferenceEpub: String = HipatiaPreferencesManager.READER_PREF_INTERNAL,
        readerPreferencePdf: String = HipatiaPreferencesManager.READER_PREF_INTERNAL,
        backgroundVerification: Boolean = true,
        readerBlueLightFilter: Boolean = true,
        notifyNewPolls: Boolean? = null,
        notifyClubSessions: Boolean? = null,
        notifyThoughtReplies: Boolean? = null,
        preferencesManager: HipatiaPreferencesManager? = null
    ) {
        if (preferencesManager != null) {
            preferencesManagerRef = preferencesManager
        }
        val loadedPrefs = preferencesManager?.loadPreferences()
        val remoteDoc = _uiState.value.rawUserDocument
        if (remoteDoc != null && preferencesManager != null) {
            preferencesManager.saveNotificationSettings(
                notifyNewPolls = remoteDoc.notifyNewPolls,
                notifyClubSessions = remoteDoc.notifyClubSessions,
                notifyThoughtReplies = remoteDoc.notifyThoughtReplies
            )
        }
        com.uncamporojo.hipatia.data.network.BackgroundChallengeSolver.setEnabled(backgroundVerification)
        _uiState.update { state ->
            val currentRemote = state.rawUserDocument
            state.copy(
                progressDisplayMode = progressDisplayMode,
                preferredExportFormat = preferredExportFormat,
                readerPreferenceEpub = readerPreferenceEpub,
                readerPreferencePdf = readerPreferencePdf,
                backgroundVerification = backgroundVerification,
                readerBlueLightFilter = readerBlueLightFilter,
                notifyNewPolls = currentRemote?.notifyNewPolls
                    ?: notifyNewPolls
                    ?: loadedPrefs?.notifyNewPolls
                    ?: state.notifyNewPolls,
                notifyClubSessions = currentRemote?.notifyClubSessions
                    ?: notifyClubSessions
                    ?: loadedPrefs?.notifyClubSessions
                    ?: state.notifyClubSessions,
                notifyThoughtReplies = currentRemote?.notifyThoughtReplies
                    ?: notifyThoughtReplies
                    ?: loadedPrefs?.notifyThoughtReplies
                    ?: state.notifyThoughtReplies
            )
        }
    }

    fun setReaderBlueLightFilter(
        enabled: Boolean,
        preferencesManager: HipatiaPreferencesManager
    ) {
        preferencesManager.setReaderBlueLightFilterEnabled(enabled)
        _uiState.update { it.copy(readerBlueLightFilter = enabled) }
    }

    fun setBackgroundVerification(
        enabled: Boolean,
        preferencesManager: HipatiaPreferencesManager
    ) {
        preferencesManager.setBackgroundVerificationEnabled(enabled)
        com.uncamporojo.hipatia.data.network.BackgroundChallengeSolver.setEnabled(enabled)
        _uiState.update { it.copy(backgroundVerification = enabled) }
    }

    fun setReaderPreference(
        format: String,
        preference: String,
        preferencesManager: HipatiaPreferencesManager
    ) {
        val isPdf = format.equals("PDF", ignoreCase = true)
        val clean = preference.trim().ifEmpty { HipatiaPreferencesManager.READER_PREF_INTERNAL }
        if (isPdf) {
            preferencesManager.setReaderPreferencePdf(clean)
            _uiState.update { it.copy(readerPreferencePdf = clean) }
        } else {
            preferencesManager.setReaderPreferenceEpub(clean)
            _uiState.update { it.copy(readerPreferenceEpub = clean) }
        }
    }

    fun hydrateZLibrarySession(
        session: ZLibrarySession?,
        downloadsInfo: String? = null
    ) {
        activeZLibSession = session
        val resolvedDownloadsInfo = downloadsInfo?.takeIf { it.isNotBlank() }
            ?: session?.let(::formatZLibDownloadsInfo)
        _uiState.update {
            it.copy(
                zLibEmail = session?.email?.takeIf { email -> email.isNotBlank() },
                zLibConnected = session != null,
                zLibDownloadsInfo = resolvedDownloadsInfo,
                zLibErrorMessage = null
            )
        }
    }

    fun connectZLibrary(
        email: String,
        password: String,
        preferencesManager: HipatiaPreferencesManager
    ) {
        if (_uiState.value.isZLibAuthenticating) return
        val cleanEmail = email.trim()
        if (cleanEmail.isBlank() || password.isBlank()) return

        _uiState.update {
            it.copy(
                isZLibAuthenticating = true,
                errorMessage = null,
                zLibErrorMessage = null
            )
        }
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) {
                ZLibraryEapiClient.login(cleanEmail, password)
            }
            result.onSuccess { session ->
                val resolvedEmail = session.email.ifBlank { cleanEmail }
                val downloadsInfo = formatZLibDownloadsInfo(session).orEmpty()
                withContext(Dispatchers.IO) {
                    preferencesManager.saveZLibrarySession(
                        userId = session.userId,
                        userKey = session.userKey,
                        email = resolvedEmail,
                        downloadsInfo = downloadsInfo
                    )
                }
                activeZLibSession = session.copy(email = resolvedEmail)
                ShadowCatalogRepository.clearCache()
                _uiState.update {
                    it.copy(
                        zLibEmail = resolvedEmail,
                        zLibConnected = true,
                        zLibDownloadsInfo = downloadsInfo.ifBlank { null },
                        zLibErrorMessage = null,
                        isZLibAuthenticating = false,
                        infoMessage = "Cuenta de Z-Library conectada correctamente."
                    )
                }
                val currentQuery = _uiState.value.catalogSearchQuery
                if (currentQuery.trim().length >= 2) {
                    executeCatalogSearch(page = 1, debounceMs = 0L)
                }
            }.onFailure { err ->
                val message = err.message ?: "No se pudo iniciar sesión en Z-Library."
                _uiState.update {
                    it.copy(
                        isZLibAuthenticating = false,
                        zLibErrorMessage = message,
                        infoMessage = message
                    )
                }
            }
        }
    }

    /**
     * Abre el navegador visible integrado sobre un espejo de Z-Library para iniciar sesión
     * manualmente y capturar automáticamente `remix_userid` / `remix_userkey`.
     */
    fun requestZLibraryBrowserLogin() {
        val mirrors = ZLibraryEapiClient.preferredBrowserMirrors()
        val primary = mirrors.firstOrNull() ?: "https://z-lib.gl"
        _uiState.update {
            it.copy(
                zLibErrorMessage = null,
                pendingWebVerification = PendingWebVerification(
                    targetUrl = primary,
                    providerName = "Z-Library",
                    action = PendingChallengeAction.ZLibraryBrowserLogin,
                    fallbackUrls = mirrors.drop(1),
                    requireExplicitLogin = true
                )
            )
        }
    }

    /**
     * Registra automáticamente una sesión de Z-Library detectada a partir de cookies de navegador
     * (`remix_userid` y `remix_userkey`), consultando `/eapi/user/profile` para obtener email y cuota.
     */
    fun onZLibraryBrowserCookiesCaptured(
        userId: String,
        userKey: String,
        preferencesManager: HipatiaPreferencesManager
    ) {
        val cleanId = userId.trim()
        val cleanKey = userKey.trim()
        if (cleanId.isEmpty() || cleanKey.isEmpty()) return

        val baseSession = ZLibrarySession(userId = cleanId, userKey = cleanKey)
        activeZLibSession = baseSession
        ShadowCatalogRepository.clearCache()

        viewModelScope.launch {
            val resolvedSession = withContext(Dispatchers.IO) {
                ZLibraryEapiClient.fetchProfile(baseSession).getOrDefault(baseSession)
            }
            val resolvedEmail = resolvedSession.email
            val downloadsInfo = formatZLibDownloadsInfo(resolvedSession).orEmpty()
            withContext(Dispatchers.IO) {
                preferencesManager.saveZLibrarySession(
                    userId = resolvedSession.userId,
                    userKey = resolvedSession.userKey,
                    email = resolvedEmail,
                    downloadsInfo = downloadsInfo
                )
            }
            activeZLibSession = resolvedSession
            val wasAlreadyConnected = _uiState.value.zLibConnected
            _uiState.update {
                it.copy(
                    zLibEmail = resolvedEmail.ifBlank { null },
                    zLibConnected = true,
                    zLibDownloadsInfo = downloadsInfo.ifBlank { null },
                    zLibErrorMessage = null,
                    isZLibAuthenticating = false,
                    infoMessage = if (wasAlreadyConnected) it.infoMessage else "Sesión de Z-Library detectada y vinculada."
                )
            }
        }
    }

    fun disconnectZLibrary(preferencesManager: HipatiaPreferencesManager) {
        activeZLibSession = null
        ShadowCatalogRepository.clearCache()
        viewModelScope.launch {
            withContext(Dispatchers.IO) {
                preferencesManager.clearZLibrarySession()
            }
        }
        _uiState.update {
            it.copy(
                zLibEmail = null,
                zLibConnected = false,
                zLibDownloadsInfo = null,
                zLibErrorMessage = null,
                isZLibAuthenticating = false,
                infoMessage = "Cuenta de Z-Library desconectada."
            )
        }
        val currentQuery = _uiState.value.catalogSearchQuery
        if (currentQuery.trim().length >= 2) {
            executeCatalogSearch(page = 1, debounceMs = 0L)
        }
    }

    /**
     * Actualiza la cuota diaria de Z-Library desde `/eapi/user/profile` tras una descarga exitosa.
     */
    fun refreshZLibraryQuota(preferencesManager: HipatiaPreferencesManager) {
        val currentSession = activeZLibSession ?: return
        viewModelScope.launch {
            val refreshed = withContext(Dispatchers.IO) {
                ZLibraryEapiClient.fetchProfile(currentSession).getOrNull()
            } ?: return@launch
            val downloadsInfo = formatZLibDownloadsInfo(refreshed).orEmpty()
            withContext(Dispatchers.IO) {
                preferencesManager.saveZLibrarySession(
                    userId = refreshed.userId,
                    userKey = refreshed.userKey,
                    email = refreshed.email,
                    downloadsInfo = downloadsInfo
                )
            }
            activeZLibSession = refreshed
            _uiState.update {
                it.copy(
                    zLibEmail = refreshed.email.ifBlank { it.zLibEmail },
                    zLibDownloadsInfo = downloadsInfo.ifBlank { it.zLibDownloadsInfo }
                )
            }
        }
    }

    private fun formatZLibDownloadsInfo(session: ZLibrarySession): String? {
        return if (session.downloadsLimit > 0) {
            "Descargas hoy: ${session.downloadsToday} / ${session.downloadsLimit}"
        } else {
            null
        }
    }

    fun onProgressDisplayModeChange(mode: ProgressDisplayMode) {
        _uiState.update { it.copy(progressDisplayMode = mode) }
        val uid = _uiState.value.userProfile.uid
        if (uid.isNotBlank()) {
            viewModelScope.launch {
                syncRepository.updateUserPreferences(uid = uid, progressDisplayMode = mode.name)
            }
        }
    }

    fun onPreferredExportFormatChange(format: String) {
        val clean = if (format.trim().equals("PDF", ignoreCase = true)) "PDF" else "EPUB"
        _uiState.update { it.copy(preferredExportFormat = clean) }
        val uid = _uiState.value.userProfile.uid
        if (uid.isNotBlank()) {
            viewModelScope.launch {
                syncRepository.updateUserPreferences(uid = uid, preferredExportFormat = clean)
            }
        }
    }

    fun onThemeModeChangeSynced(mode: ThemeMode) {
        _uiState.update { it.copy(syncedThemeMode = mode) }
        val uid = _uiState.value.userProfile.uid
        if (uid.isNotBlank()) {
            viewModelScope.launch {
                syncRepository.updateUserPreferences(uid = uid, themeMode = mode.name)
            }
        }
    }

    fun onNotificationPreferencesChange(
        preferencesManager: HipatiaPreferencesManager,
        notifyNewPolls: Boolean,
        notifyClubSessions: Boolean,
        notifyThoughtReplies: Boolean
    ) {
        preferencesManagerRef = preferencesManager
        preferencesManager.saveNotificationSettings(
            notifyNewPolls = notifyNewPolls,
            notifyClubSessions = notifyClubSessions,
            notifyThoughtReplies = notifyThoughtReplies
        )
        _uiState.update {
            it.copy(
                notifyNewPolls = notifyNewPolls,
                notifyClubSessions = notifyClubSessions,
                notifyThoughtReplies = notifyThoughtReplies
            )
        }
        val uid = _uiState.value.userProfile.uid.ifBlank {
            _uiState.value.rawUserDocument?.uid.orEmpty()
        }
        if (uid.isNotBlank()) {
            viewModelScope.launch {
                syncRepository.updateUserPreferences(
                    uid = uid,
                    notifyNewPolls = notifyNewPolls,
                    notifyClubSessions = notifyClubSessions,
                    notifyThoughtReplies = notifyThoughtReplies
                )
            }
        }
    }

    /**
     * Hidrata al arrancar la app los estados de lectura guardados (`reader_state/`) y los libros
     * cuyos binarios siguen descargados en el almacenamiento local (`books/`).
     */
    fun hydrateLocalStorageState(
        savedStates: Map<String, ReaderBookState>,
        persistedDownloads: List<BookUiModel>
    ) {
        _uiState.update { state ->
            val mergedStates = state.readerStatesByBookId.toMutableMap()
            savedStates.forEach { (bookId, diskState) ->
                val current = mergedStates[bookId]
                mergedStates[bookId] = if (current == null) {
                    diskState
                } else {
                    mergeReaderStates(local = diskState, remote = current)
                }
            }
            val downloadedIds = state.localDownloadedIds + persistedDownloads.map { it.id }

            fun enrichBook(b: BookUiModel): BookUiModel {
                val st = mergedStates[b.id]
                val dl = persistedDownloads.firstOrNull { it.id == b.id }
                return b.copy(
                    isDownloaded = b.isDownloaded || downloadedIds.contains(b.id),
                    localEpubPath = b.localEpubPath ?: dl?.localEpubPath,
                    localPdfPath = b.localPdfPath ?: dl?.localPdfPath,
                    pages = if (b.pages > 0) b.pages else (st?.totalPages?.takeIf { it > 1 } ?: 0),
                    personalProgressFraction = resolveBookProgressFraction(b.personalProgressFraction, st)
                )
            }

            val mergedDownloaded = (persistedDownloads + state.downloadedBooks)
                .distinctBy { it.id }
                .map(::enrichBook)

            val completedLocalBooks = mergedDownloaded.filter { it.personalProgressFraction >= 0.98f }
            val mergedReadBooks = (state.readBooks + completedLocalBooks)
                .distinctBy { it.id }
                .map(::enrichBook)

            state.copy(
                readerStatesByBookId = mergedStates,
                localDownloadedIds = downloadedIds,
                downloadedBooks = mergedDownloaded,
                catalogBooks = state.catalogBooks.map(::enrichBook),
                readBooks = mergedReadBooks,
                bookOfTheMonth = state.bookOfTheMonth?.let(::enrichBook)
            )
        }

        val uid = _uiState.value.userProfile.uid
        if (uid.isNotBlank() && savedStates.isNotEmpty()) {
            viewModelScope.launch {
                savedStates.values.forEach { localSt ->
                    if (localSt.personalProgressFraction > 0f ||
                        localSt.highlights.isNotEmpty() ||
                        localSt.bookmarks.isNotEmpty()
                    ) {
                        syncRepository.upsertUserReadingState(uid = uid, state = localSt)
                    }
                }
            }
        }
    }

    /**
     * Elimina el rastro del libro como fichero local (desmarcándolo de Descargados),
     * CONSERVANDO toda la información recogida del lector (progreso, citas, notas, marcadores y estado de lectura).
     */
    fun onLocalBookFilesDeleted(book: BookUiModel) {
        _uiState.update { state ->
            val updatedIds = state.localDownloadedIds - book.id
            val preservedFraction = state.readerStatesByBookId[book.id]?.personalProgressFraction
                ?: book.personalProgressFraction

            fun clearLocalFileFlag(target: BookUiModel): BookUiModel {
                if (target.id != book.id) return target
                return target.copy(
                    isDownloaded = false,
                    localEpubPath = null,
                    localPdfPath = null,
                    personalProgressFraction = preservedFraction
                )
            }

            state.copy(
                localDownloadedIds = updatedIds,
                downloadedBooks = state.downloadedBooks.filterNot { it.id == book.id },
                catalogBooks = state.catalogBooks.map(::clearLocalFileFlag),
                readBooks = state.readBooks.map(::clearLocalFileFlag),
                bookOfTheMonth = state.bookOfTheMonth?.let(::clearLocalFileFlag),
                activeReaderBook = state.activeReaderBook?.let(::clearLocalFileFlag),
                infoMessage = "Descarga de «${book.title}» eliminada. Tu progreso, citas y notas se han conservado."
            )
        }
    }

    /**
     * Búsqueda en tiempo real con sugerencias (`GoogleSuggestApi`), filtros avanzados y paginación.
     */
    fun onCatalogSearchQueryChange(newQuery: String) {
        val trimmed = newQuery.trim()
        catalogSearchJob?.cancel()
        suggestionsJob?.cancel()
        nextPageJob?.cancel()

        if (trimmed.isEmpty() && _uiState.value.searchAuthor.isBlank() && _uiState.value.searchPublisher.isBlank()) {
            _uiState.update {
                it.copy(
                    catalogSearchQuery = newQuery,
                    catalogSuggestions = emptyList(),
                    isLoadingSuggestions = false,
                    isCatalogSearching = false,
                    catalogPage = 1,
                    hasMoreCatalogPages = false
                )
            }
            restoreDiscoveryCatalog()
            return
        }

        _uiState.update { state ->
            val knownPool = (state.downloadedBooks + state.readBooks + baseClubCatalog + state.catalogBooks)
                .distinctBy { it.id }
            val instantMatches = if (trimmed.isNotEmpty()) filterCatalogBooks(knownPool, trimmed) else state.catalogBooks
            state.copy(
                catalogSearchQuery = newQuery,
                isCatalogSearching = trimmed.length >= 2 || state.searchAuthor.isNotBlank(),
                isLoadingSuggestions = trimmed.length >= 2,
                catalogSuggestions = if (trimmed.length < 2) emptyList() else state.catalogSuggestions,
                catalogBooks = if (instantMatches.isNotEmpty()) instantMatches else state.catalogBooks,
                catalogPage = 1,
                hasMoreCatalogPages = false,
                catalogSearchStatusLabel = if (trimmed.isNotEmpty()) "Buscando «$trimmed»…" else state.catalogSearchStatusLabel
            )
        }

        if (trimmed.length >= 2) {
            suggestionsJob = viewModelScope.launch {
                delay(280)
                val suggestions = runCatching {
                    shadowCatalogRepository.fetchSuggestions(trimmed)
                }.getOrDefault(emptyList())
                _uiState.update { state ->
                    if (state.catalogSearchQuery.trim() != trimmed) return@update state
                    state.copy(
                        catalogSuggestions = suggestions,
                        isLoadingSuggestions = false
                    )
                }
            }
        }

        if (trimmed.length >= 2 || _uiState.value.searchAuthor.isNotBlank()) {
            executeCatalogSearch(page = 1, debounceMs = 220L)
        }
    }

    fun onSelectSearchSuggestion(suggestion: String) {
        val clean = suggestion.trim()
        if (clean.isEmpty()) return
        suggestionsJob?.cancel()
        _uiState.update {
            it.copy(
                catalogSearchQuery = clean,
                catalogSuggestions = emptyList(),
                isLoadingSuggestions = false
            )
        }
        executeCatalogSearch(page = 1, debounceMs = 0L)
    }

    fun clearSearchSuggestions() {
        suggestionsJob?.cancel()
        _uiState.update { it.copy(catalogSuggestions = emptyList(), isLoadingSuggestions = false) }
    }

    fun onSearchSourceChange(source: SearchProviderId) {
        _uiState.update { it.copy(searchSource = source) }
        retriggerSearchIfActive(debounceMs = 0L)
    }

    fun onSearchLanguageChange(language: String) {
        _uiState.update { it.copy(searchLanguage = language) }
        retriggerSearchIfActive(debounceMs = 0L)
    }

    fun onSearchFileTypeChange(fileType: String) {
        _uiState.update { it.copy(searchFileType = fileType) }
        retriggerSearchIfActive(debounceMs = 0L)
    }

    fun onSearchYearChange(year: String) {
        _uiState.update { it.copy(searchYear = year) }
        retriggerSearchIfActive(debounceMs = 0L)
    }

    fun onSearchSortChange(sort: String) {
        _uiState.update { it.copy(searchSort = sort) }
        retriggerSearchIfActive(debounceMs = 0L)
    }

    fun onSearchAuthorChange(author: String) {
        _uiState.update { it.copy(searchAuthor = author) }
        retriggerSearchIfActive(debounceMs = 350L)
    }

    fun onSearchPublisherChange(publisher: String) {
        _uiState.update { it.copy(searchPublisher = publisher) }
        retriggerSearchIfActive(debounceMs = 350L)
    }

    fun onResetSearchFilters() {
        _uiState.update {
            it.copy(
                searchSource = SearchProviderId.AUTO,
                searchLanguage = "Todos",
                searchFileType = "Todos",
                searchYear = "Todos",
                searchSort = "Relevancia",
                searchAuthor = "",
                searchPublisher = ""
            )
        }
        retriggerSearchIfActive(debounceMs = 0L)
    }

    /**
     * Solicita la siguiente página remota de resultados y la añade al listado actual.
     */
    fun loadNextCatalogPage() {
        val currentState = _uiState.value
        if (currentState.isCatalogSearching || currentState.isLoadingNextCatalogPage || !currentState.hasMoreCatalogPages) {
            return
        }
        val query = buildSearchQuery(currentState, page = currentState.catalogPage + 1)
        if (query.isEmpty) return

        nextPageJob?.cancel()
        _uiState.update { it.copy(isLoadingNextCatalogPage = true) }

        nextPageJob = viewModelScope.launch {
            try {
                val nextPageBooks = shadowCatalogRepository.searchCatalog(
                    query = query,
                    baseCatalog = emptyList(),
                    zLibSession = activeZLibSession,
                    fastDiscoveryMode = false
                )
                _uiState.update { state ->
                    if (state.catalogSearchQuery.trim() != query.text.trim()) return@update state
                    val existingIds = state.catalogBooks.mapTo(HashSet()) { it.id }
                    val existingMd5s = state.catalogBooks.mapNotNullTo(HashSet()) { b ->
                        b.md5Hash.takeIf { it.isNotBlank() }
                    }
                    val newUnique = enrichBooksWithLocalState(
                        books = nextPageBooks.filterNot { book ->
                            existingIds.contains(book.id) ||
                                (book.md5Hash.isNotBlank() && existingMd5s.contains(book.md5Hash))
                        },
                        state = state
                    )
                    val combined = state.catalogBooks + newUnique
                    state.copy(
                        isLoadingNextCatalogPage = false,
                        catalogPage = query.page,
                        hasMoreCatalogPages = newUnique.isNotEmpty(),
                        catalogBooks = combined,
                        catalogSearchStatusLabel = "Resultados para «${query.text.trim()}» (${combined.size} obras · pág. ${query.page})"
                    )
                }
            } catch (ex: WebVerificationRequiredException) {
                _uiState.update {
                    it.copy(
                        isLoadingNextCatalogPage = false,
                        pendingWebVerification = PendingWebVerification(
                            targetUrl = ex.targetUrl,
                            providerName = ex.providerName,
                            action = PendingChallengeAction.CatalogSearch,
                            fallbackUrls = ex.fallbackUrls
                        )
                    )
                }
            } catch (ex: CancellationException) {
                throw ex
            } catch (ex: Exception) {
                _uiState.update {
                    it.copy(
                        isLoadingNextCatalogPage = false,
                        infoMessage = ex.message ?: "No se pudieron cargar más resultados."
                    )
                }
            }
        }
    }

    private fun retriggerSearchIfActive(debounceMs: Long) {
        val state = _uiState.value
        if (state.catalogSearchQuery.trim().length >= 2 || state.searchAuthor.isNotBlank() || state.searchPublisher.isNotBlank()) {
            executeCatalogSearch(page = 1, debounceMs = debounceMs)
        } else if (state.catalogSearchQuery.isBlank()) {
            restoreDiscoveryCatalog()
        }
    }

    private fun restoreDiscoveryCatalog() {
        val currentCategory = _uiState.value.selectedDiscoveryCategory
        if (_uiState.value.trendingItems.isEmpty()) {
            loadDefaultCatalogDiscovery(currentCategory)
        } else {
            _uiState.update { state ->
                state.copy(
                    isCatalogSearching = false,
                    catalogBooks = baseClubCatalog,
                    catalogPage = 1,
                    hasMoreCatalogPages = false,
                    catalogSearchStatusLabel = "Tendencias · $currentCategory (${state.trendingItems.size} obras destacadas)"
                )
            }
        }
    }

    private fun executeCatalogSearch(page: Int = 1, debounceMs: Long = 180L) {
        catalogSearchJob?.cancel()
        nextPageJob?.cancel()

        val snapshot = _uiState.value
        val searchQuery = buildSearchQuery(snapshot, page)
        if (searchQuery.isEmpty) return

        val queryTextSnapshot = snapshot.catalogSearchQuery.trim()
        _uiState.update {
            it.copy(
                isCatalogSearching = true,
                catalogPage = page,
                catalogSearchStatusLabel = "Buscando «${queryTextSnapshot.ifBlank { searchQuery.author }}»…"
            )
        }

        catalogSearchJob = viewModelScope.launch {
            if (debounceMs > 0L) delay(debounceMs)
            val currentState = _uiState.value
            val localLibraryBase = (currentState.downloadedBooks + currentState.readBooks + baseClubCatalog)
                .distinctBy { it.id }

            try {
                var correctedQuery: String? = null
                val results = shadowCatalogRepository.searchCatalog(
                    query = searchQuery,
                    baseCatalog = localLibraryBase,
                    zLibSession = activeZLibSession,
                    onQueryCorrected = { correctedQuery = it },
                    onQuickPartialResults = { quickPartial ->
                        _uiState.update { state ->
                            if (state.catalogSearchQuery.trim() != queryTextSnapshot) return@update state
                            val enrichedPartial = enrichBooksWithLocalState(quickPartial, state)
                            state.copy(
                                catalogBooks = enrichedPartial,
                                catalogSearchStatusLabel = "Buscando «${queryTextSnapshot.ifBlank { searchQuery.author }}»… (${enrichedPartial.size} obras encontradas)"
                            )
                        }
                    }
                )
                _uiState.update { state ->
                    if (state.catalogSearchQuery.trim() != queryTextSnapshot) return@update state
                    val enriched = enrichBooksWithLocalState(results, state)
                    val displayQuery = queryTextSnapshot.ifBlank { searchQuery.author }
                    val fixed = correctedQuery
                    state.copy(
                        isCatalogSearching = false,
                        catalogBooks = enriched,
                        catalogPage = page,
                        hasMoreCatalogPages = enriched.isNotEmpty(),
                        catalogSearchStatusLabel = if (fixed != null) {
                            "Mostrando resultados para «$fixed» en lugar de «$displayQuery» (${enriched.size} obras)"
                        } else {
                            "Resultados para «$displayQuery» (${enriched.size} obras)"
                        }
                    )
                }
                scheduleBackgroundCatalogCardEnrichment(results, queryTextSnapshot)
            } catch (ex: WebVerificationRequiredException) {
                _uiState.update { state ->
                    if (state.catalogSearchQuery.trim() != queryTextSnapshot) return@update state
                    state.copy(
                        isCatalogSearching = false,
                        pendingWebVerification = PendingWebVerification(
                            targetUrl = ex.targetUrl,
                            providerName = ex.providerName,
                            action = PendingChallengeAction.CatalogSearch,
                            fallbackUrls = ex.fallbackUrls
                        )
                    )
                }
            } catch (ex: CancellationException) {
                throw ex
            } catch (ex: Throwable) {
                _uiState.update { state ->
                    if (state.catalogSearchQuery.trim() != queryTextSnapshot) return@update state
                    state.copy(
                        isCatalogSearching = false,
                        catalogSearchStatusLabel = ex.message ?: "No se pudo completar la búsqueda."
                    )
                }
            }
        }
    }

    private fun buildSearchQuery(state: HipatiaSessionUiState, page: Int): SearchQuery {
        val cleanLang = state.searchLanguage.takeUnless { it.equals("Todos", ignoreCase = true) }.orEmpty()
        val cleanExt = state.searchFileType.takeUnless { it.equals("Todos", ignoreCase = true) }.orEmpty()
        val cleanYear = when {
            state.searchYear.equals("Todos", ignoreCase = true) -> ""
            state.searchYear.equals("Anterior a 1980", ignoreCase = true) -> "Before 1980"
            else -> state.searchYear
        }
        val cleanSort = when {
            state.searchSort.equals("Reciente", ignoreCase = true) -> "newest"
            else -> ""
        }
        val hasAnyFilter = state.searchSource != SearchProviderId.AUTO ||
            cleanLang.isNotEmpty() ||
            cleanExt.isNotEmpty() ||
            cleanYear.isNotEmpty() ||
            cleanSort.isNotEmpty() ||
            state.searchAuthor.isNotBlank() ||
            state.searchPublisher.isNotBlank()

        return SearchQuery(
            text = state.catalogSearchQuery.trim(),
            author = state.searchAuthor.trim(),
            publisher = state.searchPublisher.trim(),
            fileType = cleanExt,
            language = cleanLang,
            year = cleanYear,
            sort = cleanSort,
            page = page,
            source = state.searchSource,
            filtersEnabled = hasAnyFilter
        )
    }

    private fun enrichBooksWithLocalState(
        books: List<BookUiModel>,
        state: HipatiaSessionUiState
    ): List<BookUiModel> {
        val ratingsByKey = state.userBookRatings.associateBy { it.ratingKey }
        return books.map { b ->
            val localReaderState = state.readerStatesByBookId[b.id]
            val matchedRating = ratingsByKey[
                BookRatingKey.from(b.md5Hash, b.title, b.author)
            ]
            val userRating = b.userRating ?: matchedRating?.rating
            val userReviewNote = b.userReviewNote.ifBlank { matchedRating?.reviewNote.orEmpty() }
            b.copy(
                isDownloaded = b.isDownloaded || state.localDownloadedIds.contains(b.id),
                pages = if (b.pages > 0) b.pages else (localReaderState?.totalPages?.takeIf { it > 1 } ?: 0),
                personalProgressFraction = resolveBookProgressFraction(
                    bookFraction = b.personalProgressFraction,
                    readerState = localReaderState
                ),
                userRating = userRating,
                userReviewNote = userReviewNote
            )
        }
    }

    private fun scheduleBackgroundCatalogCardEnrichment(
        books: List<BookUiModel>,
        queryTextSnapshot: String
    ) {
        catalogCardEnrichmentJob?.cancel()
        val targets = books
            .filter { LibrarySanitizer.isPlaceholderSynopsis(it.synopsis, it.title) }
            .take(8)
        if (targets.isEmpty()) return

        catalogCardEnrichmentJob = viewModelScope.launch {
            targets.chunked(4).forEach { batch ->
                if (!isActive || _uiState.value.catalogSearchQuery.trim() != queryTextSnapshot) return@launch
                coroutineScope {
                    batch.forEach { book ->
                        launch {
                            runCatching { enrichBookDetail(book) }
                        }
                    }
                }
            }
        }
    }

    /**
     * Consulta los servicios editoriales (Z-Library eAPI, Apple Books, Google Books y OpenLibrary)
     * cuando una ficha de libro tiene sinopsis de relleno o metadatos incompletos, y propaga
     * el resultado al estado de la biblioteca.
     */
    suspend fun enrichBookDetail(book: BookUiModel): BookUiModel {
        val enriched = shadowCatalogRepository.enrichBookMetadata(
            book = book,
            zLibSession = activeZLibSession
        )
        if (enriched != book) {
            fun applyEnriched(item: BookUiModel): BookUiModel {
                return if (item.id == enriched.id ||
                    (enriched.md5Hash.isNotBlank() && item.md5Hash.equals(enriched.md5Hash, ignoreCase = true))
                ) {
                    item.copy(
                        author = enriched.author,
                        genre = enriched.genre,
                        synopsis = enriched.synopsis,
                        pages = enriched.pages,
                        coverUrl = enriched.coverUrl ?: item.coverUrl,
                        hasCompleteMetadata = enriched.hasCompleteMetadata
                    )
                } else {
                    item
                }
            }

            _uiState.update { state ->
                state.copy(
                    catalogBooks = state.catalogBooks.map(::applyEnriched),
                    downloadedBooks = state.downloadedBooks.map(::applyEnriched),
                    readBooks = state.readBooks.map(::applyEnriched),
                    bookOfTheMonth = state.bookOfTheMonth?.let(::applyEnriched)
                )
            }
        }
        return enriched
    }

    fun requestWebVerificationForDownload(
        exception: WebVerificationRequiredException,
        book: BookUiModel,
        openReaderAfter: Boolean,
        openExternallyAfter: Boolean = false,
        forceInternalReader: Boolean = false
    ) {
        _uiState.update {
            it.copy(
                pendingWebVerification = PendingWebVerification(
                    targetUrl = exception.targetUrl,
                    providerName = exception.providerName,
                    action = PendingChallengeAction.BookDownload(
                        book = book,
                        openReaderAfter = openReaderAfter,
                        openExternallyAfter = openExternallyAfter,
                        forceInternalReader = forceInternalReader
                    ),
                    fallbackUrls = exception.fallbackUrls
                )
            )
        }
    }

    fun dismissWebVerification() {
        _uiState.update { it.copy(pendingWebVerification = null) }
    }

    /**
     * Limpia el reto resuelto; si era una búsqueda de catálogo la reintenta automáticamente
     * y devuelve la acción pendiente por si era una descarga que deba reanudarse en la UI.
     */
    fun consumeSolvedWebVerification(): PendingWebVerification? {
        val pending = _uiState.value.pendingWebVerification
        _uiState.update { it.copy(pendingWebVerification = null) }
        when (val action = pending?.action) {
            is PendingChallengeAction.CatalogSearch -> {
                ShadowCatalogRepository.clearCache()
                executeCatalogSearch(page = 1, debounceMs = 0L)
            }
            is PendingChallengeAction.PollProposalSearch -> {
                ShadowCatalogRepository.clearCache()
                clubController.searchBooksForPollProposal(action.query, debounceMs = 0L)
            }
            else -> Unit
        }
        return pending
    }

    /**
     * Bloqueos de concurrencia contra pulsaciones erráticas o repetidas.
     */
    fun tryAcquireBookDownload(bookId: String): Boolean {
        val current = _uiState.value
        if (current.downloadingBookIds.contains(bookId)) return false
        _uiState.update { it.copy(downloadingBookIds = it.downloadingBookIds + bookId) }
        return true
    }

    fun releaseBookDownload(bookId: String) {
        _uiState.update { it.copy(downloadingBookIds = it.downloadingBookIds - bookId) }
    }

    fun tryAcquireOpenReader(bookId: String): Boolean {
        val current = _uiState.value
        if (current.openingReaderBookId != null || current.activeReaderBook?.id == bookId) return false
        _uiState.update { it.copy(openingReaderBookId = bookId) }
        return true
    }

    fun releaseOpenReader() {
        _uiState.update { it.copy(openingReaderBookId = null) }
    }

    fun tryAcquireExport(): Boolean {
        if (_uiState.value.isExportingBook) return false
        _uiState.update { it.copy(isExportingBook = true) }
        return true
    }

    fun releaseExport() {
        _uiState.update { it.copy(isExportingBook = false) }
    }

    /**
     * Registra en memoria de sesión que un libro ha sido descargado localmente en `.epub` y/o `.pdf`,
     * incorporándolo a la pestaña Descargados y actualizando sus capítulos y formatos reales.
     */
    fun onBookDownloadedLocally(
        book: BookUiModel,
        epubPath: String,
        pdfPath: String,
        parsedChapters: List<BookChapterContent>,
        availableFormats: List<String>,
        realPageCount: Int
    ) {
        _uiState.update { state ->
            val cleanFormats = availableFormats.ifEmpty { book.availableFormats }
            val resolvedPages = if (realPageCount > 0) realPageCount else book.pages
            val updatedBook = book.copy(
                isDownloaded = true,
                localEpubPath = epubPath,
                localPdfPath = pdfPath,
                pages = resolvedPages,
                availableFormats = cleanFormats,
                chapters = if (parsedChapters.isNotEmpty()) parsedChapters else book.chapters
            )
            val newIds = state.localDownloadedIds + updatedBook.id
            val updatedCatalog = (state.catalogBooks.map {
                if (it.id == updatedBook.id) updatedBook else it
            } + listOf(updatedBook)).distinctBy { it.id }

            val updatedDownloaded = (state.downloadedBooks.filterNot { it.id == updatedBook.id } + updatedBook)
                .distinctBy { it.id }

            val currentMonthBook = state.bookOfTheMonth
            val updatedMonthBook = if (currentMonthBook != null && currentMonthBook.id == updatedBook.id) {
                updatedBook.copy(
                    progressFraction = currentMonthBook.progressFraction,
                    personalProgressFraction = currentMonthBook.personalProgressFraction,
                    currentChapterGoal = currentMonthBook.currentChapterGoal,
                    readMonthLabel = currentMonthBook.readMonthLabel
                )
            } else {
                currentMonthBook
            }

            state.copy(
                localDownloadedIds = newIds,
                downloadingBookIds = state.downloadingBookIds - updatedBook.id,
                catalogBooks = updatedCatalog,
                downloadedBooks = updatedDownloaded,
                bookOfTheMonth = updatedMonthBook,
                activeReaderBook = if (state.activeReaderBook?.id == updatedBook.id) updatedBook else state.activeReaderBook,
                infoMessage = "«${book.title}» descargado en el dispositivo (${cleanFormats.joinToString(" + ")})."
            )
        }
    }

    fun openReaderForBook(book: BookUiModel) {
        _uiState.update {
            it.copy(
                activeReaderBook = book,
                openingReaderBookId = null
            )
        }
    }

    fun closeReader() {
        _uiState.update {
            it.copy(
                activeReaderBook = null,
                openingReaderBookId = null
            )
        }
    }

    /**
     * Registra manualmente la página actual leída en un servicio externo o edición física,
     * calcula el porcentaje equivalente, limpia el locator previo de Readium para que al abrir
     * el lector integrado salte a esa posición, y sincroniza con Firestore.
     */
    fun updateManualReadingProgress(
        book: BookUiModel,
        page: Int,
        totalPages: Int
    ) {
        val totalError = ManualReadingProgressRules.validateTotalPages(totalPages)
        if (totalError != null) {
            _uiState.update { it.copy(errorMessage = totalError) }
            return
        }
        val pageError = ManualReadingProgressRules.validateManualPage(page, totalPages)
        if (pageError != null) {
            _uiState.update { it.copy(errorMessage = pageError) }
            return
        }

        val fraction = ManualReadingProgressRules.pageToProgressFraction(page, totalPages)
        val existing = _uiState.value.readerStatesByBookId[book.id]
        val nowMs = System.currentTimeMillis()
        val updatedState = (existing ?: ReaderBookState(bookId = book.id)).copy(
            lastPageIndex = (page - 1).coerceAtLeast(0),
            totalPages = totalPages,
            personalProgressFraction = fraction,
            readiumLocatorJson = null,
            updatedAtMs = nowMs,
            bookTitle = existing?.bookTitle?.ifBlank { book.title } ?: book.title,
            bookAuthor = existing?.bookAuthor?.ifBlank { book.author } ?: book.author,
            bookGenre = existing?.bookGenre?.ifBlank { book.genre } ?: book.genre,
            bookSynopsis = existing?.bookSynopsis?.ifBlank { book.synopsis } ?: book.synopsis,
            bookCoverUrl = existing?.bookCoverUrl ?: book.coverUrl,
            bookSourceLabel = existing?.bookSourceLabel?.ifBlank { book.sourceLabel } ?: book.sourceLabel,
            bookMirrorUrls = existing?.bookMirrorUrls?.ifEmpty { book.mirrorUrls } ?: book.mirrorUrls
        )
        onReaderStateUpdated(updatedState)
        val pct = (fraction * 100f).roundToInt().coerceIn(0, 100)
        _uiState.update {
            it.copy(infoMessage = "Progreso registrado: pág. $page de $totalPages ($pct%).")
        }
    }

    /**
     * Actualiza el progreso de lectura desde el lector digital integrado.
     */
    fun onReaderStateUpdated(updatedState: ReaderBookState) {
        val stampedState = if (updatedState.updatedAtMs > 0L) {
            updatedState
        } else {
            updatedState.copy(updatedAtMs = System.currentTimeMillis())
        }
        val fraction = stampedState.personalProgressFraction.coerceIn(0f, 1f)
        _uiState.update { state ->
            val updatedMap = state.readerStatesByBookId + (stampedState.bookId to stampedState)

            fun applyFraction(book: BookUiModel): BookUiModel {
                if (book.id != stampedState.bookId) return book
                return book.copy(
                    personalProgressFraction = fraction,
                    pages = if (book.pages > 0) book.pages else (stampedState.totalPages.takeIf { it > 1 } ?: 0)
                )
            }

            val updatedReadBooks = state.readBooks.map(::applyFraction).let { currentRead ->
                if (fraction >= 0.98f && currentRead.none { it.id == stampedState.bookId }) {
                    val completedBook = state.activeReaderBook
                        ?: state.downloadedBooks.firstOrNull { it.id == stampedState.bookId }
                        ?: state.catalogBooks.firstOrNull { it.id == stampedState.bookId }
                    if (completedBook != null) {
                        currentRead + completedBook.copy(
                            personalProgressFraction = fraction,
                            readMonthLabel = completedBook.readMonthLabel ?: "Completado"
                        )
                    } else {
                        currentRead
                    }
                } else {
                    currentRead
                }
            }

            state.copy(
                readerStatesByBookId = updatedMap,
                bookOfTheMonth = state.bookOfTheMonth?.let(::applyFraction),
                catalogBooks = state.catalogBooks.map(::applyFraction),
                downloadedBooks = state.downloadedBooks.map(::applyFraction),
                readBooks = updatedReadBooks,
                activeReaderBook = state.activeReaderBook?.let(::applyFraction)
            )
        }

        val currentState = _uiState.value
        val clubId = currentState.userProfile.activeClubId
        val uid = currentState.userProfile.uid
        if (uid.isNotBlank()) {
            readerSyncJobsByBookId[stampedState.bookId]?.cancel()
            readerSyncJobsByBookId[stampedState.bookId] = viewModelScope.launch {
                delay(400)
                syncRepository.upsertUserReadingState(uid = uid, state = stampedState)
                if (!clubId.isNullOrBlank()) {
                    syncRepository.updateReadingProgressTransaction(
                        clubId = clubId,
                        bookId = stampedState.bookId,
                        uid = uid,
                        progressFraction = fraction
                    )
                }
            }
        }
    }

    /**
     * Comparte una cita anotada en el lector digital directamente en el muro de pensamientos del Club.
     */
    fun shareHighlightToClub(bookTitle: String, highlight: KindleHighlightQuote) {
        val state = _uiState.value
        val resolvedBookTitle = bookTitle.trim().ifBlank {
            state.activeReaderBook?.title
                ?: state.bookOfTheMonth?.title
                ?: "Lectura del club"
        }
        val chapterLabel = "${highlight.chapterTitle} · Loc ${highlight.locNumber}"
        val note = highlight.personalNote.ifBlank {
            "Cita subrayada desde el lector integrado de Hipatia."
        }
        clubController.publishThought(
            chapter = chapterLabel,
            quote = highlight.quoteText,
            comment = note,
            categoryTag = "Citas",
            bookTitleOverride = resolvedBookTitle
        )
        _uiState.update {
            it.copy(infoMessage = "Cita compartida en el muro del club.")
        }
    }

    fun signInWithEmail(email: String, password: String) {
        if (_uiState.value.isBusy) return
        viewModelScope.launch {
            _uiState.update { it.copy(isBusy = true, errorMessage = null) }
            val result = authRepository.signInWithEmailAndPassword(email, password)
            result.onFailure { err ->
                _uiState.update {
                    it.copy(isBusy = false, errorMessage = err.message ?: "Error al iniciar sesión.")
                }
            }
        }
    }

    fun registerWithEmail(
        displayName: String,
        handle: String,
        email: String,
        password: String
    ) {
        if (_uiState.value.isBusy) return
        viewModelScope.launch {
            _uiState.update { it.copy(isBusy = true, errorMessage = null) }
            val result = authRepository.registerWithEmailAndPassword(
                displayName = displayName,
                rawHandle = handle,
                rawEmail = email,
                password = password
            )
            result.onFailure { err ->
                _uiState.update {
                    it.copy(isBusy = false, errorMessage = err.message ?: "No se pudo completar el registro.")
                }
            }
        }
    }

    fun onGoogleIdTokenReceived(idToken: String) {
        if (_uiState.value.isBusy) return
        viewModelScope.launch {
            _uiState.update { it.copy(isBusy = true, errorMessage = null) }
            val result = authRepository.signInWithGoogleIdToken(idToken)
            result.onFailure { err ->
                _uiState.update {
                    it.copy(isBusy = false, errorMessage = err.message ?: "Error al iniciar sesión con Google.")
                }
            }
        }
    }

    fun onGoogleSignInError(message: String) {
        _uiState.update { it.copy(isBusy = false, errorMessage = message) }
    }

    fun completeGoogleHandle(displayName: String, handle: String) {
        if (_uiState.value.isBusy) return
        viewModelScope.launch {
            _uiState.update { it.copy(isBusy = true, errorMessage = null) }
            val result = authRepository.completeProfileWithUniqueHandle(displayName, handle)
            result.onFailure { err ->
                _uiState.update {
                    it.copy(isBusy = false, errorMessage = err.message ?: "No se pudo reservar el alias.")
                }
            }
        }
    }

    fun createClub(clubName: String, description: String) {
        if (_uiState.value.isBusy) return
        val userDoc = _uiState.value.rawUserDocument ?: return
        viewModelScope.launch {
            _uiState.update { it.copy(isBusy = true, errorMessage = null) }
            val result = syncRepository.createClubWithAdminRole(
                user = userDoc,
                clubName = clubName,
                clubDescription = description
            )
            result.onSuccess {
                _uiState.update {
                    it.copy(
                        isBusy = false,
                        isClubOnboardingDialogRequested = false,
                        infoMessage = "Club creado correctamente."
                    )
                }
            }.onFailure { err ->
                _uiState.update {
                    it.copy(isBusy = false, errorMessage = err.message ?: "No se pudo crear el club.")
                }
            }
        }
    }

    fun joinClubByCode(inviteCode: String) {
        if (_uiState.value.isBusy) return
        val userDoc = _uiState.value.rawUserDocument ?: return
        viewModelScope.launch {
            _uiState.update { it.copy(isBusy = true, errorMessage = null) }
            val result = syncRepository.joinClubByInviteCode(userDoc, inviteCode)
            result.onSuccess {
                _uiState.update {
                    it.copy(
                        isBusy = false,
                        isClubOnboardingDialogRequested = false,
                        infoMessage = "Te has unido al club correctamente."
                    )
                }
            }.onFailure { err ->
                _uiState.update {
                    it.copy(isBusy = false, errorMessage = err.message ?: "Código de invitación inválido.")
                }
            }
        }
    }

    fun skipClubOnboarding() {
        if (_uiState.value.isBusy) return
        val uid = _uiState.value.rawUserDocument?.uid ?: authRepository.currentUser?.uid ?: return
        viewModelScope.launch {
            _uiState.update { it.copy(isBusy = true, errorMessage = null) }
            syncRepository.skipClubOnboarding(uid)
            _uiState.update {
                it.copy(
                    stage = SessionStage.AUTHENTICATED_READY,
                    isBusy = false,
                    isClubOnboardingDialogRequested = false
                )
            }
        }
    }

    fun openClubOnboardingFlow() {
        _uiState.update { it.copy(isClubOnboardingDialogRequested = true, errorMessage = null) }
    }

    fun closeClubOnboardingFlow() {
        _uiState.update { it.copy(isClubOnboardingDialogRequested = false, errorMessage = null) }
    }

    fun leaveCurrentClub(successorOwnerUid: String? = null) {
        clubController.leaveCurrentClub(successorOwnerUid = successorOwnerUid)
    }

    fun transferClubOwnership(newOwnerUid: String) {
        clubController.transferClubOwnership(newOwnerUid)
    }

    fun voteInActivePoll(optionId: String) {
        clubController.voteInActivePoll(optionId)
    }

    fun publishThought(
        chapter: String,
        quote: String,
        comment: String,
        categoryTag: String = ""
    ) {
        clubController.publishThought(
            chapter = chapter,
            quote = quote,
            comment = comment,
            categoryTag = categoryTag
        )
    }

    /**
     * Expone el contenedor estable de acciones de club y valoraciones para `HipatiaAppShell`.
     */
    fun buildClubUiActions(): ClubUiActions = ClubUiActions(
        onSwitchClub = clubController::switchActiveClub,
        onUpdateClubMetadata = clubController::updateClubMetadata,
        onRotateInviteCode = { clubController.rotateInviteCode() },
        onUpdateMemberRole = clubController::updateMemberRole,
        onRemoveMember = clubController::removeClubMember,
        onTransferClubOwnership = clubController::transferClubOwnership,
        onTransferOwnershipAndLeaveClub = { successorUid ->
            clubController.leaveCurrentClub(successorOwnerUid = successorUid)
        },
        onLeaveClub = { clubController.leaveCurrentClub(successorOwnerUid = null) },
        onDeleteClubAsLastMember = { clubController.deleteClubAsLastMember() },
        onRateBook = clubController::rateBook,
        onDeleteBookRating = clubController::deleteBookRating,
        onCreateBookList = clubController::createBookList,
        onUpdateBookList = clubController::updateBookList,
        onDeleteBookList = clubController::deleteBookList,
        onToggleBookInList = clubController::toggleBookInList,
        onSetClubCurrentBook = clubController::setClubCurrentBook,
        onMarkClubBookAsRead = clubController::markClubBookAsRead,
        onVotePollOption = ::voteInActivePoll,
        onCreatePoll = clubController::createPoll,
        onProposeBookToPoll = { book ->
            val pollId = _uiState.value.activePoll?.id
            if (pollId.isNullOrBlank()) {
                _uiState.update { it.copy(errorMessage = "No hay ninguna encuesta activa.") }
            } else {
                clubController.proposeBookToPoll(pollId, book)
            }
        },
        onRemovePollProposal = { optionId ->
            val pollId = _uiState.value.activePoll?.id
            if (pollId.isNullOrBlank()) {
                _uiState.update { it.copy(errorMessage = "No hay ninguna encuesta activa.") }
            } else {
                clubController.removePollProposal(pollId, optionId)
            }
        },
        onClosePoll = { applyWinner ->
            val pollId = _uiState.value.activePoll?.id
            if (pollId.isNullOrBlank()) {
                _uiState.update { it.copy(errorMessage = "No hay ninguna encuesta activa.") }
            } else {
                clubController.closePoll(pollId, applyWinner)
            }
        },
        onSearchBooksForPollProposal = { query ->
            clubController.searchBooksForPollProposal(query)
        },
        onSearchBooksForPollWithFilters = { query, provider, language ->
            clubController.searchBooksForPollProposal(query = query, provider = provider, language = language)
        },
        onImportExternalBooks = clubController::importExternalLibraryEntries,
        onClearPollProposalSearch = clubController::clearPollProposalSearch,
        onPublishThought = { chapter, quote, comment, categoryTag ->
            clubController.publishThought(
                chapter = chapter,
                quote = quote,
                comment = comment,
                categoryTag = categoryTag
            )
        },
        onToggleThoughtLike = clubController::toggleThoughtLike,
        onEditThought = clubController::editThought,
        onDeleteThought = clubController::deleteThought,
        onOpenThoughtComments = clubController::openThoughtComments,
        onCloseThoughtComments = clubController::closeThoughtComments,
        onAddThoughtComment = clubController::addThoughtComment,
        onDeleteThoughtComment = clubController::deleteThoughtComment,
        onCreateClubEvent = clubController::createClubEvent,
        onUpdateClubEvent = clubController::updateClubEvent,
        onDeleteClubEvent = clubController::deleteClubEvent,
        onUpdateProfile = clubController::updateProfile,
        onUpdateShowcaseBooks = clubController::updateShowcaseBooks,
        onUploadAvatarUri = clubController::uploadAvatarUri,
        onOpenPublicProfile = clubController::openPublicProfile,
        onClosePublicProfile = clubController::closePublicProfile
    )

    fun sendPasswordResetEmail(email: String) {
        clubController.sendPasswordResetEmail(email)
    }

    fun changePassword(currentPassword: String, newPassword: String) {
        clubController.changePassword(currentPassword, newPassword)
    }

    fun deleteAccountWithPassword(currentPassword: String) {
        clubController.deleteAccountWithPassword(currentPassword)
    }

    fun deleteAccountWithGoogleIdToken(idToken: String) {
        clubController.deleteAccountWithGoogleIdToken(idToken)
    }

    fun postInfoMessage(message: String) {
        _uiState.update { it.copy(infoMessage = message) }
    }

    fun signOut() {
        authRepository.signOut()
    }

    fun clearMessages() {
        _uiState.update { it.copy(errorMessage = null, infoMessage = null) }
    }

    fun checkForAppUpdateOnStartup(
        preferencesManager: HipatiaPreferencesManager,
        currentVersionName: String
    ) {
        if (hasCheckedAppUpdate) return
        hasCheckedAppUpdate = true

        viewModelScope.launch {
            val skippedTag = withContext(Dispatchers.IO) {
                preferencesManager.getSkippedUpdateTag()
            }
            val release = GitHubAppUpdateManager.checkForUpdate(
                currentVersionName = currentVersionName,
                skippedTag = skippedTag
            ) ?: return@launch

            _uiState.update { state ->
                if (state.appUpdateState is AppUpdateDialogState.Hidden) {
                    state.copy(appUpdateState = AppUpdateDialogState.Available(release))
                } else {
                    state
                }
            }
        }
    }

    fun startAppUpdateDownload(
        context: Context,
        release: AppReleaseInfo,
        onInstallReady: (AppReleaseInfo, File) -> Unit
    ) {
        val asset = release.apkAsset ?: return
        appUpdateDownloadJob?.cancel()
        val appContext = context.applicationContext

        appUpdateDownloadJob = viewModelScope.launch {
            _uiState.update {
                it.copy(appUpdateState = AppUpdateDialogState.Downloading(release, progress = 0f))
            }

            val result = GitHubAppUpdateManager.downloadApk(
                context = appContext,
                asset = asset,
                onProgress = { progress ->
                    _uiState.update { state ->
                        if (state.appUpdateState is AppUpdateDialogState.Downloading) {
                            state.copy(
                                appUpdateState = AppUpdateDialogState.Downloading(release, progress)
                            )
                        } else {
                            state
                        }
                    }
                }
            )

            result.fold(
                onSuccess = { apkFile ->
                    val needsPermission = !GitHubAppUpdateManager.canInstallPackages(appContext)
                    _uiState.update {
                        it.copy(
                            appUpdateState = AppUpdateDialogState.ReadyToInstall(
                                release = release,
                                apkFile = apkFile,
                                needsPermission = needsPermission
                            )
                        )
                    }
                    if (!needsPermission) {
                        onInstallReady(release, apkFile)
                    }
                },
                onFailure = { error ->
                    _uiState.update {
                        it.copy(
                            appUpdateState = AppUpdateDialogState.Error(
                                release = release,
                                message = error.message
                                    ?: "No se pudo descargar la actualización. Puedes abrir la versión en el navegador."
                            )
                        )
                    }
                }
            )
        }
    }

    fun cancelAppUpdateDownload() {
        appUpdateDownloadJob?.cancel()
        appUpdateDownloadJob = null
        _uiState.update { it.copy(appUpdateState = AppUpdateDialogState.Hidden) }
    }

    fun dismissAppUpdateDialog() {
        if (_uiState.value.appUpdateState is AppUpdateDialogState.Downloading) return
        _uiState.update { it.copy(appUpdateState = AppUpdateDialogState.Hidden) }
    }

    fun skipAppUpdateVersion(
        preferencesManager: HipatiaPreferencesManager,
        tagName: String
    ) {
        viewModelScope.launch(Dispatchers.IO) {
            preferencesManager.saveSkippedUpdateTag(tagName)
        }
        _uiState.update { it.copy(appUpdateState = AppUpdateDialogState.Hidden) }
    }

    fun onInstallPermissionResult(
        context: Context,
        onInstallReady: (AppReleaseInfo, File) -> Unit
    ) {
        val current = _uiState.value.appUpdateState as? AppUpdateDialogState.ReadyToInstall ?: return
        val granted = GitHubAppUpdateManager.canInstallPackages(context.applicationContext)
        if (granted) {
            _uiState.update {
                it.copy(
                    appUpdateState = current.copy(
                        needsPermission = false,
                        permissionDeniedOnce = false
                    )
                )
            }
            onInstallReady(current.release, current.apkFile)
        } else {
            _uiState.update {
                it.copy(
                    appUpdateState = current.copy(
                        needsPermission = true,
                        permissionDeniedOnce = true
                    )
                )
            }
        }
    }

    fun markInstallLaunchError(release: AppReleaseInfo) {
        _uiState.update {
            it.copy(
                appUpdateState = AppUpdateDialogState.Error(
                    release = release,
                    message = "No se pudo abrir el instalador del sistema. Puedes descargar el APK desde el navegador."
                )
            )
        }
    }
}
