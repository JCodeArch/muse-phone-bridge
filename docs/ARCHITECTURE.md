# Architecture — Muse Phone Bridge

## Goal

Give Muse read access to files on the user's own Android phone, only for
folders the user explicitly grants, only while pairing is active, and only
for that one user.

## Trust model

- The phone is the user's. The user installs the app, pairs it, and picks
  the folders. Every step needs the user on the phone.
- "Exclusive" means: one pairing token, one Muse session, one Google
  account. The token is generated on the phone, shown once, and can be
  revoked from the app at any time. Revocation deletes the token on the
  phone and the app refuses all further requests.
- No other phone can be added without installing the app on it, opening it,
  and completing pairing there, in the owner's hands.

## Components

### Android app (`app/`)

- `MainActivity`: pairing screen (shows pairing code, revoke button),
  folder picker (`ACTION_OPEN_DOCUMENT_TREE`), list of granted folders
  with a remove button per folder.
- `PairingStore`: generates and stores the pairing token in
  EncryptedSharedPreferences. Never logs it.
- `FolderGrantStore`: stores the SAF tree URIs the user granted, with
  `takePersistableUriPermission`. A folder is readable only while its
  grant is stored; removing it in the app releases the permission.
- `BridgeService`: handles two operations, both requiring the pairing
  token in the request header:
  - `list(folderId)` — names, sizes and dates of files in a granted folder.
  - `upload(fileId, destination)` — reads one file and uploads it to the
    destination the user chose (Google Drive, first version).

### Why the phone uploads, not Muse

The phone sits behind NAT / mobile data, so Muse's server cannot open a
connection to it. The phone therefore initiates every transfer: it lists
and uploads on request, and Muse never connects inbound to the phone.
No relay server is used in the MVP, so no third party ever holds the files.

## Permissions (Android)

- V1 used only the folder picker (SAF). V2 adds the system permission
  **All files access** (`MANAGE_EXTERNAL_STORAGE`): the app asks Android
  to open Settings, and the user turns on "Allow access to all files"
  for Muse Bridge. With it, the app can read any directory on shared
  storage with the plain File API. Other apps' private data stays out.
- `INTERNET` — only to upload to the user's own Drive.
- No contacts, SMS, location, camera or microphone permissions.

## How Muse reaches the phone (extension model)

The app does **not** send anything to Drive. It is an extension of
Muse on the phone: Muse sends a command — count the files in a
directory, check whether a file exists, list a directory, or send a
file — and the app runs it on the device and hands the result back to
Muse. Muse then uploads the file wherever the user asked, for example
their Drive folder "Eden Emulador".

On-device, the extension point is `MuseBridgeProvider`
(`content://com.jonathas.musebridge/...`), backed by
`BridgeCommandExecutor`. Every command needs the pairing token, and
the user approved directory access first.

## Security notes

- Pairing token: 256-bit, generated on device, rotated on re-pairing.
- All uploads go to the user's own Google Drive account, authenticated on
  the phone with the account the user signs into in the app.
- The app never uploads a file the user did not ask for, and never lists
  a folder the user did not grant.
- Large files (Switch games are often several GB): uploads are chunked
  and resumable, and the app shows progress. Drive storage limits still
  apply — the app warns before uploading when the file is larger than
  the free space the user has.

## Milestones

1. Scaffold + pairing screen + folder grants (this repo now).
2. File listing for a granted folder.
3. Upload one file to a chosen Drive folder, with progress.
4. Muse-side: a connector doc describing the paired channel, so Muse can
   ask the app to list / upload only with the user's instruction.
