# Testing and regression detection

## Test levels

| Level | What it establishes | What needs separate verification |
| --- | --- | --- |
| JVM, `app/tests/unit` | Parsing, access/state rules, serialization, cryptographic vectors, snapshot/event reconciliation | Android Keystore, real windows/permissions/IO, R8 optimization |
| Android, `app/tests/instrumented` | Production HTTP client with a synthetic loopback peer, DataStore/Keystore, Compose, lifecycle | Compatibility with a deployed backend and external providers |
| Web interop, `app/tests/interop` | Compatibility of real Android/web crypto providers | Complete user exchanges between installed clients |
| Optimized APK, `app/tests/release` and `host` | R8/JNI/resources, emoji database, runtime fixtures in release builds | Production vitals, Play delivery, live backend |
| Dedicated backend and providers | Real IAM, Workspace events, files, push, and calls | Long-term production statistics |

Basic build commands are in [development.md](development.md); specialized
scenarios and isolation procedures are in
[app/tests/README.md](../app/tests/README.md). This checkout has no
`.github/workflows`; the presence of tests does not establish that external CI
runs every level automatically.

## Regression map

The names below identify existing test classes or groups sharing a prefix.
This map describes covered contracts; it does not establish full line coverage.

| Contract / risk | Checks |
| --- | --- |
| History freshness, UTC order, page boundaries, deduplication, cancellation and pending sends | `ConversationHistoryTest`, `MessageHistorySnapshotTest` |
| Cache-first display, resume after a failed read, missing live events, late edits and deletes, first unread beyond 100 rows | `ChatHistoryLoadingUiTest`, `ChatTimestampRegressionTest` |
| Manual scrolling, rendering after return to the newest attachment and following the next encrypted message | `EncryptedConversationUiTest.fullConversationRetainsComposerAttachmentsReplyEditSelectionAndReactions` |
| Overlapping background and share dialog catalogs, including the native file chooser | `IncomingShareUiTest` |
| Startup entity JSON to DTO to UIO, nested payload/item isolation, typed HTTP and pinned requests, shared realtime mapping | `WorkspaceUioMappingTest`, `StartupUioInstrumentedTest`, `AuthenticationRefreshInstrumentedTest` |
| Duplicate project UUIDs after password/OTP login, first-record metadata, retry, project scope and return to login | `ProjectsDuplicateIdentityTest` |
| Crashlytics initialized with debug collection disabled | `CrashlyticsConfigurationTest`, `CrashlyticsReleaseInstrumentation`; separate synthetic crash/restart acceptance in Firebase |
| HTTP status, refresh/relogin, credential replacement | `AuthenticationReloginPolicyTest`, `ProtectedRequestAuthenticationTest`, `AuthenticationRefreshInstrumentedTest` |
| Incomplete/extended errors, Throwable message, blank-message fallback and JSON round-trip, login/OTP/refresh JSON, query lists, percent encoding | `ApiErrorTest`, `ResponseErrorTest`, `SessionRequestContractTest`, `RequestQuerySerializationTest`, `WorkspaceRequestHttpContractTest` |
| Draft revision / If-Match, read/read-up-to, notification/done actions over real HTTP | `DraftRequestContractTest`, `WorkspaceRequestHttpContractTest` |
| Confirmed account owner, server/project changes | `ConfirmedAccountContextTest`, `VerifiedOwnerAuthenticationTest`, `ServerConfigCompatibilityTest` |
| Event URL, cursor, retries, missed events, stale history | `RealtimeTransportPolicyTest`, `RealtimeRecoveryInstrumentedTest`, `MessageHistorySnapshotTest` |
| Member snapshots, late responses, user search | `StreamMembershipStateTest`, `StreamMembershipInstrumentedTest`, `UserSearchTest` |
| Ordinary/direct/encrypted stream creation without legacy `source`, canonical key metadata and one selected member | `AddStreamRequestContractTest`, `WorkspaceRequestHttpContractTest#streamCreationUsesSupportedFieldsWithTheProductionJsonConfiguration`, `EncryptedChatRuntimeInstrumentedTest#createEncryptedStreamFinalizesKeyAndInvitationRetryDoesNotCreateAnotherStream` |
| Chat ordering, completion holds, folder pins, active and gray badges, persisted sort mode | `DesktopSidebarParityTest`, `ActivityTimestampTest`, `ChatFolderNavigationTest`, `SidebarSettingsTest`, `StreamAvatarMigrationTest` |
| Taps on links and plain text in chat and topic previews follow row navigation without launching a browser. Links in the conversation open normally. | `ChatFolderNavigationTest`, `MessageTextSelectionUiTest` |
| Delayed receipt, text and call link backgrounds, folder totals, overlapping reads, delayed counts across renames and message deletion, stale catalog, notification changes, refusal and restart | `ChatHistoryLoadingUiTest`, `ReadDeliveryTest`, `ChatFolderNavigationTest` |
| Active unread, topic overrides, first unread message, folders | `InboxUnreadTest`, `InboxInstrumentedTest`, `NotificationIndicatorRepositoryTest` |
| Markdown, URNs, links, snapshots, bounded quotes | `UrnParserTest`, `MarkdownAttachmentUrnParsingTest`, `ForwardedQuoteParsingTest`, `MessageQuote*Test`, `ChatHistoryPresentationTest` |
| Single taps on message text, quotes and bubble padding, quick like request for the tapped message, link navigation, native text selection and copying, whole-message selection and swipe to reply | `MessageTextSelectionUiTest` |
| Sending/forwarding/deletion/selection, partial failures | `MessageDeletion*Test`, `DeleteMessage*Test`, `MessageSelection*Test`, `MessageForwardingTest`, `Forward*Test`, `EncryptedMessageForwardingTest` |
| Uncertain-forward cancel/reopen/Back cycles, verification and explicit abandon, dialog-window focus | `ForwardMessagesUiTest` |
| External sharing, grants, attachments, safe filenames | `ExternalMessageShareTest`, `ExternalShareGrantTest`, `AttachmentFileNameTest`, `WorkspaceFileUploadTest` |
| Incoming Android shares, platform chooser and cross-app read grants, interrupted folder gestures and topic-panel movement, direct-chat topic selection, bottom composer placement, recipient changes, edit reset on recreation, catalog retry, cancellation and delivery read-back | `IncomingShareUiTest` |
| Web-link origin/UUID/port/IPv6 handling, device-locale independence | `WorkspaceShareTest` |
| Message time, unit boundaries, Russian declension, timezone/DST | `MessageTimeFormattingTest` |
| Mention composer and emoji | `ComposerMentionTest`, `EmojiReactionTest`, optimized emoji driver |
| Cached Inbox navigation during HTTP failure, counter bursts, concurrent topic renames and preview retry after HTTP 503 | `InboxInstrumentedTest` |
| Delayed receipt checks, batch reads, topic deletion during history load, folder and file events, reaction updates | `ReadDeliveryTest` |
| Attachment download on tap, failure and retry | `ChatHistoryLoadingUiTest` |
| Channel picture rendering, realtime replacement and reset, account-scoped memory and disk reuse, concurrent loads and cache migration | `StreamAvatarContractTest`, `StreamAvatarMigrationTest`, `StreamInfoAvailabilityUiTest`, `AvatarImageRequestTest` |
| Avatar origins/redirects and credential minimization | `AvatarOriginTest`, `AvatarImageRequestTest`, `AvatarRedirectPolicyTest` |
| Remote TLS enforcement before transport, redirect/downgrade rejection, exact loopback exceptions and private error text | `WorkspaceTransportPolicyTest`, `WorkspaceTransportTest` |
| Encryption, key requests/grants/rotation, deletion, stale runtime | `WorkspaceChatCryptoTest`, `ChatKeyStorageTest`, `EncryptedChat*Test`, `EncryptedConversationUiTest`, interop verifier |
| Blurred encrypted bodies in normal bubbles, author/time/alignment, accessibility, narrow windows/themes, key-menu guard and unlock transition | `EncryptedMessagePlaceholderUiTest`, `EncryptedConversationUiTest` |
| Compact conversation chrome, rendered text/icon/lock contrast in both themes, long titles, 200% font scaling, touch targets and sending with the real keyboard | `EncryptedConversationUiTest.conversationChrome*`, `conversationHeaderDoesNotClipTextAtLargeAccessibilityFontScale`, `protectedHeaderUsesThemeLockBeforeTitle`, `composerAttachmentStaysNearLeadingEdgeWithKeyboard` |
| Real keyboard and message actions after push navigation, system Back dismissing the menu before the keyboard, composer position after reopening the chat, bottom navigation restored on exit | `PushLinkNavigationTest` |
| Rendered protected bubble/author/marker palette, own-author/body/timestamp/topic-label/marker contrast, locked bodies and live light/dark changes | `EncryptedConversationUiTest#decryptedMessageBodiesRemainReadableAcrossLiveThemeChanges`, `EncryptedConversationUiTest#lockedMessageBubblesFollowThePaletteAcrossLiveThemeChanges` |
| Contact and channel profiles, delayed stream loading, saved contact routes from released APKs, return to the direct chat, channel tabs and participant navigation | `ChatProfileNavigationUiTest` |
| Protected stream, settings, notifications, call action | `ProtectedStream*Test`, `StreamInfoAvailabilityUiTest` |
| Login/OTP server-error and empty/whitespace fallback Toasts, repeated identical failures, navigation, layout | `AuthenticationErrorUiTest`, `AuthenticationUiTest`, `AuthReviewRegressionTest`, `ProfileNavigationUiTest`, `PublicationWindowTest` |
| Firebase release configuration, token/payload log privacy and notification content | `verifyFirebaseReleaseConfig`, `FirebaseTokenLoggingTest`; opt-in `FirebaseRegistrationSmokeTest` and dedicated notification acceptance |
| Push entry points and WorkManager wiring enabled, Firebase Analytics still disabled, warm and cold notification links | `PushConfigurationTest`, `PushLinkNavigationTest` |
| Encrypted topic snapshots, removal of old push receipts on upgrade, read/zero ordering and expiry | `PushRouteTest`, `EncryptedTopicPushTest`, `EncryptedPushReceiptTest`; opt-in real FCM acceptance in [mobile push](mobile-push.md) |

