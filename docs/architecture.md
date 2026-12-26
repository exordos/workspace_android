# Architecture

## Application boundaries

The project contains one Android module, `:app`. It implements a Workspace client;
the backend, IAM, and calling provider are separate systems. The HTTP contract
lives in `data/remote/dto/`; the server enforces server-side access rules.

Source paths below are relative to
`app/src/main/java/com/exordos/workspace/`.

```mermaid
flowchart TD
    App[WorkspaceApplication] --> Client[WorkspaceAPIClient / Ktor]
    App --> Servers[ServerRepository]
    App --> Store[EventsRepositoryStore]
    Activity[MainActivity / Compose Navigation] --> VM[UserViewModel and screen ViewModels]
    VM --> Servers
    VM --> Store
    VM --> Client
    Store --> Events[EventsRepository per connection]
    Events --> Client
    Client --> HTTP[Workspace REST / IAM]
    Events <--> WS[Workspace events WebSocket]
    Servers --> Preferences[Preferences DataStore]
    Servers --> Tokens[SecureTokenStore / Android Keystore]
    VM --> Runtime[EncryptedChatRuntime / Session]
    Runtime --> Keys[ChatKeyStorage / Android Keystore]
    Runtime --> Client
```

Dependencies are assembled manually. `WorkspaceApplication` is declared in the
manifest, with its implementation in `MainActivity.kt`. The Application creates
the shared Ktor client, `WorkspaceAPIClient`, `SecureTokenStore`,
`EventsRepositoryStore`, and `ServerRepository`. `MainActivity` attaches the API
client to `UserViewModel`. Screen models use factories in
`ViewModelFactories.kt`. The project has no separate DI container or Gradle
feature modules.

## Presentation and navigation

`MainActivity.kt` contains the Compose entry point and navigation graphs.
`Destinations.kt` defines serializable routes for authentication, the main screen,
conversations, and profile. `ApplicationSwitcher` waits for local settings to
load, then selects organization setup, login/project selection, or the main app.

Each `modules/<feature>/` directory contains a screen and its ViewModel; more
complex operations are extracted into nearby classes. A model receives its
repository and client through a factory, runs work in `viewModelScope`, and
exposes `StateFlow`. Compose renders state and invokes model actions. Shared
components, avatars, and the theme live in `ui/`.

`UserViewModel` exposes the selected connection, settings, and credentials.
`WorkspaceViewModel` holds the current call message and sends the FCM token.
`ServerRepository` passes persisted connection changes to `EventsRepositoryStore`,
which creates, replaces, and closes each connection's `EventsRepository`.
Each `EventsRepository` owns its coroutine scope and realtime connection,
including reconnection, event probes, and cursor recovery.

Connections are selected by the local `ServerConfig.id`. The server address and
`projectUuid` are separate fields and do not replace that ID.

## Storage and state scope

| Data | Owner / mechanism | Lifecycle |
| --- | --- | --- |
| Connections, selected ID, chat sort mode | `ServerRepository`, Preferences DataStore `settings` | Persist across launches |
| Access/refresh tokens and the confirmed owner used for cleanup | `SecureTokenStore`, EncryptedSharedPreferences `secure_tokens` | Scoped to connection ID and protected by Android Keystore |
| Channels, topics, members, folders, messages and drafts | `EventsRepository` and Room | A separate cache for each connection, reconciled with the API |
| History page boundaries, in-flight requests and observed deletions | `EventsRepository` | In memory for the current repository. Opening a topic after a restart validates the cache again. |
| Encryption keys and unfinished exchanges | `ChatKeyStorage`, `EncryptedChatKeyStore` | Separate encrypted storage scoped by server/project/user/device/stream/key |
| Quotes, message selection, composer, decrypted presentation | Screen model / `EncryptedChatRuntime` | Scoped to the current screen and verified account |
| Downloaded attachments | `AttachmentStorage` and file cache | Download on tap and save to Downloads through MediaStore |

