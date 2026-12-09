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

## Driving mobile Gmail over the relay (agent notes, 2026-12-09)

Two gotchas hit while verifying an Empero signup email through the phone's WebView:

1. **`element.click()` does not open emails.** In mobile Gmail the row click works via JS, but the
   "Confirm email" CTA inside the opened conversation needs a *trusted* event — synthetic JS clicks
   are ignored. Fix: get the CTA's bounding box (`getBoundingClientRect`) and send a real pointer
   event over CDP:

       Input.dispatchMouseEvent  {type:"mousePressed",  x, y, button:"left", clickCount:1}
       Input.dispatchMouseEvent  {type:"mouseReleased", x, y, button:"left", clickCount:1}

   (`Input.dispatchTouchEvent` also works; the WS round-trip can time out on slow links — retry.)

2. **Verify links are one-shot and expire in 15 minutes.** If the inbox shows an old mail, don't
   dig for its link — request a fresh one (Empero: login page → "Email link" tab → email →
   "Email me a sign-in link"), then read the newest mail. The conversation URL flips to
   `#cv/...` once the email is open; links then appear in the main document.

Also: a brand-new Google account sign-in over the relay will trigger phone-verification
("tap the sign-in notification, tap NN"). That one genuinely needs the human — hand the code to
the user instead of retrying.
