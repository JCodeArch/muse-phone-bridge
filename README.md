# Muse Phone Bridge

Companion app for the user's own Android phone, built so Muse — the user's
personal assistant — can read files the user explicitly shares, such as the
games and settings installed in the Eden emulator.

## What it is

- An Android app the user installs on **their own phone only**.
- The user pairs the app once with a pairing code shown on the phone.
- The user picks exactly which folders the app may share (Storage Access
  Framework, SAF). Nothing else on the phone is readable.
- The app only talks to the user's own Muse session, authenticated with the
  pairing token. There is no access for any other phone, account or person.
- The user can revoke pairing at any time from the app, which stops all access.

## What it is not

- Not a remote-control tool, not a way to access someone else's phone.
- No background file scanning, no contacts, messages, location or camera
  access. Files only, only from folders the user picked.

## How it works (MVP)

1. Pairing: the app generates a one-time pairing code. The user gives that
   code to Muse once. Muse stores only a token, never the phone's credentials.
2. Folder grant: the user picks a folder (for example the Eden games folder)
   with the Android folder picker. Android keeps the grant; the app stores
   the folder URI, not a copy of the files.
3. Listing: Muse asks the app, through the paired channel, to list the files
   in a granted folder (name, size, date). No file content leaves the phone
   unless the user asks for that specific file.
4. Upload: when the user asks Muse to back up a file, the app reads that one
   file from the granted folder and sends it to the destination the user
   chose (for example their Google Drive folder "Eden Emulador").

The first version uploads through the phone itself (the app holds the Drive
upload), because the phone is behind NAT and Muse cannot reach it directly.
A relay is intentionally out of scope for the MVP — no third-party server
ever sees the files.

## Install (APK)

Every push to `main` builds a debug APK in GitHub Actions
(`.github/workflows/build-apk.yml`). Download it from the Actions run
for the latest commit, under Artifacts: `muse-bridge-debug-apk`.
Install the APK on the user's own phone, then follow `docs/SETUP.md`
to pair and grant a folder.

## Docs

- `docs/ARCHITECTURE.md` — pairing, permissions and security model
- `docs/SETUP.md` — how to build, install and pair
- `docs/MUSE_CONNECTOR.md` — how Muse talks to the paired phone
- `docs/V2_PLAN.md` — planned full-phone access (V2, not built yet)
- `CHANGELOG.md`, `CONTRIBUTING.md`, `SECURITY.md`

## Project layout

- `app/` — Android app (Kotlin, minSdk 26, targetSdk 34)
  - `MainActivity.kt` — pairing screen, folder picker, granted-folder list
  - `PairingStore.kt` — pairing token storage (EncryptedSharedPreferences)
  - `FolderGrantStore.kt` — SAF folder URIs the user granted
  - `FileListing.kt` — list files in a granted folder
  - `DriveUpload.kt` — chunked, resumable upload of one file to Drive
  - `BridgeService.kt` — the paired file-listing / upload service

## Status

Steps 1–4 done in code: scaffold, pairing screen + folder grants,
file listing, and chunked Drive upload. Step 5 is the test on the
user's own phone (install, pair, grant the Eden folder, list, then
upload one file). See `docs/SETUP.md`.
