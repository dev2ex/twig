# Sharing service

Shared rules and the task index are in [AGENTS.md](../../AGENTS.md).
Read the matching [lessons](../lessons/) before changing this area.
Update this reference in place when behavior changes.

## Service architecture and protocol behavior

**Sharing** (`com.twig.app.share`) offers two independent outputs in one explicit
foreground session. The LAN output uses `HttpServer` (HTTP/1.1 on a bare ServerSocket: request parsing, Basic auth,
Range, keep-alive, chunked request bodies, 100-continue) + `ShareHandler`
(GET/POST for browsers, PROPFIND/PUT/MKCOL/MOVE/COPY/LOCK for WebDAV clients) +
`WebUi` (self-contained HTML/CSS/JS with streaming `Multipart` upload) + `ShareRoot`
(URL path ↔ XFile) + `Discovery` (UDP probe/response) + `ShareService` (foreground
service). The UI is only `ui/ShareDialogs` (config/status dialog + scan dialog), there
is no separate Activity; the entry point is in the **action bar** (`as_share`), the icon
becomes a filled fan while the service runs (`syncShareIcon`, refresh all three action
bars), and the shared scope defaults to the green-highlighted
`PaneViewModel.currentDir` — there is no directory picker in the dialog because the
entry point sits next to the file tree and the location was already chosen before the
dialog opened. The configuration dialog has a close icon. While sharing is active,
the status dialog uses a down chevron to dismiss it while sharing continues.
For LAN sessions without authentication, the QR code contains just the primary URL.
Password-protected LAN sessions offer a browser invitation on the primary address.
The status dialog can copy the invitation or display the same URL as a QR code.
Anyone with the link gets the current share permissions. After Host validation, a
root GET exchanges the random invitation for a separate HttpOnly session cookie
and redirects to a clean root. Only GET/HEAD and CSRF-checked POST use the cookie.
The link ends in `/?invite=<token>` with 9 random bytes encoded as 12 Base64url characters.
The cookie uses 16 random bytes encoded as 22 unpadded Base64url characters.
Both secrets live in the server instance and expire on restart. HTTP carries them
in cleartext, so use this on trusted networks.

A few settled decisions:
- **Read-only by default**. Each output has its own switch. LAN write checks run through
  `ShareHandler.requireWrite` in one place, not scattered across handlers.
- **In "all backends" mode top-level segments are stable source addresses**, such as
  `WebDAV-NAS` and `External-SDCARD`. Connection collisions use deterministic suffixes;
  old scheme addresses and previous lowercase source addresses remain aliases. Removable-volume addresses are persisted so
  localization and hotplug do not change saved mount points.
- **`..` is always rejected** (`ShareRoot.segments` returns null). Browser folder
  transfers address the parent directory and validate each uploaded entry as one
  name. The older multipart upload reduces file names to their last segment.
- **`DAV: 2` must be advertised and LOCK must be implemented** (even as a fake lock
  that does not actually lock): macOS Finder and Windows Explorer mount read-only as
  soon as they see no LOCK support, which would make writing pointless. Likewise
  `PROPPATCH` must answer 207 rather than 501, or Finder decides the copy failed and
  deletes the file it just uploaded.
- **The WakeLock is held only while requests are in flight** (`HttpServer`'s `onActive`
  callback); when idle the foreground service is enough. The WiFi lock, on the other
  hand, is held for the whole sharing session (once the screen is off and WiFi sleeps,
  the device disappears from the LAN).
- **No START_STICKY**: if the process really was killed, the sockets and threads are
  gone, and the system restarting the service would only produce an empty shell with
  `session == null`. Dying with the process is more honest.

## On-device sharing through SAF

On Android 8+ users can enable the DocumentsProvider alongside HTTP/WebDAV
or alone. SAF alone opens no LAN socket, starts no discovery beacon and holds no Wi-Fi lock.
The saved output choices also apply to the long-press shortcut. LAN write access never
enables SAF writes.

The system picker sees a root only while the session enables SAF. The provider requires
MANAGE_DOCUMENTS or a system URI grant. It never starts a share or restores connections.
Each explicitly shared SAF directory has one device-local mapping from a hash of its
connection identity and path to its scheme and path. All-sources mounts are derived
from live sources. Browsing adds no mappings. Child IDs append relative backend path
components (visible to clients), using hashes for opaque paths. The same file can
have different IDs through different roots. A saved grant keeps its original ID
when a parent or all sources are shared. Opaque third-party URIs have no derivable
ancestors. Resolution walks published listings with elevation disabled and checks
both the granted tree and the requested descendant against the current scope.
An all-sources grant includes newly available sources. Stopping unpublishes the root
and invalidates existing handles, even if the same scope is shared again. All files,
including local ones, use proxy descriptors. Previously delivered bytes can remain in
the client's cache.

