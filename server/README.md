# Muse Bridge relay — deploy

The relay only forwards opaque, end-to-end encrypted blobs. It must
run behind TLS (WSS). Plain `ws://` is not enough.

## Option 1 — Fly.io (recommended)

```bash
fly launch --no-deploy   # pick a region, no database
fly deploy
fly certs create relay.seudominio.com   # or use the fly.dev address
```

`fly.toml` in this folder already sets the port and health check.

## Option 2 — Render

Create a Web Service from this repo, root directory `server`,
build command `npm install`, start command `npm start`. Render
gives you a `https://…onrender.com` address — use it as
`wss://…onrender.com`.

## Option 3 — Cloudflare Tunnel (no public server)

```bash
cloudflared tunnel --url http://localhost:8080
```

Use the `https://…trycloudflare.com` address as `wss://…`.

## After deploy

1. Note the public address, e.g. `wss://relay.seudominio.com`.
2. Put it in the Muse Bridge app as the relay URL.
3. Pair with the QR code, the 6-digit code, or the copied key.
4. Test: Muse sends `count` for a granted directory and the Bridge
   answers through the relay.
