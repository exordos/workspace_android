# Implemented features

This catalog describes flows available in the code. Google Play release status
is tracked separately. Source paths refer to the main Kotlin package
`com.exordos.workspace`.

| Area | Implemented behavior | Main code |
| --- | --- | --- |
| Organizations and login | Add a Workspace address, login/password, OTP, project selection, multiple connections, switching, relogin, and logout | `modules/chooseserver`, `login`, `otp`, `projects`, `profile`; `data/UserDataRepository.kt` |
| Session refresh | Refresh on 401, coalesce concurrent refreshes, reject late responses from another login | `data/remote/WorkspaceAPIClient.kt`, `ProtectedRequestAuthentication.kt` |
| Transport security | HTTPS/WSS for remote API, realtime and avatars, including redirects; exact loopback exceptions for local development | `data/remote/WorkspaceHttpClient.kt` |
| Conversation catalog | Messenger is the default tab when opening a Workspace project. It lists channels and direct conversations with the last message, unread badges, search, and three ordering options. | `MainActivity.kt`, `modules/chatchannels`, `creationbase` |
| Channels and members | Create channels/direct conversations, select and add members, open the channel profile from the conversation title or menu, browse its description and participants in separate tabs, and manage notifications; protected settings and roles | `modules/createstream`, `createdirectstream`, `adduserstostream`, `streaminfo` |
| Topics | List, create, open conversations, mark done, set notification modes | `modules/topics`, `ui/CreateTopic.kt`, notification/done DTOs |
| Channel pictures | Channel pictures appear in the chat list, conversation header, and channel information. They update in real time, and protected channels keep their lock badge. | `modules/streaminfo`, `ui/Avatar*` |
| Folders | Tap a tab or drag the chat list sideways. Personal and Channels show the chats assigned by the server to each folder. Pages and the tab indicator move together. Touch a moving page to catch it, then continue dragging in either direction. The first and last pages overscroll. Manage folders and receive realtime counter updates. | `modules/chatchannels`, `addfolder`, `foldersettings`; `data/EventsRepository.kt` |
| Regular conversations | History, Markdown, sending and editing, optimistic sends reconciled with HTTP and events | `modules/chatdialog/ChatDialogViewModel.kt`, `ChatDialogScreen.kt` |
| Quotes and mentions | Swipe a message left and release past the reply threshold to quote it in the composer. Full/selected quotes, source loading with retry, author snapshots, composer suggestions, atomic mention editing | `SwipeToReply.kt`, `MessageQuoteResolver.kt`, `MarkdownPayloadParser` in `ChatDialogViewModel.kt`, `ComposerMention.kt`, `SendMessageView.kt` |
| Reactions | Display emoji/counts, add and remove reactions, handle aliases | `EmojiReactionsView.kt`, reaction DTOs, `ChatDialogScreen.kt` |
| Selection and deletion | Select multiple messages, confirm deletion, retain failed items for retry | `MessageSelection.kt`, `MessageDeletion.kt`, and related Compose controls |
| Forwarding | Forward to another Workspace conversation with materialized snapshots and attachments; share externally through the Android share sheet and temporary URI grants | `MessageForwarding.kt`, `ForwardContentPreparation.kt`, `ExternalMessageShare.kt`, `ForwardToWorkspaceActivity.kt` |
| Share to Workspace | Choose Exordos Workspace from Android’s share menu for text, links, photos, videos and files. Use the messenger folder tabs and swipes to find a chat. Choose a topic for a channel or a direct chat in the active organization. After selecting a recipient, review attachments and edit the text in the bottom composer, then tap Send. | `MainActivity.kt`, `modules/share/IncomingShare*.kt` |
| Photos and files | Picker/camera, multipart upload, image preview/zoom, download and file sharing through FileProvider | `SendMessageView.kt`, `ImageMessageView.kt`, `AttachmentStorage` in `ChatDialogViewModel.kt` |
| My activity | Inbox based on active unread and topic overrides, navigation to the first unread message/mention, mentions list | `modules/home`, `homeinbounds`, `homementions` |
| Server drafts | Load the server list, open a regular conversation with draft text, delete drafts, remove a used draft after sending | `modules/homedrafts`, `ChatDialogViewModel.kt` |
| Contact profiles | Tap a direct conversation title or a participant to see their photo in a full-width header, presence and contact details. Write, call or share from the profile. Writing from an open direct conversation returns to that conversation. | `modules/chatuserinfo` |
| Profile and appearance | Profile, avatar, presence, connection and UI settings, navigation between profile screens | `modules/profile`, `ownusersettings`, `visualsettings`; `ui/Avatar*` |
| Links | Web links to the selected channel/contact, sharing through the Android chooser | `modules/share/WorkspaceShare.kt` |
| Events | WebSocket replay, backoff, HTTP probing, expired cursor recovery, open-chat history recovery | `data/EventsRepository.kt`, `MessageHistorySnapshot.kt` |
| Push | Firebase service, Android notification channel, navigation through notification intents | `data/MyFirebaseMessagingService.kt`, `MainActivity.kt` |
| Calls | Create a link/room, launch the Jitsi SDK from a chat/channel information screen, send a call-link message | `CallMessageView.kt`, `ChatDialogScreen.kt`, `streaminfo` |

## Chat and topic order

Choose **Profile → Appearance** to sort by last message, unread first or name.
Pins apply within the current folder. Pinned and unpinned chats each put fully
muted chats last. Names use the device language and numeric order. Topic order
always uses recent activity within open, muted and completed groups. Unread
first promotes open, unmuted topics with active unread messages and their
chats. A larger count gives no additional priority.