`EventsRepositoryStore` keeps repositories by connection ID. `syncWith` creates
missing instances and closes removed ones; a configuration change replaces an
incompatible instance. `ServerRepository` serializes session changes with a mutex:
a late refresh must not overwrite newer credentials or restore a removed
connection.

## Chat list ordering

The local `chat_sort_mode` preference accepts `last_message`, `unread_first` and
`alphabetical`. An absent or unknown value falls back to the previous
`is_unread_first` flag. The default is last message.

Room schema 3 adds nullable stream creation time and folder item pin, order
and split unread fields. The 2-to-3 migration retains existing messages, drafts
and folder membership. Until synchronization fills the new fields, empty chats
use the update time and folder rows use stream counters. A missing message for
a known head has unknown activity. A topic derives its passive count from the
total and active counts in the same snapshot. Topic responses require an
explicit active count so push reconciliation can retry an incomplete response
without retiring a notification.

`ChatViewModel.sidebar` combines Room streams, topics and message heads for
one repository. Room loads only previews referenced by a stream or topic.
A single read transaction pairs stream and topic pointers with their previews.
Moving either pointer refreshes the list without deleting older cached rows.
Completing an open, unmuted topic keeps the chat's previous
unread priority and activity until reopening, newer active traffic or a change
of list or sort mode. The ViewModel retains this position when collection
stops in the background. The hold is scoped to the current account and list,
and never changes the preview, badge or stored state. Folder membership and
order are applied per page. The all-chats page includes streams for which a
folder item has not arrived yet.

## Offline operation

Room contains a partial history. After a successful online catalog sync, the
encrypted token store binds it to the connection, base URL, project and user
confirmed by the server. An explicit credential replacement invalidates the
binding. A refresh within the same session preserves it. Existing installations
need one successful sync after upgrading. Restoring the display user does not
grant a verified session for protected operations. Before publishing a new
owner, the repository checks the previous confirmed identity. A different or
unknown owner requires clearing the connection's cached rows in one Room
transaction. An update from an older build with the same confirmed identity
keeps the existing database.

* The UI displays cached folders, streams and topics while the catalog updates.
  A transient failure leaves the cached view available with a retry action.
  A successful full stream list also reconciles removals missed while offline.
  Only unchanged streams present before the request and missing from the
  response go through the same cleanup as a live removal event. Each catalog
  write checks the stream removal revision captured before the request so
  an older response cannot restore a stream removed during the refresh.
  Authorization failure invalidates the cached catalog binding. If a catalog
  request renews the session after the owner check, startup verifies the new
  credential before publishing the refreshed catalog.
* On foreground entry the client reuses a complete catalog for up to 60
  seconds while the verified account, credential and active WebSocket match
  and no recovery is pending. Reconnecting the network still triggers
  synchronization. Concurrent startup requests share a load. Each connection
  owns one realtime loop. Reconnect preserves its cursor. Refresh includes the
  open conversation and up to three locally stored conversations with the most
  recent messages, ranked by instant across UTC offsets. A complete latest
  page reconciles deletions in the returned
  time range. A full page preserves older history and ambiguous boundary ties.
  Empty responses and rows newer than the returned head require explicit
  deletion events or authoritative cursor recovery before removal.
* An authenticated, non-replayed topic notification enqueues a connected
  WorkManager job scoped to the conversation. The worker checks the registration,
  account and project again, then refreshes topic metadata and the first page
  without opening a screen or acknowledging messages. A successful page
  clears a previous first-page error in the open conversation. The topic
  preview respects message deletions and stream membership removals that
  occurred while the request was in flight. WorkManager stores identifiers
  only. Android may defer execution.
