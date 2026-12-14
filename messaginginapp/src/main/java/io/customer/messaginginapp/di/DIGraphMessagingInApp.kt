package io.customer.messaginginapp.di

import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import com.google.gson.Gson
import io.customer.messaginginapp.MessagingInAppModuleConfig
import io.customer.messaginginapp.ModuleMessagingInApp
import io.customer.messaginginapp.gist.data.AnonymousMessageManager
import io.customer.messaginginapp.gist.data.AnonymousMessageManagerImpl
import io.customer.messaginginapp.gist.data.listeners.GistQueue
import io.customer.messaginginapp.gist.data.listeners.Queue
import io.customer.messaginginapp.gist.data.sse.HeartbeatTimer
import io.customer.messaginginapp.gist.data.sse.InAppSseLogger
import io.customer.messaginginapp.gist.data.sse.SseConnectionManager
import io.customer.messaginginapp.gist.data.sse.SseDataParser
import io.customer.messaginginapp.gist.data.sse.SseRetryHelper
import io.customer.messaginginapp.gist.data.sse.SseService
import io.customer.messaginginapp.gist.presentation.GistProvider
import io.customer.messaginginapp.gist.presentation.GistSdk
import io.customer.messaginginapp.gist.presentation.PollingLifecycleManager
import io.customer.messaginginapp.gist.presentation.SseLifecycleManager
import io.customer.messaginginapp.gist.presentation.hostwindow.DialogModalWindowFactory
import io.customer.messaginginapp.gist.presentation.hostwindow.HostActivityTracker
import io.customer.messaginginapp.gist.presentation.hostwindow.HostWindowModalPresenter
import io.customer.messaginginapp.gist.presentation.hostwindow.InAppMessagingManagerModalDismisser
import io.customer.messaginginapp.gist.presentation.hostwindow.InAppMessagingManagerModalStateSource
import io.customer.messaginginapp.gist.utilities.ModalMessageGsonParser
import io.customer.messaginginapp.gist.utilities.ModalMessageParser
import io.customer.messaginginapp.gist.utilities.ModalMessageParserDefault
import io.customer.messaginginapp.inbox.NotificationInbox
import io.customer.messaginginapp.inbox.VisualInbox
import io.customer.messaginginapp.inbox.data.InboxRepository
import io.customer.messaginginapp.reservedactions.ModalDisplayHold
import io.customer.messaginginapp.reservedactions.PushPermissionController
import io.customer.messaginginapp.reservedactions.ReservedActionRouter
import io.customer.messaginginapp.reservedactions.ResumedActivityTracker
import io.customer.messaginginapp.state.InAppMessagingAction
import io.customer.messaginginapp.state.InAppMessagingManager
import io.customer.messaginginapp.state.PendingQueuePassOnResume
import io.customer.messaginginapp.store.InAppPreferenceStore
import io.customer.messaginginapp.store.InAppPreferenceStoreImpl
import io.customer.sdk.CustomerIOInstance
import io.customer.sdk.core.di.SDKComponent
import io.customer.sdk.core.util.HandlerMainThreadPoster
import java.util.concurrent.ConcurrentHashMap

internal val SDKComponent.gistQueue: GistQueue
    get() = singleton<GistQueue> { Queue() }

val SDKComponent.inAppModuleConfig: MessagingInAppModuleConfig
    get() = inAppMessaging.moduleConfig

internal val SDKComponent.gistProvider: GistProvider
    get() = singleton<GistProvider> {
        GistSdk(
            siteId = inAppModuleConfig.siteId,
            dataCenter = inAppModuleConfig.dataCenter,
            colorScheme = inAppModuleConfig.colorScheme,
            publicKey = inAppModuleConfig.publicKey
        )
    }

internal val SDKComponent.inAppPreferenceStore: InAppPreferenceStore
    get() = singleton<InAppPreferenceStore> { InAppPreferenceStoreImpl(android().applicationContext) }

