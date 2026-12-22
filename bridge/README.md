# FaceNative bridge

Private bridge between the iPhone 6 relay and FaceNative. Runs [beeper/registration-relay](https://github.com/beeper/registration-relay) at commit 07b20603 (not included here: clone it, build it with Go 1.27.5 and put the program at `bin\registration_relay.exe`).

- Public address: `https://your-bridge.example.ts.net`, through Tailscale Funnel. Only `/api/v1` is published.
- The bridge itself listens on 127.0.0.1:8000. Metrics are on 127.0.0.1:5000 and not published.
- There is no access token. Anyone holding the iPhone's code can use its relay, so keep the code private.
- `run\secret.dpapi` is encrypted for this Windows account. Keep it: a new secret makes the iPhone's saved code invalid. `run\bridge.log` can contain codes.
- Needed only for setup and renewal. This PC must be awake, with Tailscale connected.

## Commands (PowerShell)

    .\start-bridge.ps1
    .\stop-bridge.ps1
    tailscale funnel status
    tailscale funnel --https=443 off
    tailscale funnel --bg --set-path /api/v1 http://127.0.0.1:8000/api/v1

The bridge does not start with Windows. The Funnel setting persists until turned off.

## iPhone (iOS 12.5.8, Amethyst active)

1. Put your own address in a copy of `iphone\config.example.json` and save it as `/var/mobile/config.json` BEFORE installing the relay. Without it the relay registers with Beeper.
2. Install `dev.copper.relayserver_0.0.1-6+debug_iphoneos-arm.deb` from the [0.0.2 release](https://github.com/OpenBubbles/relayserver/releases/tag/0.0.2).
3. Reopen `/var/mobile/config.json`. The relay adds `state.code` once connected. Never share `state.code` or `state.secret`.
4. In FaceNative, set the bridge to the public address, enter the code, leave the access token empty.

## Tests

`node test\fake-iphone.mjs` (local, restarts the bridge) and `node test\public.mjs your-bridge.example.ts.net <public ip>`.
