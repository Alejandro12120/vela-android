# Vela for Android

Android client for [Vela](https://github.com/Alejandro12120/Vela), the SSH/SFTP client.

Status: the planned scope is implemented on `vela-core` 0.2.4 and Rust 1.99.1, and the full
instrumented suite and a live SSH session have been checked on an Android 16 (API 36) emulator.
A physical device, biometric signing and TalkBack still need checking (see the manual checklist).
Nothing is released yet.

Implemented: save, edit and delete servers; create, list and delete Android Keystore Ed25519 keys;
view, copy and share their OpenSSH public keys. Connect with Keystore-backed SSH keys or with a
password asked on connect (never saved to disk), verify a new server's fingerprint, inspect its
live key-exchange security and browse remote folders.
Create folders, rename files/folders and delete files, links or whole folder trees on the server.
Download files and folders to a location selected in the system picker, with a foreground service,
progress notification and cancellation. Upload selected files or a folder from the system picker,
with remote conflict choices and background decision notifications.
Keys can require strong biometrics for every use. Biometric signing needs device
verification; CI exercises non-biometric signing through both Kotlin and Rust on Android 13 and 14.
On Android 14 (API 34) or later, Keys also imports an existing Ed25519 private key by pasting its
unencrypted OpenSSH text (`-----BEGIN OPENSSH PRIVATE KEY-----` through the END line).
The bottom-right Add key FAB opens a menu with Generate key and Import key; on Android 13,
the Generate key FAB opens generation directly. The empty state also offers the supported actions.
Passphrase-protected keys, other key types, PEM/PKCS#8 input and file import are not supported.
The imported key is stored only in the Android Keystore and cannot be exported from Vela.

Implemented scope:

- Generate an Ed25519 key in the Android Keystore (never exportable) and share its OpenSSH public key.
- Import an unencrypted OpenSSH Ed25519 private key by pasting its text on Android 14 or later.
- Save servers (name, host, port, user, optional starting folder for Files and Terminal, and either
  an SSH key or password authentication — passwords are asked on connect and never written to disk).
- Connect with post-quantum key exchange (`mlkem768x25519-sha256`) when the server supports it, with
  trust-on-first-use host key verification and a Post-quantum / Classical / Unknown indicator.
- Browse remote folders over SFTP; create folders, rename files/folders and delete files, links or
  folder trees after confirmation.
- See each item's permissions, owner and group, and change permissions of files and folders,
  optionally including a folder's contents.
- Move files and folders within the same server: choose Move, open the destination, then Move here.
- Download files and recursive folders (including empty folders) to system-selected destinations.
  Downloads continue in the background with progress and Cancel in both the app and notification.
- Upload selected files and recursive folders, preserving empty folders and the selected folder name.
  Choose Replace (regular files only), Keep both, Skip or Cancel transfer for remote conflicts,
  optionally applying the choice to remaining conflicts.
- Retry a failed or cancelled transfer from its card without choosing the files again. A single-file
  download asks for the destination again.
- Open a terminal alongside Files on the same connection, with an IME/hardware keyboard, extra keys,
  pinch zoom, scrollback, text selection, copy and paste, up to eight tabs per server and a background
  connection notification. Open terminal here starts a shell in the current or a chosen folder.

## Architecture

- `app/`: Kotlin and Jetpack Compose UI, Material 3 Expressive components only.
- `vela-android-core/`: Rust SSH/SFTP core exposed through asynchronous UniFFI APIs.
- `uniffi-bindgen/`: host-side binding generator, using the same UniFFI version as the core.

The Rust terminal core opens independent PTY/shell channels on an existing connection,
alongside SFTP. It uses `alacritty_terminal =0.26.0` for parsing, damage-tracked row frames,
scrollback, selection, colors and keyboard modes; no local shell or clipboard access is used.
See [the terminal API contract](docs/terminal-core.md) for the Kotlin-facing methods,
rendering format, defaults, lifetime and CI verification notes.

The session has Files and Terminal destinations. Terminal opens one shell on first use and retains
it across navigation, rotation and Activity recreation. A 56dp tab strip sits below the status bar;
content respects system bars/cutouts. The NavigationBar hides while the terminal keyboard is visible.
Back first hides the keyboard, then returns to Files. Leaving Files confirms closing an open
terminal; with active transfers the existing cancel/keep choices also explain terminal closure.
A disconnected session uses the existing reconnect flow; reconnect creates a fresh shell. When a
shell closes while SSH remains connected, the channel is released and the session returns to Files.
A reported nonzero status shows a short “Terminal exited with status N” snackbar; zero or missing
status is silent. Opening Terminal again starts a new shell. A dropped connection or failure to open
stays on Terminal with its existing recovery actions.

Up to eight terminal tabs share the connection, each with its own channel, history, title and
selection. Tabs show the sanitized server title, or “Shell N” with a number not reused during the
session. Closing a tab closes only its channel. A shell that exits is removed and an adjacent tab is
shown; the session returns to Files only after the last one. Switching tabs releases sticky
modifiers and drops uncommitted IME text. Hidden tabs keep receiving output and take the current size
when shown. Reconnecting opens one fresh shell, not the previous set of tabs.

Touch and hold selects a word with haptic feedback; dragging, then or later, moves the end of the
selection. While text is selected the tab strip becomes a bar of the same height with Clear, Whole
lines, Copy and Paste, so the terminal is not resized. A tap, Back or any input clears the selection.
Dragging does not scroll while text is selected, and output that scrolls the selection ends the drag;
touch and hold again to select anew. Paste is also always in the tab strip, enabled when the
clipboard has text. Ctrl+Shift+C and Ctrl+Shift+V copy and paste from a hardware keyboard. Paste goes
through Rust, which removes ESC and adds bracketed-paste markers when requested. The server can never
read or write the clipboard.

The platform Canvas draws cached row display lists, rebuilt only from damaged Rust rows. A single
process-scoped consumer coalesces updates to display frames. UTF-8 byte ranges are decoded before
drawing; backgrounds precede glyphs to preserve wide characters. Stable Compose text-input sessions
provide the Android InputConnection, buffering composition until commit, with suggestions/autocorrect
disabled. Terminal input is streamed to the server and is not retained as editable field history.
The two-row Material extra-key bar offers sticky, one-shot Control/Alt, repeatable 24dp Material
Symbols arrows (fixed directions in RTL) and a
persistent FN layout containing F1–F12. The second normal row includes one blank slot before the
keyboard toggle to fit the requested nine-column grid. Rows are 48dp high; on a 411dp display keys
are about 45.7dp wide. At large system font sizes both rows scroll together to retain readable labels.
The system monospace default is measured at 1sp to fit about 88 columns across a 411dp reference
width (roughly 8sp at normal font scale); actual columns/rows follow available pixels and measured
cells. Pinch clamps the font to 6–32sp and persists app-wide in SharedPreferences. Size, inset and
zoom changes debounce remote PTY resize by 100ms. Drag/fling scroll history; alternate-screen drags
send Up/Down instead. The terminal bell gives brief haptic feedback.

Terminal defaults use dynamic Material surface/onSurface/primary. VGA ANSI16 entries meeting 4.5:1
against the surface are retained; lower-contrast entries mix toward onSurface until they meet that
threshold. Server palette overrides and extended xterm colors retain their normal meanings and can
choose lower contrast. No app theme picker or static fallback scheme is added.

A separate foreground service runs only while a shell is opening/open. Its ongoing notification
says “Terminal connected to <server>” (or “N terminals connected to <server>”), opens Terminal, and
offers Disconnect. Disconnect closes the terminal/session UI while preserving a connection needed by active transfers until their existing
service finishes. The first terminal opening requests notification permission; denial does not
block terminal use. API 34+ uses specialUse with a
manifest subtype describing an interactive SSH shell; this user-driven session is distinct from
bounded dataSync transfers. The service has its own channel/ID and does not own transfer cleanup.
No automatic process-death shell restoration yet.
Sources checked 2026-12-08: [foreground service types](https://developer.android.com/develop/background-work/services/fgs/service-types#special-use),
[notification permission](https://developer.android.com/develop/ui/compose/notifications/notification-permission).

The connection layer uses [russh](https://github.com/warp-tech/russh), asks Kotlin to sign
with the Keystore key, and runs SFTP through `vela-core` from Vela, consumed as a git dependency
pinned to a commit. russh uses the `ring` backend and pure-Rust ML-KEM, with AWS-LC disabled.

`connect` takes a target, a `KeySigner` and a `HostKeyPrompt`. Callers supply an app-private
`known_hosts_path` (for example `File(context.filesDir, "known_hosts").absolutePath`) and display
the host, port, algorithm and SHA-256 fingerprint before accepting an unknown host. A changed
key fails immediately and never offers a trust prompt. The file uses OpenSSH host lines, or
`[host]:port` for nonstandard ports; existing hashed host entries are recognized. It is app-owned,
not an imported system known-hosts file or a certificate-authority store.
Errors are typed; Kotlin exposes each error payload's Rust `message` as `detail` to avoid
colliding with `Exception.message` in UniFFI-generated code.

Create the Kotlin bridge with `KeystoreSigner.create(keys, id, activityProvider)` from a coroutine.
Its public-key callback uses a cached public line; Keystore operations run on `Dispatchers.IO`.
For biometric keys, pass a provider returning the current foreground Activity. A fresh initialized
`Signature` is authorized by the system prompt for each signing operation; it never leaves Kotlin.
Without an Activity provider a biometric key fails closed. Strong-biometric enrollment and signing
must be checked on a device because CI has no enrolled biometrics.

`parse_openssh_ed25519` checks the OpenSSH format, rejects encrypted/non-Ed25519 keys and validates
the public key against the private seed. Parsing and Keystore import run off the main thread;
Kotlin passes the returned seed directly to `KeystoreKeys.importEd25519` and wipes it on every exit.
The paste dialog keeps private text only in composition memory, never saved state or preferences,
and clears it when closed or recreated. Its bounded multiline field and scrollable content keep
the name, inline guidance, biometric switch and actions reachable with the keyboard or large fonts.
Android 13 still supports generating/signing with Ed25519 keys, but import is hidden and refused:
that platform's Keystore cannot sign with imported Ed25519 keys. Android 14 imports do not read
`KeyInfo`, which fails for these keys even when signing works.

Directory entries follow `vela-core::Entry::is_directory`, including symlinks whose targets are
directories. Listings put folders first, then case-insensitive names with a deterministic tie break.
`RemoteEntry.is_symlink` distinguishes links from real folders for delete confirmation while
preserving folder navigation through links.
Remote non-UTF-8 names use Unicode replacement characters at the UniFFI string boundary.
Call `disconnect` when finished; it closes SFTP before SSH and may be called repeatedly.
`is_connected` reports the transport state, so the browser can distinguish a closed session from
a directory read failure. The UI refreshes this state and the security indicator every five seconds,
and checks transport state immediately after a failed listing or remote mutation. The Android bridge
maps a known `io::ErrorKind::AlreadyExists` to a distinct error; other SFTP failures retain generic
access/retry guidance without claiming that permission was denied.

`Connection::create_dir(parent, name)` creates a child folder; `rename(path, new_name)` stays in the
same parent and uses vela-core's occupied-name check. Names must be nonempty, differ from `.` and
`..`, and contain neither `/` nor NUL; legal spaces are preserved. Mutation paths are absolute and
reject parent traversal. `delete(path, is_directory)` rechecks the entry with `Session::stat` (lstat),
uses `remove_file` for files/links and `remove_tree` for real directories. The boolean records consent
to recursive deletion: a cached file that has become a directory is refused until the user refreshes
and confirms folder deletion. Tree deletion does not follow symlinks. Root and the user's home
directory are protected, including resolved directory paths through parent aliases. Remote changes
by other clients can still race an operation; rename's destination check does not reserve the name.

The browser offers New folder and per-item Download/Rename/Delete menus. Name dialogs retain nonsecret input,
select the existing name for rename and submit with IME Done. File/link deletion names the item;
folder deletion warns that all contents will be permanently deleted and cannot be recovered, with
an error-colored Delete folder button. Operations show inline progress
and errors, disable actions while running and refresh the current listing on success.

`Connection::start_chmod(path, mask, bits, scope)` runs vela-core's `Session::chmod_tree` and returns
a `ChmodJob` that is already running: `processed` counts examined items, `cancel` stops between items
and `finish` returns the outcome once. Dropping the job cancels it. Only bits in `mask` change; an
empty mask is refused. Symbolic links are skipped, never followed. `ChmodOutcome.items` counts items
examined, including those already matching, because vela-core does not report them apart.

Rows show symbolic permissions and `owner:group` when the server reports them; links show only their
owner, since they have no permissions of their own. Permissions is offered for files and folders, not
links. Checkboxes change only the bits touched, while a typed octal mode sets all twelve bits, so
typing `755` also clears special bits. Folders add four scopes. While a change runs, Cancel stops it;
items already changed stay changed. The dialog closes with a snackbar summary, or stays open with the
error when nothing could be changed.

Servers are stored in app-private `filesDir/servers.json`, with a version-1 JSON envelope containing
`servers` and each server's `id`, `name`, `host`, `port`, `user` and `keyId`. `ServerStore` uses
`AtomicFile`, a shared coroutine mutex and `Dispatchers.IO` for read/modify/write. A missing file
means an empty list; unreadable, malformed or unsupported files produce an error and are not
overwritten by save/delete. Removing a server keeps its Keystore key and known-host identity;
removing a key leaves servers visible with a “Key missing” message and a way to choose another.

Servers is the root screen. State-based navigation and `BackHandler` open Keys, a scrollable
full-screen server form and a session. The form keeps related fields and their inline validation
together with room for a keyboard and large text; a radio-button dialog selects a key. Saveable
form state is retained when opening Keys and across rotation. `VelaApplication` owns one process-scoped
`SessionHolder`: the Connection, cancellable connection/listing/mutation jobs, remote dialogs,
host-trust answer, five-second status refresh and serialized transfer queue. `ServersViewModel`
attaches to it and keeps server persistence/UI state. Generation guards isolate old-session cleanup.
The holder's biometric signer provider uses a weak reference updated on Activity resume and cleared
on pause/destroy. It never retains an Activity across recreation.

Back from a session with active/queued transfers asks “Cancel transfers and disconnect?”.
Cancel transfers cancels the queue and disconnects after cleanup. Keep transferring returns to the
server list while the queue finishes, then disconnects. Transfer rows remain visible on that list;
new connections wait until the retained queue is empty. Destroying a ViewModel does not disconnect
active transfers. With an attached session UI, finishing a transfer keeps browsing available.
Idle browsing never starts a foreground service.

When a session screen resumes, Vela checks the transport and makes at most one automatic reconnect
attempt if the connection dropped. It reuses the saved server and current folder, falling back to
home only when SFTP reports that folder missing. Permission errors stay on that folder. The existing
“Reconnecting…” progress, biometric authorization and TOFU flow apply; cancelling authorization or
another failure leaves the disconnected screen with manual Reconnect. A changed host key remains
a blocking error. Reconnect dismisses old remote-action dialogs and never replaces an active
transfer's connection. Idle sessions have no permanent notification or keep-alive service.
Android 15 and later close an app's sockets about five seconds after a system picker covers it, so a
queued transfer checks the connection before it starts and replaces it if it has dropped. A transfer
that is already running is never moved to another connection.
Pending upload/download picker requests retain the session across Activity destruction in the same
process; an explicit session exit still discards them. System Activity destruction releases an idle
connection while retaining the open server/folder as a resume target in the process. After a detached
transfer finishes, it likewise releases its connection and keeps that target unless the session was
explicitly left with Keep transferring.

### Transfers and downloads

The per-entry Download action supports files, folders and explicitly selected links to folders.
A link to a file is downloaded as file contents. For a selected folder link, the Rust bridge
resolves only that top-level path with `Session::realpath` before `enqueue_staging`. SAF uses the
link's selected display name, independent of the target's basename. Nested links to folders retain
vela-core's skip policy, including links back into the same tree; the completion message reports
their count (for example, “2 links to folders were skipped”). Broken links and unsupported items
also contribute to the skipped count. Any staging error fails the job before saving its contents.

UniFFI `Connection::download(sources, staging_dir, limit_bytes)` validates named absolute source
paths without NUL or parent traversal, then enqueues work on vela-core's worker. It releases the
bridge SFTP mutex before planning/copying. `TransferJob::next_event` returns Status, Planned,
SizeLimit, File, Progress, Item and Finished events, then None when the channel closes; `cancel`
signals cancellation. Progress bytes are cumulative across the staging job, not deltas or per-file
counts. Finished preserves files/bytes/copied/skipped/errors. A conflict in fresh private staging
is unexpected: the bridge answers Cancel and emits a failed Item, with no overwrite or conflict UI.

The file picker uses ACTION_CREATE_DOCUMENT, the selected filename and a MIME type derived from
its extension (`application/octet-stream` fallback). Folder downloads use ACTION_OPEN_DOCUMENT_TREE,
then create a child folder with DocumentsContract; providers may rename occupied names and Vela
uses the returned URI. The recursive saver preserves empty directories, checks cancellation between
buffered chunks and never follows staged symlinks. All copying and provider IO run off Main.
The start-service intent forwards the destination grant before the Activity can finish.
The queue retains the returned SAF permissions until the last job using that destination ends,
so Activity destruction does not revoke access. Providers must support persistable write grants.
Failures and cancellation delete the newly created destination when the provider permits it;
cleanup failures are reported. The selected parent tree itself is never deleted.

Staging lives in app-private `noBackupFilesDir/transfer-staging/<job>`, outside cache storage so it
cannot be purged as cache during a transfer. Each job gets the volume's available bytes from StatFs,
minus the larger of 10% (rounded up) and 256 MiB. The native size guard enforces this budget during
planning and copying. Jobs run serially and recompute the budget before starting. Staging is removed
after success, failure or cancellation, after draining native cleanup; leftovers are swept on the
next process start. There is no resume after process death. Force-stop/process death may leave a
partial destination that must be removed manually, and an unreleased destination grant.

`TransferService` runs only for a nonempty queue with foreground-service type `dataSync` and the
FOREGROUND_SERVICE / FOREGROUND_SERVICE_DATA_SYNC permissions. It promotes itself promptly before
starting work, uses a low-importance “Transfers” channel, and stops when the queue is empty.
The notification names the item and phase, shows byte progress when totals are known, opens the
app when tapped and offers Cancel. Completed, failed and cancelled jobs post a final, non-ongoing
notification. The in-app card uses the same phases, including a separate “Saving…” phase for SAF,
and completion/failure also appears in a Snackbar.
Uploads use upload wording and icons throughout, including preparation, conflict notifications,
results and accessible Cancel labels. Failure results add one short reason: a closed transport,
the first failed native item, a typed connection detail or an exception fallback. Paths, document
URIs, credential/key diagnostics and long opaque values are redacted before notifications or UI.
Service-start failures, unexpected service destruction and the Android time limit report distinct
reasons. The foreground service remains active through preparation/copying/planning and cleanup;
its idle-stop path removes foreground status only if Android accepts the stop for that start ID.

The SSH transport sends a keepalive after 30 seconds without incoming traffic (russh's default
three-unanswered-probe limit), covering local preparation and conflict-decision waits without SFTP
traffic. This does not start a service while browsing. Android's
[App Standby guidance](https://developer.android.com/training/monitoring-device-state/doze-standby)
exempts an active foreground service from app-idle classification, but Doze can still suspend network
access, and a foreground service does not itself hold a CPU wake lock. Backgrounding, task removal,
screen-off power restrictions and force-stop/process death are distinct cases; see the
[service lifecycle](https://developer.android.com/reference/android/app/Service#onTaskRemoved(android.content.Intent))
and [awake guidance](https://developer.android.com/develop/background-work/background-tasks/awake).

When first starting a download or upload, Android's POST_NOTIFICATIONS permission is requested through the Activity
Result API. Denial does not block transfers; notification-drawer progress, results and Cancel are
hidden, so use the in-app Cancel control or Android's active-apps foreground-service controls.
On Android 15+, dataSync foreground services have a six-hour allowance per 24-hour period (reset
when the app returns to the foreground). `Service.onTimeout(int, int)` cancels the queue and stops
the service promptly; the process queue drains native cancellation and cleans staging/destinations.
Cancellation cannot interrupt a provider's already blocking IO call; cleanup follows when it
returns. Results can still be posted after the service stops. Transfers use no new dependencies.

Host unit tests cover host-file persistence, fingerprints, security classification, sorting,
remote name/path validation, protected deletion paths, transfer event/summary mapping and
unexpected staging conflicts, upload source validation and conflict metadata/answering.
Thirty-five ignored integration tests run only in
the SSH CI job against Debian trixie's OpenSSH 10: ML-KEM/classical exchanges, host-key rejection/change,
listing, mkdir, rename collision refusal, file delete, recursive tree delete and directory-symlink
unlink; file/file-link downloads, nested/empty folder downloads, staging limits, large-file
cancellation and selected folder links with reported nested-link skips; file uploads with mode/mtime,
merged nested/empty folder uploads, all four upload conflict answers, apply-to-all across duplicate
selected filenames, large-upload partial/temporary cleanup, and cancellation/drop while a conflict
is pending followed by another queued upload; terminal command/input echo, resize, independent shells
alongside SFTP, alternate-screen entry/exit, channel-only close, remote exit status after EOF and
opening in an initial directory; moves within the server; chmod of files and every folder scope, and
its cancellation; and retrying an upload that left a partial file behind.
Deletion tests also check
stale file-to-folder consent, root/home protection and nested links. The link integration case checks
staged target contents and selected-name placement with plain files; JVM copy tests exercise the
same selected-name mapping and recursive saver used by SAF.

### Uploads and remote conflicts

The browser's Folder actions FAB opens a stable Material3 menu: Upload files, Upload folder and
New folder. The toggle announces expanded/collapsed state; selecting an action or pressing Back
closes the menu. The upload destination is the displayed remote folder at the moment the picker
opens, even if browsing changes before the selection returns. Completion (including partial failure
or cancellation after native work starts) refreshes that folder if it is still displayed.

Files use OpenMultipleDocuments with `*/*`; folders use OpenDocumentTree. The queued job reads
DocumentsContract metadata/children and copies into the same private staging area and byte budget
as downloads, before any remote write. Empty folders and the selected tree's top-level display name
are preserved. Every display name is checked against the remote-name rules; invalid names and
repeated sibling names are skipped and reported, never renamed or overwritten in staging. Each
selected root has a separate staging subfolder, so two selected files named alike both upload and
produce ordinary remote conflicts. Provider failures or exhausted staging space fail preparation;
partial staging is removed. Preparation/copying shows bytes and supports Cancel between chunks
and provider results; an already blocking provider call must return before cancellation can proceed.
The copier bounds depth to 128 and entries to 250,000 to reject cyclic/oversized provider trees.

Staged files get mode 0644 with android.system.Os.chmod and retain the provider's last-modified time
when known. Vela-core copies file metadata; uploaded folders use the server's default permissions.
The start-service intent includes every selected URI in ClipData and forwards read grant flags;
read permissions are persisted/refcounted until the last queued user ends, including shared trees
used for both uploading and downloading. Providers must support persistable read grants. Finishing
the Activity does not revoke the service's access. Startup sweeps interrupted local staging; there
is no process-death resume, and a force-stop may leave an unreleased URI grant or remote temporary
file requiring manual cleanup. Normal cancellation drains native cleanup before deleting staging.
Completed remote items remain if later items fail or the transfer is cancelled; cancellation does
not roll back an earlier successful item.

UniFFI `Connection::upload(sources, remote_dir)` validates existing absolute local files/folders
and an absolute remote destination, clones the session and releases the bridge lock before calling
`enqueue_transfer(Spec { direction: Upload, … })`. The bridge forwards Conflict events with both
items' kind, size and modified time. `TransferJob::answer_conflict(choice, apply_to_all)` consumes
one pending conflict; a stale answer returns NoPendingConflict and unsafe overwrite returns
CannotOverwrite while keeping the prompt pending. Cancelling/dropping a job unblocks its worker.
Download staging conflicts keep the earlier Cancel + failed Item behavior.

The process-scoped queue owns the conflict and checkbox state: rotation, Activity recreation and
reopening the app in the same process show the pending dialog again. Back/outside taps leave the
dialog open, so a user must choose an explicit answer. Keep both is the prominent, non-destructive
action and gets a numbered filename; Replace is secondary/error-colored and available only for
regular-file over regular-file conflicts. Skip leaves that existing item alone. Cancel transfer
stops the current job. Apply to all affects remaining conflicts in this job only. Same-type folders
merge without prompting. Upstream applies a saved Replace policy to later conflicts too; a later
incompatible type fails that item rather than replacing it, and the result reports failure.

While the app is not visible, a high-importance Transfer decisions channel posts “Transfer needs
your decision”. Tapping opens MainActivity and its pending dialog, including after Keep transferring
returned to Servers. The decision notification clears when answered/cancelled or the app resumes;
the foreground progress notification shows “Waiting for your decision”. If notifications are denied,
reopen the app to answer the pending dialog. No upload/conflict dependencies or experimental APIs
were added.

Requires Android 13 (API 33) or later.

## Building

Builds and tests run only on GitHub Actions. Every pull request produces a debug APK as a workflow
artifact. See [AGENTS.md](AGENTS.md) for the jobs and their commands.

CI installs Gradle 9.9.3 directly; there is no Gradle wrapper. Gradle builds the Rust library for
`arm64-v8a` and `x86_64`, generates the Kotlin bindings, and packages both ABIs in the APK. All
generated sources and native libraries stay under `app/build/`. The app requests Internet access
for SSH and opens the Servers screen with a Material 3 Expressive theme that follows the
device's light/dark mode and dynamic colors. Private keys remain in the Keystore; only names and
biometric flags are stored in app-private SharedPreferences. App backup and device-to-device transfer are disabled because
restoring metadata cannot restore a Keystore private key. The biometric permission is used to
check enrollment before creating a protected key and to authorize each use of that key.

Terminal JVM tests run the real `TerminalHolder` with fakes of the generated native classes
(`app/src/sharedTest`, also used by instrumented tests): tab lifecycle, cap, remote exits, resizing,
titles, selection and clipboard routing. They also cover touch-to-cell mapping, clipboard shortcuts,
extra-key/native mappings, sticky modifier consumption, FN layouts,
size/inset/cell constraints, zoom bounds, sparse UTF-8 frame merges and exit-status notice policy.
API 33/34 Compose tests check extra-key labels/callbacks (including RTL arrows), checked and
announced state, FN swapping, keyboard toggle, Files/Terminal selection and shell-close navigation
with absent/zero/nonzero status versus transport/open failure, the tab strip, the selection bar,
long-press/drag/tap selection and hardware clipboard shortcuts. Hardware Window screenshots through
PixelCopy verify actual TerminalSurface glyphs survive later hidden/blank rows in dynamic light/dark
schemes and after a font change without new output, that selected cells use the selection
background, and that the surface never paints over the bar above it. Device IME and real SSH lifecycle checks remain
necessary.

JVM unit tests cover OpenSSH encoding, strict SPKI validation, the RFC 8032 test-1 public key,
host/port validation, breadcrumb paths, remote names, typed error messages, overflow-safe staging
budgets, filename/MIME fallbacks, progress formatting, recursive copying (including empty folders),
staged-symlink refusal and cancellation between copy chunks. Upload staging tests use the production
provider-independent copier for nested/empty folders, selected names and metadata, duplicate selected
roots, invalid/repeated sibling names, a shared byte budget, stream closure on cancellation and
provider-cycle depth limits.
The API 33 emulator test signs in the Keystore, verifies solely from the exported OpenSSH line,
rejects a tampered message, checks that the private key is not exportable, and deletes the entry.
Because API 33 lacks an Ed25519 public-key factory in its platform providers, verification uses
an explicit Bouncy Castle provider instance in the instrumented test only. The app has no Bouncy
Castle dependency and the test does not register a provider globally.
Additional instrumented tests round-trip, update and delete saved servers in an isolated directory,
and exercise the real suspending host-trust prompt through its Compose dialog, checking the full
fingerprint and both trust/cancel answers.
JVM tests cover the automatic reconnect decisions (on resume and before a transfer) and bounded/redacted failure-reason formatting.
The SSH listing case distinguishes a deleted folder from access denial for reconnect fallback.
Transfer Compose tests check the leave-session confirmation callbacks, the saving row's named
Cancel control, phase and byte count, and the upload Planning row's accessible Cancel label.
Upload conflict tests check incompatible Replace hiding,
each answer with both checkbox values, whole-row checkbox taps, and Back preserving the prompt.
Browser FAB tests check all three callbacks, accessible state and closing on selection/Back on
both API levels. Real DocumentsProvider copying, foreground/background lifecycle
and Android 15 timeout behavior remain device/manual checks.
The folder-delete Compose test checks the named folder and permanent-loss warning, the Delete folder
button and both callbacks without an SSH connection.
The Keys FAB test checks both menu actions and their callbacks on API 34, including the accessible
expanded/collapsed state and closing on selection; API 33 checks direct generation without import.
The instrumented matrix runs on API 33 and 34. On API 34 it also parses a committed test-only
OpenSSH fixture through UniFFI, imports it, checks the exported public line, verifies signatures
through Rust's signer self-test, checks non-exportability and deletes the key. API 33 skips that
test and verifies that the import API refuses the operation. Rust host tests cover valid,
encrypted, RSA, malformed and mismatched public/private input.

The launcher icon uses the artwork of Vela's `packaging/icons/vela.svg`, with a monochrome layer for
themed icons.

The [Material Symbols](https://github.com/google/material-design-icons) vector drawables are
licensed under [Apache-2.0](third_party/material-symbols/LICENSE).

## Manual checklist

1. Install the debug APK from the pull request's `vela-android-debug-apk` Actions artifact on Android
   13 or later. Open Keys from the Servers top bar. On Android 14 or later, tap the bottom-right
   Add key FAB → Generate key; on Android 13, tap Generate key directly. With the menu open,
   system Back must close it before leaving Keys. Generate a key and confirm its details hide the FAB.
2. Copy its OpenSSH public key and append it to `~/.ssh/authorized_keys` for your account on a test
   SSH/SFTP server. Keep appropriate server-side file/directory permissions.
3. Return to Servers and add its host, port, user and key. Check that blank name uses the host and
   that missing/incorrect fields display guidance. Rotate while editing to check retained input.
4. Tap the server. Compare the full SHA-256 host fingerprint against an independently verified value
   from the server administrator. Cancel once, then reconnect and choose “Trust and connect”.
   Reconnecting to an unchanged trusted host must not prompt again.
5. Inspect the security chip and its algorithm dialog. A compatible OpenSSH 9.9+ server can negotiate
   ML-KEM (“Post-quantum”); a classical-only server reports “Classical”.
6. Browse folders from the remote home directory, navigate with breadcrumbs and Up, and check file
   sizes/dates, an empty folder and a folder your account cannot read. Files have no open action;
   their overflow menu offers Download, Move, Rename, Permissions and Delete.
7. Disconnect with Back. Reconnect, close the server-side session and check the Reconnect/Back to
   servers state. Try cancelling during connection and rotate while a host-trust prompt is open.
8. On a disposable test server, change its host key after trusting it. Vela must stop the connection,
   show the new fingerprint and offer only Close. Do not change a production host key for this test.
9. Edit/delete a saved server, and delete a key used by another server to check its “Key missing”
   state. On a device with enrolled strong biometrics, repeat connection with a biometric key.
10. Check light/dark mode, TalkBack (including one labeled biometric switch) and 200% font scale.
    Confirm fields, controls, the full fingerprint and long paths remain reachable by scrolling.
11. On Android 14 or later, open Keys → bottom-right Add key FAB → Import key, enter a unique name
    and paste a disposable, unencrypted OpenSSH Ed25519 private key including both boundary lines. Check its public key
    matches the original and connect with it. Repeat with biometrics on an enrolled device.
    Check passphrase-protected, RSA, incomplete text and duplicate-name errors, then cancel/reopen
    and rotate the dialog to confirm the private text is cleared. On Android 13 confirm there is
    no Import key action. Never use the committed test fixtures on a real server.
12. On a disposable test folder, open Folder actions → New folder. Check empty, `.`, `..`, slash and occupied-name
    errors; create a folder with spaces and confirm the listing refreshes. Rotate during a dialog
    and during an operation; the input/progress must remain and the operation must run only once.
13. Rename a file and a folder from their overflow menus. Check the name is selected initially,
    IME Done submits, the parent stays the same and an occupied destination is refused without
    modifying either item. Check generic errors for an account without write access.
14. Delete a disposable file: cancel once, then confirm and check the refreshed listing. Delete a
    nested disposable folder: verify the name, permanent-loss warning, Delete folder label, error
    color; confirm and check that all nested contents are removed.
    Attempt to delete your home folder from its parent listing; it must be refused.
15. Delete a symlink to a disposable folder and verify that only the link disappears and the target
    tree stays intact. Repeat with a symlink inside a recursively deleted folder. Check TalkBack
    announces each overflow as “More options for [name]” and can reach every dialog action at 200%
    font scale in light and dark mode. Disconnect/reconnect after a failed operation.

16. Download a file to a location in the system picker; compare contents and try an unknown extension.
    Download a nested folder with an empty subfolder and verify both structure and contents. Repeat
    to an occupied name: the provider may choose a new name; existing content must stay intact.
17. Download a selected link to a folder. Confirm the saved folder uses the link's display name.
    Include a nested folder link in its target and check that it is absent from the saved tree and
    counted in the completion message. Download a file link and compare its target's contents.
18. Queue multiple downloads. Check planning, downloading and Saving… phases, bytes and determinate
    progress. Cancel one from its in-app control and one from the progress notification; check the
    final cancellation message and that staging/partial destination data is removed where supported.
19. Press Home/open recents during Planning…, Downloading… and Saving…; rotate and finish/reopen the Activity.
    Repeat with “Don’t keep activities” enabled and swipe the task from recents during a transfer.
    Downloads must continue, and tapping the notification must open Vela. Back from the session:
    test both Cancel transfers and Keep transferring. With Keep transferring, the server list shows
    progress, blocks another connection until completion and disconnects afterward.
20. Deny notification permission on a fresh install and download anyway; use in-app Cancel.
    Later enable notifications in system settings and check foreground and final notifications.
    Try a destination provider refusing writes/deletion: report failure, warn if cleanup was refused,
    and keep the selected parent folder. Check long names and transfer cards with TalkBack/200% fonts.
21. On a disposable emulator with little free device storage, download beyond the staging budget.
    Check the low-space message and cleanup; free space and retry. Force-stop mid-transfer and reopen
    to verify private staging is swept (remove any partial destination manually).
22. On an Android 15+ disposable emulator, use the official shortened dataSync timeout procedure:
    [foreground-service timeout testing](https://developer.android.com/develop/background-work/services/fgs/timeout).
    Confirm the service stops promptly, transfers cancel, and staging/partial destination cleanup
    completes without a service timeout crash. API 33/34 CI cannot exercise this callback.

23. Open Folder actions and check all three actions and TalkBack expanded/collapsed labels on Android
    13 and 14. Back must close only the menu. Upload multiple files (including two different documents
    with the same display name); upload a nested folder with empty subfolders and a name containing
    spaces. Compare names, contents, new-file mode 0644 and known modified times on the server.
24. Start a picker in folder A, destroy/recreate the Activity while the picker is open (including
    “Don’t keep activities”), then confirm the selection is queued and still targets A.
    Press Home/open recents during Preparing…, Copying…, Planning… and Uploading…; rotate and
    finish/reopen the Activity, then repeat by swiping the task from recents while the service runs.
    Check continued transfer, progress, cancellation, retained provider access, upload icons and
    “Uploaded”/“Upload cancelled” results. Back during Planning… and Uploading…: choose Keep transferring;
    the upload must finish before the retained connection closes. Repeat for downloads.
    Test local and cloud providers, unknown modified times, read-grant refusal and read failures.
    With a test provider, supply invalid/duplicate sibling display names; check skipped reporting
    and that no staged/remote item is silently renamed or overwritten.
25. Upload over existing disposable files. Check the existing/new kind, size and localized modified
    time, then each of Replace, Keep both, Skip and Cancel transfer. Check that incompatible types
    hide Replace and matching folders merge. Turn Apply to all on by tapping the label/far side of
    its row, then verify the next conflict needs no prompt; repeat for Replace/Keep both/Skip.
    Check that a later incompatible item under Replace-all fails without overwriting it.
26. Rotate/recreate with the conflict open and checkbox selected: both must remain. Back and outside
    taps must leave the dialog waiting. Background before a conflict arrives; verify the high-importance
    decision notification and waiting progress text, tap it and answer, then confirm the decision
    notification clears. Repeat after Keep transferring, and with notifications denied (reopen Vela).
27. Cancel while copying from SAF, while waiting for a decision, and during a large native upload,
    from both the app and notification. Check local staging cleanup and no in-progress remote partial
    or temporary file; earlier completed remote items remain. Queue another job to check unblocking.
    Upload beyond the staging budget and check low-space failure before remote writes. Repeat the
    Android 15 timeout procedure for uploads and verify cleanup. Review conflict metadata/actions at
    200% font size with TalkBack and in light/dark mode; every action must remain reachable.
28. Browse a nested remote folder, press Home, close the server connection externally, then return.
    Check one “Reconnecting…” attempt, the same folder and usable entries. Repeat with a biometric
    key: authorize, then repeat and cancel authorization; the disconnected screen must keep manual
    Reconnect without another automatic prompt until a later resume. Remove the folder while away:
    return to home. Deny its permissions instead: keep the folder error without falling back.
    Leave the session before returning: no reconnect. Repeat while an upload/download is active:
    no reconnect or replacement of its connection. Open a rename/delete/new-folder dialog before
    disconnecting: reconnect must dismiss it. Change the server host key while away: the hard-error
    dialog must remain, with no automatic acceptance/retry. Restore the original key after testing.
29. Interrupt the network during upload and download Planning…/copying and inspect both snackbar
    and final notification for a short useful reason. Repeat with source/destination access denied
    and with an unavailable provider. No private local path, document URI, credential or key data
    should appear. Queue another transfer as the previous service stops; it must retain foreground
    status and run. Recheck Android 15 timeout results for the explicit time-limit reason.

30. Open Terminal and tap the surface. With Spanish Gboard type commands containing ñ, accented
    vowels and composed/dead-key text; check Backspace, Enter, composing deletion, keyboard hide/show
    and Back (keyboard → Files → leave confirmation). Try Control-C/D/L and Alt combinations using
    one-shot extra keys, arrows held down, Tab/Shift-Tab and FN → F1–F12 → FN. Verify TalkBack
    announces every key and Control/Alt/FN On/Off, plus selected navigation destinations.
31. Run vim, htop and less on a disposable server: check alternate-screen entry/exit, colors,
    bold/italic/underlines/inverse/dim/hidden, wide/combining characters, cursor styles and arrow
    scrolling. Produce long output, then drag/fling history and type to return to the bottom.
    Switch Files/Terminal during a transfer; both must use the same live connection.
32. Rotate/recreate the Activity (including Don’t keep activities) while typing and while a shell is
    idle; the shell/PID and content must survive. Pinch between minimum/maximum zoom, rotate,
    leave/reopen and restart the app to check persisted font size. Check landscape/cutouts,
    light/dark mode and 200% font scale; extra-key rows scroll together when needed.
33. Press Home for several minutes with a terminal open, then reopen from its ongoing notification.
    Check the same shell remains usable. Repeat with notifications denied; reopen through launcher.
    Disconnect via notification without transfers, then during upload/download: shells close while
    transfers finish and the retained connection closes afterward. Check the two services’ separate
    notifications and no stale terminal notification after shell exit/leave.
34. Run exit and exit 7; each returns to Files, removes the terminal notification and leaves Files
    usable on the same connection. Only exit 7 shows “Terminal exited with status 7”. Repeat with a
    server that closes the shell channel without an exit status; it returns silently to Files.
    Open Terminal again after each exit and verify a new shell/PID. Repeat while already on Files
    and during a transfer. Disconnect the network/server and reject a shell/PTY request; neither
    should switch destinations or show an exit snackbar. Disconnect the network/server,
    resume and test normal reconnect and biometric cancellation; a successful reconnect gets a fresh
    shell. Test a hardware keyboard’s Escape, Tab/Shift-Tab, arrows, Home/End, Page up/down,
    Insert/Delete, F1–F12 and Ctrl/Alt/Shift combinations. Device behavior remains unverified by CI.
35. Open several terminals with +, up to eight, and check each keeps its own shell, history and
    title. Switch while typing with composed text, and rotate, zoom or show the keyboard before
    switching: stty size must match in the newly shown tab. Close the first, a middle, the active and
    the last tab. Run exit 7 in a hidden and in the visible tab: only that tab goes away, with the
    status notice. Check the notification count with Vela in the background, and TalkBack tab
    selection, Close labels and 200% font size.
36. Touch and hold a word, drag in both directions, lift and drag again, and switch Whole lines on and
    off, in light and dark mode. Copy (only Android’s own confirmation appears) and paste into another
    app. Paste several lines in bash and vim (bracketed) and in cat (not bracketed). Check that a tap,
    Back and typing clear the selection, that Paste is disabled with an empty or image clipboard, and
    Ctrl+Shift+C/V on a hardware keyboard; Ctrl+C must still interrupt.
37. Change a file's permissions with the checkboxes and by typing octal, then check them with `ls -l`.
    Repeat on a folder with each scope and a symbolic link inside: its target must not change. Cancel
    a large recursive change, and try a file owned by another user. Rotate while editing and while
    running. Check TalkBack labels, 200% font size and the keyboard over the octal field.
38. On Android 15 or later, with no terminal open, stay in the system picker for more than ten seconds
    before choosing an upload or a download destination. The session must reconnect by itself and the
    transfer must finish. Repeat with a biometric key, authorizing and then cancelling the prompt.

## License

GPL-3.0-or-later. See [LICENSE](LICENSE).