internal val SDKComponent.pushPermissionController: PushPermissionController
    get() = singleton<PushPermissionController> {
        PushPermissionController(
            context = android().applicationContext,
            logger = logger,
            foregroundActivity = { resumedActivityTracker.resumedActivity },
            onUndecided = { reprocessQueueOnNextResume() },
            onScreenOpened = { modalDisplayHold.holdUntilHostResumes() }
        )
    }

/** Holds modals while a reserved action has the user on the system prompt or the notification settings. */
internal val SDKComponent.modalDisplayHold: ModalDisplayHold
    get() = singleton<ModalDisplayHold> {
        ModalDisplayHold(android().application, logger) { inAppMessagingManager.dispatch(InAppMessagingAction.ReprocessMessageQueue) }
    }

/** Passes the queue again when the next activity resumes, for push permission messages held as undecided. */
internal fun SDKComponent.reprocessQueueOnNextResume() {
    resumedActivityTracker.runOnNextResume { inAppMessagingManager.dispatch(InAppMessagingAction.ReprocessMessageQueue) }
}

/** Registers on first use; [io.customer.messaginginapp.ModuleMessagingInApp] creates it at startup. */
internal val SDKComponent.resumedActivityTracker: ResumedActivityTracker
    get() = singleton<ResumedActivityTracker> {
        ResumedActivityTracker().also { it.register(android().application) }
    }

/** Runs the reserved `customerio://` actions a message's buttons can use. */
internal val SDKComponent.reservedActionRouter: ReservedActionRouter
    get() = singleton<ReservedActionRouter> { ReservedActionRouter(pushPermissionController, logger) }

internal val SDKComponent.inAppMessagingManager: InAppMessagingManager
    get() = singleton<InAppMessagingManager> { InAppMessagingManager(inAppMessaging) }

/**
 * Whether a queue pass is already waiting for the next resumed activity. Kept in the graph so it resets
 * together with the SDK and tests start without a pending pass.
 */
internal val SDKComponent.pendingQueuePassOnResume: PendingQueuePassOnResume
    get() = singleton<PendingQueuePassOnResume> { PendingQueuePassOnResume() }

/**
 * Lifecycle of the whole app process. It reaches STARTED only while at least one activity is
 * started, so it tells whether the user can currently see any UI of the host app. Read by the modal
 * display gate; tests override it to simulate a foregrounded or never-started process.
 */
internal val SDKComponent.processLifecycleOwner: LifecycleOwner
    get() = singleton<LifecycleOwner> { ProcessLifecycleOwner.get() }

internal val SDKComponent.pollingLifecycleManager: PollingLifecycleManager
    get() = singleton<PollingLifecycleManager> {
        PollingLifecycleManager(
            inAppMessagingManager = inAppMessagingManager,
            processLifecycleOwner = ProcessLifecycleOwner.get(),
            gistQueue = gistQueue,
            logger = logger
        )
    }

internal val SDKComponent.modalMessageParser: ModalMessageParser
    get() = singleton<ModalMessageParser> {
        ModalMessageParserDefault(
            logger = logger,
            dispatchersProvider = dispatchersProvider,
            parser = ModalMessageGsonParser(gson = Gson())
        )
    }

internal val SDKComponent.hostActivityTracker: HostActivityTracker
    get() = singleton<HostActivityTracker> {
        HostActivityTracker().also { it.register(android().application) }
    }

internal val SDKComponent.hostWindowModalPresenter: HostWindowModalPresenter
    get() = singleton<HostWindowModalPresenter> {
        HostWindowModalPresenter(
            tracker = hostActivityTracker,
            windowFactory = DialogModalWindowFactory(logger),
            stateSource = InAppMessagingManagerModalStateSource(inAppMessagingManager),
            dismisser = InAppMessagingManagerModalDismisser(inAppMessagingManager),
            mainThreadPoster = lazy { HandlerMainThreadPoster() },
            logger = logger
        )
    }

