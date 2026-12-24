package com.uncamporojo.hipatia.ui

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.NavGraph.Companion.findStartDestination
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import com.uncamporojo.hipatia.BuildConfig
import com.uncamporojo.hipatia.data.catalog.MirrorService
import com.uncamporojo.hipatia.data.catalog.SearchProviderId
import com.uncamporojo.hipatia.data.catalog.WebVerificationRequiredException
import com.uncamporojo.hipatia.data.local.EpubBookParser
import com.uncamporojo.hipatia.data.local.ExternalReaderHelper
import com.uncamporojo.hipatia.data.local.HipatiaPreferencesManager
import com.uncamporojo.hipatia.data.local.LocalBookStorageManager
import com.uncamporojo.hipatia.data.notifications.HipatiaNotificationManager
import com.uncamporojo.hipatia.data.update.GitHubAppUpdateManager
import com.uncamporojo.hipatia.domain.library.BookListRules
import com.uncamporojo.hipatia.domain.library.BookRatingKey
import com.uncamporojo.hipatia.domain.library.LibrarySanitizer
import com.uncamporojo.hipatia.domain.update.AppReleaseInfo
import com.uncamporojo.hipatia.ui.components.AppUpdateDialog
import com.uncamporojo.hipatia.ui.components.BookDetailSheet
import com.uncamporojo.hipatia.ui.components.ManualProgressDialog
import com.uncamporojo.hipatia.ui.components.BookListPickerSheet
import com.uncamporojo.hipatia.ui.components.ClubSwitcherSheet
import com.uncamporojo.hipatia.ui.components.HipatiaBottomBar
import com.uncamporojo.hipatia.ui.components.HipatiaToastHost
import com.uncamporojo.hipatia.ui.components.HipatiaToastType
import com.uncamporojo.hipatia.ui.components.HipatiaTopBar
import com.uncamporojo.hipatia.ui.components.ProfileAccountDialog
import com.uncamporojo.hipatia.ui.components.PublicProfileSheet
import com.uncamporojo.hipatia.ui.components.VisibleChallengeSolverDialog
import com.uncamporojo.hipatia.ui.components.classifyToastMessage
import com.uncamporojo.hipatia.ui.model.BookChapterContent
import com.uncamporojo.hipatia.ui.model.BookListItemUiModel
import com.uncamporojo.hipatia.ui.model.BookUiModel
import com.uncamporojo.hipatia.ui.model.ClubRole
import com.uncamporojo.hipatia.ui.model.ClubUiActions
import com.uncamporojo.hipatia.ui.model.KindleHighlightQuote
import com.uncamporojo.hipatia.ui.model.ProgressDisplayMode
import com.uncamporojo.hipatia.ui.model.ReaderBookState
import com.uncamporojo.hipatia.ui.model.ShowcaseBookUiModel
import com.uncamporojo.hipatia.ui.navigation.HipatiaRoutes
import com.uncamporojo.hipatia.ui.navigation.HipatiaTopLevelDestination
import com.uncamporojo.hipatia.ui.screens.auth.AuthScreen
import com.uncamporojo.hipatia.ui.screens.auth.BetaAccessGateScreen
import com.uncamporojo.hipatia.ui.screens.calendar.CalendarScreen
import com.uncamporojo.hipatia.ui.screens.club.ClubManagementScreen
import com.uncamporojo.hipatia.ui.screens.club.ClubOnboardingScreen
import com.uncamporojo.hipatia.ui.screens.club.ClubScreen
import com.uncamporojo.hipatia.ui.screens.home.HomeScreen
import com.uncamporojo.hipatia.ui.screens.library.LibraryScreen
import com.uncamporojo.hipatia.ui.screens.profile.ProfileScreen
import com.uncamporojo.hipatia.ui.screens.reader.KindleReaderScreen
import com.uncamporojo.hipatia.ui.screens.settings.SettingsScreen
import com.uncamporojo.hipatia.ui.session.AppUpdateDialogState
import com.uncamporojo.hipatia.ui.session.HipatiaSessionUiState
import com.uncamporojo.hipatia.ui.session.HipatiaSessionViewModel
import com.uncamporojo.hipatia.ui.session.PendingChallengeAction
import com.uncamporojo.hipatia.ui.session.PendingWebVerification
import com.uncamporojo.hipatia.ui.session.SessionStage
import com.uncamporojo.hipatia.ui.theme.ThemeMode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileInputStream

