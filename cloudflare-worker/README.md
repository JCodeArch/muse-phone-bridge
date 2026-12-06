# Muse Bridge relay on Cloudflare Workers

Free tier, no card needed. One Durable Object room per device.

## Deploy

```bash
cd cloudflare-worker
npx wrangler login
npx wrangler deploy
```

The Worker URL will be `https://muse-bridge-relay.<seu-subdominio>.workers.dev`.
Use it as `wss://muse-bridge-relay.<seu-subdominio>.workers.dev/?device_id=<device_id>`.

## How it works

Muse and the phone both connect over WSS to the same room
(`?device_id=...`). The Worker only forwards opaque encrypted
blobs from one side to the other. It never reads or stores files.
