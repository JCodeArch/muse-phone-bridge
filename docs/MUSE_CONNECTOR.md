# Muse-side connector — Muse Phone Bridge

How Muse talks to the paired phone. The app is an extension of Muse
on the device: it runs Muse's commands and hands the result back.
It sends nothing to Drive itself.

## Rules

- Muse only asks for a folder the user granted, and only when the user
  asks in chat.
- `count` returns how many files are in a directory.
- `exists` returns whether a given file exists.
- `list` returns names, sizes and dates. No file content.
- `send` hands one file to Muse, so Muse can upload it to the
  destination the user named ("Eden Emulador", folder ID
  1zjgh1MNO1i536tH9OktzSNbDcim63vKQ).
- Every request carries the pairing token. A revoked token gets no answer.
- The user can revoke pairing in the app at any time.

## Operations

- `count(path)` — count files in a directory.
- `exists(path)` — check whether a file exists.
- `list(path)` — list files in a directory.
- `send(path)` — hand one file to Muse for upload.