When extending this map, identify the failure scenario: lost acknowledgement,
account replacement during a request, an empty fresh snapshot after deletion,
revoked membership, a partial batch, an unexpected payload, or cancellation.

## Running and interpreting checks

1. Run the relevant JVM class with `--tests`, then the full JVM suite for that
   flavor. Check the supported Exordos flavor after changing requests or resources.
2. Select a dedicated Android device with `ANDROID_SERIAL`. Filter classes with
   `-Pandroid.testInstrumentationRunnerArguments.class=fully.qualified.ClassName`.
   Run the full UI suite in a clean test installation.
3. Loopback fixtures use synthetic accounts, separate DataStores, and unique
   token IDs. Close test jobs/clients and remove only your own fixtures. Do not
   clear a user's saved accounts.
4. Inspect XML/HTML reports and actual test/failure/skip counts. `UP-TO-DATE`,
   `NO-SOURCE`, and successful compilation do not prove that a test ran.
   Rotation checks wait for the software keyboard and require the submit button
   to remain reachable after the window and IME finish resizing.
5. Run lint and `git diff --check`. Run the optimized smoke test for R8-sensitive
   changes; a debug runtime cannot detect a serializer removed by R8.

Line and branch coverage are not measured. Test and file counts do not establish
a coverage percentage. Push delivery, permission denial, and the real Jitsi media
path require separate end-to-end verification; launch/link tests alone do not
cover those flows.