* The ordinary text composer saves queued sends in encrypted preferences before
  clearing input. Repeated taps during that write produce one entry. Delivery
  runs independently so the next message can be composed immediately. The
  first attempt and retries use the same canonical UUID.
  Server confirmation replaces the pending row with the returned placement.
  History reads the Room rows and pending sends under the same lock as
  confirmation, even when the server assigns a different message ID.
  The queued indicator uses the gap next to the timestamp so confirmation
  does not rewrap the text or resize the bubble.
  Delivery checks the live account and stream protection again. A definitive
  rejection or exhaustion of automatic delivery attempts exposes manual retry.
  If queuing fails, the input stays available and the client skips the POST.
  Pending rows cannot be edited on the server or used as page markers.
  An ordinary topic with no cached
  messages keeps its composer alongside the retry action if history fails.
  When the text matches a saved draft, the queued send records the draft ID
  and revision. After delivery, cleanup retries only the conditional draft
  deletion and leaves a subsequent revision intact. Sign-out removes the queue.
* Attachments, protected messages, edits, reactions and calls require a live
  connection. A failed file upload keeps the composer intact. Unvisited history
  and uncached files require a network request.

## Conversation history

The standard Exordos build uses the Workspace implementation in
`ConversationHistory.kt`, `EventsRepository` and `ChatDialogViewModel`.
The original implementation and its tests are licensed under Apache-2.0.
The APK includes the license under `assets/licenses/`. Existing dependencies,
fonts and other third-party materials retain their own licenses.

The following observable behavior defines compatibility with the tg.3 prototype.

- On entry, render the topic's Room rows while checking the newest page. A
  successful check is reusable for 60 seconds unless the topic is stale or a
  known head or first unread message is absent. Resume checks the latest
  page when the live catalog is no longer fresh. A completed check in the same
  foreground refresh also satisfies the recent-history pass if the head is
  present. An unmatched topic update gives the message event 250 ms to
  arrive before checking with the server.
- Readers of the same page in the same repository generation share a request.
  The last reader leaving cancels it. Reconcile results with live edits, deletes,
  local acknowledgments and pending sends before publishing the list.
- Fetch up to 100 messages per page. Render each UUID once, ordered by the
  absolute creation time and then UUID. A gap between cached rows and the
  newest page needs older pages before those rows belong in the same list.
- Inbox renders cached rows even when the network is unavailable. It checks
  projected active counts and the last message pointer together. A gap that
  persists for 200 ms requests topics just for the affected streams. Missing
  previews come from local messages first. If reconciliation or a preview
  lookup fails, a retry button stays above the cached rows. A preview-only
  retry requests the remaining message IDs and skips the topic list.
  A late reply cannot replace an intervening topic change or a more recent
  preview. When a topic changes during a request, Inbox retries only the
  rejected streams that still have a gap. A second conflict leaves the
  retry button available.
- Open ordinary chats at the oldest incoming unread message, including quiet
  messages. If the newest page leaves older history unknown, query incoming
  unread rows in ascending order, skipping pending reads. Inbox applies the
  notification policy and asks for mentions only when appropriate. For a
  distant match, load an unfiltered page after its UUID and bound the visible
  window on both sides. Page in either direction without joining separate
  ranges. An explicit navigation target takes priority. A missing explicit
  target still has a four-page backfill limit. If a simultaneous head refresh
  supersedes the unread lookup, retry it once for the same visit. A second
  conflict offers a manual retry.
- Closing a conversation expires a partial window without dropping its bounds.
  An offline visit still sees a contiguous range. A successful latest page
  resets the range on a new visit. During cursor recovery an open partial
  window stays in place while the client reconciles the newest page.
- Show a cached unread target immediately, even offline. Wait for the opening
  query and pending-read projection before following the bottom or sending receipts.
  In a resumed chat, acknowledge incoming readable rows whose bottom edge is
  visible across two samples. Sample again on the next frame at rest or after
  200 ms during a scroll. Encrypted placeholders qualify after decryption.
  Explicit read-through remains a separate action.
- Realtime topic deletion removes the topic, messages, reactions, receipts
  and previews together. The open screen closes. Drafts and queued text
  remain separate. The repository ignores late history and catalog results
  for the deleted topic. Replaying a folder item deletion is harmless.
  Each frame advances the in-memory cursor after its handler succeeds.
