## [5.5.2](https://github.com/customerio/customerio-android/compare/5.5.1...5.5.2) (2026-12-29)

### Bug Fixes

* **messagingpush:** remove a live notification when its activity expires ([#1033](https://github.com/customerio/customerio-android/issues/1033)) ([76f9f02](https://github.com/customerio/customerio-android/commit/76f9f02509c247c2f9c65a27f5dea6cbccaa46fe))

## [5.5.1](https://github.com/customerio/customerio-android/compare/5.5.0...5.5.1) (2026-12-29)

### Bug Fixes

* save the right user when identify and clearIdentify are called close together ([#1047](https://github.com/customerio/customerio-android/issues/1047)) ([601e9f8](https://github.com/customerio/customerio-android/commit/601e9f83e1bce013a5f5d85a8939dc981d9096be))

## [5.5.0](https://github.com/customerio/customerio-android/compare/5.4.2...5.5.0) (2026-12-28)

### Features

* **in-app:** let apps pause and resume popups ([#1041](https://github.com/customerio/customerio-android/issues/1041)) ([cd953b9](https://github.com/customerio/customerio-android/commit/cd953b9075ea92b9f981bcad76c71462f7d68994))
  * `pauseMessageDisplay()` holds popups back, for example during a checkout or a video, and `resumeMessageDisplay()` lets them show again. To start paused, call `setMessageDisplayPaused(true)` on the in-app module's config builder.
  * A popup that's already open stays open. Inline messages and the inbox aren't affected.

### Bug Fixes

* **datapipelines:** send queued events after the app is left on Android 15 and later. The system cuts an app's network seconds after it's left, so on a slow or missing connection events waited for the next open. They now go out in the background once there's a connection, through WorkManager. Nothing to configure. On every Android version, events queued while the phone was offline also go out sooner once it's back online, instead of waiting out the retry delay ([#1038](https://github.com/customerio/customerio-android/issues/1038)) ([55752a3](https://github.com/customerio/customerio-android/commit/55752a3bd))
* **datapipelines:** fix a start-up race that could leave the SDK holding every event in memory until the app was reopened. If the app was closed first, those events were lost ([#1039](https://github.com/customerio/customerio-android/issues/1039)) ([9f10d06](https://github.com/customerio/customerio-android/commit/9f10d069c))
* **datapipelines:** send each event under the user it was recorded for. An event recorded right after `identify()` or `clearIdentify()` could still go to the previous user. Events recorded before anyone is identified, such as "Application Installed" on a first launch, now always go out without a user, as on iOS. They keep the anonymous ID, so workspaces that merge anonymous events still add them to the person who logs in. Signing out with nobody signed in and then signing in also no longer deletes the device from the new user, which could cost them pushes ([#1040](https://github.com/customerio/customerio-android/issues/1040)) ([a2be15d](https://github.com/customerio/customerio-android/commit/a2be15d74))

## [5.4.2](https://github.com/customerio/customerio-android/compare/5.4.1...5.4.2) (2026-12-23)

### Bug Fixes

* skip a token registration that repeats the last device update ([#1032](https://github.com/customerio/customerio-android/issues/1032)) ([d871479](https://github.com/customerio/customerio-android/commit/d871479b8f1ae923e1813d1ed4794a85f6e0c9c8))

## [5.4.1](https://github.com/customerio/customerio-android/compare/5.4.0...5.4.1) (2026-12-23)

### Bug Fixes

* flush on background when lifecycle events are off ([#1031](https://github.com/customerio/customerio-android/issues/1031)) ([d6e9d82](https://github.com/customerio/customerio-android/commit/d6e9d82b2c4040f569d8dea10cf9764571574ab1))

## [5.4.0](https://github.com/customerio/customerio-android/compare/5.3.0...5.4.0) (2026-12-22)

### Features

* **push:** show push carousels as multi-card notifications ([#1015](https://github.com/customerio/customerio-android/issues/1015)) ([4da867b](https://github.com/customerio/customerio-android/commit/4da867b672a231eaa78ce1f276113834bc7fc4d4))

## [5.3.0](https://github.com/customerio/customerio-android/compare/5.2.0...5.3.0) (2026-12-11)

5.2.1 was tagged but never reached Maven Central, so its fix ships here.

### Features

* **messaginginapp:** add inbox counts, an unopened count listener and mark all as opened ([#1006](https://github.com/customerio/customerio-android/issues/1006)) ([3e7d80f](https://github.com/customerio/customerio-android/commit/3e7d80ff84f09d1add8f752d48ce7664911835b6))

### Bug Fixes

* **datapipelines:** when every upload fails (for example, when `cdp.customer.io` is blocked), back off instead of retrying every queued batch on every flush, and keep the backoff across app restarts. Queued events are kept and sent once uploads succeed ([#996](https://github.com/customerio/customerio-android/issues/996), [#1001](https://github.com/customerio/customerio-android/issues/1001)) ([cdf558f](https://github.com/customerio/customerio-android/commit/cdf558fe7cb335126f6cb00dab4c60e8644b4d9d), [3a5115a](https://github.com/customerio/customerio-android/commit/3a5115ab59b412841562a5c27cb477828dc10a13))
* **datapipelines:** update Segment analytics-kotlin to 1.27.0. Apps that also use Segment directly, at any version up to 1.27.0, now build and run. If your app forces or strictly pins an older Segment version, remove that pin, or the app will crash at launch ([#1005](https://github.com/customerio/customerio-android/issues/1005)) ([e1762f7](https://github.com/customerio/customerio-android/commit/e1762f7f612f773e54c7d4d7aba2c1669e04bb0f))
* **datapipelines:** keep queued event batches in the SDK's own folder. In apps that also run Segment's own Android SDK, the two used to upload each other's queued batches to the wrong place, and those events were lost. Batches already queued move over on the first launch after the update. If your app runs both SDKs, initialize Customer.io before Segment's SDK ([#1009](https://github.com/customerio/customerio-android/issues/1009)) ([9aabb27](https://github.com/customerio/customerio-android/commit/9aabb27f3b0a4eff6d7fe3294473cbe8530ff77d))
* **messaginginapp:** time out an SSE connection the server never answers ([#1003](https://github.com/customerio/customerio-android/issues/1003)) ([95f22d4](https://github.com/customerio/customerio-android/commit/95f22d49c9006fdec65c58c95c4b7074888e5c13))
* **messaginginapp:** keep messages delivered over SSE when a later poll returns 304 ([#999](https://github.com/customerio/customerio-android/issues/999)) ([3485a27](https://github.com/customerio/customerio-android/commit/3485a274fd8e8271d4e9d411e4c8a2c4f621b5cc))
* **messaginginapp:** retry a failed inbox delete after the next fetch ([#1002](https://github.com/customerio/customerio-android/issues/1002)) ([4741973](https://github.com/customerio/customerio-android/commit/47419739e89012683b663753fa74d95ed23da523))
* **messaginginapp:** keep a just-opened inbox message opened across a 304 poll ([#1008](https://github.com/customerio/customerio-android/issues/1008)) ([bf1d161](https://github.com/customerio/customerio-android/commit/bf1d16195a532e82144b6bac1219e6b5b8134edc))
* **in-app:** do not launch a modal while no activity is resumed ([#989](https://github.com/customerio/customerio-android/issues/989)) ([c8d507d](https://github.com/customerio/customerio-android/commit/c8d507d12bd53e1d1b3bb9c1b44e131a583e00b8))

## [5.2.0](https://github.com/customerio/customerio-android/compare/5.1.2...5.2.0) (2026-11-26)

### Features

* host-window modal presentation for in-app messages ([#993](https://github.com/customerio/customerio-android/issues/993)) ([2f2d3e6](https://github.com/customerio/customerio-android/commit/2f2d3e64ca34adef8aaf459273164ac7ef4070cb))

## [5.1.2](https://github.com/customerio/customerio-android/compare/5.1.1...5.1.2) (2026-11-23)

### Bug Fixes

* **in-app:** do not fetch or show modals without a started UI ([#979](https://github.com/customerio/customerio-android/issues/979)) ([1a2877d](https://github.com/customerio/customerio-android/commit/1a2877d58e3849a1c593521c8b4a540c3056db0b))

## [5.1.1](https://github.com/customerio/customerio-android/compare/5.1.0...5.1.1) (2026-11-11)

### Bug Fixes

* **datapipelines:** refresh push_enabled when the app resumes ([#978](https://github.com/customerio/customerio-android/issues/978)) ([b0f3f4b](https://github.com/customerio/customerio-android/commit/b0f3f4b95d4a4bbd7cfc79b15cd3cddcaf817bbc))

## [5.1.0](https://github.com/customerio/customerio-android/compare/5.0.3...5.1.0) (2026-11-10)

### Features

* support silent push callbacks ([#975](https://github.com/customerio/customerio-android/issues/975)) ([0265c97](https://github.com/customerio/customerio-android/commit/0265c97b43f6c1421950a6b7ec8c178a3a48ef3b))

## [5.0.3](https://github.com/customerio/customerio-android/compare/5.0.2...5.0.3) (2026-10-29)

### Bug Fixes

* move keystore work off the caller thread at init and login ([#944](https://github.com/customerio/customerio-android/issues/944)) ([10db39b](https://github.com/customerio/customerio-android/commit/10db39bf931e8c25f40872de7a4171c4efa84e8b))

## [5.0.2](https://github.com/customerio/customerio-android/compare/5.0.1...5.0.2) (2026-10-27)

### Bug Fixes

* **messaginginapp:** SSE rebind on user switch and shared queue fetches ([#964](https://github.com/customerio/customerio-android/issues/964)) ([e877e58](https://github.com/customerio/customerio-android/commit/e877e58c77aa3cb69a51deb1d381e6a9833eaec9))

## [5.0.1](https://github.com/customerio/customerio-android/compare/5.0.0...5.0.1) (2026-10-26)

### Bug Fixes

* **in-app:** draw modal messages edge-to-edge (MBL-1398) ([#959](https://github.com/customerio/customerio-android/issues/959)) ([3756565](https://github.com/customerio/customerio-android/commit/3756565659f2985ce43b705a89cbc80a921b8aab))

## [5.0.0](https://github.com/customerio/customerio-android/compare/4.26.0...5.0.0) (2026-10-26)

### ⚠ BREAKING CHANGES

* require Android API 24 and move to Firebase Messaging 26, Play services base 18.11 and WorkManager 2.12 (#950)

### Features

* require Android API 24 and move to Firebase Messaging 26, Play services base 18.11 and WorkManager 2.12 ([#950](https://github.com/customerio/customerio-android/issues/950)) ([f42c355](https://github.com/customerio/customerio-android/commit/f42c355f05a96a5d7b2fcb04d4df30a15ce7b806))

## [4.26.0](https://github.com/customerio/customerio-android/compare/4.25.2...4.26.0) (2026-10-23)

### Features

* **geofence:** add dwell and observed exit duration (MBL-2492, MBL-2494) ([#939](https://github.com/customerio/customerio-android/issues/939)) ([846251c](https://github.com/customerio/customerio-android/commit/846251ce4533bba4c1db873fe035d929994da3e7))

## [4.25.2](https://github.com/customerio/customerio-android/compare/4.25.1...4.25.2) (2026-10-22)

### Bug Fixes

* **in-app:** keep inline message taps working after host Fragment view is recreated ([#933](https://github.com/customerio/customerio-android/issues/933)) ([91125ee](https://github.com/customerio/customerio-android/commit/91125ee0c2ec834563061ffdda7149dfac5134fb))

## [4.25.1](https://github.com/customerio/customerio-android/compare/4.25.0...4.25.1) (2026-10-22)

### Bug Fixes

* track app lifecycle events when the SDK initializes after the first Activity ([#952](https://github.com/customerio/customerio-android/issues/952)) ([232b96c](https://github.com/customerio/customerio-android/commit/232b96c2d3d4c540ee3da88543f785c401bfc0af))

## [4.25.0](https://github.com/customerio/customerio-android/compare/4.24.0...4.25.0) (2026-10-21)

### Features

* **MBL-2543:** reject secret keys and pick region from key ([#925](https://github.com/customerio/customerio-android/issues/925)) ([b5bc060](https://github.com/customerio/customerio-android/commit/b5bc06002e75b02d82632cf9ee643d459207b278))

## [4.24.0](https://github.com/customerio/customerio-android/compare/4.23.2...4.24.0) (2026-10-21)

### Features

* **messagingpush:** support Firebase Installation IDs ([#934](https://github.com/customerio/customerio-android/issues/934)) ([d1574e1](https://github.com/customerio/customerio-android/commit/d1574e19978be6792bec760b0b374892f5b47cd3))

## [4.23.2](https://github.com/customerio/customerio-android/compare/4.23.1...4.23.2) (2026-09-29)

### Bug Fixes

* **Push:** Rich push images and remote Live Notification logos are now downsampled to the size the notification displays, which reduces memory use. Images larger than 5 MiB or 50 megapixels are skipped, and the notification still displays without the image. ([#917](https://github.com/customerio/customerio-android/issues/917)) ([17ca963](https://github.com/customerio/customerio-android/commit/17ca963a0cc3cfae9c5422297bb8de57e10c3bd5))

## [4.23.1](https://github.com/customerio/customerio-android/compare/4.23.0...4.23.1) (2026-09-29)

### Bug Fixes

* **In-app:** The real-time connection (server-sent events) used by in-app messaging now works in apps that resolve OkHttp 5. The in-app module no longer depends on OkHttp's `okhttp-sse` or `logging-interceptor` artifacts. What to do: if your app uses either of those artifacts without declaring it directly, add it to your app's dependencies. ([34fbcc6](https://github.com/customerio/customerio-android/commit/34fbcc609c22b0309030c92f15c5b65b69756d12))

## [4.23.0](https://github.com/customerio/customerio-android/compare/4.22.0...4.23.0) (2026-09-29)

### Features

* **In-app:** You can now check whether an inline in-app message is available for an element ID before you render it, for example to add an inline message to a lazy list only when there is one to show. Checking availability does not fetch, display, or mark a message as shown. What to do: in Jetpack Compose, use `rememberInlineMessageAvailability(elementId)`; otherwise, collect the `Flow` returned by `ModuleMessagingInApp.instance().observeInlineMessageAvailability(elementId)`. ([e6c860b](https://github.com/customerio/customerio-android/commit/e6c860bffc67bd67efcdfe2ffe748e6683abe7b8))

## [4.22.0](https://github.com/customerio/customerio-android/compare/4.21.1...4.22.0) (2026-09-25)

### Features

* **Geofencing:** Adds support for polygon geofences. Geofences defined as polygons are monitored by their shape, with entry and exit decided on the device; circular geofences work as before. ([#905](https://github.com/customerio/customerio-android/issues/905)) ([87d28ce](https://github.com/customerio/customerio-android/commit/87d28ce8c907bb2e80c561b921c2207788882144))

## [4.21.1](https://github.com/customerio/customerio-android/compare/4.21.0...4.21.1) (2026-09-09)

### Bug Fixes

* **In-app:** Fixed an issue where spaces in the query values of an in-app message's open-URL action were replaced with underscores before the URL reached your app. ([7fa9996](https://github.com/customerio/customerio-android/commit/7fa999681eda4842e5b8854416985169c9af7585))

## [4.21.0](https://github.com/customerio/customerio-android/compare/4.20.4...4.21.0) (2026-09-09)

### Upgrade notes

* **Inbox:** The Visual Notification Inbox no longer includes default English TalkBack labels. If you don't provide your own labels, inbox elements are not announced by name.

### Features

* **Inbox:** The Visual Notification Inbox no longer shows any built-in English text: the empty state is now a dimmed bell icon, and accessibility labels come from your app. What to do: to label the inbox for TalkBack in your app's language, pass a `NotificationInboxAccessibilityLabels` to `MessagingInAppModuleConfig.Builder.setNotificationInboxAccessibilityLabels()`. ([#834](https://github.com/customerio/customerio-android/issues/834)) ([a6ff2e2](https://github.com/customerio/customerio-android/commit/a6ff2e2f505201f0c03012274fc057dee10ad463))

## [4.20.4](https://github.com/customerio/customerio-android/compare/4.20.3...4.20.4) (2026-09-09)

### Bug Fixes

* **In-app:** `InAppEventListener` has a new `errorWithMessage(message: InAppMessage, error: InAppMessageError)` callback that tells you why a message failed: `error.reason` is `NETWORK`, `TIMEOUT`, `RENDER_FAILED`, `WEB_VIEW_CRASHED`, or `INTERNAL_ERROR`, with optional `detail` and `code`. Existing listeners keep working, because the new callback calls `errorWithMessage(message)` by default. What to do: override the new callback if you want the failure reason. ([#828](https://github.com/customerio/customerio-android/issues/828)) ([f9789ae](https://github.com/customerio/customerio-android/commit/f9789aeaff8a1a9c662fc9b587c9dfb0b09cde40))

## [4.20.3](https://github.com/customerio/customerio-android/compare/4.20.2...4.20.3) (2026-09-08)

### Bug Fixes

* **Build tooling:** Security dependency update for Faraday, a Fastlane build dependency, to 1.10.6. SDK runtime behavior is unchanged. ([#845](https://github.com/customerio/customerio-android/issues/845)) ([787d310](https://github.com/customerio/customerio-android/commit/787d3100a5289840be6b6c22e2e60409bc47c06b))

## [4.20.2](https://github.com/customerio/customerio-android/compare/4.20.1...4.20.2) (2026-08-21)

### Bug Fixes

* **In-app:** In-app message requests now include your app's package name (its `applicationId`) so that messages can be filtered by app. ([#812](https://github.com/customerio/customerio-android/issues/812)) ([bbd5616](https://github.com/customerio/customerio-android/commit/bbd561674b0c0ad46ae191d20166fda70a5e102e))

## [4.20.1](https://github.com/customerio/customerio-android/compare/4.20.0...4.20.1) (2026-08-06)

### Bug Fixes

* **Geofencing:** Improves geofence accuracy and reliability. A large geofence the device is inside is no longer dropped in favor of geofences with nearer centers, an exit is no longer reported for a geofence that was never entered, a repeated entry is no longer reported as a second arrival, and nearby geofences refresh from a fresh location when the app comes to the foreground. ([#809](https://github.com/customerio/customerio-android/issues/809)) ([007bac0](https://github.com/customerio/customerio-android/commit/007bac0e3e767ac71cb80d3252a48c082405ef50))

## [4.20.0](https://github.com/customerio/customerio-android/compare/4.19.0...4.20.0) (2026-07-30)

### Features

* **Inbox:** Adds the Visual Notification Inbox in the new `messaginginbox` module. It provides the Jetpack Compose components `NotificationInboxOverlay`, `NotificationInboxBell`, and `NotificationInboxView`, which display inbox messages using your workspace's branding. What to do: to handle inbox message actions yourself, register an `InboxEventListener` with `MessagingInAppModuleConfig.Builder.setInboxEventListener()`. ([#769](https://github.com/customerio/customerio-android/issues/769)) ([e28fa9f](https://github.com/customerio/customerio-android/commit/e28fa9f9653dc2c11c4a215c0ec23c2021bea04e))
* **Push:** Adds Live Notifications: ongoing notifications that update in place, similar to iOS Live Activities, with built-in segments and countdown timer templates. They are opt-in. What to do: enable them with `MessagingPushModuleConfig.Builder.enableLiveNotificationTypes()` (optionally `setLiveNotificationBranding()`, or `enableCustomLiveNotificationTypes()` with `setLiveNotificationCallback()` for your own layouts), and start, update, or end them locally with `startLiveNotification`, `updateLiveNotification`, and `endLiveNotification` on `ModuleMessagingPushFCM`. ([#734](https://github.com/customerio/customerio-android/issues/734)) ([6409037](https://github.com/customerio/customerio-android/commit/6409037fcc85a169759480be4eb34c6445c09359))
* **Geofencing:** Adds on-device geofencing in the new `geofence` module. The SDK registers your workspace's nearest geofences, refreshes them as the device moves and after a reboot, and sends enter and exit transitions for identified users as `Geofence Transition` events, including when the app isn't running. What to do: add the `geofence` module, configure it with `GeofenceModuleConfig.Builder`, and request location permissions in your app, since the SDK does not declare them. ([#763](https://github.com/customerio/customerio-android/issues/763)) ([7a1f85b](https://github.com/customerio/customerio-android/commit/7a1f85b734802863f25353eb08b3370978c45eb3))

## [4.19.0](https://github.com/customerio/customerio-android/compare/4.18.2...4.19.0) (2026-07-01)

### Features

* **In-app:** In-app messages now support dark mode. By default (`ColorScheme.AUTO`), messages follow the device's dark mode setting and update live when it changes, including while a modal message is displayed. What to do: to force a mode, call `MessagingInAppModuleConfig.Builder.setColorScheme(ColorScheme.LIGHT)` or `ColorScheme.DARK`, or change it at runtime with `ModuleMessagingInApp.instance().setColorScheme()`. ([#761](https://github.com/customerio/customerio-android/issues/761)) ([7ff6b4c](https://github.com/customerio/customerio-android/commit/7ff6b4cbed6e5e0f32506f1e6836c228fd109b6c))

## [4.18.2](https://github.com/customerio/customerio-android/compare/4.18.1...4.18.2) (2026-06-22)

### Bug Fixes

* **In-app:** In-app message polling now follows your app's foreground and background state instead of restarting on every activity change. This fixes an issue where dismissing a modal message could immediately refetch and re-show a message that had failed to load, repeatedly. ([#746](https://github.com/customerio/customerio-android/issues/746)) ([5d30ba1](https://github.com/customerio/customerio-android/commit/5d30ba19f412884ca109539486d14bae9b843e9e))

## [4.18.1](https://github.com/customerio/customerio-android/compare/4.18.0...4.18.1) (2026-06-15)

### Bug Fixes

* **Push, In-app:** Security hardening. `NotificationClickReceiverActivity` is no longer exported, so other apps can't launch it, and the in-app message WebView no longer allows `file://` or `content://` access. ([#733](https://github.com/customerio/customerio-android/issues/733)) ([1323529](https://github.com/customerio/customerio-android/commit/13235298de8a3eb0c9ece2fe2c9eab677cd65689))

## [4.18.0](https://github.com/customerio/customerio-android/compare/4.17.1...4.18.0) (2026-06-04)

### Features

* **Data Pipelines, Push:** The SDK sends fewer duplicate events. Repeated `identify` calls for the same user with no traits are skipped within a session (reset by `clearIdentify()`), automatic screen tracking no longer sends the same screen twice in a row, and push delivered metrics are stored on the device and sent once, either in the background or when the app returns to the foreground. ([#715](https://github.com/customerio/customerio-android/issues/715)) ([5324714](https://github.com/customerio/customerio-android/commit/5324714e021708a47f730cb4c7de5630b022d8eb))

## [4.17.1](https://github.com/customerio/customerio-android/compare/4.17.0...4.17.1) (2026-05-18)

### Bug Fixes

* Defined a working range of versions for the Segment Analytics ([#679](https://github.com/customerio/customerio-android/issues/679)) ([865851b](https://github.com/customerio/customerio-android/commit/865851bac927c9063bd1774cb4e4109b3029ec53))

## [4.17.0](https://github.com/customerio/customerio-android/compare/4.16.1...4.17.0) (2026-03-09)

### Features

* Location enrichment ([#666](https://github.com/customerio/customerio-android/issues/666)) ([8d856bc](https://github.com/customerio/customerio-android/commit/8d856bcd811c9d8872041a4baf541272a69edd83))

## [4.16.1](https://github.com/customerio/customerio-android/compare/4.16.0...4.16.1) (2026-02-24)

### Bug Fixes

* in-app messages not displaying when app returns from background with SSE enabled  ([#663](https://github.com/customerio/customerio-android/issues/663)) ([9fb8156](https://github.com/customerio/customerio-android/commit/9fb81565dfdc458cf8bcc1baa89a6d1ebdc2272e))

## [4.16.0](https://github.com/customerio/customerio-android/compare/4.15.2...4.16.0) (2026-02-20)

### Features

* support for notification inbox ([#660](https://github.com/customerio/customerio-android/issues/660)) ([7bc46da](https://github.com/customerio/customerio-android/commit/7bc46daa84bd909f58fe99ce7d70855f6086292a))

## [4.15.2](https://github.com/customerio/customerio-android/compare/4.15.1...4.15.2) (2026-02-16)

### Bug Fixes

* Downgrade OkHttp to v4 ([#653](https://github.com/customerio/customerio-android/issues/653)) ([8d97548](https://github.com/customerio/customerio-android/commit/8d975488d6baac398ae6a6353fc50e1f53e305a0))

## [4.15.1](https://github.com/customerio/customerio-android/compare/4.15.0...4.15.1) (2026-02-04)

### Bug Fixes

* In app improvements ([#640](https://github.com/customerio/customerio-android/issues/640)) ([2270377](https://github.com/customerio/customerio-android/commit/22703777fa43d091600e93a873908b2538185f7e))

## [4.15.0](https://github.com/customerio/customerio-android/compare/4.14.0...4.15.0) (2026-01-13)

### Features

* In-App SSE ([#636](https://github.com/customerio/customerio-android/issues/636)) ([6cba369](https://github.com/customerio/customerio-android/commit/6cba369610d4fd8c5d4fc8454ff9b7abe6c28421))

## [4.14.0](https://github.com/customerio/customerio-android/compare/4.13.0...4.14.0) (2025-11-24)

### Features

* lead capture for anonymous messages ([#634](https://github.com/customerio/customerio-android/issues/634)) ([8342099](https://github.com/customerio/customerio-android/commit/834209952352d3deb26a8dcee9cd12d1a8413f40))

## [4.13.0](https://github.com/customerio/customerio-android/compare/4.12.1...4.13.0) (2025-10-29)

### Features

* support for Android 16 ([#626](https://github.com/customerio/customerio-android/issues/626)) ([2e36d0b](https://github.com/customerio/customerio-android/commit/2e36d0bc6edd5ad89af3891821a82b9cee8d0383))

## [4.12.1](https://github.com/customerio/customerio-android/compare/4.12.0...4.12.1) (2025-10-24)

### Bug Fixes

* prevent message type crash in release builds ([#623](https://github.com/customerio/customerio-android/issues/623)) ([4fef7a8](https://github.com/customerio/customerio-android/commit/4fef7a8a5f382091d0213a00e2ec1892ba439185))

## [4.12.0](https://github.com/customerio/customerio-android/compare/4.11.0...4.12.0) (2025-10-08)

### Features

* in-app anonymous support ([#614](https://github.com/customerio/customerio-android/issues/614)) ([bfcbb80](https://github.com/customerio/customerio-android/commit/bfcbb806a8af61e7e8f8f1c2998aba85ec154dc0))

## [4.11.0](https://github.com/customerio/customerio-android/compare/4.10.2...4.11.0) (2025-10-07)

### Features

* Improve push notificaiton delivery receipts delay ([#618](https://github.com/customerio/customerio-android/issues/618)) ([ce5cdf3](https://github.com/customerio/customerio-android/commit/ce5cdf370d97825f83843bf163767e02e871c292))

## [4.10.2](https://github.com/customerio/customerio-android/compare/4.10.1...4.10.2) (2025-10-03)

### Bug Fixes

* optimize inline in-app reloading ([#611](https://github.com/customerio/customerio-android/issues/611)) ([a201c86](https://github.com/customerio/customerio-android/commit/a201c86fe78b75f84b8796f8b367de24a65566f9))

## [4.10.1](https://github.com/customerio/customerio-android/compare/4.10.0...4.10.1) (2025-08-29)

### Bug Fixes

* prevent GistModalActivity crash on early back press ([#608](https://github.com/customerio/customerio-android/issues/608)) ([ea725f0](https://github.com/customerio/customerio-android/commit/ea725f02e39b5aae5b0ca1895795f3d39de20afb))

## [4.10.0](https://github.com/customerio/customerio-android/compare/4.9.0...4.10.0) (2025-08-21)

### Features

* Align public API with other CIO SDK platforms ([#600](https://github.com/customerio/customerio-android/issues/600)) ([fedbcc9](https://github.com/customerio/customerio-android/commit/fedbcc954a254bcbc678f1091098f94d634963db))

## [4.9.0](https://github.com/customerio/customerio-android/compare/4.8.0...4.9.0) (2025-08-18)

### Features

* Added support for queue sticky sessions ([#598](https://github.com/customerio/customerio-android/issues/598)) ([4dd7639](https://github.com/customerio/customerio-android/commit/4dd7639120800d81712c0ed50656e10ed9a65d45))

## [4.8.0](https://github.com/customerio/customerio-android/compare/4.7.1...4.8.0) (2025-08-11)

### Features

* Support for Kotlin 2.1.21 ([#591](https://github.com/customerio/customerio-android/issues/591)) ([b5f94ff](https://github.com/customerio/customerio-android/commit/b5f94ff89f487dd32db07bef9d5b4f528fa77af5))

## [4.7.1](https://github.com/customerio/customerio-android/compare/4.7.0...4.7.1) (2025-07-22)

### Bug Fixes

* crash when build attributes are nullable ([#584](https://github.com/customerio/customerio-android/issues/584)) ([33a938f](https://github.com/customerio/customerio-android/commit/33a938f030b2bb4883fa5a391b1511135aebf0a0))

## [4.7.0](https://github.com/customerio/customerio-android/compare/4.6.3...4.7.0) (2025-07-16)

### Features

* Add ability to configure messaging channels for local notifications ([#582](https://github.com/customerio/customerio-android/issues/582)) ([75ac690](https://github.com/customerio/customerio-android/commit/75ac6900c21bf97e05f1808cb7524ecb4437ca5e))

## [4.6.3](https://github.com/customerio/customerio-android/compare/4.6.2...4.6.3) (2025-06-25)

### Bug Fixes

* expose inline classes for wrapper support ([#579](https://github.com/customerio/customerio-android/issues/579)) ([1459529](https://github.com/customerio/customerio-android/commit/145952954532ff65ed6e4ecd93f01c93c15b25fc))

## [4.6.2](https://github.com/customerio/customerio-android/compare/4.6.1...4.6.2) (2025-06-25)

### Bug Fixes

* Sanitize unsupported numeric values ([#569](https://github.com/customerio/customerio-android/issues/569)) ([e75a721](https://github.com/customerio/customerio-android/commit/e75a721239ff17624f963760157766a8b88d9ae6))

## [4.6.1](https://github.com/customerio/customerio-android/compare/4.6.0...4.6.1) (2025-05-29)

### Bug Fixes

* finish modal message early if sdk is not initialized ([#561](https://github.com/customerio/customerio-android/issues/561)) ([83003b5](https://github.com/customerio/customerio-android/commit/83003b53e38fdc74cc608715112d65fb502ec802))

## [4.6.0](https://github.com/customerio/customerio-android/compare/4.5.8...4.6.0) (2025-05-23)

### Features

* inline in app messages ([#557](https://github.com/customerio/customerio-android/issues/557)) ([854a8ad](https://github.com/customerio/customerio-android/commit/854a8ad0445953768de9b15964a482ee45ae1463))

## [4.5.8](https://github.com/customerio/customerio-android/compare/4.5.7...4.5.8) (2025-04-24)

### Bug Fixes

* use SDK instead of analytics for tracking in plugin ([#521](https://github.com/customerio/customerio-android/issues/521)) ([1c0b7a6](https://github.com/customerio/customerio-android/commit/1c0b7a6c7bc3b14820b9c6bab3168025206cbfbd))

## [4.5.7](https://github.com/customerio/customerio-android/compare/4.5.6...4.5.7) (2025-04-18)

### Bug Fixes

* delete old device token on token refresh ([#517](https://github.com/customerio/customerio-android/issues/517)) ([ccb9de2](https://github.com/customerio/customerio-android/commit/ccb9de27e7ad38e2569a5a9d91d9fec2cd5293ce))

## [4.5.6](https://github.com/customerio/customerio-android/compare/4.5.5...4.5.6) (2025-04-11)

### Bug Fixes

* support null handling in nested structures ([#508](https://github.com/customerio/customerio-android/issues/508)) ([bf6cb1b](https://github.com/customerio/customerio-android/commit/bf6cb1bdf62b43e4dbaade46efaca449ea296f4e))

## [4.5.5](https://github.com/customerio/customerio-android/compare/4.5.4...4.5.5) (2025-04-01)

### Bug Fixes

* screen view order ([#500](https://github.com/customerio/customerio-android/issues/500)) ([6877daf](https://github.com/customerio/customerio-android/commit/6877daf98235ce9c96a2ce4932f188efb2c33a71))

## [4.5.4](https://github.com/customerio/customerio-android/compare/4.5.3...4.5.4) (2025-04-01)

### Bug Fixes

* offline events storage sync ([#498](https://github.com/customerio/customerio-android/issues/498)) ([6f3d16f](https://github.com/customerio/customerio-android/commit/6f3d16fe01a675cfa522099230baf03650cf9c42))

## [4.5.3](https://github.com/customerio/customerio-android/compare/4.5.2...4.5.3) (2025-02-18)

### Bug Fixes

* improve push delivery tracking for Android 14 and above ([#493](https://github.com/customerio/customerio-android/issues/493)) ([ea5c7a7](https://github.com/customerio/customerio-android/commit/ea5c7a780e3c4cfd5160faf69cf0e5bd2a99fd23))

## [4.5.2](https://github.com/customerio/customerio-android/compare/4.5.1...4.5.2) (2025-01-08)

### Bug Fixes

* Fix in-app messages overlay background color being ignored from message payload ([#485](https://github.com/customerio/customerio-android/issues/485)) ([dba96e0](https://github.com/customerio/customerio-android/commit/dba96e071cc06f7bb2cf486c9145e2dfaaab376c))

## [4.5.1](https://github.com/customerio/customerio-android/compare/4.5.0...4.5.1) (2025-01-07)

### Bug Fixes

* update java sample display name ([#484](https://github.com/customerio/customerio-android/issues/484)) ([cc77bbb](https://github.com/customerio/customerio-android/commit/cc77bbbe8833263e18a4b846ab425dbfbd95a52b))

## [4.5.0](https://github.com/customerio/customerio-android/compare/4.4.1...4.5.0) (2024-12-17)

### Features

* add option to disable screen view usage ([#474](https://github.com/customerio/customerio-android/issues/474)) ([b5ea8e9](https://github.com/customerio/customerio-android/commit/b5ea8e91927c4e6a9aed8530227190d4eeaca7cc))

## [4.4.1](https://github.com/customerio/customerio-android/compare/4.4.0...4.4.1) (2024-11-29)

### Bug Fixes

* Fixes issue with legacy renderer bridge ([#469](https://github.com/customerio/customerio-android/issues/469)) ([ecd89dd](https://github.com/customerio/customerio-android/commit/ecd89ddbeb0abe9f6bac8704ee6be66410c0837c))

## [4.4.0](https://github.com/customerio/customerio-android/compare/4.3.0...4.4.0) (2024-11-13)

### Features

* support for large in-app messages ([#456](https://github.com/customerio/customerio-android/issues/456)) ([b8331bf](https://github.com/customerio/customerio-android/commit/b8331bf7cea27628ebbb4d3070a897e1073c789f))

## [4.3.0](https://github.com/customerio/customerio-android/compare/4.2.0...4.3.0) (2024-10-16)

### Features

* support for wrapper SDKs ([#442](https://github.com/customerio/customerio-android/issues/442)) ([5c70469](https://github.com/customerio/customerio-android/commit/5c70469e35479ceebba048949a6b65786d8cf355))

## [4.2.0](https://github.com/customerio/customerio-android/compare/4.1.0...4.2.0) (2024-09-11)

### Features

* in-app message revamp ([#431](https://github.com/customerio/customerio-android/issues/431)) ([682ac42](https://github.com/customerio/customerio-android/commit/682ac4221f2e118599fe75129c09f6595af5a9ff))

## [4.1.0](https://github.com/customerio/customerio-android/compare/4.0.1...4.1.0) (2024-08-09)

### Features

* public api for dismiss message ([#420](https://github.com/customerio/customerio-android/issues/420)) ([8bfc37d](https://github.com/customerio/customerio-android/commit/8bfc37dea3cbf96c5508f8aeb7f8ebe112db12ce))

## [4.0.1](https://github.com/customerio/customerio-android/compare/4.0.0...4.0.1) (2024-07-25)

### Bug Fixes

* android user agent version ([#415](https://github.com/customerio/customerio-android/issues/415)) ([1358719](https://github.com/customerio/customerio-android/commit/13587190e45d0b25c97846dc41d9cbc91e8bce48))

## [4.0.0](https://github.com/customerio/customerio-android/compare/3.11.1...4.0.0) (2024-07-24)

### ⚠ BREAKING CHANGES

* android as CDP source (#412)

### Features

* add support for automatic activity screen tracking ([#334](https://github.com/customerio/customerio-android/issues/334)) ([9d239c8](https://github.com/customerio/customerio-android/commit/9d239c895a975b7980c39e0ae0cb587cb1fb07a9))
* added track methods ([#328](https://github.com/customerio/customerio-android/issues/328)) ([81d825f](https://github.com/customerio/customerio-android/commit/81d825f0b5e6c56acf8d850057246def849b7ef4))
* android as CDP source ([#412](https://github.com/customerio/customerio-android/issues/412)) ([772b489](https://github.com/customerio/customerio-android/commit/772b4895a5d0599f6b4b375e925a012545d70cc3))
* expose public APIs to identify and clear profiles ([#322](https://github.com/customerio/customerio-android/issues/322)) ([09dea32](https://github.com/customerio/customerio-android/commit/09dea3274af83e767cfbc1d8615e7893e2156c90))
* track device with attributes ([#341](https://github.com/customerio/customerio-android/issues/341)) ([7cb17c1](https://github.com/customerio/customerio-android/commit/7cb17c1e8e7aa9f1ad8e71c01f2f80dab38ee7d9))
* track metric event ([#335](https://github.com/customerio/customerio-android/issues/335)) ([f7af4e6](https://github.com/customerio/customerio-android/commit/f7af4e6ae899cde5a28683d2e0995e65fe01ddb9))

## [3.11.1](https://github.com/customerio/customerio-android/compare/3.11.0...3.11.1) (2024-07-15)

### Bug Fixes

* remove gist pre-loading ([#393](https://github.com/customerio/customerio-android/issues/393)) ([8c8ee89](https://github.com/customerio/customerio-android/commit/8c8ee8900eeb0ef8008b8cb1b955b17fb0bd425e))

## [3.11.0](https://github.com/customerio/customerio-android/compare/3.10.0...3.11.0) (2024-06-17)

### Features

* do not show modal message if screen changes and page rule mismatches ([#355](https://github.com/customerio/customerio-android/issues/355)) ([ee756d6](https://github.com/customerio/customerio-android/commit/ee756d64a791657ec2f05cedb173a2870db923f1))

## [3.10.0](https://github.com/customerio/customerio-android/compare/3.9.2...3.10.0) (2024-04-18)


### Features

* support for android gradle plugin 8 ([#296](https://github.com/customerio/customerio-android/issues/296)) ([90b31ef](https://github.com/customerio/customerio-android/commit/90b31ef28f1c276f90526631e2784579cf5a6702))

## [3.9.2](https://github.com/customerio/customerio-android/compare/3.9.1...3.9.2) (2024-04-08)


### Bug Fixes

* added consumer rules for R8 full mode ([#298](https://github.com/customerio/customerio-android/issues/298)) ([3aa6757](https://github.com/customerio/customerio-android/commit/3aa675756266cf81de1f99adcb830079128c3584))

## [3.9.1](https://github.com/customerio/customerio-android/compare/3.9.0...3.9.1) (2024-03-21)


### Bug Fixes

* last used format for device ([#287](https://github.com/customerio/customerio-android/issues/287)) ([726667b](https://github.com/customerio/customerio-android/commit/726667ba4380b21cdf88042fe1984596f08f82f1))

## [3.9.0](https://github.com/customerio/customerio-android/compare/3.8.2...3.9.0) (2024-02-12)


### Features

* use new header to set polling interval ([#285](https://github.com/customerio/customerio-android/issues/285)) ([966c9cb](https://github.com/customerio/customerio-android/commit/966c9cbd03a896a48c120ae495847705382b82c9))

## [3.8.2](https://github.com/customerio/customerio-android/compare/3.8.1...3.8.2) (2024-01-18)


### Bug Fixes

* ensure messages are only shown once ([#281](https://github.com/customerio/customerio-android/issues/281)) ([f73e13f](https://github.com/customerio/customerio-android/commit/f73e13fddedc6fe36a6b7afd12db94014fb89014))

## [3.8.1](https://github.com/customerio/customerio-android/compare/3.8.0...3.8.1) (2023-12-06)


### Bug Fixes

* fixes a thread safety issue with currentMessage being out of sync ([#279](https://github.com/customerio/customerio-android/issues/279)) ([bb72944](https://github.com/customerio/customerio-android/commit/bb729449ad28e6b8afc1159d84c6ab63f732e526))

## [3.8.0](https://github.com/customerio/customerio-android/compare/3.7.1...3.8.0) (2023-11-14)


### Features

* improve push click behavior ([#247](https://github.com/customerio/customerio-android/issues/247)) ([bcc5318](https://github.com/customerio/customerio-android/commit/bcc5318b1ea055cfaa29d5ee35ef6ae53e340f1b))

## [3.7.1](https://github.com/customerio/customerio-android/compare/3.7.0...3.7.1) (2023-11-09)


### Bug Fixes

* add priority field to message and sorting by priority within local store ([#276](https://github.com/customerio/customerio-android/issues/276)) ([ddb0359](https://github.com/customerio/customerio-android/commit/ddb035983a9db5b5b7a711843a3dc15a8dc45a02))

## [3.7.0](https://github.com/customerio/customerio-android/compare/3.6.7...3.7.0) (2023-10-25)


### Features

* persistant in-app messages ([#269](https://github.com/customerio/customerio-android/issues/269)) ([4fcb781](https://github.com/customerio/customerio-android/commit/4fcb781a3cf1a0e3b1414a6096deac40495250eb))

## [3.6.7](https://github.com/customerio/customerio-android/compare/3.6.6...3.6.7) (2023-10-17)


### Bug Fixes

* added exception handling for when browser doesn't exist ([#271](https://github.com/customerio/customerio-android/issues/271)) ([aaddad5](https://github.com/customerio/customerio-android/commit/aaddad53281ac22c1e8a73340fcb24e7522e4648))

### [3.6.6](https://github.com/customerio/customerio-android/compare/3.6.5...3.6.6) (2023-09-15)


### Bug Fixes

* stack-overflow caused by BQ recursion ([#251](https://github.com/customerio/customerio-android/issues/251)) ([365a5b6](https://github.com/customerio/customerio-android/commit/365a5b690ed37667dfb6782629ad56743d97904d))

### [3.6.5](https://github.com/customerio/customerio-android/compare/3.6.4...3.6.5) (2023-08-23)


### Bug Fixes

* prevent concurrency issues in in-app listeners ([#246](https://github.com/customerio/customerio-android/issues/246)) ([72dafd7](https://github.com/customerio/customerio-android/commit/72dafd7e55091dbf64719fadc1cc9ff4010a00a4))

### [3.6.4](https://github.com/customerio/customerio-android/compare/3.6.3...3.6.4) (2023-07-21)


### Bug Fixes

* in-app messaging proguard rules missing ([#241](https://github.com/customerio/customerio-android/issues/241)) ([c494bb0](https://github.com/customerio/customerio-android/commit/c494bb01ed4c3a7e552e381a88b3e27264c553ba))

### [3.6.3](https://github.com/customerio/customerio-android/compare/3.6.2...3.6.3) (2023-07-14)


### Bug Fixes

* prevent empty identifier and device token ([#240](https://github.com/customerio/customerio-android/issues/240)) ([e9b5d0c](https://github.com/customerio/customerio-android/commit/e9b5d0cf74e52dde042ffc6a6412f443821d24bf))

### [3.6.2](https://github.com/customerio/customerio-android/compare/3.6.1...3.6.2) (2023-07-13)


### Bug Fixes

* duplicate classes crash on wrappers ([#239](https://github.com/customerio/customerio-android/issues/239)) ([ead2175](https://github.com/customerio/customerio-android/commit/ead217559c675b561410ea97886b4d4dfa6af2c0))

### [3.6.1](https://github.com/customerio/customerio-android/compare/3.6.0...3.6.1) (2023-07-12)


### Bug Fixes

* migrate in-app module from gist to CIO ([#221](https://github.com/customerio/customerio-android/issues/221)) ([d6fda6d](https://github.com/customerio/customerio-android/commit/d6fda6df4c81b2499039cae857a7bbd3ccccafd6))

## [3.6.0](https://github.com/customerio/customerio-android/compare/3.5.3...3.6.0) (2023-07-07)


### Features

* expose device token ([#235](https://github.com/customerio/customerio-android/issues/235)) ([deaa916](https://github.com/customerio/customerio-android/commit/deaa9164d7a9666823dfa4e6c09e3c20d6a3cfeb))

### [3.5.3](https://github.com/customerio/customerio-android/compare/3.5.2...3.5.3) (2023-07-03)


### Bug Fixes

* expose push tracking to wrapper sdks ([#227](https://github.com/customerio/customerio-android/issues/227)) ([3bc1345](https://github.com/customerio/customerio-android/commit/3bc134507f1539329a4ed015e7b0ae5a76d109e0))

### [3.5.2](https://github.com/customerio/customerio-android/compare/3.5.1...3.5.2) (2023-06-09)


### Bug Fixes

* set auto track screen to false by default ([#216](https://github.com/customerio/customerio-android/issues/216)) ([71fcf52](https://github.com/customerio/customerio-android/commit/71fcf528bb52f7d2fcc6c9cecf686927e3c9b77b))

### [3.5.1](https://github.com/customerio/customerio-android/compare/3.5.0...3.5.1) (2023-06-01)


### Bug Fixes

* improve delivered metrics ([#204](https://github.com/customerio/customerio-android/issues/204)) ([831d1d9](https://github.com/customerio/customerio-android/commit/831d1d92c7abcf861b73e1301fbed57b0945b44b))

## [3.5.0](https://github.com/customerio/customerio-android/compare/3.4.3...3.5.0) (2023-05-26)


### Features

* dismiss in-app message ([#186](https://github.com/customerio/customerio-android/issues/186)) ([89794f3](https://github.com/customerio/customerio-android/commit/89794f32ed7d8de3f699bfa5f985c179c5b3762c))

### [3.4.3](https://github.com/customerio/customerio-android/compare/3.4.2...3.4.3) (2023-05-19)


### Bug Fixes

* minor only auto update for gist ([#210](https://github.com/customerio/customerio-android/issues/210)) ([c00d50c](https://github.com/customerio/customerio-android/commit/c00d50c22e8c0e21d445d678833fc0bb81b70d0b))

### [3.4.3](https://github.com/customerio/customerio-android/compare/3.4.2...3.4.3) (2023-05-19)


### Bug Fixes

* minor only auto update for gist ([#210](https://github.com/customerio/customerio-android/issues/210)) ([c00d50c](https://github.com/customerio/customerio-android/commit/c00d50c22e8c0e21d445d678833fc0bb81b70d0b))

### [3.4.2](https://github.com/customerio/customerio-android/compare/3.4.1...3.4.2) (2023-04-22)


### Bug Fixes

* multiple Queue instances being created ([#190](https://github.com/customerio/customerio-android/issues/190)) ([406626c](https://github.com/customerio/customerio-android/commit/406626c467bb65616fd66184bc0fc5005b3b335b))

### [3.4.1](https://github.com/customerio/customerio-android/compare/3.4.0...3.4.1) (2023-04-20)


### Bug Fixes

* push opened metrics tracked on Android 12 ([#184](https://github.com/customerio/customerio-android/issues/184)) ([d2e52fa](https://github.com/customerio/customerio-android/commit/d2e52fa35be34cf0248d3c775614f487234cf8d4))

## [3.4.0](https://github.com/customerio/customerio-android/compare/3.3.2...3.4.0) (2023-04-19)


### Features

* in app click tracking ([#187](https://github.com/customerio/customerio-android/issues/187)) ([4ad1f35](https://github.com/customerio/customerio-android/commit/4ad1f35c6ba5e67f07dd78f1169ef4b9b1ed547a))

### [3.3.2](https://github.com/customerio/customerio-android/compare/3.3.1...3.3.2) (2023-03-10)


### Bug Fixes

* remove tasks from queue with 400 http response ([#177](https://github.com/customerio/customerio-android/issues/177)) ([3ed104a](https://github.com/customerio/customerio-android/commit/3ed104a65be9cb673e4ab694335adef5d0047b8d))

### [3.3.1](https://github.com/customerio/customerio-android/compare/3.3.0...3.3.1) (2023-03-07)


### Bug Fixes

* prevent crash for file not found exception ([#178](https://github.com/customerio/customerio-android/issues/178)) ([be8a2d9](https://github.com/customerio/customerio-android/commit/be8a2d9776114a2b8b86c6972c29dc6aec5e02f1))

## [3.3.0](https://github.com/customerio/customerio-android/compare/3.2.0...3.3.0) (2023-02-22)


### Features

* add setting a in-app event listener ([#147](https://github.com/customerio/customerio-android/issues/147)) ([5fd9559](https://github.com/customerio/customerio-android/commit/5fd95590788b518c3fddcea60795c04e128c49a7))
* in-app feature no longer requires orgId ([#163](https://github.com/customerio/customerio-android/issues/163)) ([fc2a08e](https://github.com/customerio/customerio-android/commit/fc2a08eda19a2f6387790aec442512fb115e0ea0))


### Bug Fixes

* image not shown when image url in notification payload ([#172](https://github.com/customerio/customerio-android/issues/172)) ([0abdc85](https://github.com/customerio/customerio-android/commit/0abdc85ba5213f758e03a378d9374b89dd28d335))
* moved shared wrapper code ([#158](https://github.com/customerio/customerio-android/issues/158)) ([51af98f](https://github.com/customerio/customerio-android/commit/51af98f13ec1ab26fbd2bbc160a817eb19ccb080))
* remove currentRoute parameter in in-app event listener ([#159](https://github.com/customerio/customerio-android/issues/159)) ([688e4a5](https://github.com/customerio/customerio-android/commit/688e4a53a031b02a1ef81b61e328b1a35cd77381))
* rename in app listener keys ([#164](https://github.com/customerio/customerio-android/issues/164)) ([f540eaf](https://github.com/customerio/customerio-android/commit/f540eaf10310ab97e57912fe5382f39319a565af))
* set gist dependency to use latest 3.X.Y version ([#170](https://github.com/customerio/customerio-android/issues/170)) ([a019c36](https://github.com/customerio/customerio-android/commit/a019c36cc1fd37e6180170d2d5f703e2ac8c48e8))
* set gist user token incase identifier exists ([#162](https://github.com/customerio/customerio-android/issues/162)) ([44cc4d1](https://github.com/customerio/customerio-android/commit/44cc4d11fc11a2e96fcdc0fa1b83f012fb25fbd5))
* update CustomerIOFirebaseMessagingService to open ([#174](https://github.com/customerio/customerio-android/issues/174)) ([edce7f5](https://github.com/customerio/customerio-android/commit/edce7f5b640a76b1fdfa029b9b0dabea281c677c))
* upgrade dependencies ([#146](https://github.com/customerio/customerio-android/issues/146)) ([6da8b8d](https://github.com/customerio/customerio-android/commit/6da8b8d3d16fa1c9c0acdb6012271a2252b30951))
* use maven style dependency range syntax ([#171](https://github.com/customerio/customerio-android/issues/171)) ([ba83214](https://github.com/customerio/customerio-android/commit/ba83214ec1218b36bc824ddca355a6fd5041b65e))

## [3.3.0-beta.5](https://github.com/customerio/customerio-android/compare/3.3.0-beta.4...3.3.0-beta.5) (2023-02-22)


### Bug Fixes

* update CustomerIOFirebaseMessagingService to open ([#174](https://github.com/customerio/customerio-android/issues/174)) ([edce7f5](https://github.com/customerio/customerio-android/commit/edce7f5b640a76b1fdfa029b9b0dabea281c677c))

## [3.3.0-beta.4](https://github.com/customerio/customerio-android/compare/3.3.0-beta.3...3.3.0-beta.4) (2023-02-17)


### Bug Fixes

* image not shown when image url in notification payload ([#172](https://github.com/customerio/customerio-android/issues/172)) ([0abdc85](https://github.com/customerio/customerio-android/commit/0abdc85ba5213f758e03a378d9374b89dd28d335))

## [3.3.0-beta.3](https://github.com/customerio/customerio-android/compare/3.3.0-beta.2...3.3.0-beta.3) (2023-02-16)


### Bug Fixes

* use maven style dependency range syntax ([#171](https://github.com/customerio/customerio-android/issues/171)) ([ba83214](https://github.com/customerio/customerio-android/commit/ba83214ec1218b36bc824ddca355a6fd5041b65e))

## [3.3.0-beta.2](https://github.com/customerio/customerio-android/compare/3.3.0-beta.1...3.3.0-beta.2) (2023-02-16)


### Bug Fixes

* set gist dependency to use latest 3.X.Y version ([#170](https://github.com/customerio/customerio-android/issues/170)) ([a019c36](https://github.com/customerio/customerio-android/commit/a019c36cc1fd37e6180170d2d5f703e2ac8c48e8))

## [3.3.0-beta.1](https://github.com/customerio/customerio-android/compare/3.2.0...3.3.0-beta.1) (2023-02-07)


### Features

* add setting a in-app event listener ([#147](https://github.com/customerio/customerio-android/issues/147)) ([5fd9559](https://github.com/customerio/customerio-android/commit/5fd95590788b518c3fddcea60795c04e128c49a7))
* in-app feature no longer requires orgId ([#163](https://github.com/customerio/customerio-android/issues/163)) ([fc2a08e](https://github.com/customerio/customerio-android/commit/fc2a08eda19a2f6387790aec442512fb115e0ea0))


### Bug Fixes

* moved shared wrapper code ([#158](https://github.com/customerio/customerio-android/issues/158)) ([51af98f](https://github.com/customerio/customerio-android/commit/51af98f13ec1ab26fbd2bbc160a817eb19ccb080))
* remove currentRoute parameter in in-app event listener ([#159](https://github.com/customerio/customerio-android/issues/159)) ([688e4a5](https://github.com/customerio/customerio-android/commit/688e4a53a031b02a1ef81b61e328b1a35cd77381))
* rename in app listener keys ([#164](https://github.com/customerio/customerio-android/issues/164)) ([f540eaf](https://github.com/customerio/customerio-android/commit/f540eaf10310ab97e57912fe5382f39319a565af))
* set gist user token incase identifier exists ([#162](https://github.com/customerio/customerio-android/issues/162)) ([44cc4d1](https://github.com/customerio/customerio-android/commit/44cc4d11fc11a2e96fcdc0fa1b83f012fb25fbd5))
* upgrade dependencies ([#146](https://github.com/customerio/customerio-android/issues/146)) ([6da8b8d](https://github.com/customerio/customerio-android/commit/6da8b8d3d16fa1c9c0acdb6012271a2252b30951))

## [3.3.0-alpha.1](https://github.com/customerio/customerio-android/compare/3.2.0...3.3.0-alpha.1) (2023-02-06)


### Features

* add setting a in-app event listener ([#147](https://github.com/customerio/customerio-android/issues/147)) ([5fd9559](https://github.com/customerio/customerio-android/commit/5fd95590788b518c3fddcea60795c04e128c49a7))
* in-app feature no longer requires orgId ([#163](https://github.com/customerio/customerio-android/issues/163)) ([fc2a08e](https://github.com/customerio/customerio-android/commit/fc2a08eda19a2f6387790aec442512fb115e0ea0))


### Bug Fixes

* moved shared wrapper code ([#158](https://github.com/customerio/customerio-android/issues/158)) ([51af98f](https://github.com/customerio/customerio-android/commit/51af98f13ec1ab26fbd2bbc160a817eb19ccb080))
* remove currentRoute parameter in in-app event listener ([#159](https://github.com/customerio/customerio-android/issues/159)) ([688e4a5](https://github.com/customerio/customerio-android/commit/688e4a53a031b02a1ef81b61e328b1a35cd77381))
* rename in app listener keys ([#164](https://github.com/customerio/customerio-android/issues/164)) ([f540eaf](https://github.com/customerio/customerio-android/commit/f540eaf10310ab97e57912fe5382f39319a565af))
* set gist user token incase identifier exists ([#162](https://github.com/customerio/customerio-android/issues/162)) ([44cc4d1](https://github.com/customerio/customerio-android/commit/44cc4d11fc11a2e96fcdc0fa1b83f012fb25fbd5))
* upgrade dependencies ([#146](https://github.com/customerio/customerio-android/issues/146)) ([6da8b8d](https://github.com/customerio/customerio-android/commit/6da8b8d3d16fa1c9c0acdb6012271a2252b30951))

## [3.2.0](https://github.com/customerio/customerio-android/compare/3.1.1...3.2.0) (2023-02-02)


### Features

* sdk initialization re-architecture ([9e21960](https://github.com/customerio/customerio-android/commit/9e219600c45554425841d55c8ccc97891514141f))


### Bug Fixes

* cio sdk version attribute using client value ([bb90f35](https://github.com/customerio/customerio-android/commit/bb90f35061a44c1adc2ed68ed90dfa7e1860f2a4))
* user agent client support in preferences repo ([454a18e](https://github.com/customerio/customerio-android/commit/454a18eec3c4716cb809db6c91d505fa21ba5350))

## [3.2.0-beta.1](https://github.com/customerio/customerio-android/compare/3.1.1...3.2.0-beta.1) (2023-02-02)


### Features

* sdk initialization re-architecture ([9e21960](https://github.com/customerio/customerio-android/commit/9e219600c45554425841d55c8ccc97891514141f))


### Bug Fixes

* cio sdk version attribute using client value ([bb90f35](https://github.com/customerio/customerio-android/commit/bb90f35061a44c1adc2ed68ed90dfa7e1860f2a4))
* user agent client support in preferences repo ([454a18e](https://github.com/customerio/customerio-android/commit/454a18eec3c4716cb809db6c91d505fa21ba5350))

## [3.2.0-alpha.2](https://github.com/customerio/customerio-android/compare/3.2.0-alpha.1...3.2.0-alpha.2) (2022-11-30)


### Bug Fixes

* in-app messages instant delivery ([#150](https://github.com/customerio/customerio-android/issues/150)) ([a6dcf3c](https://github.com/customerio/customerio-android/commit/a6dcf3c190d25cc7052aa3e749b6258beafed1f7))

### [3.1.1](https://github.com/customerio/customerio-android/compare/3.1.0...3.1.1) (2022-11-28)


### Bug Fixes

* in-app messages instant delivery ([#150](https://github.com/customerio/customerio-android/issues/150)) ([a6dcf3c](https://github.com/customerio/customerio-android/commit/a6dcf3c190d25cc7052aa3e749b6258beafed1f7))

## [3.2.0-alpha.1](https://github.com/customerio/customerio-android/compare/3.1.0...3.2.0-alpha.1) (2022-11-17)


### Features

* sdk initialization re-architecture ([9e21960](https://github.com/customerio/customerio-android/commit/9e219600c45554425841d55c8ccc97891514141f))


### Bug Fixes

* cio sdk version attribute using client value ([bb90f35](https://github.com/customerio/customerio-android/commit/bb90f35061a44c1adc2ed68ed90dfa7e1860f2a4))
* user agent client support in preferences repo ([454a18e](https://github.com/customerio/customerio-android/commit/454a18eec3c4716cb809db6c91d505fa21ba5350))

## [3.1.0](https://github.com/customerio/customerio-android/compare/3.0.0...3.1.0) (2022-10-17)


### Features

* added shared instance for independent components ([70fa8cd](https://github.com/customerio/customerio-android/commit/70fa8cd69079c94cd20d5e9bc02e563796c5e52a))
* added support to modify notification small icon ([b93c2dc](https://github.com/customerio/customerio-android/commit/b93c2dc653c32d58da83e4a01afffef01b0fbfd1))


### Bug Fixes

* in-app messages stop delivering ([4027502](https://github.com/customerio/customerio-android/commit/40275020b73748864fab504234057170bd5b5561))
* in-app system link causes app reopen ([6349081](https://github.com/customerio/customerio-android/commit/6349081c74bf595b06dd1157a382c6c4b884ac55))
* updated json adapter usage to safe parsing ([f72280b](https://github.com/customerio/customerio-android/commit/f72280b3435be18274d81aee71303ae6ca9fda01))

## [3.1.0-beta.1](https://github.com/customerio/customerio-android/compare/3.0.0...3.1.0-beta.1) (2022-10-17)


### Features

* added shared instance for independent components ([70fa8cd](https://github.com/customerio/customerio-android/commit/70fa8cd69079c94cd20d5e9bc02e563796c5e52a))
* added support to modify notification small icon ([b93c2dc](https://github.com/customerio/customerio-android/commit/b93c2dc653c32d58da83e4a01afffef01b0fbfd1))


### Bug Fixes

* in-app messages stop delivering ([4027502](https://github.com/customerio/customerio-android/commit/40275020b73748864fab504234057170bd5b5561))
* in-app system link causes app reopen ([6349081](https://github.com/customerio/customerio-android/commit/6349081c74bf595b06dd1157a382c6c4b884ac55))
* updated json adapter usage to safe parsing ([f72280b](https://github.com/customerio/customerio-android/commit/f72280b3435be18274d81aee71303ae6ca9fda01))

## [3.1.0-alpha.2](https://github.com/customerio/customerio-android/compare/3.1.0-alpha.1...3.1.0-alpha.2) (2022-10-17)


### Bug Fixes

* in-app system link causes app reopen ([6349081](https://github.com/customerio/customerio-android/commit/6349081c74bf595b06dd1157a382c6c4b884ac55))

## [3.1.0-alpha.1](https://github.com/customerio/customerio-android/compare/3.0.0...3.1.0-alpha.1) (2022-10-10)


### Features

* added shared instance for independent components ([70fa8cd](https://github.com/customerio/customerio-android/commit/70fa8cd69079c94cd20d5e9bc02e563796c5e52a))
* added support to modify notification small icon ([b93c2dc](https://github.com/customerio/customerio-android/commit/b93c2dc653c32d58da83e4a01afffef01b0fbfd1))


### Bug Fixes

* in-app messages stop delivering ([4027502](https://github.com/customerio/customerio-android/commit/40275020b73748864fab504234057170bd5b5561))
* updated json adapter usage to safe parsing ([f72280b](https://github.com/customerio/customerio-android/commit/f72280b3435be18274d81aee71303ae6ca9fda01))

## [3.0.0](https://github.com/customerio/customerio-android/compare/2.1.1...3.0.0) (2022-10-05)


### ⚠ BREAKING CHANGES

* android 12 deep link fix

### Features

* added option to customize push notification from app ([68010f8](https://github.com/customerio/customerio-android/commit/68010f84e39872dc5b0d8cfffda8f169efeaa472))
* changes for react native package ([2f20ac3](https://github.com/customerio/customerio-android/commit/2f20ac3dd1c1ba6be215d5206b22c143e37efe94))
* in app sdk ([1036c80](https://github.com/customerio/customerio-android/commit/1036c8030259eaef1472e8c004636aee02d1af8a))
* updated client to support react native user agent ([7588526](https://github.com/customerio/customerio-android/commit/7588526bef0e7bfc130b1b5a2cc8fd915bff3483))


### Bug Fixes

* android 12 deep link fix ([fd7ae28](https://github.com/customerio/customerio-android/commit/fd7ae288a9c85d8ba397419e1d20f58883f83020))
* version bump for gist sdk to resolve messaging not showing bug ([05dad42](https://github.com/customerio/customerio-android/commit/05dad421fc938431e459daadd6a83b6cc3b9d33e))

## [3.0.0-beta.2](https://github.com/customerio/customerio-android/compare/3.0.0-beta.1...3.0.0-beta.2) (2022-10-04)


### Bug Fixes

* version bump for gist sdk to resolve messaging not showing bug ([05dad42](https://github.com/customerio/customerio-android/commit/05dad421fc938431e459daadd6a83b6cc3b9d33e))

## [3.0.0-beta.1](https://github.com/customerio/customerio-android/compare/2.1.1...3.0.0-beta.1) (2022-09-01)


### ⚠ BREAKING CHANGES

* android 12 deep link fix

### Features

* added option to customize push notification from app ([68010f8](https://github.com/customerio/customerio-android/commit/68010f84e39872dc5b0d8cfffda8f169efeaa472))
* changes for react native package ([2f20ac3](https://github.com/customerio/customerio-android/commit/2f20ac3dd1c1ba6be215d5206b22c143e37efe94))
* in app sdk ([1036c80](https://github.com/customerio/customerio-android/commit/1036c8030259eaef1472e8c004636aee02d1af8a))
* updated client to support react native user agent ([7588526](https://github.com/customerio/customerio-android/commit/7588526bef0e7bfc130b1b5a2cc8fd915bff3483))


### Bug Fixes

* android 12 deep link fix ([fd7ae28](https://github.com/customerio/customerio-android/commit/fd7ae288a9c85d8ba397419e1d20f58883f83020))

## [3.0.0-alpha.2](https://github.com/customerio/customerio-android/compare/3.0.0-alpha.1...3.0.0-alpha.2) (2022-08-26)


### Features

* added option to customize push notification from app ([68010f8](https://github.com/customerio/customerio-android/commit/68010f84e39872dc5b0d8cfffda8f169efeaa472))
* updated client to support react native user agent ([7588526](https://github.com/customerio/customerio-android/commit/7588526bef0e7bfc130b1b5a2cc8fd915bff3483))

## [3.0.0-alpha.1](https://github.com/customerio/customerio-android/compare/2.2.0-alpha.1...3.0.0-alpha.1) (2022-08-12)


### ⚠ BREAKING CHANGES

* android 12 deep link fix

### Features

* changes for react native package ([2f20ac3](https://github.com/customerio/customerio-android/commit/2f20ac3dd1c1ba6be215d5206b22c143e37efe94))


### Bug Fixes

* android 12 deep link fix ([fd7ae28](https://github.com/customerio/customerio-android/commit/fd7ae288a9c85d8ba397419e1d20f58883f83020))

## [2.2.0-alpha.1](https://github.com/customerio/customerio-android/compare/2.1.1...2.2.0-alpha.1) (2022-08-03)


### Features

* in app sdk ([1036c80](https://github.com/customerio/customerio-android/commit/1036c8030259eaef1472e8c004636aee02d1af8a))

### [2.1.1](https://github.com/customerio/customerio-android/compare/2.1.0...2.1.1) (2022-08-01)


### Bug Fixes

* parsing exception for expired tasks ([440bb13](https://github.com/customerio/customerio-android/commit/440bb134a4a234f2bc15354dc0ad6ca90a1b5da8))

## [2.1.0](https://github.com/customerio/customerio-android/compare/2.0.1...2.1.0) (2022-08-01)


### Features

* delete expired background queue tasks ([8dca8b7](https://github.com/customerio/customerio-android/commit/8dca8b719f634d06c86628f154b2ff45d1bd6c79))


### Bug Fixes

* deploy code script commands ([#124](https://github.com/customerio/customerio-android/issues/124)) ([fe817d1](https://github.com/customerio/customerio-android/commit/fe817d10ee00ec5694d3b3e2caa8658c7cc9a1b1))

## [2.1.0-beta.1](https://github.com/customerio/customerio-android/compare/2.0.1...2.1.0-beta.1) (2022-08-01)


### Features

* delete expired background queue tasks ([8dca8b7](https://github.com/customerio/customerio-android/commit/8dca8b719f634d06c86628f154b2ff45d1bd6c79))


### Bug Fixes

* deploy code script commands ([#124](https://github.com/customerio/customerio-android/issues/124)) ([fe817d1](https://github.com/customerio/customerio-android/commit/fe817d10ee00ec5694d3b3e2caa8658c7cc9a1b1))

## [2.1.0-alpha.2](https://github.com/customerio/customerio-android/compare/2.1.0-alpha.1...2.1.0-alpha.2) (2022-07-25)


### Bug Fixes

* deploy code script commands ([#124](https://github.com/customerio/customerio-android/issues/124)) ([fe817d1](https://github.com/customerio/customerio-android/commit/fe817d10ee00ec5694d3b3e2caa8658c7cc9a1b1))

## [2.1.0-alpha.1](https://github.com/customerio/customerio-android/compare/2.0.1...2.1.0-alpha.1) (2022-07-25)


### Features

* delete expired background queue tasks ([8dca8b7](https://github.com/customerio/customerio-android/commit/8dca8b719f634d06c86628f154b2ff45d1bd6c79))

### [2.0.1](https://github.com/customerio/customerio-android/compare/2.0.0...2.0.1) (2022-06-13)


### Bug Fixes

* track opens fcm notification payload ([ab3cd18](https://github.com/customerio/customerio-android/commit/ab3cd18416463935ad6c09c869bc1e895d08a4b2))

## [2.0.0](https://github.com/customerio/customerio-android/compare/1.0.5...2.0.0) (2022-06-01)


### ⚠ BREAKING CHANGES

* get current FCM token on SDK startup
* register device attributes when set
* create background queue to make API synchronous

### Features

* add device and profile attribute setters ([789f09f](https://github.com/customerio/customerio-android/commit/789f09f0c58e21cb3200ad933a269c40e9f530dc))
* add device_manufacturer device attribute ([6a60f39](https://github.com/customerio/customerio-android/commit/6a60f3900c08e9e2bccc2fc76986dc4b66123c95))
* added support for custom track url ([b61a64b](https://github.com/customerio/customerio-android/commit/b61a64b1f17c6b7d98ec1a743ffd07bef6819a4f))
* added support for device attributes ([#71](https://github.com/customerio/customerio-android/issues/71)) ([5fedf26](https://github.com/customerio/customerio-android/commit/5fedf26f251259601ab89c15b5cd691361c30e9d))
* create background queue to make API synchronous ([2524460](https://github.com/customerio/customerio-android/commit/2524460e84531150b61647acc0d5156cd9a4b3b9))
* get current FCM token on SDK startup ([dda443d](https://github.com/customerio/customerio-android/commit/dda443d5f5d1f92edafe7e2f19a3e948d4d5d8f5))
* register device attributes when set ([0f5159e](https://github.com/customerio/customerio-android/commit/0f5159ef5848b6bcd7641351bae90e2938ee5677))
* set log level via SDK config ([81eea4e](https://github.com/customerio/customerio-android/commit/81eea4e00c518499f0de8052ec31aa87dd0ee31c))
* support for custom device attributes and config ([#77](https://github.com/customerio/customerio-android/issues/77)) ([a7dbaba](https://github.com/customerio/customerio-android/commit/a7dbaba4d82e5e7378f590425ee8b911072036a8))


### Bug Fixes

* added java compatibility in public constructors and methods ([acdec46](https://github.com/customerio/customerio-android/commit/acdec46cece2e3dc44186bc7ff3c690bf48830dc))
* added support for big decimal ([#56](https://github.com/customerio/customerio-android/issues/56)) ([58c791b](https://github.com/customerio/customerio-android/commit/58c791b8a6c9df91506cf75064622a399ca9a8d0))
* code cleanup ([c651ee6](https://github.com/customerio/customerio-android/commit/c651ee62e1a7698e4efad0376aab5710655a2e2f))
* delete device token when clear identify ([72f9753](https://github.com/customerio/customerio-android/commit/72f9753a721ea9de80cb63edf036f1daaf66f9ca))
* events are tracked to identified customer ([71634ed](https://github.com/customerio/customerio-android/commit/71634edf4c36538d459f8140c0c05a426b4f21b2))
* queue attempts to run all tasks on each run ([e180dea](https://github.com/customerio/customerio-android/commit/e180dea2e4fd8c334b0fe24185c179f42d6e8027))
* register device tokens http request ([b1c6872](https://github.com/customerio/customerio-android/commit/b1c68724ccb5218bfcd3e8b25743e309ddf83b26))

## [2.0.0-beta.1](https://github.com/customerio/customerio-android/compare/1.0.5...2.0.0-beta.1) (2022-05-13)


### ⚠ BREAKING CHANGES

* get current FCM token on SDK startup
* register device attributes when set
* create background queue to make API synchronous

### Features

* add device and profile attribute setters ([789f09f](https://github.com/customerio/customerio-android/commit/789f09f0c58e21cb3200ad933a269c40e9f530dc))
* add device_manufacturer device attribute ([6a60f39](https://github.com/customerio/customerio-android/commit/6a60f3900c08e9e2bccc2fc76986dc4b66123c95))
* added support for custom track url ([b61a64b](https://github.com/customerio/customerio-android/commit/b61a64b1f17c6b7d98ec1a743ffd07bef6819a4f))
* added support for device attributes ([#71](https://github.com/customerio/customerio-android/issues/71)) ([5fedf26](https://github.com/customerio/customerio-android/commit/5fedf26f251259601ab89c15b5cd691361c30e9d))
* create background queue to make API synchronous ([2524460](https://github.com/customerio/customerio-android/commit/2524460e84531150b61647acc0d5156cd9a4b3b9))
* get current FCM token on SDK startup ([dda443d](https://github.com/customerio/customerio-android/commit/dda443d5f5d1f92edafe7e2f19a3e948d4d5d8f5))
* register device attributes when set ([0f5159e](https://github.com/customerio/customerio-android/commit/0f5159ef5848b6bcd7641351bae90e2938ee5677))
* set log level via SDK config ([81eea4e](https://github.com/customerio/customerio-android/commit/81eea4e00c518499f0de8052ec31aa87dd0ee31c))
* support for custom device attributes and config ([#77](https://github.com/customerio/customerio-android/issues/77)) ([a7dbaba](https://github.com/customerio/customerio-android/commit/a7dbaba4d82e5e7378f590425ee8b911072036a8))


### Bug Fixes

* added java compatibility in public constructors and methods ([acdec46](https://github.com/customerio/customerio-android/commit/acdec46cece2e3dc44186bc7ff3c690bf48830dc))
* added support for big decimal ([#56](https://github.com/customerio/customerio-android/issues/56)) ([58c791b](https://github.com/customerio/customerio-android/commit/58c791b8a6c9df91506cf75064622a399ca9a8d0))
* code cleanup ([c651ee6](https://github.com/customerio/customerio-android/commit/c651ee62e1a7698e4efad0376aab5710655a2e2f))
* delete device token when clear identify ([72f9753](https://github.com/customerio/customerio-android/commit/72f9753a721ea9de80cb63edf036f1daaf66f9ca))
* events are tracked to identified customer ([71634ed](https://github.com/customerio/customerio-android/commit/71634edf4c36538d459f8140c0c05a426b4f21b2))
* queue attempts to run all tasks on each run ([e180dea](https://github.com/customerio/customerio-android/commit/e180dea2e4fd8c334b0fe24185c179f42d6e8027))
* register device tokens http request ([b1c6872](https://github.com/customerio/customerio-android/commit/b1c68724ccb5218bfcd3e8b25743e309ddf83b26))

## [2.0.0-alpha.4](https://github.com/customerio/customerio-android/compare/2.0.0-alpha.3...2.0.0-alpha.4) (2022-05-13)


### Bug Fixes

* added alternative route to fetch screen name for automatic tracking ([#92](https://github.com/customerio/customerio-android/issues/92)) ([37a20b5](https://github.com/customerio/customerio-android/commit/37a20b59da8778e9eba3baf067c9276ca878806d))
* delete device token when clear identify ([72f9753](https://github.com/customerio/customerio-android/commit/72f9753a721ea9de80cb63edf036f1daaf66f9ca))

## [2.0.0-alpha.3](https://github.com/customerio/customerio-android/compare/2.0.0-alpha.2...2.0.0-alpha.3) (2022-05-11)


### ⚠ BREAKING CHANGES

* get current FCM token on SDK startup
* register device attributes when set

### Features

* add device and profile attribute setters ([789f09f](https://github.com/customerio/customerio-android/commit/789f09f0c58e21cb3200ad933a269c40e9f530dc))
* added support for custom track url ([b61a64b](https://github.com/customerio/customerio-android/commit/b61a64b1f17c6b7d98ec1a743ffd07bef6819a4f))
* get current FCM token on SDK startup ([dda443d](https://github.com/customerio/customerio-android/commit/dda443d5f5d1f92edafe7e2f19a3e948d4d5d8f5))
* register device attributes when set ([0f5159e](https://github.com/customerio/customerio-android/commit/0f5159ef5848b6bcd7641351bae90e2938ee5677))
* set log level via SDK config ([81eea4e](https://github.com/customerio/customerio-android/commit/81eea4e00c518499f0de8052ec31aa87dd0ee31c))


### Bug Fixes

* queue attempts to run all tasks on each run ([e180dea](https://github.com/customerio/customerio-android/commit/e180dea2e4fd8c334b0fe24185c179f42d6e8027))

## [2.0.0-alpha.2](https://github.com/customerio/customerio-android/compare/2.0.0-alpha.1...2.0.0-alpha.2) (2022-05-02)


### Bug Fixes

* events are tracked to identified customer ([71634ed](https://github.com/customerio/customerio-android/commit/71634edf4c36538d459f8140c0c05a426b4f21b2))
* register device tokens http request ([b1c6872](https://github.com/customerio/customerio-android/commit/b1c68724ccb5218bfcd3e8b25743e309ddf83b26))

## [1.0.5](https://github.com/customerio/customerio-android/compare/1.0.4...1.0.5) (2022-04-30)


### Bug Fixes

* added alternative route to fetch screen name for automatic tracking ([#92](https://github.com/customerio/customerio-android/issues/92)) ([37a20b5](https://github.com/customerio/customerio-android/commit/37a20b59da8778e9eba3baf067c9276ca878806d))

## [2.0.0-alpha.1](https://github.com/customerio/customerio-android/compare/1.1.0-alpha.3...2.0.0-alpha.1) (2022-04-20)


### ⚠ BREAKING CHANGES

* create background queue to make API synchronous

### Features

* create background queue to make API synchronous ([2524460](https://github.com/customerio/customerio-android/commit/2524460e84531150b61647acc0d5156cd9a4b3b9))

## [1.1.0-alpha.3](https://github.com/customerio/customerio-android/compare/1.1.0-alpha.2...1.1.0-alpha.3) (2022-04-19)


### Features

* add device_manufacturer device attribute ([6a60f39](https://github.com/customerio/customerio-android/commit/6a60f3900c08e9e2bccc2fc76986dc4b66123c95))

## [1.1.0-alpha.2](https://github.com/customerio/customerio-android/compare/1.1.0-alpha.1...1.1.0-alpha.2) (2022-03-25)


### Features

* support for custom device attributes and config ([#77](https://github.com/customerio/customerio-android/issues/77)) ([a7dbaba](https://github.com/customerio/customerio-android/commit/a7dbaba4d82e5e7378f590425ee8b911072036a8))


### Bug Fixes

* added java compatibility in public constructors and methods ([2bb73be](https://github.com/customerio/customerio-android/commit/2bb73be50dd66ef7e308d587b19daaf66c7e0968))
* allow http requests in host app ([#74](https://github.com/customerio/customerio-android/issues/74)) ([1035648](https://github.com/customerio/customerio-android/commit/103564882df611e956a54cba0c2635acd3f1997a))
* code cleanup ([c651ee6](https://github.com/customerio/customerio-android/commit/c651ee62e1a7698e4efad0376aab5710655a2e2f))
* crash using invalid characters in HTTP header ([#75](https://github.com/customerio/customerio-android/issues/75)) ([81a065e](https://github.com/customerio/customerio-android/commit/81a065ee44e1df58b3009287966e913f2888a6e1))

## [1.1.0-alpha.1](https://github.com/customerio/customerio-android/compare/1.0.1...1.1.0-alpha.1) (2022-03-21)


### Features

* added support for device attributes ([#71](https://github.com/customerio/customerio-android/issues/71)) ([5fedf26](https://github.com/customerio/customerio-android/commit/5fedf26f251259601ab89c15b5cd691361c30e9d))
* support for custom device attributes and config ([#77](https://github.com/customerio/customerio-android/issues/77)) ([a7dbaba](https://github.com/customerio/customerio-android/commit/a7dbaba4d82e5e7378f590425ee8b911072036a8))


### Bug Fixes

* added java compatibility in public constructors and methods ([acdec46](https://github.com/customerio/customerio-android/commit/acdec46cece2e3dc44186bc7ff3c690bf48830dc))
* added support for big decimal ([#56](https://github.com/customerio/customerio-android/issues/56)) ([58c791b](https://github.com/customerio/customerio-android/commit/58c791b8a6c9df91506cf75064622a399ca9a8d0))

## [1.0.4](https://github.com/customerio/customerio-android/compare/1.0.3...1.0.4) (2022-03-21)


### Bug Fixes

* crash using invalid characters in HTTP header ([#75](https://github.com/customerio/customerio-android/issues/75)) ([81a065e](https://github.com/customerio/customerio-android/commit/81a065ee44e1df58b3009287966e913f2888a6e1))

## [1.0.3](https://github.com/customerio/customerio-android/compare/1.0.2...1.0.3) (2022-03-15)


### Bug Fixes

* allow http requests in host app ([#74](https://github.com/customerio/customerio-android/issues/74)) ([1035648](https://github.com/customerio/customerio-android/commit/103564882df611e956a54cba0c2635acd3f1997a))

## [1.0.2](https://github.com/customerio/customerio-android/compare/1.0.1...1.0.2) (2022-03-11)


### Bug Fixes

* added java compatibility in public constructors and methods ([2bb73be](https://github.com/customerio/customerio-android/commit/2bb73be50dd66ef7e308d587b19daaf66c7e0968))

## [1.0.1](https://github.com/customerio/customerio-android/compare/1.0.0...1.0.1) (2022-01-25)


### Bug Fixes

* number parsing coverts to double ([#57](https://github.com/customerio/customerio-android/issues/57)) ([72a80fe](https://github.com/customerio/customerio-android/commit/72a80fe38932a199dda68b3fcbfd10b3d025f450))

## [1.0.1-beta.1](https://github.com/customerio/customerio-android/compare/1.0.0...1.0.1-beta.1) (2022-01-21)


### Bug Fixes

* number parsing coverts to double ([#57](https://github.com/customerio/customerio-android/issues/57)) ([72a80fe](https://github.com/customerio/customerio-android/commit/72a80fe38932a199dda68b3fcbfd10b3d025f450))

# 1.0.0 (2022-01-19)


### Bug Fixes

* pro-guarding removal of enums  ([#39](https://github.com/customerio/customerio-android/issues/39)) ([dd27d35](https://github.com/customerio/customerio-android/commit/dd27d3567172b5c8b1e0bdd989126afa8f290541))
* timestamp conversion issue ([#37](https://github.com/customerio/customerio-android/issues/37)) ([d986f54](https://github.com/customerio/customerio-android/commit/d986f546c9200fd5477de719db2e6b804fe9308f))
* updated host endpoints ([#53](https://github.com/customerio/customerio-android/issues/53)) ([efe2b9e](https://github.com/customerio/customerio-android/commit/efe2b9e36e0fe86abd9666f2d3af4fb84eadcdfb))
* user agent ([#42](https://github.com/customerio/customerio-android/issues/42)) ([37af83e](https://github.com/customerio/customerio-android/commit/37af83ed0f73d4123354f2cf8d68befbd172c8f8))


### Features

* automatic screen tracking ([#52](https://github.com/customerio/customerio-android/issues/52)) ([8f95ebb](https://github.com/customerio/customerio-android/commit/8f95ebb59a1dbb94060a44a3db21b8bd2bac5723))
* event tracking, identify customer ([#29](https://github.com/customerio/customerio-android/issues/29)) ([5181268](https://github.com/customerio/customerio-android/commit/51812682a79154b9fdc38ac604fb0cc2c4c74156))
* manual screen tracking ([#51](https://github.com/customerio/customerio-android/issues/51)) ([213a278](https://github.com/customerio/customerio-android/commit/213a278e668f0e26ffef5983d6357b5370f96ad2))
* Push notification  ([#31](https://github.com/customerio/customerio-android/issues/31)) ([c639802](https://github.com/customerio/customerio-android/commit/c639802a44ea442212c65155efeb470f7c6ac64e))
* Rich push support  ([#34](https://github.com/customerio/customerio-android/issues/34)) ([2480127](https://github.com/customerio/customerio-android/commit/2480127f976f01f91c3d75f55ffc2589a2b58f59))

# [1.0.0-beta.2](https://github.com/customerio/customerio-android/compare/1.0.0-beta.1...1.0.0-beta.2) (2022-01-18)


### Bug Fixes

* updated host endpoints ([#53](https://github.com/customerio/customerio-android/issues/53)) ([efe2b9e](https://github.com/customerio/customerio-android/commit/efe2b9e36e0fe86abd9666f2d3af4fb84eadcdfb))

# [1.0.0-alpha.9](https://github.com/customerio/customerio-android/compare/1.0.0-alpha.8...1.0.0-alpha.9) (2022-01-14)


### Bug Fixes

* updated host endpoints ([#53](https://github.com/customerio/customerio-android/issues/53)) ([efe2b9e](https://github.com/customerio/customerio-android/commit/efe2b9e36e0fe86abd9666f2d3af4fb84eadcdfb))

# [1.0.0-alpha.8](https://github.com/customerio/customerio-android/compare/1.0.0-alpha.7...1.0.0-alpha.8) (2021-12-15)


### Features

* automatic screen tracking ([#52](https://github.com/customerio/customerio-android/issues/52)) ([8f95ebb](https://github.com/customerio/customerio-android/commit/8f95ebb59a1dbb94060a44a3db21b8bd2bac5723))

# 1.0.0-beta.1 (2021-12-16)


### Bug Fixes

* pro-guarding removal of enums  ([#39](https://github.com/customerio/customerio-android/issues/39)) ([dd27d35](https://github.com/customerio/customerio-android/commit/dd27d3567172b5c8b1e0bdd989126afa8f290541))
* timestamp conversion issue ([#37](https://github.com/customerio/customerio-android/issues/37)) ([d986f54](https://github.com/customerio/customerio-android/commit/d986f546c9200fd5477de719db2e6b804fe9308f))
* user agent ([#42](https://github.com/customerio/customerio-android/issues/42)) ([37af83e](https://github.com/customerio/customerio-android/commit/37af83ed0f73d4123354f2cf8d68befbd172c8f8))


### Features

* automatic screen tracking ([#52](https://github.com/customerio/customerio-android/issues/52)) ([8f95ebb](https://github.com/customerio/customerio-android/commit/8f95ebb59a1dbb94060a44a3db21b8bd2bac5723))
* event tracking, identify customer ([#29](https://github.com/customerio/customerio-android/issues/29)) ([5181268](https://github.com/customerio/customerio-android/commit/51812682a79154b9fdc38ac604fb0cc2c4c74156))
* manual screen tracking ([#51](https://github.com/customerio/customerio-android/issues/51)) ([213a278](https://github.com/customerio/customerio-android/commit/213a278e668f0e26ffef5983d6357b5370f96ad2))
* Push notification  ([#31](https://github.com/customerio/customerio-android/issues/31)) ([c639802](https://github.com/customerio/customerio-android/commit/c639802a44ea442212c65155efeb470f7c6ac64e))
* Rich push support  ([#34](https://github.com/customerio/customerio-android/issues/34)) ([2480127](https://github.com/customerio/customerio-android/commit/2480127f976f01f91c3d75f55ffc2589a2b58f59))

# [1.0.0-alpha.7](https://github.com/customerio/customerio-android/compare/1.0.0-alpha.6...1.0.0-alpha.7) (2021-12-14)


### Features

* manual screen tracking ([#51](https://github.com/customerio/customerio-android/issues/51)) ([213a278](https://github.com/customerio/customerio-android/commit/213a278e668f0e26ffef5983d6357b5370f96ad2))

# [1.0.0-alpha.6](https://github.com/customerio/customerio-android/compare/1.0.0-alpha.5...1.0.0-alpha.6) (2021-11-23)


### Bug Fixes

* user agent ([#42](https://github.com/customerio/customerio-android/issues/42)) ([37af83e](https://github.com/customerio/customerio-android/commit/37af83ed0f73d4123354f2cf8d68befbd172c8f8))

# [1.0.0-alpha.5](https://github.com/customerio/customerio-android/compare/1.0.0-alpha.4...1.0.0-alpha.5) (2021-11-18)


### Bug Fixes

* pro-guarding removal of enums  ([#39](https://github.com/customerio/customerio-android/issues/39)) ([dd27d35](https://github.com/customerio/customerio-android/commit/dd27d3567172b5c8b1e0bdd989126afa8f290541))

# [1.0.0-alpha.4](https://github.com/customerio/customerio-android/compare/1.0.0-alpha.3...1.0.0-alpha.4) (2021-11-17)


### Bug Fixes

* timestamp conversion issue ([#37](https://github.com/customerio/customerio-android/issues/37)) ([d986f54](https://github.com/customerio/customerio-android/commit/d986f546c9200fd5477de719db2e6b804fe9308f))

# [1.0.0-alpha.3](https://github.com/customerio/customerio-android/compare/1.0.0-alpha.2...1.0.0-alpha.3) (2021-11-11)


### Features

* Rich push support  ([#34](https://github.com/customerio/customerio-android/issues/34)) ([2480127](https://github.com/customerio/customerio-android/commit/2480127f976f01f91c3d75f55ffc2589a2b58f59))

# [1.0.0-alpha.2](https://github.com/customerio/customerio-android/compare/1.0.0-alpha.1...1.0.0-alpha.2) (2021-11-02)


### Features

* Push notification  ([#31](https://github.com/customerio/customerio-android/issues/31)) ([c639802](https://github.com/customerio/customerio-android/commit/c639802a44ea442212c65155efeb470f7c6ac64e))

# 1.0.0-alpha.1 (2021-10-15)


### Features

* event tracking, identify customer ([#29](https://github.com/customerio/customerio-android/issues/29)) ([5181268](https://github.com/customerio/customerio-android/commit/51812682a79154b9fdc38ac604fb0cc2c4c74156))
