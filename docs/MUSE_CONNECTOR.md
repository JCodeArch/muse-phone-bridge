# Muse-side connector — Muse Phone Bridge

How Muse talks to the paired phone. This is a design doc, not a live
connection yet: the app must be installed, paired and granted folders
first (see `docs/SETUP.md`).

## Rules

- Muse only asks for a folder the user granted, and only when the user
  asks in chat.
- `list` returns names, sizes and dates. No file content.
- `upload` moves exactly one file the user named, to exactly the Drive
  folder the user named ("Eden Emulador", folder ID
  1zjgh1MNO1i536tH9OktzSNbDcim63vKQ).
- Every request carries the pairing token. A revoked token gets no answer.
- The user can revoke pairing in the app at any time.

## Operations

- `list(folder)` — list files in a granted folder.
- `upload(file, driveFolderId)` — chunked, resumable upload of one file.