- Room schema 4 adds a read queue without rewriting history or drafts. An entry
  records the owner and message identifiers, active or passive classification,
  delivery status and optional mutation ID. The connection and project select
  the database. The repository retries transient errors after leaving the
  conversation and resumes on reconnect, verification or catalog load. Changing
  users clears the old catalog but preserves undelivered reads for that owner.
  Each POST targets a single message. Journal admission starts status polling.
  A matching read response, event, history row or applied mutation confirms
  the stored bit.
- The conversation and Inbox treat pending messages as read immediately.
  The list projects pending changes over server totals, independently tracking
  whether topic and stream counters already include each read. If a counter
  drops before an individual receipt arrives, the client checks pending IDs.
  Another device may have read a different message in the same topic. Confirmed rows
  remain until both counters catch up. Each catalog request covers only the
  confirmations that preceded it. A bounded post-confirmation lookup supplies
  authoritative counts for live events with confirmed reads still affecting
  the badge. Once both projections have settled, a possible replay that raises
  the count without a new unread head also triggers verification. If the
  lookup fails, keep the live counts without retiring outstanding reads.
  WebSocket processing publishes metadata immediately and schedules these
  checks outside the frame loop. A newer counter snapshot supersedes the
  older check. Local metadata edits keep the check running. Its result
  updates counts on the current row, preserving renames, key rotations and
  cleared message pointers.
  A batch read acknowledges only the listed IDs for the current project
  and viewer. A single receipt never implies a read-through range.
  Inbox, forwarding, drafts, push and encrypted chat topic requests use the
  same pre-request confirmation snapshot as the full catalog.
  Stream and topic notification changes reclassify outstanding reads, including
  topic overrides. A permanent refusal removes just that pending entry.
  The Chat navigation badge sums the projected active unread count of each
  non-archived stream once across all folders.
- Follow new messages at the bottom. While the reader is browsing older
  messages, keep the visible position. Resume following after returning to the
  bottom. The encrypted chat uses the same ordering and scroll rules. The
  conversation list disables the stretch effect at its edges to avoid continuous
  redraws after a fling over a resized attachment.

The package name, account storage,
push registration, key storage, Workspace HTTP API and event transport are
unchanged. A fallback build needs the same signing identity and package,
and a higher version code. It must support Room schema 4 to open a migrated
cache. The previous client cannot display or drain the
encrypted outbox. Its per-connection logout also leaves those entries in
storage. Returning to an outbox-aware build can resume delivery for the same
verified account. Drain pending sends, reads and conditional draft cleanup before
testing a fallback built with schema 4 support. A general rollback with pending
work requires a build that still handles that queue.

## HTTP and authentication

The API/realtime and avatar clients use `workspaceHttpClient`. Its sending hook
requires HTTPS/WSS for remote hosts, including redirect targets. Plain HTTP/WS
is limited to the exact loopback hosts `localhost`, `127.0.0.1`, and `::1` for
local development. A blocked request never reaches the engine, and its error
does not include the URL or credentials.

`data/remote/APIClient.kt` defines `ApiRequest<RequestData, Response, Error>`:
relative URL, HTTP method, body, credential requirement, additional headers, and
multipart data. The production transport is in `WorkspaceAPIClient.kt`.
New operations use `performRequest` and a separate DTO. Account-sensitive
operations pass the captured `serverId` and `serverConfig`; protected mutations
also use `ProtectedRequestAuthentication`.

GET data is serialized with Kotlin Serialization Properties and appended to the
URL. List index suffixes become repeated query keys. Kotlin Serialization handles
JSON bodies; file uploads use multipart. Responses accept unknown JSON fields.
The result is `ApiResult.Success` or `ApiResult.Error(ApiError)`. The error model
keeps the backend code, message, and actual HTTP status separate. Initial responses
and retries after refresh use `responseError`: structured `msg`/`code` fields are
preserved, while unrecognized bodies retain their raw text and HTTP status code.
`ApiError.message` exposes `errorMessage` through the `Throwable` contract even
after JSON decoding; blank text uses a readable fallback for consumers such as
the login and OTP Toasts. The raw `errorMessage` and serialized fields stay unchanged.
The screens consume a displayed error by returning to Idle, so identical fast
responses still produce a new Toast when the intermediate Loading frame is skipped.
`ApiErrorTest`, `ResponseErrorTest`, `WorkspaceRequestHttpContractTest` and
`AuthenticationErrorUiTest` cover these boundaries.