## Conversation history acceptance

After generating the Room snapshot, run `./gradlew spotlessCheck` in the same
checkout. Repeat after a second build. The generated version 2 JSON has no
trailing newline and must not break formatting checks on source files.

1. Use the same input data for the baseline and the candidate. Verify that a
   cached row is visible while the newest page is blocked. Send a delete and
   an edit before releasing that response. Neither an obsolete row nor a
   duplicate should reappear.
2. Open an Inbox target on a 120-message topic with the ninth message unread.
   Confirm that the second page is requested, the ninth row appears, and
   the hidden last message receives no read acknowledgement. Repeat after
   pausing the activity and failing one read request.
   Reopen 30 cached messages with a delayed response. Check the first drawn
   frame for the last message of a read conversation or the oldest unread one.
   With a final message taller than the viewport, check that its end is visible
   immediately if read, or its start if unread, even while the response is pending.
   Repeat with a tall failed send in the outbox. Its end should be visible
   unless an earlier incoming unread message takes priority.
   There should be no full-screen loader or jump when the composer appears.
   Delay channel details with an empty composer and with a multiline draft.
   Check short and long histories. The draft must stay hidden until the channel
   arrives, then appear without shifting or covering the last message.
   Expand a short read message beyond the viewport during refresh. Its end
   should be visible after refresh if the reader did not scroll.
   Scroll up before returning the same history and verify the position is preserved.
   Repeat after scrolling back down slightly. Return older read rows, with
   and without a newer read row, then finish the unread lookup. Check the
   same message stays in place after both responses.
   Open an ordinary chat with 30 unread messages. Check that the oldest is
   on screen, then scroll slowly. Compare individual read requests and the
   remaining count with the visible rows. Repeat with a short cache and
   delayed refresh, a message taller than the viewport and an unread range
   over five pages deep. For the tall message, check that its notification
   disappears as soon as the top is visible and returns on pause. No read
   should be sent until the bottom comes into view. Open an unread cached
   message while its refresh is blocked, then fail that request. Its card
   should stay hidden while the row is visible and the message must remain unread.
   Check that paging forward never exposes a gap or
   marks skipped messages read. Race the initial unread lookup against a
   tail refresh, both when the anchor needs another page and when a
   replacement head moves a cached anchor outside the loaded range.
   Close and reopen offline, then exercise cursor recovery
   with the distant unread window open. The cached tail must stay hidden.
   Refresh the newest 100 rows of a fully loaded Inbox topic. An earlier
   unread message outside that response must still win over a new arrival.
