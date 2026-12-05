# Security policy

## Scope

Muse Phone Bridge is a companion app for the user's **own** Android phone.
It is not a tool for accessing anyone else's phone.

## Reporting a vulnerability

Open a private issue in this repository or tell the owner directly.
Do not publish exploit details before a fix is available.

## What the app must never do

- Read a folder the user did not grant.
- Upload a file the user did not ask for.
- Send the pairing token anywhere except the paired Muse session.
- Access contacts, messages, call log, location, camera or microphone.
