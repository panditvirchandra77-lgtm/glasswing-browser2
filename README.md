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
