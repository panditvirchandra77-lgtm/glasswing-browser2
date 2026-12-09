# Glasswing Browser 2

Same browser UI as Glasswing Browser (tabs, history, back/forward/reload, URL bar), with the agent layer removed:
no bridge JS, no gateway link, no command bus, no screen mirror, no mic, no background service, no boot receiver.
Permissions: INTERNET and ACCESS_NETWORK_STATE only. Package `com.glasswing.browser2`, so it installs next to the original.

## Desktop site fix
The old desktop mode only changed the user agent. Most sites (EPFO included) ship
`<meta name="viewport" content="width=device-width">`, so the WebView still laid the page out at
phone width (~412 css px) and the site served its mobile layout. Desktop mode now also pins the
viewport to 1280 css px from document start (like desktop Chrome), hides mobile hints
(touch points, platform, UA-CH mobile), and lets overview mode zoom the full page to fit the screen.

Menu: Desktop site, Always desktop site, Full screen (Back exits), Fit page to screen, Clear cookies & cache.

## v2.1.0: Agent CDP relay (off by default)

Menu → **Agent CDP relay** → Start. This turns on WebView debugging and runs a small relay inside the app:

    box --TCP--> <phone tun0 100.x>:9222/<token>/...  -->  localabstract:webview_devtools_remote_<pid>

- It binds only to the Tailscale interface (tun0), never the carrier IP.
- Only the allowed peer IPs can connect (default `100.77.172.18`, editable).
- Every path must start with `/<token>`. **New token** rotates it.
- `/json/version` is rewritten so `webSocketDebuggerUrl` points back through the relay (`/devtools/browser`), because a WebView does not list a browser target by itself.
- v2.1.1+: once ON it keeps running when the app is minimized or the screen is off (foreground service + wakelock, "Agent CDP relay ON" notification). Swiping the app away from Recents stops it. Set Battery → Unrestricted for this app and Tailscale.

On the box:

    curl http://<phone-100.x>:9222/<token>/json/version
    volleybot handoff --cdp http://<phone-100.x>:9222/<token> --reason "EPFO captcha"
