# V2 plan — full-phone access (planned, not built yet)

V1 gives Muse access to **one folder at a time**, chosen by the user with
the Android folder picker (SAF). V2 explores access to the **whole phone**,
still only the user's own phone, still only with their explicit consent.

## Why V2 is a separate version

Full-phone access is a much bigger trust and security decision than one
folder. It must not ship as a silent change to V1. V2 is planned here so
the user can review the model first, then approve it explicitly.

## What V2 would add

- A single, explicit "full access" grant in the app, separate from the
  folder grants in V1. The user turns it on deliberately, knowing what
  it covers, and can turn it off the same way.
- Scoped categories the user can switch on/off individually, instead of
  one all-or-nothing switch:
  - Files: all storage, not just one folder (still SAF / MediaStore,
    still no access to other apps' private data).
  - Photos and videos: the phone's media library.
  - Downloads and documents.
  - Installed apps list (names only, to find emulator / game folders).
- Everything else stays out unless the user asks for it in a later
  version: contacts, messages, call log, location, camera and microphone
  are **not** in V2.

## What does not change in V2

- One phone, one user, one pairing token. No access to anyone else's phone.
- Muse only acts when the user asks in chat. The app never scans or
  uploads in the background on its own.
- Every request still carries the pairing token. Revoking pairing in the
  app stops all access immediately, including full-phone access.
- Uploads still go only to destinations the user chose (for example
  their Google Drive folder "Eden Emulador").
- An audit log in the app: what Muse listed, what was uploaded, and when.
  The user can see it and clear the pairing from the same screen.

## Open questions before building V2

1. Android's full-storage permission (`MANAGE_EXTERNAL_STORAGE`) is
   restricted by Google Play and needs justification; the app is
   distributed outside Play (GitHub release) in the MVP, so this is a
   distribution decision, not just a code change.
2. Large media libraries: listing everything is slow and noisy, so V2
   needs search / filtering before any bulk listing.
3. The user must confirm the exact category list above before V2 is
   built. Nothing in V2 is assumed approved by approving V1.

## Status

Planned only. No V2 code in this repo yet.