3. In a protected chat, scroll back past an attachment, receive a message,
   then return to the bottom. Check that the viewport settles and the next
   incoming message appears. Repeat after other protected chat tests.
4. Replace credentials on the same connection and sync an empty account.
   After an offline restart only the second account's rows may appear.
   In an empty ordinary topic, fail the first page, keep retry available,
   and queue a message. For a matching draft, fail its conditional deletion,
   restart and verify that cleanup resumes without another send. Repeat with
   a newer draft revision and check that it survives. Reject a local queue
   write and check that the composer keeps its text without sending a POST.
   Exhaust transient delivery attempts and retry manually. A queued row must
   not offer a server edit or become the marker for fetching older messages.
   While a direct send is pending, type new text and confirm it survives.
   Delay the response to an attachment message. Tap Send twice and add a
   second file. Check for one upload, one message and the new file still in
   the composer. Revoke a stream membership while offline, then add a
   different stream during reconnect. Verify that only the revoked stream,
   its folder entry, topics and cached history disappear.
   Repeat with a removal followed by a rejoin of the same stream before
   the older list arrives. The stream and its new history must survive even
   when every field matches the original row.
   Revoke membership between the stream and topic responses and again after
   a push commits history but before it publishes a preview. Neither response
   may restore the removed rows. Repeat the push with a replacement account.
   Tap Send twice before the plain text enqueue completes. Expect one entry.
   Rotate the token during the final delivery attempt and check manual retry.
   Retry a delivered draft deletion while the stream endpoint is unavailable.
   Fail the second unread page, retry and verify the first unread row is visible.
   Renew the session during catalog loading. A successful push must notify
   the open conversation and leave a previously deleted preview empty.
   Include recent topics whose timestamps use different offsets.
   Open an unread topic and return while navigation is still in progress.
   Swipe left before the panel settles and check that the topic is visible.
   Also interrupt a rightward dismissal with a left swipe. On the Compose
   test clock, check that opening a topic removes the chat list within
   150 ms. On return, check that the conversation is gone and the same
   topic panel is back in place within 150 ms.
   In a custom folder, use Android Back twice to go from a conversation
   through topics to channels. Verify that the folder stays selected and
   the channel can be reopened. Repeat with the toolbar arrows. With the
   new topic form open, the first Back should dismiss only the form.
   Send a message at the bottom of a full conversation. Delay confirmation,
   return a different ID and check the previous row and the sent bubble on
   successive frames. Only one copy of the message should be visible.
   Hold two read responses in a chat with five active unread messages in two folders.
   Verify the topic, chat, both active folder totals and Chat badge change
   immediately. Expect three unread, then four after a new arrival. Release
   responses in reverse order and replay the read event. Only the pending
   backgrounds should change. Mute the chat and check that the navigation
   badge excludes quiet messages and archived chats. Retry offline across a
   restart, switch accounts, and verify that locked and offscreen messages
   remain unread.
5. Test updating without uninstalling on an isolated installation. Record the
   application UID, first install time, authenticated account, cached message
   and ability to read a synthetic chat key. Use the same signing identity
   throughout. Before installing a fallback, verify that it supports Room
   schema 4 and uses the same package and a higher version code. A schema-3
   engine cannot open a migrated cache, even with an empty outbox. Drain pending
   reads, sends and cleanup entries before testing a fallback without queue support.
   A clean-queue fallback does not verify rollback with queued work.
   Local signing does not exercise Play delivery.
6. For notification acceptance record the receipt, system notification card,
   tap destination and resulting unread counters separately. Distinguish a
   local payload from an event delivered through Firebase on a live account.

## Google Play: criteria and evidence