@Composable
fun HipatiaAppRoot(
    themeMode: ThemeMode,
    onThemeModeChange: (ThemeMode) -> Unit,
    sessionViewModel: HipatiaSessionViewModel = viewModel(),
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val sessionState by sessionViewModel.uiState.collectAsStateWithLifecycle()
    val storageManager = remember(context) { LocalBookStorageManager(context) }
    val preferencesManager = remember(context) { HipatiaPreferencesManager(context) }

    // 1. Hidratar preferencias, sesión Z-Library, espejos SLUM y almacenamiento local al iniciar
    LaunchedEffect(Unit) {
        val (localPrefs, zLibSession, localStoragePair) = withContext(Dispatchers.IO) {
            val prefs = preferencesManager.loadPreferences()
            val zLib = preferencesManager.loadZLibrarySession()
            val states = storageManager.loadAllSavedReaderStates()
            val downloads = storageManager.loadPersistedDownloadedBooks()
            Triple(prefs, zLib, states to downloads)
        }
        sessionViewModel.hydrateLocalPreferences(
            progressDisplayMode = localPrefs.progressDisplayMode,
            preferredExportFormat = localPrefs.preferredExportFormat,
            readerPreferenceEpub = localPrefs.readerPreferenceEpub,
            readerPreferencePdf = localPrefs.readerPreferencePdf,
            backgroundVerification = localPrefs.backgroundVerification,
            readerBlueLightFilter = localPrefs.readerBlueLightFilter,
            notifyNewPolls = localPrefs.notifyNewPolls,
            notifyClubSessions = localPrefs.notifyClubSessions,
            notifyThoughtReplies = localPrefs.notifyThoughtReplies,
            preferencesManager = preferencesManager
        )
        sessionViewModel.hydrateZLibrarySession(
            session = zLibSession,
            downloadsInfo = localPrefs.zLibDownloadsInfo
        )
        sessionViewModel.hydrateSlumCatalogue(preferencesManager)
        sessionViewModel.hydrateLocalStorageState(
            savedStates = localStoragePair.first,
            persistedDownloads = localStoragePair.second
        )
        sessionViewModel.checkForAppUpdateOnStartup(
            preferencesManager = preferencesManager,
            currentVersionName = BuildConfig.VERSION_NAME
        )
    }

    val appContext = context.applicationContext
    val launchApkInstaller: (AppReleaseInfo, File) -> Unit = { release, apkFile ->
        runCatching {
            appContext.startActivity(GitHubAppUpdateManager.createInstallApkIntent(appContext, apkFile))
        }.onFailure {
            sessionViewModel.markInstallLaunchError(release)
        }
    }

    val installPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult()
    ) {
        sessionViewModel.onInstallPermissionResult(
            context = context,
            onInstallReady = launchApkInstaller
        )
    }

    // 2. Re-sincronizar cuando cambia el uid de la sesión activa
    LaunchedEffect(sessionState.userProfile.uid) {
        if (sessionState.userProfile.uid.isNotBlank()) {
            val (savedStates, persistedDownloads) = withContext(Dispatchers.IO) {
                storageManager.loadAllSavedReaderStates() to storageManager.loadPersistedDownloadedBooks()
            }
            sessionViewModel.hydrateLocalStorageState(
                savedStates = savedStates,
                persistedDownloads = persistedDownloads
            )
        }
    }

    // 3. Persistir en disco cualquier estado de lectura fusionado desde Firestore
    LaunchedEffect(sessionState.readerStatesByBookId) {
        val currentMap = sessionState.readerStatesByBookId
        if (currentMap.isNotEmpty()) {
            withContext(Dispatchers.IO) {
                currentMap.values.forEach { state ->
                    storageManager.saveReaderState(state)
                }
            }
        }
    }

    LaunchedEffect(sessionState.syncedThemeMode) {
        val synced = sessionState.syncedThemeMode
        if (synced != null && synced != themeMode) {
            onThemeModeChange(synced)
        }
    }

    LaunchedEffect(sessionState.progressDisplayMode, sessionState.preferredExportFormat) {
        preferencesManager.saveProgressDisplayMode(sessionState.progressDisplayMode)
        preferencesManager.savePreferredExportFormat(sessionState.preferredExportFormat)
    }

    val handleThemeModeChange: (ThemeMode) -> Unit = { nextMode ->
        onThemeModeChange(nextMode)
        sessionViewModel.onThemeModeChangeSynced(nextMode)
    }

    val handleProgressDisplayModeChange: (ProgressDisplayMode) -> Unit = { nextMode ->
        preferencesManager.saveProgressDisplayMode(nextMode)
        sessionViewModel.onProgressDisplayModeChange(nextMode)
    }

    val handlePreferredExportFormatChange: (String) -> Unit = { format ->
        preferencesManager.savePreferredExportFormat(format)
        sessionViewModel.onPreferredExportFormatChange(format)
    }

    when {
        sessionState.stage == SessionStage.LOADING -> {
            Box(
                modifier = modifier.fillMaxSize(),
                contentAlignment = Alignment.Center
            ) {
                CircularProgressIndicator(color = MaterialTheme.colorScheme.primary)
            }
        }

        sessionState.stage == SessionStage.UNAUTHENTICATED ||
            sessionState.stage == SessionStage.NEEDS_GOOGLE_HANDLE -> {
            AuthScreen(
                isBusy = sessionState.isBusy,
                errorMessage = sessionState.errorMessage,
                needsGoogleHandleCompletion = sessionState.stage == SessionStage.NEEDS_GOOGLE_HANDLE,
                initialGoogleName = sessionState.pendingGoogleDisplayName,
                initialGoogleEmail = sessionState.pendingGoogleEmail,
                onSignInWithEmail = sessionViewModel::signInWithEmail,
                onRegisterWithEmail = sessionViewModel::registerWithEmail,
                onGoogleIdTokenReceived = sessionViewModel::onGoogleIdTokenReceived,
                onGoogleSignInError = sessionViewModel::onGoogleSignInError,
                onCompleteGoogleHandle = sessionViewModel::completeGoogleHandle,
                onSignOutClick = sessionViewModel::signOut,
                onSendPasswordResetEmail = sessionViewModel::sendPasswordResetEmail,
                modifier = modifier
            )
        }

        sessionState.stage == SessionStage.NEEDS_BETA_ACCESS -> {
            BetaAccessGateScreen(
                status = sessionState.betaAccessStatus,
                userEmail = sessionState.betaAccessEmail,
                userDisplayName = sessionState.betaAccessDisplayName,
                isRequesting = sessionState.isRequestingBetaAccess,
                errorMessage = sessionState.errorMessage,
                onRequestAccess = sessionViewModel::requestBetaAccess,
                onRetry = sessionViewModel::retryBetaAccessCheck,
                onSignOut = sessionViewModel::signOut,
                modifier = modifier
            )
        }

        sessionState.stage == SessionStage.NEEDS_CLUB_ONBOARDING ||
            sessionState.isClubOnboardingDialogRequested -> {
            ClubOnboardingScreen(
                userName = sessionState.userProfile.name,
                isBusy = sessionState.isBusy,
                errorMessage = sessionState.errorMessage,
                onJoinByInviteCode = sessionViewModel::joinClubByCode,
                onCreateClub = sessionViewModel::createClub,
                onSkipForNow = {
                    if (sessionState.isClubOnboardingDialogRequested) {
                        sessionViewModel.closeClubOnboardingFlow()
                    } else {
                        sessionViewModel.skipClubOnboarding()
                    }
                },
                hasExistingClubs = sessionState.clubMemberships.isNotEmpty(),
                onCancelClick = if (sessionState.isClubOnboardingDialogRequested) {
                    sessionViewModel::closeClubOnboardingFlow
                } else {
                    null
                },
                modifier = modifier
            )
        }

        else -> {
            val clubActions = remember(sessionViewModel) {
                sessionViewModel.buildClubUiActions()
            }
            HipatiaAppShell(
                themeMode = themeMode,
                onThemeModeChange = handleThemeModeChange,
                sessionState = sessionState,
                clubActions = clubActions,
                notifyNewPolls = sessionState.notifyNewPolls,
                onNotifyNewPollsChange = { enabled ->
                    sessionViewModel.onNotificationPreferencesChange(
                        preferencesManager = preferencesManager,
                        notifyNewPolls = enabled,
                        notifyClubSessions = sessionState.notifyClubSessions,
                        notifyThoughtReplies = sessionState.notifyThoughtReplies
                    )
                },
                notifyClubSessions = sessionState.notifyClubSessions,
                onNotifyClubSessionsChange = { enabled ->
                    sessionViewModel.onNotificationPreferencesChange(
                        preferencesManager = preferencesManager,
                        notifyNewPolls = sessionState.notifyNewPolls,
                        notifyClubSessions = enabled,
                        notifyThoughtReplies = sessionState.notifyThoughtReplies
                    )
                },
                notifyThoughtReplies = sessionState.notifyThoughtReplies,
                onNotifyThoughtRepliesChange = { enabled ->
                    sessionViewModel.onNotificationPreferencesChange(
                        preferencesManager = preferencesManager,
                        notifyNewPolls = sessionState.notifyNewPolls,
                        notifyClubSessions = sessionState.notifyClubSessions,
                        notifyThoughtReplies = enabled
                    )
                },
                onProgressDisplayModeChange = handleProgressDisplayModeChange,
                onPreferredExportFormatChange = handlePreferredExportFormatChange,
                onOpenClubOnboarding = sessionViewModel::openClubOnboardingFlow,
                onSignOut = sessionViewModel::signOut,
                onChangePassword = sessionViewModel::changePassword,
                onDeleteAccountWithPassword = sessionViewModel::deleteAccountWithPassword,
                onDeleteAccountWithGoogleIdToken = sessionViewModel::deleteAccountWithGoogleIdToken,
                onAccountError = sessionViewModel::onGoogleSignInError,
                onCatalogSearchQueryChange = sessionViewModel::onCatalogSearchQueryChange,
                onSuggestionSelected = sessionViewModel::onSelectSearchSuggestion,
                onClearSearchSuggestions = sessionViewModel::clearSearchSuggestions,
                onSearchSourceChange = sessionViewModel::onSearchSourceChange,
                onSearchLanguageChange = sessionViewModel::onSearchLanguageChange,
                onSearchFileTypeChange = sessionViewModel::onSearchFileTypeChange,
                onSearchYearChange = sessionViewModel::onSearchYearChange,
                onSearchSortChange = sessionViewModel::onSearchSortChange,
                onSearchAuthorChange = sessionViewModel::onSearchAuthorChange,
                onSearchPublisherChange = sessionViewModel::onSearchPublisherChange,
                onResetSearchFilters = sessionViewModel::onResetSearchFilters,
                onLoadNextCatalogPage = sessionViewModel::loadNextCatalogPage,
                onSelectDiscoveryCategory = sessionViewModel::onSelectDiscoveryCategory,
                onRefreshDiscoveryCatalog = sessionViewModel::onRefreshDiscoveryCatalog,
                onEnsureDiscoveryLoaded = sessionViewModel::ensureDiscoveryLoaded,
                onTrendingBookClick = sessionViewModel::onTrendingBookClick,
                onTryAcquireBookDownload = sessionViewModel::tryAcquireBookDownload,
                onReleaseBookDownload = sessionViewModel::releaseBookDownload,
                onTryAcquireOpenReader = sessionViewModel::tryAcquireOpenReader,
                onReleaseOpenReader = sessionViewModel::releaseOpenReader,
                onTryAcquireExport = sessionViewModel::tryAcquireExport,
                onReleaseExport = sessionViewModel::releaseExport,
                onBookDownloadedLocally = sessionViewModel::onBookDownloadedLocally,
                onLocalBookFilesDeleted = sessionViewModel::onLocalBookFilesDeleted,
                onOpenReaderForBook = sessionViewModel::openReaderForBook,
                onCloseReader = sessionViewModel::closeReader,
                onReaderStateUpdated = sessionViewModel::onReaderStateUpdated,
                onUpdateManualReadingProgress = sessionViewModel::updateManualReadingProgress,
                onShareHighlightToClub = sessionViewModel::shareHighlightToClub,
                onPostInfoMessage = sessionViewModel::postInfoMessage,
                onClearMessages = sessionViewModel::clearMessages,
                onConnectZLibrary = { email, password ->
                    sessionViewModel.connectZLibrary(email, password, preferencesManager)
                },
                onConnectZLibraryBrowser = sessionViewModel::requestZLibraryBrowserLogin,
                onZLibrarySessionCaptured = { userId, userKey ->
                    sessionViewModel.onZLibraryBrowserCookiesCaptured(userId, userKey, preferencesManager)
                },
                onDisconnectZLibrary = {
                    sessionViewModel.disconnectZLibrary(preferencesManager)
                },
                onRefreshZLibraryQuota = {
                    sessionViewModel.refreshZLibraryQuota(preferencesManager)
                },
                onRefreshMirrors = sessionViewModel::refreshSlumMirrors,
                onMirrorAutoModeChange = sessionViewModel::setMirrorAutoMode,
                onToggleMirrorEnabled = sessionViewModel::setMirrorEnabled,
                onMoveMirror = sessionViewModel::moveMirror,
                onReaderPreferenceEpubChange = { pref ->
                    sessionViewModel.setReaderPreference("EPUB", pref, preferencesManager)
                },
                onReaderPreferencePdfChange = { pref ->
                    sessionViewModel.setReaderPreference("PDF", pref, preferencesManager)
                },
                onReaderBlueLightFilterChange = { enabled ->
                    sessionViewModel.setReaderBlueLightFilter(enabled, preferencesManager)
                },
                onBackgroundVerificationChange = { enabled ->
                    sessionViewModel.setBackgroundVerification(enabled, preferencesManager)
                },
                onWebVerificationRequired = sessionViewModel::requestWebVerificationForDownload,
                onDismissWebVerification = sessionViewModel::dismissWebVerification,
                onConsumeSolvedWebVerification = sessionViewModel::consumeSolvedWebVerification,
                onEnrichBookDetail = sessionViewModel::enrichBookDetail,
                modifier = modifier
            )
        }
    }

    AppUpdateDialog(
        state = sessionState.appUpdateState,
        onStartDownload = { release ->
            sessionViewModel.startAppUpdateDownload(
                context = context,
                release = release,
                onInstallReady = launchApkInstaller
            )
        },
        onCancelDownload = sessionViewModel::cancelAppUpdateDownload,
        onDismissLater = sessionViewModel::dismissAppUpdateDialog,
        onSkipVersion = { tagName ->
            sessionViewModel.skipAppUpdateVersion(preferencesManager, tagName)
        },
        onRequestInstallPermission = {
            runCatching {
                installPermissionLauncher.launch(
                    GitHubAppUpdateManager.createInstallPermissionIntent(context)
                )
            }
        },
        onInstallApk = launchApkInstaller,
        onOpenInBrowser = { url ->
            GitHubAppUpdateManager.createOpenBrowserIntent(url)?.let { intent ->
                runCatching { context.startActivity(intent) }
            }
            sessionViewModel.dismissAppUpdateDialog()
        }
    )
}

