# Orbit

Orbit is a self-hosted server for your Eclipse devices on the local network,
with a web dashboard for managing devices and Orbit users. Roaming user sync is
experimental. Current Eclipse clients can restore encrypted user settings,
media sign-ins, Home layouts and Marketplace installation recipes during onboarding.

## Eclipse 1.6.2

Orbit 1.6.2 adds **Sync issues** to the dashboard: TVs on Eclipse TV 1.6.3 or later report user
sync problems (such as a user changed on two TVs) and you can dismiss them or choose which TV's
settings to keep. It needs no server migration; update the TVs too. Input appearance now syncs
only between inputs with the same title, so differing inputs no longer cause mismatches.

Orbit 1.6.1 relays "Download to..." requests between paired TVs: the Music, Movies and
Shows options modal in Eclipse TV 1.6.3 can ask another online TV to download an item from
its own media server. Requests carry only item ids and use the existing `/signal` relay and
`GET /api/v1/devices`, so no server migration or data reset is needed.

## Eclipse 1.6

Orbit and Eclipse TV now share release number **1.6**. This Orbit release keeps
the existing API and storage format; no server migration or data reset is needed.
Update TVs from [Eclipse TV 1.6](https://github.com/OnishaX/Eclipse-TV/releases/tag/v1.6)
and companion apps from the Eclipse Marketplace. TV 1.6 adds current-app mic search,
Mic / Search button mapping, and keyboard navigation and appearance improvements.
Older Orbit-compatible TVs can continue using this server.

## Run it

```sh
docker compose up -d --build
```

Open `http://<server-ip>:7340` and create the admin account. You can also set
`ORBIT_ADMIN_PASSWORD` to create it on first start.

Without Compose:

```sh
docker build -t eclipse-orbit .
docker run -d --name eclipse-orbit --network host -v orbit-data:/data -v orbit-storage:/storage eclipse-orbit
```

The `orbit-data` volume holds Orbit's current state and backups. The separate
`orbit-storage` volume is reserved for future storage features and is not
currently used by Orbit.

Host networking lets TVs find Orbit with UDP broadcast. If you publish ports
instead (`-p 7340:7340 -p 7341:7341/udp`), discovery usually won't cross Docker's
bridge network, so devices need the server URL entered by hand.

On Docker Desktop for macOS or Windows, turn on **Settings › Resources ›
Network › Enable host networking**. Without it, the dashboard isn't reachable
at port 7340.

## Published image

[image.yml](.github/workflows/image.yml) builds Orbit for
`linux/amd64` and `linux/arm64` and publishes it to
`ghcr.io/onishax/eclipse-orbit` in the GitHub Container Registry:

- `latest`: every push to `main` (pushes that change only Markdown files are skipped)
- `1.6.2`: a pushed `v1.6.2` tag
- `sha-<commit>`: every published build

Pull requests build the image but don't publish it. New GHCR packages are
private. To let other machines pull without signing in, open the package on
GitHub, choose **Package settings**, and change its visibility to **Public**.
Then, on a NAS or any other machine, you need only `compose.yaml` with
`image: ghcr.io/onishax/eclipse-orbit:latest` and the `build:` line removed.

## Add device to Orbit

1. On the TV, choose **Add device to Orbit** during onboarding or in
   **Settings › Connections › Eclipse Orbit**. The TV finds the server, calls `POST /api/v1/pair`, and
   shows `pairUrl` as a QR code with the six-character code.
2. Scan the QR code with your phone, sign in to the dashboard, check that the
   code matches the TV, name the device, and choose **Add to Orbit**.
3. The TV polls `POST /api/v1/pair/{code}/poll` with its secret. After approval,
   it receives its device token once. During onboarding, choose **Restore all
   Orbit users**, **Restore only assigned users**, or **Set up without restoring**.
   All-user restore explicitly assigns the server's current users to this TV;
   pairing alone still grants no user assignments. Enter the same backup
   passphrase, code or PIN used on the source TV. For a new server, set and confirm
   a passphrase instead. Securely remembering it on the TV is optional.
   Restored users retain their PINs and profile colours and are selected through the user switcher.

Pairing codes expire after 10 minutes by default (`ORBIT_PAIRING_TTL_SECONDS`).

The dashboard can assign Orbit users to a device. On the TV, open
**Settings › Connections › Eclipse Orbit › server name**, set the same strong
Orbit passphrase on each device, and choose **Add users** to import assigned
users as separate TV users. To link an existing TV user, open **Settings ›
Users › user › Connections › Eclipse**. Linking a PIN-protected user requires
the PIN, and a settings choice is offered when necessary. Imported users without
an existing Orbit profile start without a PIN.

When creating a TV user, **Connect to Eclipse Orbit** can create and assign a new
Orbit account for that device. The switch defaults on when the TV is paired.
Paired devices are permitted to create and assign new Orbit users; the local
user remains available if account creation fails.

Eclipse TV 1.5.3 and newer can also sync Jellyfin server addresses, server names
and each linked user's sign-ins inside the passphrase-encrypted user profile.
Orbit stores only the encrypted payload; it cannot read the Jellyfin tokens.
Update all participating TVs before using this expanded profile format.
Each TV installs its bundled Jellyfin plugin when synced connections exist.
Eclipse TV 1.5.4 and newer also include Navidrome addresses and account credentials, plus
Marketplace install recipes and user Home layouts. Onboarding reinstalls downloads
using Marketplace validation, excludes compatibility packs, and skips hardware
inputs that the receiving TV cannot bind. Device port mappings and USB grants
never roam. Existing local users and other users' accounts are preserved.
Retrying an interrupted restore does not duplicate imported users.
Update and sync the source TV first: older vaults do not contain the new data.
Third-party bundles installed before their source URLs were recorded need
reinstalling from their pinned GitHub URLs before backup.
On the TV's Orbit page, the left-footer **Refresh** action reloads server
information and synchronizes linked users; it does not pair an unjoined TV.

Linked users sync while the Eclipse launcher activity is running. Remote
changes are deferred until Home is safe to update; conflicts require an explicit
choice in Orbit users. Assignments never automatically remove local users.
This feature is still experimental, so keep local copies of important settings.

## Configuration

| Variable | Default | Purpose |
| --- | --- | --- |
| `ORBIT_SERVER_NAME` | `Orbit` | Name shown in the dashboard and discovery |
| `ORBIT_HTTP_PORT` | `7340` | Dashboard, API and WebSocket |
| `ORBIT_DISCOVERY_PORT` | `7341` | UDP discovery |
| `ORBIT_DATA_DIR` | `/data` | State and backups (Docker volume) |
| `ORBIT_ADMIN_USER` / `ORBIT_ADMIN_PASSWORD` | `admin` / unset | Optional first-run admin account |
| `ORBIT_PUBLIC_URL` | unset | Base URL in QR codes when Orbit runs behind a reverse proxy |

## Device API

Device requests send `Authorization: Bearer <token>`.

| Endpoint | Purpose |
| --- | --- |
| UDP `who is Orbit?` → port 7341 | Discovery reply: `{id, name, port}` |
| `GET /api/v1/info` | Server identity (no authentication) |
| `POST /api/v1/pair`, `POST /api/v1/pair/{code}/poll` | QR pairing |
| `GET /api/v1/me`, `GET /api/v1/devices`, `GET /api/v1/profiles` | Device, peer devices and Eclipse users |
| `GET /api/v1/profile-vaults`, `PUT /api/v1/profile-vaults/{id}` | Passphrase-encrypted user profiles, including Jellyfin connections on supported TVs |
| `GET /api/v1/assigned-profiles` | Assigned users and their encrypted profiles in one consistent response |
| `POST /api/v1/assigned-profiles/all` | Explicit TV-side all-user restore opt-in; assigns all current users to the requesting TV and returns their encrypted profiles |
| `PUT /api/v1/profiles/{id}` | Create and assign a user to the requesting device; retries with the same ID are idempotent |
| `GET` / `PUT /api/v1/passphrase-verifier` | Read or initialize the encrypted, write-once shared-passphrase verifier |
| `DELETE /api/v1/me` | Leave Orbit (removes this device and its backup) |
| `PUT` / `GET /api/v1/backup` | Store or retrieve a device's JSON backup (not yet used by Eclipse; not encrypted by Orbit) |
| `WS /api/v1/signal` | Relays `{to, type, payload}` between devices and adds `from`; also sends `presence` events |

The signalling socket handles messaging, file-sharing offers and WebRTC call
setup (offer, answer and ICE). Call audio and video go directly between devices
on the LAN.

Profile vault writes require assignment to the device and a `baseRevision`;
stale writes return HTTP 409. Vaults use base64-encoded 16-byte salt, 12-byte
nonce and AES-256-GCM ciphertext with its 16-byte tag. Eclipse derives the key
from the shared passphrase using PBKDF2-HMAC-SHA256 with 310,000 iterations;
the authenticated data is `eclipse-orbit-profile-v1:<serverId>:<profileId>`.
Orbit only validates the envelope, not whether a client actually encrypted
the contents. Eclipse's experimental sync does not run while its launcher
activity is stopped by another app.
Use HTTPS for transport: encryption does not protect device tokens sent over
Orbit's default HTTP connection.
The verifier encrypts `eclipse-orbit-passphrase-v1` using the same profile
cipher and the associated-data profile ID `passphrase-verifier`. The first
initializer wins; every device must decrypt it before synchronizing. Existing
experimental vaults created without a verifier require migration and cannot
initialize one automatically. The verifier allows offline passphrase guessing
if Orbit's data is exposed, so use a strong passphrase.
The experimental Eclipse profile snapshot includes the user name, colour, PIN
verifier and portable preferences. Device-specific input mappings, install
flags, last focus, USB folder grants, and permission prompts are excluded.
Version 3 snapshots add Marketplace download recipes (not bundle files) and
Navidrome servers/account credentials to version 2's encrypted Jellyfin data.
Only current clients can read version 3; older snapshots remain importable.
Compatibility packs are not part of download recipes.

## Sync issues

TVs can report sync problems (for example "this user's settings changed on two
TVs" or "passphrase not set") so the admin can see and resolve them in the
dashboard's **Sync issues** section. Profile vaults stay end-to-end encrypted;
issues carry only short messages, and are stored in `state.json`.

Device API (`Authorization: Bearer <token>`):

| Endpoint | Purpose |
| --- | --- |
| `PUT /api/v1/issues` | Report `{profileId, userName, code, message}` (`profileId`/`userName` may be `null`; `profileId` is a UUID, `userName` 1–60 characters, `code` matches `[a-z0-9-]{1,40}`, `message` 1–300 characters). Upserts by device, `profileId` and `code`, and returns `{id}`. A dismissed issue stays dismissed and a pending resolution is kept. Each device keeps at most 200 issues (oldest dismissed, then oldest, are dropped). |
| `DELETE /api/v1/issues?profileId=&code=` | The problem is gone: removes this device's matching issues and returns `{removed}`. Give `profileId` and/or `code`, or `all=true` to clear every issue of the device. |
| `GET /api/v1/issues/resolutions` | `[{issueId, profileId, action}]` for this device's issues with an admin-requested resolution (`use-this-tv` or `use-orbit`). Poll it on each sync cycle. |
| `POST /api/v1/issues/{issueId}/done` | `{ok, message}` after applying a resolution. `ok: true` removes the issue; `ok: false` clears the resolution, keeps the issue open and replaces its message with `message` if given. 404 for unknown issues or issues of other devices. |

Admin API (dashboard session): `GET /api/admin/issues` (newest first, with device
and user names, `status` of `open` or `dismissed`, `resolution` and `deviceOnline`),
`POST /api/admin/issues/{id}/dismiss` (also cancels a pending resolution),
`POST /api/admin/issues/{id}/reopen`, `DELETE /api/admin/issues/{id}`,
`POST /api/admin/issues/clear-dismissed` and
`POST /api/admin/issues/{id}/resolve` with `{"action": "use-this-tv" | "use-orbit"}`.
Only open `conflict` and `needs-setup` issues of existing devices can be resolved
(400 otherwise); the TV applies the request on its next sync cycle. Removing a
device deletes its issues; removing a user keeps them.

## Roadmap

- Harden and validate roaming user sync, including lifecycle and recovery cases
- A dedicated backup/restore page in Settings and richer backup management
- Messaging and AirDrop-style file sharing, with file transfers over WebRTC
  data channels or Orbit upload/download
- Voice calls, then video and group video (group calls may need an SFU)

## Development

```sh
./gradlew run   # data goes to ./data
```