Source: [Play Console technical quality requirements](https://support.google.com/googleplay/android-developer/answer/17492799),
checked on October 16, 2026. Mobile/tablet requirements apply; native Jitsi
dependencies require 64-bit and 16 KB checks on the final artifact.

- Current thresholds: overall user-perceived crash rate 1.09%, ANR rate 0.47%;
  per phone model, 8% for each. Excessive partial wake locks: 5%.
- From February 15, 2027, use the daily P90 for Anon RSS + Swap over a
  rolling seven-day period, by RAM tier and app state. See the updated
  [memory and DEX requirements](https://support.google.com/googleplay/android-developer/answer/18852573). For 4/6/8/12/16 GB tiers, foreground limits are
  2/2.25/2.25/3.25/4.25 GB; user-perceived services and background limits are
  1/1.25/1.5/1.75/2 GB. Bitmap limits: 200 MB for services/background,
  400 MB for cached apps.
- From February 2027: apps with DEX size above 10 MB require at least 25% each
  for optimization, obfuscation, and shrinking; check the uploaded bundle's
  metrics.
- From April 2027: zero-tap sign-in restoration for apps with login; check
  Restore Credentials and applicable exemptions.

The release gate checks the optimized APK on a device: launch, login,
chat/attachments, native SDKs, rotation, resizing, edge-to-edge, keyboard, and
memory in foreground/background/cached states. Select the RAM tier using actual
`Total Memory`, rather than the device's advertised capacity alone.

Check that the packaged APK does not require Wi-Fi hardware. A permission from
a dependency can otherwise imply an installation filter even without an
explicit hardware requirement in the app manifest. Run this against the
optimized APK with `aapt2` from the Android SDK Build Tools:

```sh
python3 app/tests/host/verify_optional_wifi.py --aapt2 /path/to/aapt2 \
  app/build/outputs/apk/exordos/release/app-exordos-release-unsigned.apk
```

The current build enables R8 and resource shrinking, but that does not measure
optimization percentages. Local memory samples do not establish production P90.
Without fresh release-specific data, Console vitals, 28-day memory, DEX
percentages, and Console recommendations remain `NOT RUN`; compliance has not
been established. Before publication, recheck the source, exact release artifact,
and Console. Store individual run results in the external archive rather than
turning them into a permanent product contract.

FCM ID parsing, cancellation and independent notification intents are covered by
`NotificationMessageIdTest`, `FirebaseNotificationsTest` and the optimized
`FirebaseNotificationReleaseInstrumentation` driver; see [test commands](../app/tests/README.md#fcm-notification-regressions).

Source-package migrations additionally require the old-installation replacement
checks in [the test guide](../app/tests/README.md#source-package-migration-and-installed-app-updates):
saved accounts and encrypted tokens, current typed-route restoration, existing
home-screen icons, background tasks and the current launcher/activity components.
A clean install alone does not exercise these contracts.

For a push-disabled candidate, pass `-e checkPushDisabled true` to both the
`seed` and `verify` calls of `PackageUpgradeInstrumentation`. The old debug
fixture must have Google Play services: the driver enables delegation through
the old Firebase SDK, then verifies that replacement cleared it as well as
preserving the account fingerprints. Manifest defaults alone do not reset a
delegate initialized by an older SDK.

## Offline acceptance

Use an isolated Android device or emulator and a fresh session. Record which
build was installed before and after the upgrade. Preserve the app data.

1. Complete one online catalog sync. Open a populated topic and verify a known
   message. Stop the process and disconnect the test device. Confirm that there
   is no default network before starting the app again.
2. Open the saved folder, stream and topic. Verify that cached messages stay
   visible through a failed sync. Send plain text to an authorized private
   fixture. Restart offline and verify its queued state.
3. Publish one uniquely identifiable message from the fixture while offline.
   Reconnect without tapping Retry. Check for one incoming row and one server
   placement of the outgoing text. Repeat with a lost POST response and verify
   the same canonical UUID. Check permanent rejection and user replacement.
4. Send a topic update with the client in the background. Distinguish FCM
   receipt, the Android notification and persistence in Room. Disconnect
   before inspecting the cached row. Verify duplicate notification suppression
   and that a background refresh never sends a read action.
5. Check interruption during startup, repeated starts, foreground resume,
   message edits and deletions, protected chats and an upload failure.
   Run the instrumented StartupUioInstrumentedTest, EncryptedTopicPushTest,
   ChatHistoryLoadingUiTest and ChatTimestampRegressionTest and the local
   ConversationHistoryTest. Record untested scenarios separately.
