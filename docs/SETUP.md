# Setup — Muse Phone Bridge

## Build

1. Open the project in Android Studio (Hedgehog or newer).
2. Sync Gradle. Min SDK 26, target SDK 34.
3. Build > Make Project, then Run on the user's own phone.

No API keys are in the repo. The Drive upload uses the Google account the
user signs into in the app on the phone.

## Install and pair (step 5)

1. Install the app on the user's own Android phone.
2. Open it. It shows a pairing code.
3. Give that code to Muse once. Muse stores only the token.
4. Tap "Escolher uma pasta" and pick the folder to share — for example
   the Eden games folder. Only that folder becomes readable.
5. Test: ask Muse to list the files in that folder. Muse shows names,
   sizes and dates, and uploads nothing.
6. Test upload: ask Muse to back up one file to the Drive folder
   "Eden Emulador". The app shows upload progress on the phone.
7. To stop all access: tap "Revogar pareamento" in the app.

## What is still manual in this version

- The transport between Muse and the phone is the paired channel described
  in `docs/ARCHITECTURE.md`: the phone initiates transfers; there is no
  relay server. The first working path is listing + upload from the app,
  driven by the user's instruction in chat.
- A full background service with push is out of scope for the MVP.
