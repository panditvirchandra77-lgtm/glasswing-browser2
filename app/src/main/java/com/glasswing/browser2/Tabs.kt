package com.glasswing.browser2

import android.webkit.WebView
import androidx.webkit.ScriptHandler

/** One browser tab = one WebView + its mode. */
class Tab(val id: Int, val web: WebView) {
    var desktop = false
    /** Document-start script that forces the desktop layout; removed when desktop is turned off. */
    var desktopScript: ScriptHandler? = null
    val url: String get() = web.url ?: ""
    val title: String get() = web.title ?: ""
}

object DesktopUa {
    const val UA = "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

    /** Layout width a desktop page is given, like a laptop window. */
    const val WIDTH = 1280

    /**
     * Why the UA alone is not enough: most sites ship
     * <meta name="viewport" content="width=device-width">, so with useWideViewPort the
     * WebView still lays the page out at phone width (~400 css px) and media queries pick
     * the mobile CSS. Desktop Chrome ignores that tag; this script does the same by
     * pinning the viewport to WIDTH css px, so overview mode zooms the whole page to fit
     * the screen. It also hides the mobile hints (touch points, platform, UA-CH mobile).
     */
    val SCRIPT = """
(function(){
  if (window.__gwDesktop) return; window.__gwDesktop = true;
  var W = $WIDTH;
  try {
    Object.defineProperty(navigator, 'platform', {get: function(){ return 'Linux x86_64'; }});
    Object.defineProperty(navigator, 'maxTouchPoints', {get: function(){ return 0; }});
    if (navigator.userAgentData) {
      var b = navigator.userAgentData.brands;
      var d = {brands: b, mobile: false, platform: 'Linux',
        getHighEntropyValues: function(){ return Promise.resolve({brands: b, mobile: false, platform: 'Linux', model: '', platformVersion: ''}); },
        toJSON: function(){ return {brands: b, mobile: false, platform: 'Linux'}; }};
      Object.defineProperty(navigator, 'userAgentData', {get: function(){ return d; }});
    }
  } catch (e) {}
  var want = 'width=' + W;
  function fix(){
    var ms = document.querySelectorAll('meta[name="viewport" i]');
    if (!ms.length) {
      var head = document.head || document.getElementsByTagName('head')[0];
      if (!head) return;
      var m = document.createElement('meta'); m.name = 'viewport'; head.appendChild(m); ms = [m];
    }
    for (var i = 0; i < ms.length; i++) if (ms[i].getAttribute('content') !== want) ms[i].setAttribute('content', want);
  }
  fix();
  var mo = new MutationObserver(fix);
  mo.observe(document.documentElement || document, {childList: true, subtree: true, attributes: true, attributeFilter: ['content']});
  document.addEventListener('DOMContentLoaded', fix);
  window.addEventListener('load', function(){ fix(); setTimeout(function(){ mo.disconnect(); }, 4000); });
})();
""".trimIndent()
}