IAM login and refresh use
`/api/core/v1/iam/clients/default/actions/get_token/invoke` without a Bearer header.
Login supports `X-OTP`. A regular request receiving 401 may retry once after a
refresh. A mutex coalesces concurrent refreshes; saving the result checks the
previous refresh token. A temporary network or server failure alone must not
delete a session. A protected operation also checks its original context so that
a late response cannot affect a replacement login.

`downloadFile` reads the body in 64 KiB chunks into a temporary `.part` file next
to the destination. It keeps a 32 MiB free-space reserve, checks the length of an
uncompressed response, and atomically replaces the destination. Cancellation or
failure removes the temporary file. Uploads differ: their source bytes may be
held in memory.

## DTO and UIO boundaries

Entity responses follow `HTTP JSON -> response DTO -> UIO`. Wire DTOs in
`data/remote/dto/` contain immutable API fields and serialization annotations.
Plain Kotlin models in `data/uio/` own presentation methods and mutable screen
state, including resolved users, last messages and encrypted-message projections.
Nested payloads and folder items are UIOs too; mappers copy mutable collections
and nested objects so presentation changes cannot mutate the decoded response.

`UIORequest` specifies a DTO-to-UIO mapper. The typed `performRequest` overload
uses the existing HTTP, error and refresh path to decode the DTO, then returns
`ApiResult<UIO, ApiError>`. Authentication pinning preserves this request type.
The raw `ApiRequest` overload remains the transport path for protocol responses
such as tokens, cursor metadata and mutation acknowledgements. Do not erase an
entity request to `ApiRequest` in a wrapper; preserve `UIORequest` to retain its
mapped return type.

The mapped entities are users (including `/me`), streams, topics, messages,
message reactions, folders and their items, stream bindings, drafts, projects,
and server settings. Full-entity mutation responses use the same boundary.
Realtime events decode the corresponding DTO and invoke the same `toUio`
mapper before repository updates. Repository flows, message caches, ViewModels,
push reconciliation and screens use UIOs. Message payloads convert back to a
wire DTO only when constructing an outgoing encrypted request.

## Events and HTTP snapshot reconciliation

`EventsRepository.kt` loads server settings and entities, applies events, and
publishes updated flows. The WebSocket endpoint is
`/api/workspace/v1/events/ws`; HTTPS becomes WSS, HTTP becomes WS, and an explicit
port is preserved. Authentication uses the subprotocol
`workspace.events.v1, bearer.<access-token>`.

The cursor consists of `epoch_generation` and `last_epoch_version`. A boundary is
captured before snapshots, then later events are replayed. Reconnection uses a
backoff from 1 to 30 seconds. An HTTP probe every 30 seconds detects missed visible
events.

Close code 4410, an HTTP 410 probe response, and the typed `epoch_pruned` frame
trigger cursor recovery. The open conversation receives fresh history; inactive
caches are marked stale and reloaded when opened. Unavailable history for an
inactive chat must not delay a working connection.

Concurrent paths require explicit reconciliation:

- `MessageHistorySnapshot.kt` merges HTTP history with pending sends and message
  creation/edit/deletion events received during the request.
- `StreamMembershipState.kt` preserves membership changes received after a member
  snapshot started.
- Recovery and stream-deletion revisions reject obsolete responses.
- Counters, the selected folder, and its contents update together with the shared
  catalog; read/mute/topic overrides affect active unread state.

## Encrypted chats and external resources

Cryptography is split between `data/crypto/` (format and storage),
`EncryptedChatSession` (exchanges and decisions), and `EncryptedChatRuntime`
(UI/repository binding). `EventsRepository` retains ciphertext; decrypted
messages and previews form a separate projection. The chat list skips history
when no encrypted row is visible. For visible rows it reads the current wire
message and, for service events, selects the previous encrypted message by
timestamp and UUID before loading its body. The stream information screen
reads only key announcements for that stream. Reading or changing keys
requires a verified `/me`, current credentials, and membership. Logout, context
changes, revoked access, and local key deletion invalidate the associated
presentation. See [encrypted-chats.md](encrypted-chats.md) for the full contract.

