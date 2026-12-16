package com.glasswing.browser2

/**
 * The JavaScript that defines window.glasswing at document-start.
 *
 * Design notes (from the spec):
 *  - Innocuous object name (window.glasswing), no obvious "automation"/"cdp" markers.
 *  - Only defines DOM helpers here; native-side callbacks carry the real work
 *    (MotionEvent injection, screenshots, mirror, mic) so the page never sees them.
 *  - Removed / re-nulled on sensitive origins by the native side (SensitiveGuard).
 */
object BridgeJs {
    const val SCRIPT = """
(function(){
  if (window.__gw_installed) return;
  window.__gw_installed = true;

  function text(el){
    if (el == null) return '';
    return (el.innerText != null ? el.innerText : (el.textContent || '')).slice(0, 8000);
  }
  function norm(s){ return (s||'').trim().toLowerCase(); }

  var api = {
    version: '1.0',
    ping: function(){ return 'pong'; },
    url: function(){ return location.href; },
    title: function(){ return document.title; },
    query: function(sel, all){
      try {
        if (all) {
          var list = document.querySelectorAll(sel);
          var out = [];
          for (var i=0;i<list.length && i<200;i++) out.push({index:i, tag:list[i].tagName, text:text(list[i])});
          return out;
        }
        var el = document.querySelector(sel);
        return el ? {tag: el.tagName, text: text(el)} : null;
      } catch(e){ return {error: String(e)}; }
    },
    textOf: function(sel){
      try { var el = sel ? document.querySelector(sel) : document.body; return text(el); }
      catch(e){ return 'ERR:'+e; }
    },
    fill: function(sel, value){
      try {
        var el = document.querySelector(sel);
        if (!el) return {ok:false, error:'not found'};
        el.focus();
        var proto = el.tagName === 'TEXTAREA' ? window.HTMLTextAreaElement.prototype : window.HTMLInputElement.prototype;
        var setter = Object.getOwnPropertyDescriptor(proto, 'value');
        if (setter && setter.set) setter.set.call(el, value); else el.value = value;
        el.dispatchEvent(new Event('input', {bubbles:true}));
        el.dispatchEvent(new Event('change', {bubbles:true}));
        return {ok:true};
      } catch(e){ return {ok:false, error:String(e)}; }
    },
    click: function(sel){
      try {
        var el = document.querySelector(sel);
        if (!el) return {ok:false, error:'not found'};
        el.scrollIntoView({block:'center'});
        el.click();
        return {ok:true};
      } catch(e){ return {ok:false, error:String(e)}; }
    },
    // Click the first clickable element whose visible text (or aria-label) contains `txt`.
    clickText: function(txt){
      try {
        txt = (txt||'').trim().toLowerCase();
        var all = document.querySelectorAll('button,a,[role=button],input[type=submit],[onclick]');
        for (var i=0;i<all.length;i++){
          var el = all[i];
          var t = (el.innerText || el.value || el.getAttribute('aria-label') || '').trim().toLowerCase();
          if (t && t.indexOf(txt) !== -1){
            el.scrollIntoView({block:'center'});
            el.click();
            return {ok:true, index:i, tag:el.tagName, text:t.slice(0,80)};
          }
        }
        return {ok:false, error:'no element with text: '+txt};
      } catch(e){ return {ok:false, error:String(e)}; }
    },
    // Dump matching elements with outerHTML snippets (attrs), for selector discovery.
    dump: function(sel, max){
      try {
        max = max || 120;
        var list = document.querySelectorAll(sel || '*');
        var out = [];
        for (var i=0;i<list.length && i<max;i++){
          var el = list[i];
          out.push({index:i, tag:el.tagName, id:el.id||'', cls:(el.className||'').toString().slice(0,120),
                    name:el.getAttribute && (el.getAttribute('name')||''),
                    aria:el.getAttribute && (el.getAttribute('aria-label')||''),
                    text:(el.innerText||'').trim().slice(0,80),
                    html:(el.outerHTML||'').slice(0,300)});
        }
        return out;
      } catch(e){ return {error:String(e)}; }
    },
    // Run arbitrary JS in the page context; returns the stringified result.
    eval: function(js){
      try { var r = eval(js); return {ok:true, type: typeof r, value: (typeof r === 'string' ? r.slice(0,20000) : JSON.stringify(r).slice(0,20000))}; }
      catch(e){ return {ok:false, error:String(e)}; }
    },
    // Same-origin fetch wrapper so the agent can hit portal endpoints with the
    // page's cookies. Native side only returns the parsed JSON / status.
    fetch: function(path, opts){
      try {
        return fetch(path, opts||{}).then(function(r){
          return r.text().then(function(t){
            return {status: r.status, ok: r.ok, headers: {'content-type': r.headers.get('content-type')}, body: t.slice(0,20000)};
          });
        }).catch(function(e){ return {error:String(e)}; });
      } catch(e){ return Promise.resolve({error:String(e)}); }
    },
    form: function(sel){ return api.query(sel, false); }
  };

  try {
    Object.defineProperty(window, 'glasswing', { value: api, writable: false, configurable: false, enumerable: false });
  } catch(e){
    window.glasswing = api;
  }
})();
"""
}
