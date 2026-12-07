# Session list: multi-client contract

`ChatsState.sessions` is the only drawer catalog. Stored conversations, gateway runtime IDs and historical delegate IDs are not interchangeable. The drawer does not attach to chats, read histories or build another catalog to determine activity.

| Evidence | What AllFather does |
| --- | --- |
| `GET /api/profiles/sessions` | Reads the active filter with the existing profile, source and archive rules. Requests `min_messages=0` so a stored empty conversation can be listed before its first reply. The gateway must actually publish the record. Model, activity and counts are optional, not defaulted to invented values. |
| `/api/ws` event `sessions.changed` | An invalidation **without a row ID**, not a row delta. Coalesces a burst and reconciles the already loaded pages; an invalidation during a read schedules one trailing read. Stable rows keep their values and lazy keys. |
| `session.title` | Applies the stored ID in the payload to the identified row without loading a page. An ambiguous same-ID row across profiles is reconciled instead of guessing. Local rename is immediate; an explicit RPC refusal is not retried as a PATCH. The existing optimistic-concurrency PATCH path is used for detached sessions. Rollback restores the title and its searchability, not the entire row. |
| `session.active_list`, `session.info` | Map runtime IDs to stored IDs; working/waiting are live. Idle alone does not mean a completed turn. An observed transition from live to absent/idle in a successful snapshot can mark a turn finished. Failed or malformed snapshots and socket loss cannot finish a turn. |
| `message.start`, `message.complete`, `message.done`, `tool.start`, `tool.complete`, `subagent.start`, `subagent.complete` | Update the affected row from observed events. A completed tool or delegate is **not** a completed parent turn. No token fetches. Other clients are not guaranteed to receive the initiating socket’s stream. In its absence the list shows the host’s activity timestamp, not an invented tool name. |
| `subagent.roster` | Only positive `subagents` counts for the stored ID produce a badge. `background` and observed/historical children are not added. No badge on failure or on older gateways (`-32601` is remembered until reconnect). |
| Lifecycle | Disconnect clears transient snapshots, event labels and mappings; reconnect re-reads both snapshots and the catalog. While the drawer intersects the window **and** its lifecycle is resumed, a 30-second backstop reads the two aggregate RPCs, never individual rows or histories. Hidden/background drawers do not run the backstop. |

Read marks belong to this client, account, endpoint, profile and stored ID; they are not published as global read receipts. A terminal receipt retains its success/failure/interruption and read flag across recreation. A known message count takes precedence over timestamp changes (e.g. renaming); when counts are absent the server timestamp is the fallback. Phone time is not a watermark. Unknown pre-existing rows start read on the initial baseline; new rows discovered from subsequent catalog changes can be unread. Unscoped legacy read marks are not reassigned to an unauthenticated identity. Stars, drafts, saved searches, layouts and historical delegate trees retain their existing owners.

## Implementation references

Protocol behavior was independently implemented against **hermes-mobile `d6ebc909c5fd7f76fe6224970bf4ac0415594e36`** (Apache-2.0). No reference UI or source files were copied; the fork license is unchanged. Paths in the reference are relative to `app/src/main/java/com/m57/hermescontrol/`:

- `data/ws/EventParser.kt`, `SessionLiveStatusSource.kt`, `SubagentRosterDecoder.kt`: wire events and aggregate RPCs. Fork: existing `HermesClient.parseFrames` → `AppGraph.listen` → `ChatsState`; `GatewaySessionListSource` uses that same client and credentials.
- `ui/sessions/SessionLiveStatusReducer.kt`, `SessionsViewModel.kt` (`startLiveStatusTracking`, `requestLiveStatusSnapshot`, `requestLiveWorkRoster`, `applySessionTitle`): snapshot, change, connection and attention rules. Fork: `SessionListLive`, `ChatsState`.
- `ui/sessions/components/SessionCard.kt` → `SessionLiveStatusIndicator` / `SessionLiveWorkIndicator`: evidence is rendered separately from stored history. Fork: `ChatsScreen.Sidebar` → `SidebarRow` → `DrawerRows`; both metadata switches and the eleven layouts remain.

## Regression gate

`gradlew.bat :app:testDebugUnitTest --max-workers=1 --tests "app.hermesandroid.sessions.*"`

`SessionListSyncTest` uses two real app graphs, **synthetic** host snapshots and parsed wire frames through both inboxes. With one page, each client makes one page read plus one active/roster pair on connection; 400 token frames add no reads; twelve consecutive catalog invalidations add one page read per client. The visible-only backstop performs no page read. `SessionListParityTest` checks optimistic rename, refusal, read receipts, and targeted broadcast title updates; `SessionListEvidenceTest` checks malformed/rebound data; `DrawerSurfaceTest` exercises the badge and existing Compose layouts. This is a local JVM/Robolectric check, not a physical-device or live gateway claim. A client disconnected for an entire turn may detect new messages on reconnect without knowing whether the turn ended successfully: it must not manufacture that terminal state.