Messages are encrypted, but attachment bytes and metadata use the regular
upload/download endpoints. Keys are not granted automatically; transfer between
devices uses an authenticated request/grant exchange.

Coil avatar requests use `ui/AvatarImageRequest.kt`. Credentials are allowed for
the selected Workspace origin and removed when a redirect changes the origin;
the client rejects HTTPS-to-HTTP redirects. `modules/share/WorkspaceShare.kt` builds
contact and channel links from the exact origin and UUID. These are web links;
the manifest's launcher does not declare a general VIEW handler.

Channel pictures use the stream snapshot's optional `avatar` URN. The Room
migration adds the nullable reference to the existing messenger cache. The app
accepts these references for channels, including Zulip channels.

For channel pictures, Coil shares memory and disk entries between the chat
list, conversation header and channel information. The key includes the
connection, project, viewer, stream and canonical file URL. A token refresh
keeps the same entry. A changed avatar UUID selects a new one. Cached bytes
need no separate access probe. Without an owner the loader cannot share a
channel picture. Stream removal takes the corresponding rows off screen.
Pictures in protected channels are available regardless of the chat key and the
lock remains visible.

Inline images, quotes and ordinary file downloads use the account, channel
and file version in their cache keys. File events invalidate changed or
removed versions without prefetching bytes. When a fresh event cursor skips
an interval, its generation and position select a new attachment cache. Offline
startup retains the previous entries until that boundary is known. Resuming
the same cursor leaves the cache intact. Ordinary files start downloading
only on tap. A failed transfer can be retried from the same row.

Android shares enter through the launcher’s `SEND` and `SEND_MULTIPLE` filters.
The receive flow waits for a verified Workspace account. Its destination picker
uses the messenger catalog, including its folder tabs, swipe state, chat rows
and draggable topics panel. The folder selected in the picker stays local to
the share session. Choosing a topic in a channel or direct chat opens a bottom
composer below the interactive catalog, using the conversation’s text field and send button.
Edits live in the open composer. A recipient change or Activity recreation
starts the editor with the original shared text. After process death, a new
share starts from the Android share menu. Attachments require Android content
URI read grants. After the user taps Send, the app stages files in bounded
buffers and uses the existing stream-scoped upload and verification contract. The share pins its requests to
the selected account and confirms the message by reading back the server’s UUID.
Protected destinations use the existing encrypted message runtime. On startup,
Workspace removes temporary attachment files left by previous share processes.

The FCM service lives in `data/MyFirebaseMessagingService.kt`; notification
intents pass `deeplink` to `MainActivity`. The bouncer's `BaseChatMessage` emits
non-negative decimal `workspace_message_id` values; `RemoveNotificationMessage`
emits a comma-separated `message_ids` list. `NotificationMessageId` rejects
missing or malformed values and canonicalizes leading zeros. Small IDs retain
the old untagged Android notification key; wider integers use a full decimal
tag without truncation or hashing. Each removal is validated independently.
The same canonical identity distinguishes immutable activity PendingIntents,
so updating one message changes only its own extras. The current UI retains
the delivered deeplink but does not yet resolve it to a chat; legacy numeric
sender IDs also need a defined mapping to Workspace UUIDs.

Calls launch the Jitsi SDK from a chat
or channel information screen. This separate integration requires provider and
device-permission checks.

## Crash diagnostics

Firebase provider discovery initializes Crashlytics before the application for
uncaught Java/Kotlin crash reports. Debug manifests disable automatic collection;
release builds use the SDK default and the Crashlytics Gradle plugin associates
R8 mappings with the injected build ID. The application adds no custom crash
logs, user identifiers or Analytics integration. Firebase reporting and Play
Android vitals are independent delivery paths. See [development](development.md)
for local build exclusions and publication acceptance.