@Composable
fun HipatiaAppShell(
    themeMode: ThemeMode,
    onThemeModeChange: (ThemeMode) -> Unit,
    sessionState: HipatiaSessionUiState = HipatiaSessionUiState(stage = SessionStage.AUTHENTICATED_READY),
    clubActions: ClubUiActions = ClubUiActions(),
    notifyNewPolls: Boolean = true,
    onNotifyNewPollsChange: (Boolean) -> Unit = {},
    notifyClubSessions: Boolean = true,
    onNotifyClubSessionsChange: (Boolean) -> Unit = {},
    notifyThoughtReplies: Boolean = true,
    onNotifyThoughtRepliesChange: (Boolean) -> Unit = {},
    onProgressDisplayModeChange: (ProgressDisplayMode) -> Unit = {},
    onPreferredExportFormatChange: (String) -> Unit = {},
    onOpenClubOnboarding: () -> Unit = {},
    onSignOut: () -> Unit = {},
    onChangePassword: (currentPassword: String, newPassword: String) -> Unit = { _, _ -> },
    onDeleteAccountWithPassword: (currentPassword: String) -> Unit = {},
    onDeleteAccountWithGoogleIdToken: (idToken: String) -> Unit = {},
    onAccountError: (String) -> Unit = {},
    onCatalogSearchQueryChange: (String) -> Unit = {},
    onSuggestionSelected: (String) -> Unit = {},
    onClearSearchSuggestions: () -> Unit = {},
    onSearchSourceChange: (SearchProviderId) -> Unit = {},
    onSearchLanguageChange: (String) -> Unit = {},
    onSearchFileTypeChange: (String) -> Unit = {},
    onSearchYearChange: (String) -> Unit = {},
    onSearchSortChange: (String) -> Unit = {},
    onSearchAuthorChange: (String) -> Unit = {},
    onSearchPublisherChange: (String) -> Unit = {},
    onResetSearchFilters: () -> Unit = {},
    onLoadNextCatalogPage: () -> Unit = {},
    onSelectDiscoveryCategory: (String) -> Unit = {},
    onRefreshDiscoveryCatalog: () -> Unit = {},
    onEnsureDiscoveryLoaded: () -> Unit = {},
    onTrendingBookClick: (String) -> Unit = {},
    onTryAcquireBookDownload: (String) -> Boolean = { true },
    onReleaseBookDownload: (String) -> Unit = {},
    onTryAcquireOpenReader: (String) -> Boolean = { true },
    onReleaseOpenReader: () -> Unit = {},
    onTryAcquireExport: () -> Boolean = { true },
    onReleaseExport: () -> Unit = {},
    onBookDownloadedLocally: (
        book: BookUiModel,
        epubPath: String,
        pdfPath: String,
        parsedChapters: List<BookChapterContent>,
        availableFormats: List<String>,
        realPageCount: Int
    ) -> Unit = { _, _, _, _, _, _ -> },
    onLocalBookFilesDeleted: (BookUiModel) -> Unit = {},
    onOpenReaderForBook: (BookUiModel) -> Unit = {},
    onCloseReader: () -> Unit = {},
    onReaderStateUpdated: (ReaderBookState) -> Unit = {},
    onUpdateManualReadingProgress: (BookUiModel, Int, Int) -> Unit = { _, _, _ -> },
    onShareHighlightToClub: (String, KindleHighlightQuote) -> Unit = { _, _ -> },
    onPostInfoMessage: (String) -> Unit = {},
    onClearMessages: () -> Unit = {},
    onConnectZLibrary: (email: String, password: String) -> Unit = { _, _ -> },
    onConnectZLibraryBrowser: () -> Unit = {},
    onZLibrarySessionCaptured: (userId: String, userKey: String) -> Unit = { _, _ -> },
    onDisconnectZLibrary: () -> Unit = {},
    onRefreshZLibraryQuota: () -> Unit = {},
    onRefreshMirrors: () -> Unit = {},
    onMirrorAutoModeChange: (Boolean) -> Unit = {},
    onToggleMirrorEnabled: (MirrorService, String, Boolean) -> Unit = { _, _, _ -> },
    onMoveMirror: (MirrorService, String, Int) -> Unit = { _, _, _ -> },
    onReaderPreferenceEpubChange: (String) -> Unit = {},
    onReaderPreferencePdfChange: (String) -> Unit = {},
    onReaderBlueLightFilterChange: (Boolean) -> Unit = {},
    onBackgroundVerificationChange: (Boolean) -> Unit = {},
    onWebVerificationRequired: (
        exception: WebVerificationRequiredException,
        book: BookUiModel,
        openReaderAfter: Boolean,
        openExternallyAfter: Boolean,
        forceInternalReader: Boolean
    ) -> Unit = { _, _, _, _, _ -> },
    onDismissWebVerification: () -> Unit = {},
    onConsumeSolvedWebVerification: () -> PendingWebVerification? = { null },
    onEnrichBookDetail: suspend (BookUiModel) -> BookUiModel = { it },
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val coroutineScope = rememberCoroutineScope()
    val storageManager = remember(context) { LocalBookStorageManager(context) }
    val preferencesManager = remember(context) { HipatiaPreferencesManager(context) }
    val snackbarHostState = remember { SnackbarHostState() }

    val navController = rememberNavController()
    val navBackStackEntry by navController.currentBackStackEntryAsState()
    val currentRoute = navBackStackEntry?.destination?.route ?: HipatiaRoutes.HOME

    var isProfileDialogOpen by remember { mutableStateOf(false) }
    var isClubSwitcherOpen by remember { mutableStateOf(false) }
    var isMistbookSyncOpen by remember { mutableStateOf(false) }
    var pollPickerMode by remember { mutableStateOf("PROPOSE") }
    var pollDraftBooks by remember { mutableStateOf<List<BookUiModel>>(emptyList()) }
    var createPollTriggerNonce by remember { mutableStateOf(0) }
    var selectedBookForDetail by remember { mutableStateOf<BookUiModel?>(null) }
    var bookForListPicker by remember { mutableStateOf<BookUiModel?>(null) }
    var isEnrichingSelectedBook by remember { mutableStateOf(false) }
    var pendingDeleteLocalBook by remember { mutableStateOf<BookUiModel?>(null) }
    var manualProgressTargetBook by remember { mutableStateOf<BookUiModel?>(null) }

    val onToggleFutureReads: (BookUiModel) -> Unit = { book ->
        clubActions.onToggleBookInList(BookListRules.DEFAULT_FUTURE_READS_ID, book)
    }

    val resolveKnownOrMinimalBook: (
        bookId: String,
        ratingKey: String,
        title: String,
        author: String,
        coverUrl: String?
    ) -> BookUiModel = { bookId, ratingKey, title, author, coverUrl ->
        val knownBooks = listOfNotNull(sessionState.bookOfTheMonth) +
            sessionState.downloadedBooks +
            sessionState.readBooks +
            sessionState.catalogBooks
        val matchedBook = knownBooks.firstOrNull { candidate ->
            (bookId.isNotBlank() && candidate.id == bookId) ||
                BookRatingKey.from(candidate.md5Hash, candidate.title, candidate.author) == ratingKey ||
                (candidate.title.equals(title, ignoreCase = true) &&
                    candidate.author.equals(author, ignoreCase = true))
        }
        matchedBook ?: BookUiModel(
            id = bookId.ifBlank { ratingKey },
            title = title,
            author = author,
            genre = "General",
            synopsis = "",
            pages = 0,
            coverUrl = coverUrl
        )
    }

    val openBookFromListItem: (BookListItemUiModel) -> Unit = { item ->
        selectedBookForDetail = resolveKnownOrMinimalBook(
            item.bookId,
            item.ratingKey,
            item.title,
            item.author,
            item.coverUrl
        )
    }

    val openBookFromShowcase: (ShowcaseBookUiModel) -> Unit = { showcase ->
        selectedBookForDetail = resolveKnownOrMinimalBook(
            showcase.bookId,
            showcase.ratingKey,
            showcase.title,
            showcase.author,
            showcase.coverUrl
        )
    }

    LaunchedEffect(selectedBookForDetail?.id) {
        val target = selectedBookForDetail ?: run {
            isEnrichingSelectedBook = false
            return@LaunchedEffect
        }
        val needsEnrichment = com.uncamporojo.hipatia.domain.library.LibrarySanitizer.isPlaceholderSynopsis(
            target.synopsis,
            target.title
        ) || target.pages <= 0 || target.coverUrl.isNullOrBlank()
        if (!needsEnrichment) {
            isEnrichingSelectedBook = false
            return@LaunchedEffect
        }
        isEnrichingSelectedBook = true
        try {
            val enriched = onEnrichBookDetail(target)
            if (selectedBookForDetail?.id == target.id) {
                selectedBookForDetail = enriched
            }
        } finally {
            if (selectedBookForDetail?.id == target.id || selectedBookForDetail == null) {
                isEnrichingSelectedBook = false
            }
        }
    }
    var pendingExportBookAndFormat by remember { mutableStateOf<Pair<BookUiModel, String>?>(null) }

    val isAppDarkTheme = when (themeMode) {
        ThemeMode.SYSTEM -> isSystemInDarkTheme()
        ThemeMode.LIGHT_PAPYRUS -> false
        ThemeMode.DARK_LIBRARY -> true
    }

    val exportDocumentLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("*/*")
    ) { targetUri ->
        val pending = pendingExportBookAndFormat
        pendingExportBookAndFormat = null
        if (targetUri != null && pending != null) {
            val (book, format) = pending
            coroutineScope.launch {
                try {
                    storageManager.exportBookToUri(book, format, targetUri)
                        .onSuccess { msg -> onPostInfoMessage(msg) }
                        .onFailure { err ->
                            onPostInfoMessage(err.message ?: "No se pudo exportar el archivo.")
                        }
                } finally {
                    onReleaseExport()
                }
            }
        } else {
            onReleaseExport()
        }
    }

    val openDownloadedBookWithPreference: (
        book: BookUiModel,
        preferredFormat: String?,
        forceExternal: Boolean,
        forceInternal: Boolean
    ) -> Unit = { book, preferredFormat, forceExternal, forceInternal ->
        val target = resolveLocalBookFileAndMime(
            book = book,
            preferredFormat = preferredFormat ?: sessionState.preferredExportFormat
        )
        if (target == null || forceInternal) {
            onOpenReaderForBook(book)
        } else {
            val (localFile, mimeType) = target
            val savedPref = if (mimeType == ExternalReaderHelper.MIME_PDF) {
                sessionState.readerPreferencePdf
            } else {
                sessionState.readerPreferenceEpub
            }
            val shouldOpenExternally = forceExternal || savedPref != ExternalReaderHelper.READER_INTERNAL
            if (shouldOpenExternally) {
                val targetPackage = if (savedPref == ExternalReaderHelper.READER_INTERNAL) {
                    ExternalReaderHelper.READER_ASK
                } else {
                    savedPref
                }
                val result = ExternalReaderHelper.openBookExternally(
                    context = context,
                    file = localFile,
                    mimeType = mimeType,
                    targetPackage = targetPackage
                )
                result.onFailure { err ->
                    onPostInfoMessage(
                        err.message ?: "No se encontró ninguna aplicación compatible instalada."
                    )
                }
                onReleaseOpenReader()
            } else {
                onOpenReaderForBook(book)
            }
        }
    }

    val triggerDownloadBook: (BookUiModel, Boolean, Boolean, Boolean) -> Unit =
        { book, openReaderAfter, openExternallyAfter, forceInternalReader ->
            val shouldOpenAfter = openReaderAfter || openExternallyAfter
            val acquired = if (shouldOpenAfter) {
                onTryAcquireOpenReader(book.id)
            } else {
                onTryAcquireBookDownload(book.id)
            }

            if (acquired) {
                coroutineScope.launch {
                    try {
                        if (!storageManager.isBookDownloaded(book.id)) {
                            onPostInfoMessage("Descargando fichero original de «${book.title}»…")
                        }
                        storageManager.ensureBookDownloaded(book = book)
                            .onSuccess { artifacts ->
                                onBookDownloadedLocally(
                                    book,
                                    artifacts.epubFile.absolutePath,
                                    artifacts.pdfFile.absolutePath,
                                    artifacts.parsedChapters,
                                    artifacts.availableFormats,
                                    artifacts.realPageCount
                                )
                                if (artifacts.usedZLibrary) {
                                    onRefreshZLibraryQuota()
                                }
                                val resolvedPages = if (artifacts.realPageCount > 0) artifacts.realPageCount else book.pages
                                val enrichedBook = book.copy(
                                    isDownloaded = true,
                                    localEpubPath = artifacts.epubFile.absolutePath,
                                    localPdfPath = artifacts.pdfFile.absolutePath,
                                    pages = resolvedPages,
                                    availableFormats = artifacts.availableFormats.ifEmpty { book.availableFormats },
                                    chapters = artifacts.parsedChapters.ifEmpty { book.chapters }
                                )
                                if (selectedBookForDetail?.id == book.id) {
                                    selectedBookForDetail = enrichedBook
                                }
                                if (shouldOpenAfter) {
                                    selectedBookForDetail = null
                                    openDownloadedBookWithPreference(
                                        enrichedBook,
                                        sessionState.preferredExportFormat,
                                        openExternallyAfter,
                                        forceInternalReader
                                    )
                                }
                            }
                            .onFailure { error ->
                                if (error is WebVerificationRequiredException) {
                                    onWebVerificationRequired(
                                        error,
                                        book,
                                        openReaderAfter,
                                        openExternallyAfter,
                                        forceInternalReader
                                    )
                                } else {
                                    onPostInfoMessage(
                                        error.message ?: "No se pudo descargar el fichero real de «${book.title}»."
                                    )
                                }
                            }
                    } finally {
                        onReleaseBookDownload(book.id)
                        if (shouldOpenAfter) {
                            onReleaseOpenReader()
                        }
                    }
                }
            }
        }

    val triggerExportBook: (BookUiModel, String) -> Unit = { book, format ->
        if (onTryAcquireExport()) {
            val cleanFormat = format.trim().uppercase()
            val ext = if (cleanFormat == "PDF") "pdf" else "epub"
            val safeTitle = LibrarySanitizer.sanitizeFileName(book.title, "hipatia_libro")
            pendingExportBookAndFormat = book to cleanFormat
            exportDocumentLauncher.launch("$safeTitle.$ext")
        }
    }

    val requestDeleteLocalBook: (BookUiModel) -> Unit = { book ->
        pendingDeleteLocalBook = book
    }

    var currentToastType by remember { mutableStateOf(HipatiaToastType.INFO) }

    LaunchedEffect(sessionState.infoMessage, sessionState.errorMessage) {
        val err = sessionState.errorMessage?.takeIf { it.isNotBlank() }
        val msg = sessionState.infoMessage?.takeIf { it.isNotBlank() }
        if (err != null) {
            currentToastType = classifyToastMessage(err, isError = true)
            snackbarHostState.showSnackbar(err)
        }
        if (msg != null) {
            currentToastType = classifyToastMessage(msg, isError = false)
            snackbarHostState.showSnackbar(msg)
        }
        if (err != null || msg != null) {
            onClearMessages()
        }
    }

    val user = sessionState.userProfile
    val hasActiveClub = user.hasActiveClub

    var hasRequestedNotificationPermission by remember { mutableStateOf(false) }
    val startupNotificationPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            HipatiaNotificationManager.scheduleEventReminders(
                context = context,
                clubName = user.clubName,
                events = if (hasActiveClub) sessionState.events else emptyList(),
                notifyClubSessions = sessionState.notifyClubSessions
            )
        }
    }

    LaunchedEffect(Unit) {
        HipatiaNotificationManager.ensureChannels(context)
    }

    LaunchedEffect(
        sessionState.notifyNewPolls,
        sessionState.notifyClubSessions,
        sessionState.notifyThoughtReplies
    ) {
        val anyNotificationEnabled = sessionState.notifyNewPolls ||
            sessionState.notifyClubSessions ||
            sessionState.notifyThoughtReplies
        if (anyNotificationEnabled &&
            !hasRequestedNotificationPermission &&
            android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU &&
            !HipatiaNotificationManager.hasNotificationPermission(context)
        ) {
            hasRequestedNotificationPermission = true
            runCatching {
                startupNotificationPermissionLauncher.launch(android.Manifest.permission.POST_NOTIFICATIONS)
            }
        }
    }

    LaunchedEffect(
        hasActiveClub,
        user.clubName,
        sessionState.events,
        sessionState.notifyClubSessions
    ) {
        HipatiaNotificationManager.scheduleEventReminders(
            context = context,
            clubName = user.clubName,
            events = if (hasActiveClub) sessionState.events else emptyList(),
            notifyClubSessions = sessionState.notifyClubSessions
        )
    }

    val syncedClubId = if (hasActiveClub) {
        sessionState.activeClubDocument?.id?.takeIf { it.isNotBlank() && it == user.activeClubId }
    } else {
        null
    }
    var prevObservedClubId by remember { mutableStateOf<String?>(null) }
    var prevObservedUid by remember { mutableStateOf<String?>(null) }
    var prevPollId by remember { mutableStateOf<String?>(null) }
    var prevOwnThoughtCommentCounts by remember { mutableStateOf<Map<String, Int>>(emptyMap()) }

    LaunchedEffect(
        syncedClubId,
        user.uid,
        sessionState.activePoll,
        sessionState.thoughts,
        sessionState.notifyNewPolls,
        sessionState.notifyThoughtReplies
    ) {
        if (syncedClubId == null) {
            prevObservedClubId = null
            prevObservedUid = null
            prevPollId = null
            prevOwnThoughtCommentCounts = emptyMap()
            return@LaunchedEffect
        }

        val currentOwnThoughtCounts = sessionState.thoughts
            .filter { user.uid.isNotBlank() && it.authorUid == user.uid }
            .associate { it.id to it.commentsCount }

        if (prevObservedClubId != syncedClubId || prevObservedUid != user.uid) {
            prevObservedClubId = syncedClubId
            prevObservedUid = user.uid
            prevPollId = sessionState.activePoll?.id
            prevOwnThoughtCommentCounts = currentOwnThoughtCounts
            return@LaunchedEffect
        }

        val currentPoll = sessionState.activePoll
        if (currentPoll != null && currentPoll.isOpen && currentPoll.id != prevPollId) {
            if (sessionState.notifyNewPolls) {
                val clubLabel = user.clubName?.takeIf { it.isNotBlank() } ?: "tu club de lectura"
                HipatiaNotificationManager.notifyIfPermitted(
                    context = context,
                    channelId = HipatiaNotificationManager.CHANNEL_CLUB_ACTIVITY,
                    notificationId = currentPoll.id.hashCode(),
                    title = "Nueva encuesta en $clubLabel",
                    body = currentPoll.title.ifBlank { "Ya puedes votar en la nueva encuesta del club." }
                )
            }
        }
        if (currentPoll != null) {
            prevPollId = currentPoll.id
        }

        if (sessionState.notifyThoughtReplies) {
            sessionState.thoughts
                .filter { user.uid.isNotBlank() && it.authorUid == user.uid }
                .forEach { thought ->
                    val previousCount = prevOwnThoughtCommentCounts[thought.id]
                    if (previousCount != null && thought.commentsCount > previousCount) {
                        val bookPart = thought.bookTitle.takeIf { it.isNotBlank() }
                            ?.let { " sobre «$it»" }
                            .orEmpty()
                        HipatiaNotificationManager.notifyIfPermitted(
                            context = context,
                            channelId = HipatiaNotificationManager.CHANNEL_CLUB_ACTIVITY,
                            notificationId = thought.id.hashCode(),
                            title = "Nueva respuesta en tu pensamiento",
                            body = "Tienes una nueva respuesta en tu pensamiento$bookPart."
                        )
                    }
                }
        }
        prevOwnThoughtCommentCounts = currentOwnThoughtCounts
    }

    // Si hay un libro abierto en el lector digital integrado, mostrarlo a pantalla completa
    val activeReaderBook = sessionState.activeReaderBook
    if (activeReaderBook != null) {
        val initialReaderState = remember(activeReaderBook.id) {
            sessionState.readerStatesByBookId[activeReaderBook.id]
                ?: storageManager.loadReaderStateOrNull(activeReaderBook.id)
                ?: preferencesManager.loadPreferences().let { prefs ->
                    ReaderBookState(
                        bookId = activeReaderBook.id,
                        readerPaperTheme = prefs.readerPaperTheme,
                        fontFamilyKey = prefs.readerFontFamily,
                        fontScale = prefs.readerFontScale,
                        lineHeight = prefs.readerLineHeight,
                        pageMargins = prefs.readerPageMargins,
                        publisherStyles = prefs.readerPublisherStyles,
                        scrollMode = prefs.readerScrollMode,
                        textAlign = prefs.readerTextAlign,
                        bookTitle = activeReaderBook.title,
                        bookAuthor = activeReaderBook.author,
                        bookGenre = activeReaderBook.genre,
                        bookSynopsis = activeReaderBook.synopsis,
                        bookCoverUrl = activeReaderBook.coverUrl,
                        bookSourceLabel = activeReaderBook.sourceLabel,
                        bookMirrorUrls = activeReaderBook.mirrorUrls
                    )
                }
        }
        KindleReaderScreen(
            book = activeReaderBook,
            initialReaderState = initialReaderState,
            hasActiveClub = hasActiveClub,
            isAppDarkTheme = isAppDarkTheme,
            progressDisplayMode = sessionState.progressDisplayMode,
            blueLightFilterEnabled = sessionState.readerBlueLightFilter,
            onBlueLightFilterChange = onReaderBlueLightFilterChange,
            onStateChanged = { updatedState ->
                storageManager.saveReaderState(updatedState)
                onReaderStateUpdated(updatedState)
            },
            onShareHighlightToClub = { quote ->
                onShareHighlightToClub(activeReaderBook.title, quote)
            },
            onCloseReader = onCloseReader,
            modifier = modifier
        )
        return
    }

    val isSecondaryScreen = currentRoute == HipatiaRoutes.PROFILE ||
        currentRoute == HipatiaRoutes.ACHIEVEMENTS ||
        currentRoute == HipatiaRoutes.POLL_CATALOG_PICKER ||
        currentRoute == HipatiaRoutes.SETTINGS ||
        currentRoute == HipatiaRoutes.CLUB_MANAGEMENT
    val topBarTitle = when (currentRoute) {
        HipatiaRoutes.HOME -> "Inicio"
        HipatiaRoutes.CLUB -> "Club"
        HipatiaRoutes.CALENDAR -> "Calendario"
        HipatiaRoutes.LIBRARY -> "Biblioteca"
        HipatiaRoutes.POLL_CATALOG_PICKER -> "Elegir libro para encuesta"
        HipatiaRoutes.PROFILE -> "Perfil de Lector"
        HipatiaRoutes.ACHIEVEMENTS -> "Logros e insignias"
        HipatiaRoutes.SETTINGS -> "Ajustes"
        HipatiaRoutes.CLUB_MANAGEMENT -> if (
            user.clubRole == ClubRole.ADMIN || user.clubRole == ClubRole.SUPERVISOR
        ) {
            "Gestionar club"
        } else {
            "Detalles del club"
        }
        else -> "Hipatia"
    }

    val clubSubtitle = if (hasActiveClub) {
        val roleSuffix = user.clubRole?.let { " · ${it.label}" } ?: ""
        "${user.clubName}$roleSuffix"
    } else {
        "Sin club · Toca aquí para unirte"
    }

    val navigateToTopLevel: (HipatiaTopLevelDestination) -> Unit = { destination ->
        navController.navigate(destination.route) {
            popUpTo(navController.graph.findStartDestination().id) {
                saveState = true
            }
            launchSingleTop = true
            restoreState = true
        }
    }

    Scaffold(
        modifier = modifier.fillMaxSize(),
        containerColor = MaterialTheme.colorScheme.background,
        snackbarHost = {
            HipatiaToastHost(
                hostState = snackbarHostState,
                toastType = currentToastType
            )
        },
        topBar = {
            HipatiaTopBar(
                title = topBarTitle,
                clubSubtitle = clubSubtitle,
                userInitials = user.initials,
                userPhotoUrl = user.photoUrl,
                showBackButton = isSecondaryScreen,
                onAvatarClick = { isProfileDialogOpen = true },
                onBackClick = { navController.popBackStack() },
                showClubSwitcher = !isSecondaryScreen,
                onClubSwitcherClick = { isClubSwitcherOpen = true }
            )
        },
        bottomBar = {
            if (!isSecondaryScreen) {
                HipatiaBottomBar(
                    currentRoute = currentRoute,
                    onDestinationSelected = navigateToTopLevel
                )
            }
        }
    ) { innerPadding ->
        NavHost(
            navController = navController,
            startDestination = HipatiaRoutes.HOME,
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
            enterTransition = { fadeIn(animationSpec = tween(100)) },
            exitTransition = { fadeOut(animationSpec = tween(100)) },
            popEnterTransition = { fadeIn(animationSpec = tween(100)) },
            popExitTransition = { fadeOut(animationSpec = tween(100)) }
        ) {
            composable(HipatiaRoutes.HOME) {
                val knownBooksForProposal = remember(
                    sessionState.catalogBooks,
                    sessionState.downloadedBooks,
                    sessionState.readBooks
                ) {
                    (sessionState.catalogBooks + sessionState.downloadedBooks + sessionState.readBooks)
                        .distinctBy { it.id }
                }
                HomeScreen(
                    hasActiveClub = hasActiveClub,
                    clubMemberships = sessionState.clubMemberships,
                    activeClubName = user.clubName,
                    currentUserRole = user.clubRole,
                    currentUid = user.uid,
                    bookOfTheMonth = sessionState.bookOfTheMonth,
                    poll = sessionState.activePoll,
                    events = sessionState.events,
                    pollProposalSearchQuery = sessionState.pollProposalSearchQuery,
                    pollProposalSearchResults = sessionState.pollProposalSearchResults,
                    isSearchingPollProposal = sessionState.isSearchingPollProposal,
                    knownBooksForProposal = knownBooksForProposal,
                    clubActions = clubActions,
                    activeClubId = user.activeClubId,
                    progressDisplayMode = sessionState.progressDisplayMode,
                    isOpeningReader = sessionState.bookOfTheMonth != null &&
                        sessionState.openingReaderBookId == sessionState.bookOfTheMonth.id,
                    isVotingPoll = sessionState.isVotingPoll,
                    isSavingClubAction = sessionState.isSavingClubAction,
                    onOpenClubManagementClick = {
                        navController.navigate(HipatiaRoutes.CLUB_MANAGEMENT) {
                            launchSingleTop = true
                        }
                    },
                    onOpenCatalogForProposal = {
                        pollPickerMode = "PROPOSE"
                        navController.navigate(HipatiaRoutes.POLL_CATALOG_PICKER) {
                            launchSingleTop = true
                        }
                    },
                    onOpenCatalogForCreatePoll = {
                        pollPickerMode = "CREATE_DRAFT"
                        navController.navigate(HipatiaRoutes.POLL_CATALOG_PICKER) {
                            launchSingleTop = true
                        }
                    },
                    createPollTriggerNonce = createPollTriggerNonce,
                    pollDraftBooks = pollDraftBooks,
                    onRemovePollDraftBook = { bookId ->
                        pollDraftBooks = pollDraftBooks.filterNot { it.id == bookId }
                    },
                    onClearPollDraftBooks = { pollDraftBooks = emptyList() },
                    onExploreCatalogClick = {
                        navigateToTopLevel(HipatiaTopLevelDestination.LIBRARY)
                    },
                    onOpenCalendarClick = {
                        navigateToTopLevel(HipatiaTopLevelDestination.CALENDAR)
                    },
                    onBookClick = { book -> selectedBookForDetail = book },
                    onOpenReaderClick = { book -> triggerDownloadBook(book, true, false, false) },
                    onUpdateManualProgressClick = { book -> manualProgressTargetBook = book },
                    onJoinOrCreateClubClick = onOpenClubOnboarding
                )
            }
            composable(HipatiaRoutes.CLUB) {
                ClubScreen(
                    hasActiveClub = hasActiveClub,
                    thoughts = sessionState.thoughts,
                    currentUid = user.uid,
                    currentUserRole = user.clubRole,
                    isPublishingThought = sessionState.isPublishingThought,
                    isSavingClubAction = sessionState.isSavingClubAction,
                    activeThoughtIdForComments = sessionState.activeThoughtIdForComments,
                    activeThoughtComments = sessionState.activeThoughtComments,
                    onNewThoughtSubmit = clubActions.onPublishThought,
                    clubActions = clubActions,
                    onJoinOrCreateClubClick = onOpenClubOnboarding
                )
            }
            composable(HipatiaRoutes.CALENDAR) {
                CalendarScreen(
                    hasActiveClub = hasActiveClub,
                    events = sessionState.events,
                    currentUserRole = user.clubRole,
                    isSavingClubAction = sessionState.isSavingClubAction,
                    clubActions = clubActions,
                    onJoinOrCreateClubClick = onOpenClubOnboarding
                )
            }
            composable(HipatiaRoutes.LIBRARY) {
                LibraryScreen(
                    hasActiveClub = hasActiveClub,
                    readBooks = sessionState.readBooks,
                    downloadedBooks = sessionState.downloadedBooks,
                    catalogBooks = sessionState.catalogBooks,
                    onBookClick = { book -> selectedBookForDetail = book },
                    onOpenReaderClick = { book -> triggerDownloadBook(book, true, false, false) },
                    onOpenExternalReaderClick = { book -> triggerDownloadBook(book, false, true, false) },
                    onDownloadBookClick = { book -> triggerDownloadBook(book, false, false, false) },
                    onDeleteLocalBookClick = requestDeleteLocalBook,
                    onExportBookClick = { book, format ->
                        val resolvedFormat = if (sessionState.preferredExportFormat in book.availableFormats) {
                            sessionState.preferredExportFormat
                        } else {
                            format
                        }
                        triggerExportBook(book, resolvedFormat)
                    },
                    userBookLists = sessionState.userBookLists,
                    clubMemberships = sessionState.clubMemberships,
                    activeClubId = user.activeClubId,
                    onCreateBookList = clubActions.onCreateBookList,
                    onUpdateBookList = clubActions.onUpdateBookList,
                    onDeleteBookList = clubActions.onDeleteBookList,
                    onToggleFutureReads = onToggleFutureReads,
                    onOpenBookListPicker = { bookForListPicker = it },
                    onListBookClick = openBookFromListItem,
                    onRemoveBookFromList = { listId, item ->
                        clubActions.onToggleBookInList(
                            listId,
                            BookUiModel(
                                id = item.bookId.ifBlank { item.ratingKey },
                                title = item.title,
                                author = item.author,
                                genre = "General",
                                synopsis = "",
                                pages = 0,
                                coverUrl = item.coverUrl
                            )
                        )
                    },
                    progressDisplayMode = sessionState.progressDisplayMode,
                    discoveryCategories = sessionState.discoveryCategories,
                    selectedDiscoveryCategory = sessionState.selectedDiscoveryCategory,
                    onSelectDiscoveryCategory = onSelectDiscoveryCategory,
                    onRefreshDiscoveryCatalog = onRefreshDiscoveryCatalog,
                    onEnsureDiscoveryLoaded = onEnsureDiscoveryLoaded,
                    trendingItems = sessionState.trendingItems,
                    isTrendingLoading = sessionState.isTrendingLoading,
                    onTrendingBookClick = onTrendingBookClick,
                    catalogSearchQuery = sessionState.catalogSearchQuery,
                    onCatalogSearchQueryChange = onCatalogSearchQueryChange,
                    searchSuggestions = sessionState.catalogSuggestions,
                    isLoadingSuggestions = sessionState.isLoadingSuggestions,
                    onSuggestionSelected = onSuggestionSelected,
                    onClearSearchSuggestions = onClearSearchSuggestions,
                    selectedSource = sessionState.searchSource,
                    onSourceChange = onSearchSourceChange,
                    selectedLanguage = sessionState.searchLanguage,
                    onLanguageChange = onSearchLanguageChange,
                    selectedFileType = sessionState.searchFileType,
                    onFileTypeChange = onSearchFileTypeChange,
                    selectedYear = sessionState.searchYear,
                    onYearChange = onSearchYearChange,
                    selectedSort = sessionState.searchSort,
                    onSortChange = onSearchSortChange,
                    authorFilter = sessionState.searchAuthor,
                    onAuthorFilterChange = onSearchAuthorChange,
                    publisherFilter = sessionState.searchPublisher,
                    onPublisherFilterChange = onSearchPublisherChange,
                    onResetSearchFilters = onResetSearchFilters,
                    catalogPage = sessionState.catalogPage,
                    hasMoreRemotePages = sessionState.hasMoreCatalogPages,
                    isLoadingNextPage = sessionState.isLoadingNextCatalogPage,
                    onLoadNextCatalogPage = onLoadNextCatalogPage,
                    isCatalogSearching = sessionState.isCatalogSearching,
                    catalogStatusLabel = sessionState.catalogSearchStatusLabel,
                    downloadingBookIds = sessionState.downloadingBookIds,
                    openingReaderBookId = sessionState.openingReaderBookId,
                    isExportingBook = sessionState.isExportingBook,
                    onJoinOrCreateClubClick = onOpenClubOnboarding
                )
            }
            composable(HipatiaRoutes.POLL_CATALOG_PICKER) {
                val isDraftMode = pollPickerMode == "CREATE_DRAFT"
                val selectedKeys = remember(pollDraftBooks, sessionState.activePoll, isDraftMode) {
                    if (isDraftMode) {
                        pollDraftBooks.map { it.id }.toSet()
                    } else {
                        sessionState.activePoll?.options?.map { it.ratingKey }?.toSet() ?: emptySet()
                    }
                }
                LibraryScreen(
                    hasActiveClub = hasActiveClub,
                    readBooks = emptyList(),
                    downloadedBooks = emptyList(),
                    catalogBooks = sessionState.catalogBooks,
                    onBookClick = {},
                    catalogSearchQuery = sessionState.catalogSearchQuery,
                    onCatalogSearchQueryChange = onCatalogSearchQueryChange,
                    searchSuggestions = sessionState.catalogSuggestions,
                    isLoadingSuggestions = sessionState.isLoadingSuggestions,
                    onSuggestionSelected = onSuggestionSelected,
                    onClearSearchSuggestions = onClearSearchSuggestions,
                    selectedSource = sessionState.searchSource,
                    onSourceChange = onSearchSourceChange,
                    selectedLanguage = sessionState.searchLanguage,
                    onLanguageChange = onSearchLanguageChange,
                    selectedFileType = sessionState.searchFileType,
                    onFileTypeChange = onSearchFileTypeChange,
                    selectedYear = sessionState.searchYear,
                    onYearChange = onSearchYearChange,
                    selectedSort = sessionState.searchSort,
                    onSortChange = onSearchSortChange,
                    authorFilter = sessionState.searchAuthor,
                    onAuthorFilterChange = onSearchAuthorChange,
                    publisherFilter = sessionState.searchPublisher,
                    onPublisherFilterChange = onSearchPublisherChange,
                    onResetSearchFilters = onResetSearchFilters,
                    catalogPage = sessionState.catalogPage,
                    hasMoreRemotePages = sessionState.hasMoreCatalogPages,
                    isLoadingNextPage = sessionState.isLoadingNextCatalogPage,
                    onLoadNextCatalogPage = onLoadNextCatalogPage,
                    isCatalogSearching = sessionState.isCatalogSearching,
                    catalogStatusLabel = sessionState.catalogSearchStatusLabel,
                    discoveryCategories = sessionState.discoveryCategories,
                    selectedDiscoveryCategory = sessionState.selectedDiscoveryCategory,
                    onSelectDiscoveryCategory = onSelectDiscoveryCategory,
                    onRefreshDiscoveryCatalog = onRefreshDiscoveryCatalog,
                    onEnsureDiscoveryLoaded = onEnsureDiscoveryLoaded,
                    trendingItems = sessionState.trendingItems,
                    isTrendingLoading = sessionState.isTrendingLoading,
                    isPollPickerMode = true,
                    pollPickerActionLabel = if (isDraftMode) "Añadir" else "Proponer",
                    pollPickerSelectedKeys = selectedKeys,
                    onSelectBookForPoll = { book ->
                        if (isDraftMode) {
                            val exists = pollDraftBooks.any { it.id == book.id }
                            pollDraftBooks = if (exists) {
                                pollDraftBooks.filterNot { it.id == book.id }
                            } else if (pollDraftBooks.size < 20) {
                                pollDraftBooks + book
                            } else {
                                pollDraftBooks
                            }
                        } else {
                            clubActions.onProposeBookToPoll(book)
                            navController.popBackStack()
                        }
                    },
                    onFinishPollPicker = {
                        createPollTriggerNonce++
                        navController.popBackStack()
                    }
                )
            }
            composable(HipatiaRoutes.PROFILE) {
                val availableShowcaseCandidates = remember(
                    sessionState.readBooks,
                    sessionState.downloadedBooks,
                    sessionState.catalogBooks,
                    sessionState.userBookRatings,
                    sessionState.userBookLists
                ) {
                    val fromBooks = (
                        sessionState.readBooks +
                            sessionState.downloadedBooks +
                            sessionState.catalogBooks
                        ).map { book ->
                        ShowcaseBookUiModel(
                            ratingKey = BookRatingKey.from(book.md5Hash, book.title, book.author),
                            bookId = book.id,
                            title = book.title,
                            author = book.author,
                            coverUrl = book.coverUrl
                        )
                    }
                    val fromRatings = sessionState.userBookRatings.map { rating ->
                        ShowcaseBookUiModel(
                            ratingKey = rating.ratingKey,
                            bookId = rating.bookId,
                            title = rating.title,
                            author = rating.author,
                            coverUrl = rating.coverUrl
                        )
                    }
                    val fromLists = sessionState.userBookLists.flatMap { it.items }.map { item ->
                        ShowcaseBookUiModel(
                            ratingKey = item.ratingKey,
                            bookId = item.bookId,
                            title = item.title,
                            author = item.author,
                            coverUrl = item.coverUrl
                        )
                    }
                    (fromBooks + fromRatings + fromLists)
                        .filter { it.title.isNotBlank() }
                        .distinctBy { it.ratingKey }
                }
                ProfileScreen(
                    user = user,
                    clubMemberships = sessionState.clubMemberships,
                    clubMembers = sessionState.clubMembers,
                    userBookRatings = sessionState.userBookRatings,
                    userBookLists = sessionState.userBookLists,
                    activeClubId = user.activeClubId,
                    clubActions = clubActions,
                    onJoinOrCreateClubClick = onOpenClubOnboarding,
                    onOpenClubManagementClick = {
                        navController.navigate(HipatiaRoutes.CLUB_MANAGEMENT) {
                            launchSingleTop = true
                        }
                    },
                    onListBookClick = openBookFromListItem,
                    profileBadges = sessionState.profileBadges,
                    onOpenAchievementsClick = {
                        navController.navigate(HipatiaRoutes.ACHIEVEMENTS) {
                            launchSingleTop = true
                        }
                    },
                    isUploadingAvatar = sessionState.isUploadingAvatar,
                    availableShowcaseCandidates = availableShowcaseCandidates,
                    onShowcaseBookClick = openBookFromShowcase,
                    onRatedBookClick = { rating ->
                        val knownBooks = listOfNotNull(sessionState.bookOfTheMonth) +
                            sessionState.downloadedBooks +
                            sessionState.readBooks +
                            sessionState.catalogBooks
                        val matchedBook = knownBooks.firstOrNull { candidate ->
                            (rating.bookId.isNotBlank() && candidate.id == rating.bookId) ||
                                BookRatingKey.from(candidate.md5Hash, candidate.title, candidate.author) == rating.ratingKey ||
                                (candidate.title.equals(rating.title, ignoreCase = true) &&
                                    candidate.author.equals(rating.author, ignoreCase = true))
                        }
                        selectedBookForDetail = matchedBook ?: BookUiModel(
                            id = rating.bookId.ifBlank { rating.ratingKey },
                            title = rating.title,
                            author = rating.author,
                            genre = "General",
                            synopsis = "",
                            pages = 0,
                            coverUrl = rating.coverUrl,
                            userRating = rating.rating
                        )
                    }
                )
            }
            composable(HipatiaRoutes.CLUB_MANAGEMENT) {
                ClubManagementScreen(
                    state = sessionState,
                    actions = clubActions,
                    onNavigateToLibrary = {
                        navigateToTopLevel(HipatiaTopLevelDestination.LIBRARY)
                    },
                    onAddAnotherClubClick = onOpenClubOnboarding,
                    onBookClick = { book -> selectedBookForDetail = book },
                    onShowMessage = onPostInfoMessage
                )
            }
            composable(HipatiaRoutes.ACHIEVEMENTS) {
                com.uncamporojo.hipatia.ui.screens.profile.AchievementsScreen(
                    badges = sessionState.profileBadges
                )
            }
            composable(HipatiaRoutes.SETTINGS) {
                SettingsScreen(
                    currentThemeMode = themeMode,
                    onThemeModeChange = onThemeModeChange,
                    currentProgressDisplayMode = sessionState.progressDisplayMode,
                    onProgressDisplayModeChange = onProgressDisplayModeChange,
                    preferredExportFormat = sessionState.preferredExportFormat,
                    onPreferredExportFormatChange = onPreferredExportFormatChange,
                    notifyNewPolls = notifyNewPolls,
                    onNotifyNewPollsChange = onNotifyNewPollsChange,
                    notifyClubSessions = notifyClubSessions,
                    onNotifyClubSessionsChange = onNotifyClubSessionsChange,
                    notifyThoughtReplies = notifyThoughtReplies,
                    onNotifyThoughtRepliesChange = onNotifyThoughtRepliesChange,
                    zLibEmail = sessionState.zLibEmail,
                    zLibConnected = sessionState.zLibConnected,
                    zLibDownloadsInfo = sessionState.zLibDownloadsInfo,
                    zLibErrorMessage = sessionState.zLibErrorMessage,
                    isZLibAuthenticating = sessionState.isZLibAuthenticating,
                    onConnectZLibrary = onConnectZLibrary,
                    onConnectZLibraryBrowser = onConnectZLibraryBrowser,
                    onDisconnectZLibrary = onDisconnectZLibrary,
                    mirrorAutoMode = sessionState.mirrorAutoMode,
                    mirrorsByService = sessionState.mirrorsByService,
                    isRefreshingMirrors = sessionState.isRefreshingMirrors,
                    onRefreshMirrors = onRefreshMirrors,
                    onMirrorAutoModeChange = onMirrorAutoModeChange,
                    onToggleMirrorEnabled = onToggleMirrorEnabled,
                    onMoveMirror = onMoveMirror,
                    readerPreferenceEpub = sessionState.readerPreferenceEpub,
                    onReaderPreferenceEpubChange = onReaderPreferenceEpubChange,
                    readerPreferencePdf = sessionState.readerPreferencePdf,
                    onReaderPreferencePdfChange = onReaderPreferencePdfChange,
                    readerBlueLightFilter = sessionState.readerBlueLightFilter,
                    onReaderBlueLightFilterChange = onReaderBlueLightFilterChange,
                    backgroundVerification = sessionState.backgroundVerification,
                    onBackgroundVerificationChange = onBackgroundVerificationChange,
                    authProvider = sessionState.rawUserDocument?.authProvider ?: "PASSWORD",
                    userEmail = user.email,
                    hasActiveClub = hasActiveClub,
                    isAccountBusy = sessionState.isSavingClubAction || sessionState.isBusy,
                    onOpenClubManagementClick = {
                        navController.navigate(HipatiaRoutes.CLUB_MANAGEMENT) {
                            launchSingleTop = true
                        }
                    },
                    onOpenMistbookSyncClick = { isMistbookSyncOpen = true },
                    onChangePassword = onChangePassword,
                    onDeleteAccountWithPassword = onDeleteAccountWithPassword,
                    onDeleteAccountWithGoogleIdToken = onDeleteAccountWithGoogleIdToken,
                    onAccountError = onAccountError
                )
            }
        }
    }

    if (isProfileDialogOpen) {
        ProfileAccountDialog(
            user = user,
            onDismiss = { isProfileDialogOpen = false },
            onNavigateToProfile = {
                isProfileDialogOpen = false
                navController.navigate(HipatiaRoutes.PROFILE) {
                    launchSingleTop = true
                }
            },
            onNavigateToSettings = {
                isProfileDialogOpen = false
                navController.navigate(HipatiaRoutes.SETTINGS) {
                    launchSingleTop = true
                }
            },
            onJoinOrCreateClubClick = {
                isProfileDialogOpen = false
                onOpenClubOnboarding()
            },
            onSignOutClick = {
                isProfileDialogOpen = false
                onSignOut()
            }
        )
    }

    if (isClubSwitcherOpen) {
        ClubSwitcherSheet(
            clubMemberships = sessionState.clubMemberships,
            activeClubId = user.activeClubId,
            onSelectClub = { clubId -> clubActions.onSwitchClub(clubId) },
            onOpenClubManagement = {
                navController.navigate(HipatiaRoutes.CLUB_MANAGEMENT) {
                    launchSingleTop = true
                }
            },
            onAddClub = onOpenClubOnboarding,
            onDismiss = { isClubSwitcherOpen = false }
        )
    }

    if (isMistbookSyncOpen) {
        com.uncamporojo.hipatia.ui.components.MistbookSyncSheet(
            userBookRatings = sessionState.userBookRatings,
            userBookLists = sessionState.userBookLists,
            readBooks = sessionState.readBooks,
            isBusy = sessionState.isSavingClubAction,
            onImportEntries = clubActions.onImportExternalBooks,
            onNotifyInfo = { msg -> coroutineScope.launch { snackbarHostState.showSnackbar(msg) } },
            onNotifyError = { msg -> coroutineScope.launch { snackbarHostState.showSnackbar(msg) } },
            onDismiss = { isMistbookSyncOpen = false }
        )
    }

    if (sessionState.activePublicProfile != null || sessionState.isLoadingPublicProfile) {
        PublicProfileSheet(
            profile = sessionState.activePublicProfile,
            isLoading = sessionState.isLoadingPublicProfile,
            onOpenListBook = { item ->
                clubActions.onClosePublicProfile()
                openBookFromListItem(item)
            },
            onOpenShowcaseBook = { showcase ->
                clubActions.onClosePublicProfile()
                openBookFromShowcase(showcase)
            },
            onDismiss = clubActions.onClosePublicProfile
        )
    }

    selectedBookForDetail?.let { selectedBook ->
        val liveClubBook = listOfNotNull(sessionState.bookOfTheMonth)
            .plus(sessionState.readBooks)
            .firstOrNull { it.id == selectedBook.id }
        val book = if (liveClubBook != null) {
            selectedBook.copy(
                clubStatus = liveClubBook.clubStatus,
                clubRating = liveClubBook.clubRating,
                ratingsCount = liveClubBook.ratingsCount,
                ratingsByUser = liveClubBook.ratingsByUser,
                progressByUser = liveClubBook.progressByUser,
                reviewNotesByUser = liveClubBook.reviewNotesByUser,
                userRating = liveClubBook.userRating ?: selectedBook.userRating,
                userReviewNote = liveClubBook.userReviewNote.ifBlank { selectedBook.userReviewNote }
            )
        } else {
            selectedBook
        }
        val ratingKey = BookRatingKey.from(book.md5Hash, book.title, book.author)
        val personalRatingEntry = sessionState.userBookRatings
            .firstOrNull { it.ratingKey == ratingKey }
        val personalRating = personalRatingEntry?.rating ?: book.userRating
        val personalReviewNote = personalRatingEntry?.reviewNote ?: book.userReviewNote
        val isClubBook = user.hasActiveClub && (
            book.id == sessionState.bookOfTheMonth?.id ||
                sessionState.catalogBooks.any { it.id == book.id } ||
                sessionState.readBooks.any { it.id == book.id }
            )
        BookDetailSheet(
            book = book,
            progressDisplayMode = sessionState.progressDisplayMode,
            preferredExportFormat = sessionState.preferredExportFormat,
            isDownloading = sessionState.downloadingBookIds.contains(book.id),
            isOpeningReader = sessionState.openingReaderBookId == book.id,
            isExporting = sessionState.isExportingBook,
            isEnrichingMetadata = isEnrichingSelectedBook,
            currentUid = user.uid,
            currentClubRole = user.clubRole,
            hasActiveClub = hasActiveClub,
            clubMembers = sessionState.clubMembers,
            personalRating = personalRating,
            personalReviewNote = personalReviewNote,
            userBookLists = sessionState.userBookLists,
            isClubBook = isClubBook,
            onDownloadBook = { target -> triggerDownloadBook(target, false, false, false) },
            onDeleteLocalBook = { target -> requestDeleteLocalBook(target) },
            onExportBook = { target, format -> triggerExportBook(target, format) },
            onOpenReader = { target ->
                triggerDownloadBook(target, true, false, true)
            },
            onOpenExternalReader = { target, chosenFormat ->
                selectedBookForDetail = null
                openDownloadedBookWithPreference(target, chosenFormat, true, false)
            },
            onRateBook = clubActions.onRateBook,
            onDeleteBookRating = clubActions.onDeleteBookRating,
            onToggleFutureReads = onToggleFutureReads,
            onOpenBookListPicker = { bookForListPicker = it },
            onSetAsClubCurrentBook = { target ->
                clubActions.onSetClubCurrentBook(target, "", true)
            },
            onUpdateManualProgress = { target -> manualProgressTargetBook = target },
            onDismiss = { selectedBookForDetail = null }
        )
    }

    manualProgressTargetBook?.let { targetBook ->
        ManualProgressDialog(
            book = targetBook,
            readerState = sessionState.readerStatesByBookId[targetBook.id],
            onConfirm = { page, totalPages ->
                onUpdateManualReadingProgress(
                    targetBook,
                    page,
                    totalPages
                )
                val updatedFraction = com.uncamporojo.hipatia.domain.library.ManualReadingProgressRules
                    .pageToProgressFraction(page, totalPages)
                if (selectedBookForDetail?.id == targetBook.id) {
                    selectedBookForDetail = selectedBookForDetail?.copy(
                        personalProgressFraction = updatedFraction,
                        pages = if ((selectedBookForDetail?.pages ?: 0) > 0) selectedBookForDetail!!.pages else totalPages
                    )
                }
                manualProgressTargetBook = null
            },
            onDismiss = { manualProgressTargetBook = null }
        )
    }

    bookForListPicker?.let { targetBook ->
        BookListPickerSheet(
            book = targetBook,
            userBookLists = sessionState.userBookLists,
            clubMemberships = sessionState.clubMemberships,
            activeClubId = sessionState.userProfile.activeClubId,
            onToggleBookInList = clubActions.onToggleBookInList,
            onCreateList = clubActions.onCreateBookList,
            onDismiss = { bookForListPicker = null }
        )
    }

    sessionState.pendingWebVerification?.let { verification ->
        VisibleChallengeSolverDialog(
            url = verification.targetUrl,
            providerName = verification.providerName,
            fallbackUrls = verification.fallbackUrls,
            requireExplicitLogin = verification.requireExplicitLogin,
            onZLibrarySessionCaptured = { userId, userKey, _ ->
                onZLibrarySessionCaptured(userId, userKey)
            },
            onSolved = { _ ->
                val resolved = onConsumeSolvedWebVerification()
                when (val action = resolved?.action) {
                    is PendingChallengeAction.BookDownload -> {
                        triggerDownloadBook(
                            action.book,
                            action.openReaderAfter,
                            action.openExternallyAfter,
                            action.forceInternalReader
                        )
                    }
                    is PendingChallengeAction.PollProposalSearch -> {
                        clubActions.onSearchBooksForPollProposal(action.query)
                    }
                    else -> Unit
                }
            },
            onBinaryDownloaded = { tempFile, extHint ->
                val resolved = onConsumeSolvedWebVerification()
                val action = resolved?.action
                if (action is PendingChallengeAction.BookDownload) {
                    coroutineScope.launch {
                        val imported = withContext(Dispatchers.IO) {
                            importChallengeBinaryForBook(
                                storageManager = storageManager,
                                book = action.book,
                                tempFile = tempFile,
                                extHint = extHint
                            )
                        }
                        if (imported != null) {
                            onBookDownloadedLocally(
                                action.book,
                                imported.localEpubPath.orEmpty(),
                                imported.localPdfPath.orEmpty(),
                                imported.chapters,
                                imported.availableFormats,
                                imported.pages
                            )
                            if (selectedBookForDetail?.id == action.book.id) {
                                selectedBookForDetail = imported
                            }
                            if (action.openReaderAfter || action.openExternallyAfter) {
                                openDownloadedBookWithPreference(
                                    imported,
                                    sessionState.preferredExportFormat,
                                    action.openExternallyAfter,
                                    action.forceInternalReader
                                )
                            }
                        } else {
                            triggerDownloadBook(
                                action.book,
                                action.openReaderAfter,
                                action.openExternallyAfter,
                                action.forceInternalReader
                            )
                        }
                    }
                } else {
                    runCatching { tempFile.delete() }
                }
            },
            onDismiss = onDismissWebVerification
        )
    }

    pendingDeleteLocalBook?.let { targetBook ->
        AlertDialog(
            onDismissRequest = { pendingDeleteLocalBook = null },
            title = { Text("Eliminar archivo local") },
            text = {
                Text(
                    "Se borrará el fichero descargado de «${targetBook.title}» de tu dispositivo para liberar espacio. " +
                        "Se conservarán todas tus citas, comentarios, marcadores y tu progreso de lectura."
                )
            },
            confirmButton = {
                Button(
                    colors = ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.error,
                        contentColor = MaterialTheme.colorScheme.onError
                    ),
                    onClick = {
                        pendingDeleteLocalBook = null
                        coroutineScope.launch {
                            withContext(Dispatchers.IO) {
                                storageManager.deleteLocalBookFiles(targetBook.id)
                            }
                            onLocalBookFilesDeleted(targetBook)
                            if (selectedBookForDetail?.id == targetBook.id) {
                                selectedBookForDetail = selectedBookForDetail?.copy(
                                    isDownloaded = false,
                                    localEpubPath = null,
                                    localPdfPath = null
                                )
                            }
                        }
                    }
                ) {
                    Text("Eliminar fichero")
                }
            },
            dismissButton = {
                TextButton(onClick = { pendingDeleteLocalBook = null }) {
                    Text("Cancelar")
                }
            }
        )
    }
}