internal val SDKComponent.anonymousMessageManager: AnonymousMessageManager
    get() = singleton<AnonymousMessageManager> {
        AnonymousMessageManagerImpl()
    }

internal val SDKComponent.inAppSseLogger: InAppSseLogger
    get() = singleton<InAppSseLogger> { InAppSseLogger(logger) }

internal val SDKComponent.sseDataParser: SseDataParser
    get() = singleton<SseDataParser> {
        SseDataParser(inAppSseLogger, Gson())
    }

internal val SDKComponent.heartbeatTimer: HeartbeatTimer
    get() = singleton<HeartbeatTimer> {
        HeartbeatTimer(inAppSseLogger, scopeProvider.inAppLifecycleScope)
    }

internal val SDKComponent.sseService: SseService
    get() = singleton<SseService> {
        SseService(
            sseLogger = inAppSseLogger,
            inAppMessagingManager = inAppMessagingManager
        )
    }

internal val SDKComponent.sseRetryHelper: SseRetryHelper
    get() = singleton<SseRetryHelper> {
        SseRetryHelper(
            sseLogger = inAppSseLogger,
            scope = scopeProvider.inAppLifecycleScope
        )
    }

internal val SDKComponent.sseConnectionManager: SseConnectionManager
    get() = singleton<SseConnectionManager> {
        SseConnectionManager(
            sseLogger = inAppSseLogger,
            sseService = sseService,
            sseDataParser = sseDataParser,
            anonymousMessageManager = anonymousMessageManager,
            inAppMessagingManager = inAppMessagingManager,
            gistQueue = gistQueue,
            heartbeatTimer = heartbeatTimer,
            retryHelper = sseRetryHelper,
            scope = scopeProvider.inAppLifecycleScope
        )
    }

internal val SDKComponent.sseLifecycleManager: SseLifecycleManager
    get() = singleton<SseLifecycleManager> {
        SseLifecycleManager(
            inAppMessagingManager = inAppMessagingManager,
            processLifecycleOwner = ProcessLifecycleOwner.get(),
            sseConnectionManager = sseConnectionManager,
            sseLogger = inAppSseLogger,
            gistQueue = gistQueue
        )
    }

/**
 * Stores custom attributes that will be injected into the Gist renderer.
 * These attributes are passed to the Gist WebView via the configuration.
 */
internal val SDKComponent.gistCustomAttributes: ConcurrentHashMap<String, Any>
    get() = singleton { ConcurrentHashMap<String, Any>() }

/**
 * Get the [ModuleMessagingInApp] instance from the [CustomerIOInstance]
 * needed for the in-app messaging dismiss() method
 */
@Suppress("UnusedReceiverParameter")
fun CustomerIOInstance.inAppMessaging(): ModuleMessagingInApp = SDKComponent.inAppMessaging

internal val SDKComponent.inAppMessaging: ModuleMessagingInApp
    get() = ModuleMessagingInApp.instance()

/**
 * Provides singleton instance of [NotificationInbox] for managing inbox messages.
 */
internal val SDKComponent.notificationInbox: NotificationInbox
    get() = singleton {
        NotificationInbox(
            logger = logger,
            coroutineScope = scopeProvider.inAppLifecycleScope,
            dispatchersProvider = dispatchersProvider,
            inAppMessagingManager = inAppMessagingManager
        )
    }

/**
 * Provides the visual-inbox data-layer repository (caching + fetch orchestration).
 */
internal val SDKComponent.inboxRepository: InboxRepository
    get() = singleton {
        InboxRepository(inAppMessagingManager = inAppMessagingManager)
    }

/**
 * Provides the [VisualInbox] data-layer facade consumed by the inbox overlay.
 */
internal val SDKComponent.visualInbox: VisualInbox
    get() = singleton {
        VisualInbox(
            notificationInbox = notificationInbox,
            repository = inboxRepository,
            inAppMessagingManager = inAppMessagingManager
        )
    }