Search and the share picker show matching destinations without collapsing
them. Otherwise, fully muted chats and channels inactive for 180 days can be
expanded below the list. Pins and the current conversation stay visible.
A direct conversation stays visible regardless of age unless fully muted.
Tapping the last message, including a link, has the same effect as tapping
the row. A chat row shows its topics and a topic row opens the conversation.
Links are active inside the conversation.
Expand the topic preview to see more open topics and then completed topics.
Opening a conversation from the chat list and returning to it both use an
80 ms fade. The selected chat’s topic panel returns in place without
repeating its entrance animation. Returning to Inbox, Drafts or Mentions
keeps the 180 ms fade.
From the topics panel, use Android Back, tap the back arrow or swipe right
to return to the channel list in the same folder. A left swipe during
dismissal brings the same topics back.

The badge shows the active count, or the passive count in gray when there
are no active messages. A muted channel can have exceptions for a topic's
mentions or all messages. Direct chat controls offer all messages or mute.

Opening a chat takes you to the first unread incoming message. If there are
none, you see the latest messages. Inbox still takes you to the first message
that matches your notification settings. Messages count as read as their
bottom edges come into view. Skipping ahead leaves unseen messages unread.
Their backgrounds pulse gently until the server confirms the read. You can
leave the conversation while confirmation is pending. The app retries after
a connection failure. If the server refuses a read, its unread count returns.

The bottom Chat badge counts active unread messages in non-archived chats.
A chat in several folders contributes only once. Quiet messages still have
gray badges in the chat and topic lists. They do not increase the Chat badge,
folder totals or Inbox count.
The [push delivery rules](mobile-push.md) remain independent of list updates.

## Message actions and text selection

Tap the message text, a quote, or the bubble around an attachment to open
the message menu. Tap **👍** in the top row to like the message. Tapping
a link, image or file still opens the link, previews the image or downloads
the file. Swipe left to reply.

Long-press a word in a message body to select text, adjust the native Android
selection handles, then choose **Copy**. The clipboard receives the selected
rendered text, including Unicode characters, without Markdown formatting markers.
The same behavior is available in rendered quotes and decrypted message bodies.
Each rendered text block has its own selection; attachments and locked encrypted
placeholders do not expose selectable plaintext.

Long-pressing the author or timestamp still opens the same menu. In message
selection mode, tapping a bubble selects or deselects the whole message.

## Encrypted chats

The client supports encrypted stream creation, `e2ee` ciphertext, key requests,
manual grants and rejections, owner rotation, local key-generation management,
and requests for historical key generations from a locked message's context menu.
Messages support regular chat actions through a separate plaintext projection:
quoting, editing, selection, forwarding, deletion, and reactions. List previews
are decrypted only with an available local key and a verified context. A device
without the key shows a locked state with a key-request path. Rotation and
uncertain HTTP results preserve the identity of unfinished operations.
See the [encryption contract](encrypted-chats.md) for details.

## Boundaries and unfinished areas

- `CalendarScreen` and `MailScreen` display an in-development placeholder; these
  screens do not implement a working calendar or mail client.
- `CallsScreen` is a placeholder for a separate section. Jitsi integration within
  a conversation does not provide call history or a complete VoIP implementation.
- `HomeFlow` declares more routes than `HomeScreen` exposes. The user menu
  includes Inbox, mentions, and drafts. Declaring `HomeFavorites`, `HomeReactions`,
  or `HomeFeed` does not establish an implemented feature.
- `CreateDraftRequest` and `UpdateDraftRequest` exist, but the composer does not
  call them. Automatic creation/saving of new drafts from Android is not
  implemented.
- Encrypted conversations use regular server files for attachments: Markdown
  links are encrypted, but file bytes, names, and metadata are not.
- Automatic key grants and secret-key transfer through backup are excluded.
  After migrating to another device, request the key again.
- Full offline history and a general durable action queue are not implemented.
  Push/Jitsi require their own infrastructure and real delivery/media checks;
  loopback tests do not establish those results.
- Restore Credentials API is not integrated into the current code. Requirements
  and release applicability are checked separately in the [quality plan](testing.md).

## Crash diagnostics

Release builds include Firebase Crashlytics for uncaught Java/Kotlin failures;
local debug builds disable automatic report collection. The integration does not
add a reporting control or test-crash action to the user interface. Deployment
and first cloud report verification remain release acceptance steps described in
[development](development.md#crash-reporting).

## Polls

Open the attachment menu in an ordinary conversation and choose **Create poll**.
Add up to 20 questions with 2–20 options each. The editor supports correct
answers, multiple choices, anonymity, changes to votes, a deadline, permission
to add options and results shown either immediately or after voting.
Creating a poll leaves any unsent chat text in the composer.

Each tap submits one choice. The card changes after the server confirms the
vote. In a multiple-choice poll without revoting, a voter can still select
additional options. Each question has its own visibility and selection state.
Anonymous polls never offer voter lookup. On public polls, tap the voter count
to load names for a visible result. Forwarding creates a plain snapshot of
the visible results. It does not create another vote.

The author, owner, administrators and moderators can update the deadline,
change who can add options and close a poll. A closed poll is read-only.
The client stores the questions and personalized state together. Previously
cached rows gain these details on the next history refresh.

Regression coverage includes PollMessageTest, PollMigrationTest, PollUiTest and
the loopback vote in ChatHistoryLoadingUiTest. For cross-client acceptance,
create an anonymous two-question poll on the web, vote on just one question
on Android, verify the web update and reopen the conversation. Check that the
other result stays hidden until voting or closing. Repeat in the other direction
with a public poll, review voter names, then close it while the phone is offline.
