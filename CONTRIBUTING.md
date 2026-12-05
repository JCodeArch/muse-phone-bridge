# Contributing

## How to work on this repo

- Keep the trust model in `docs/ARCHITECTURE.md` intact: the user grants
  folders explicitly, Muse acts only when asked, and pairing can be
  revoked at any time.
- Do not add permissions for contacts, messages, location, camera or
  microphone without a written proposal and the user's approval.
- Do not add a relay server, analytics, or any third-party upload
  destination.
- Every new file operation must be scoped to a folder the user granted.

## Pull requests

- One change per PR, with a short description of what the user can do
  with it.
- Update `CHANGELOG.md` and the relevant doc in `docs/` in the same PR.
