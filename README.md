# Vela for Android

Android client for [Vela](https://github.com/Alejandro12120/Vela), the SSH/SFTP client.

Status: phase 2 in progress (remote file management, then transfers). Nothing is released yet.

Implemented: save, edit and delete servers; create, list and delete Android Keystore Ed25519 keys;
view, copy and share their OpenSSH public keys. Connect with Keystore-backed SSH authentication,
verify a new server's fingerprint, inspect its live key-exchange security and browse remote folders.
Create folders, rename files/folders and delete files, links or whole folder trees on the server.
Download files and folders to a location selected in the system picker, with a foreground service,
progress notification and cancellation.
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
- Save servers (name, host, port, user, key).
- Connect with post-quantum key exchange (`mlkem768x25519-sha256`) when the server supports it, with
  trust-on-first-use host key verification and a Post-quantum / Classical / Unknown indicator.
- Browse remote folders over SFTP; create folders, rename files/folders and delete files, links or
  folder trees after confirmation.
- Download files and recursive folders (including empty folders) to system-selected destinations.
  Downloads continue in the background with progress and Cancel in both the app and notification.
  Uploads and remote conflict handling remain for phase 2 step 3b.

## Architecture

- `app/`: Kotlin and Jetpack Compose UI, Material 3 Expressive components only.
- `vela-android-core/`: Rust SSH/SFTP core exposed through asynchronous UniFFI APIs.
- `uniffi-bindgen/`: host-side binding generator, using the same UniFFI version as the core.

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

### Downloads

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

On the first download, Android's POST_NOTIFICATIONS permission is requested through the Activity
Result API. Denial does not block downloads; notification-drawer progress, results and Cancel are
hidden, so use the in-app Cancel control or Android's active-apps foreground-service controls.
On Android 15+, dataSync foreground services have a six-hour allowance per 24-hour period (reset
when the app returns to the foreground). `Service.onTimeout(int, int)` cancels the queue and stops
the service promptly; the process queue drains native cancellation and cleans staging/destinations.
Cancellation cannot interrupt a provider's already blocking IO call; cleanup follows when it
returns. Results can still be posted after the service stops. Transfers use no new dependencies.

Host unit tests cover host-file persistence, fingerprints, security classification, sorting,
remote name/path validation, protected deletion paths, transfer event/summary mapping and
unexpected staging conflicts. Fifteen ignored integration tests run only in
the SSH CI job against Debian trixie's OpenSSH 10: ML-KEM/classical exchanges, host-key rejection/change,
listing, mkdir, rename collision refusal, file delete, recursive tree delete and directory-symlink
unlink; file/file-link downloads, nested/empty folder downloads, staging limits, large-file
cancellation and selected folder links with reported nested-link skips. Deletion tests also check
stale file-to-folder consent, root/home protection and nested links. The link integration case checks
staged target contents and selected-name placement with plain files; JVM copy tests exercise the
same selected-name mapping and recursive saver used by SAF.

Requires Android 13 (API 33) or later.

## Building

Builds and tests run only on GitHub Actions. Every pull request produces a debug APK as a workflow
artifact. See [AGENTS.md](AGENTS.md) for the jobs and their commands.

CI installs Gradle 9.9.3 directly; there is no Gradle wrapper. Gradle builds the Rust library for
`arm64-v8a` and `x86_64`, generates the Kotlin bindings, and packages both ABIs in the APK. All
generated sources and native libraries stay under `app/build/`. The app requests Internet access
for SSH and opens the Servers screen with a Material 3 Expressive theme that follows the
device's light/dark mode and dynamic colors. Private keys remain in the Keystore; only names and
biometric flags are stored in app-private SharedPreferences. App backup is disabled because
restoring metadata cannot restore a Keystore private key. The biometric permission is used to
check enrollment before creating a protected key and to authorize each use of that key.

JVM unit tests cover OpenSSH encoding, strict SPKI validation, the RFC 8032 test-1 public key,
host/port validation, breadcrumb paths, remote names, typed error messages, overflow-safe staging
budgets, filename/MIME fallbacks, progress formatting, recursive copying (including empty folders),
staged-symlink refusal and cancellation between copy chunks.
The API 33 emulator test signs in the Keystore, verifies solely from the exported OpenSSH line,
rejects a tampered message, checks that the private key is not exportable, and deletes the entry.
Because API 33 lacks an Ed25519 public-key factory in its platform providers, verification uses
an explicit Bouncy Castle provider instance in the instrumented test only. The app has no Bouncy
Castle dependency and the test does not register a provider globally.
Additional instrumented tests round-trip, update and delete saved servers in an isolated directory,
and exercise the real suspending host-trust prompt through its Compose dialog, checking the full
fingerprint and both trust/cancel answers.
Transfer Compose tests check the leave-session confirmation callbacks and the saving row's named
Cancel control, phase and byte count. Real DocumentsProvider copying, foreground/background lifecycle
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
   their overflow menu offers Download, Rename and Delete.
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
12. On a disposable test folder, tap New folder. Check empty, `.`, `..`, slash and occupied-name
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
19. Background the app during downloading and during Saving…; rotate and finish/reopen the Activity.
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

## License

GPL-3.0-or-later. See [LICENSE](LICENSE).