SAF defaults to read-only. Writable sessions check document flags again at mutation
time, reject invalid names and collisions, and protect the shared directory and source
mounts from rename or deletion. Both outputs use the same directory cache. Local and
remote proxy operations run without elevation, including callbacks on the I/O thread.

- Local files and `RandomWrite` sources (SMB, SFTP and NFS) support positioned writes.
  Truncating modes wait for descriptor creation. Short writes advance by the acknowledged
  count. A failed write disables further mutations on that handle. These edits are in
  place and cannot be rolled back by stopping the share. A backend without a stable
  flush operation reports unsupported fsync.
- Other writable sources accept sequential replacement with `w` or `wt`. Twig stages
  the new bytes on local disk and publishes on fsync or release. A further write after
  fsync requires another whole-file upload. WebDAV and FTP need sibling upload and
  rename permissions. Twig rechecks size and modification time before replacing the
  target, but concurrent changes with the same metadata can go undetected. S3 publishes
  via server-side copy. Nested SAF writes retain the original URI and depend on the
  underlying provider's overwrite behavior.
- Release cannot report a failed upload back to the calling app. Twig shows a save
  error for a failed close. Stopping the share discards pending unflushed replacements.
  Clients should flush and close files before stopping sharing.

## Browser uploads

Dropping a folder in a browser that exposes directory entries preserves its tree,
including empty directories. Existing directories merge in place. For same-name
files, users can overwrite, skip, or upload under the next available numbered name.
The selected action can apply to subsequent file conflicts in the same upload batch.
Closing the conflict dialog cancels the rest of the batch and keeps completed writes.
A file and directory with the same name cause an error. Replacements are staged.

## Source presentation over WebDAV

The all-sources virtual root exposes `{urn:twig:share}scope` with value `all-sources`.
It is included in allprop/propname or an explicit request and absent (404 when requested)
on ordinary directories and single-directory shares. Other clients can ignore this property.
The source addresses use `Internal-Storage`, `External-<volume name>`, `Root`, `Apps`,
`Trash`, and protocol prefixes such as `SMB-`, `SFTP-`, `WebDAV-` and `S3-`.
Unknown backend schemes retain their original addresses. Old addresses still resolve using
the previous collision rules, including duplicate connection names and volume addresses.

The WebDAV client requests the scope marker with its existing listing. Only a successful
marker on the endpoint itself enables source presentation for its immediate directories.
`SourcePresentationSource` supplies display-only type/name information without IO;
file names and paths stay intact for copying, navigation, and addressing. File rows and
grid names show the suffix with the corresponding source icon. Internal storage, root,
apps and trash reuse the client's localized labels. Unknown names, deeper directories,
and ordinary WebDAV endpoints keep their original presentation. No extra tree level is added.

## Storage capacity over WebDAV

`PROPFIND` supports empty-body/allprop, explicit prop, allprop/include and propname
selection. Unsupported requested properties are returned in a separate 404 propstat;
malformed XML, DTDs and bodies over 64 KiB receive 400. Existing ordinary properties
remain available, and capacity is never included in plain allprop responses.

RFC 4331 `DAV:quota-available-bytes` and `DAV:quota-used-bytes` describe the capacity
or quota applying to a collection, not its recursive file size. Local collections use
ordinary app-access `StatFs`; remote sources can opt into `StorageSpaceSource`.
The all-sources virtual root has no aggregate capacity. Each source reports its own
volume, and unavailable capacity stays unknown (404), including blocked/private paths.
Queries use a bounded ten-second cache, including failures. Read-only sharing can still
report physical capacity; capacity information does not grant write access.

Twig's WebDAV client requests quotas with its existing Depth:1 directory listing,
caches successful quota propstats for the directory itself and children, and renders
known values on the endpoint and its immediate top-level directories (including shared
internal storage and `Root`) as available/total
using the existing localized capacity text. Deeper folders retain ordinary metadata.
Rendering never triggers network IO. Total means available plus used, so quota-based servers
show the allocated quota rather than a physical drive's size. Refreshing/relisting
updates snapshots. Ordinary stat/exists requests do not ask for quotas.