private fun resolveLocalBookFileAndMime(
    book: BookUiModel,
    preferredFormat: String
): Pair<File, String>? {
    val pdfFile = book.localPdfPath?.takeIf { it.isNotBlank() }?.let(::File)?.takeIf { it.exists() }
    val epubFile = book.localEpubPath?.takeIf { it.isNotBlank() }?.let(::File)?.takeIf { it.exists() }
    return if (preferredFormat.equals("PDF", ignoreCase = true)) {
        pdfFile?.let { it to ExternalReaderHelper.MIME_PDF }
            ?: epubFile?.let { it to ExternalReaderHelper.MIME_EPUB }
    } else {
        epubFile?.let { it to ExternalReaderHelper.MIME_EPUB }
            ?: pdfFile?.let { it to ExternalReaderHelper.MIME_PDF }
    }
}

private fun importChallengeBinaryForBook(
    storageManager: LocalBookStorageManager,
    book: BookUiModel,
    tempFile: File,
    extHint: String?
): BookUiModel? {
    return runCatching {
        if (!tempFile.exists() || tempFile.length() < 5_000L) return null
        val isPdf = extHint.equals("PDF", ignoreCase = true)
        val destFile = if (isPdf) {
            storageManager.getLocalPdfFile(book.id)
        } else {
            storageManager.getLocalEpubFile(book.id)
        }
        tempFile.copyTo(destFile, overwrite = true)
        tempFile.delete()

        val chapters = if (!isPdf) {
            val mediaDir = File(destFile.parentFile, "${LibrarySanitizer.sanitizeFileName(book.id)}_media")
            runCatching {
                FileInputStream(destFile).use { input ->
                    EpubBookParser.parseEpubStream(input, mediaDir)
                }
            }.getOrDefault(emptyList())
        } else {
            emptyList()
        }

        val formats = if (isPdf) listOf("PDF") else listOf("EPUB")
        book.copy(
            isDownloaded = true,
            localEpubPath = if (!isPdf) destFile.absolutePath else null,
            localPdfPath = if (isPdf) destFile.absolutePath else null,
            availableFormats = formats,
            chapters = chapters.ifEmpty { book.chapters }
        )
    }.getOrNull()
}
