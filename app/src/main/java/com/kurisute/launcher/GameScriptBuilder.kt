package com.kurisute.launcher


/**
 * Builds the document-start JavaScript injected across all WebView frames:
 * A. Smart Android DPR cap (720p baseline or bounded supersampling) + live requestAnimationFrame FPS limiter
 * B. Fallback WebAudio / HTMLMediaElement mute hook
 * C. Anti-suspend visibility override (keeps Unity running while side menu is open)
 * D. Borderless 16:9 CSS & viewport fit for DMM shell, osapi gadget iframe, and Unity WebGL iframe
 */
object GameScriptBuilder {

    const val PERF_CONSOLE_PREFIX = "__CRYSTAL_PERF_STATUS__:"
    const val PROTO_CONSOLE_PREFIX = "__CRYSTAL_PROTO__:"
    const val REGION_BLOCKED_MARKER = "__KURISUTE_REGION_BLOCKED__"

    fun buildCombinedInjectSource(
        fgFps: Int,
        qualityTier: Int,
        nativeQuality: Boolean,
        muted: Boolean,
        borderlessEnabled: Boolean = true
    ): String {
        val safeFps = if (fgFps == 60) 60 else 30
        val supersample = qualityTier == 2
        val svgQuality = qualityTier > 0 && !nativeQuality
        val mutedJs = if (muted) "true" else "false"
        val borderlessJs = if (borderlessEnabled) "true" else "false"

        return """
(function () {
  // === Message relay helper (top -> osapi -> game iframe) ===
  function relayToChildren(msg) {
    try {
      var frames = document.querySelectorAll('iframe');
      for (var i = 0; i < frames.length; i++) {
        try {
          if (frames[i].contentWindow) {
            frames[i].contentWindow.postMessage(msg, '*');
          }
        } catch (_) {}
      }
    } catch (_) {}
  }

  window.__kurisuteBroadcast = function (msg) {
    try { window.postMessage(msg, '*'); } catch (_) {}
    relayToChildren(msg);
  };

  if (!window.__kurisuteRelayInstalled) {
    window.__kurisuteRelayInstalled = true;
    window.addEventListener('message', function (ev) {
      var d = ev && ev.data;
      if (!d || !d.__kurisute) return;
      if (d.type === 'proto') {
        if (window === window.top && window.__KurisuteBridge && typeof window.__KurisuteBridge.onProto === 'function') {
          try { window.__KurisuteBridge.onProto(Number(d.msgId) || 0, String(d.b64 || '')); } catch (_) {}
        }
        return;
      }
      if (d.type === 'perf' && typeof window.__crystalUpdatePerf === 'function') {
        window.__crystalUpdatePerf({ fgFps: d.fgFps });
      }
      if (d.type === 'bg' && typeof window.__crystalUpdatePerf === 'function') {
        window.__crystalUpdatePerf({ isBackground: !!d.isBackground });
      }
      if (d.type === 'mute' && typeof window.__kurisuteSetMuted === 'function') {
        window.__kurisuteSetMuted(!!d.muted);
      }
      relayToChildren(d);
    });
  }

  // === A. Smart Android DPR cap (720p baseline) & Live FPS limiter ===
  try {
    var host = location.hostname || '';
    var isGameFrame = host === 'games.mofushippo.com' || host.endsWith('.cloudfront.net');
    if (isGameFrame) {
      // Older Android: attenuate the sharpened image by local contrast, then boost chroma.
      if ($svgQuality && !window.__kurisuteQuality) {
        window.__kurisuteQuality = true;
        function addFilter() {
          if (!document.body || document.getElementById('kr-cas')) return;
          var host = document.createElement('div');
          host.style.cssText = 'position:absolute;width:0;height:0;pointer-events:none';
          host.innerHTML = '<svg width="0" height="0"><defs><filter id="kr-cas" color-interpolation-filters="sRGB" x="0%" y="0%" width="100%" height="100%">' +
            '<feMorphology in="SourceGraphic" operator="dilate" radius="1" result="hi"/>' +
            '<feMorphology in="SourceGraphic" operator="erode" radius="1" result="lo"/>' +
            '<feComposite in="hi" in2="lo" operator="arithmetic" k2="1" k3="-1" result="contrast"/>' +
            '<feConvolveMatrix in="SourceGraphic" order="3" kernelMatrix="0 -1 0 -1 12 -1 0 -1 0" divisor="8" preserveAlpha="true" result="sharp"/>' +
            '<feComposite in="sharp" in2="contrast" operator="arithmetic" k1="-1" k2="1" result="fine"/>' +
            '<feComposite in="SourceGraphic" in2="contrast" operator="arithmetic" k1="1" result="edge"/>' +
            '<feComposite in="fine" in2="edge" operator="arithmetic" k2="1" k3="1"/>' +
            '<feColorMatrix type="saturate" values="1.07"/></filter></defs></svg>' +
            '<style>canvas {filter:url(#kr-cas) !important}</style>';
          document.body.appendChild(host);
        }
        if (document.body) addFilter();
        else document.addEventListener('DOMContentLoaded', addFilter, {once:true});
      }
      var origDpr = window.__kurisuteOrigDpr || window.devicePixelRatio || 1;
      window.__kurisuteOrigDpr = origDpr;

      if (!window.__crystalDprLocked) {
        window.__crystalDprLocked = true;
        try {
          Object.defineProperty(window, 'devicePixelRatio', {
            configurable: true,
            get: function () {
              var w = window.innerWidth || 1280;
              var h = window.innerHeight || 720;
              var baseCssH = Math.max(1, Math.min(h, w * 9 / 16));
              // Render above physical resolution where possible, bounded to 2880x1620.
              var target = $supersample ? Math.min(origDpr * 1.5, 1620 / baseCssH)
                : Math.min(origDpr, Math.max(0.5, 720 / baseCssH));
              return Math.round(target * 100) / 100;
            }
          });
        } catch (_) {}
      }

      if (!window.__crystalPerfInstalled) {
        window.__crystalPerfInstalled = true;
        var perfState = { fgFps: $safeFps, bgFps: 15, isBackground: false };
        window.__crystalPerfState = perfState;
        window.__crystalUpdatePerf = function (patch) {
          if (!patch || typeof patch !== 'object') return;
          if (patch.fgFps !== undefined) perfState.fgFps = Number(patch.fgFps) || 0;
          if (patch.bgFps !== undefined) perfState.bgFps = Number(patch.bgFps) || 15;
          if (patch.isBackground !== undefined) perfState.isBackground = !!patch.isBackground;
        };

        var origRAF = window.requestAnimationFrame.bind(window);
        var origCancelRAF = window.cancelAnimationFrame.bind(window);
        var pending = new Map();
        var seqId = 1;
        var lastFrameTime = 0;
        var renderedFrames = 0;
        var lastReportTime = performance.now();

        window.requestAnimationFrame = function (cb) {
          if (typeof cb !== 'function') return origRAF(cb);
          var myId = seqId++;
          var entry = { canceled: false, nativeId: 0 };
          pending.set(myId, entry);

          function step(ts) {
            if (entry.canceled) return;
            var cap = perfState.isBackground ? (perfState.bgFps || 15) : (perfState.fgFps || 0);
            if (cap > 0) {
              var minInterval = (1000 / cap) - 2.2;
              if (lastFrameTime > 0 && (ts - lastFrameTime) < minInterval) {
                entry.nativeId = origRAF(step);
                return;
              }
            }
            pending.delete(myId);
            lastFrameTime = ts;
            renderedFrames++;
            var elapsed = ts - lastReportTime;
            if (elapsed >= 1500) {
              var fps = Math.round((renderedFrames * 1000) / elapsed);
              renderedFrames = 0;
              lastReportTime = ts;
              console.info('$PERF_CONSOLE_PREFIX' + JSON.stringify({
                fps: fps,
                targetFps: cap,
                dpr: window.devicePixelRatio
              }));
            }
            cb(ts);
          }

          entry.nativeId = origRAF(step);
          return myId;
        };

        window.cancelAnimationFrame = function (id) {
          var entry = pending.get(id);
          if (entry) {
            entry.canceled = true;
            origCancelRAF(entry.nativeId);
            pending.delete(id);
          } else {
            origCancelRAF(id);
          }
        };
      } else if (typeof window.__crystalUpdatePerf === 'function') {
        window.__crystalUpdatePerf({ fgFps: $safeFps });
      }

      // === B. Fallback WebAudio / Media mute hook ===
      if (!window.__kurisuteMuteInstalled) {
        window.__kurisuteMuteInstalled = true;
        var muteState = { muted: $mutedJs };
        var masterGains = [];

        function applyMediaMute() {
          try {
            var els = document.querySelectorAll('audio, video');
            for (var i = 0; i < els.length; i++) {
              els[i].muted = muteState.muted;
            }
          } catch (_) {}
        }

        function applyAudioGainMute() {
          for (var i = 0; i < masterGains.length; i++) {
            try {
              masterGains[i].gain.value = muteState.muted ? 0 : 1;
            } catch (_) {}
          }
        }

        window.__kurisuteSetMuted = function (val) {
          muteState.muted = !!val;
          applyAudioGainMute();
          applyMediaMute();
        };

        try {
          if (window.AudioNode && AudioNode.prototype && AudioNode.prototype.connect) {
            var origConnect = AudioNode.prototype.connect;
            var ctxToGain = new WeakMap();
            AudioNode.prototype.connect = function () {
              var dest = arguments[0];
              try {
                if (dest && this.context && dest === this.context.destination) {
                  var g = ctxToGain.get(this.context);
                  if (!g) {
                    g = this.context.createGain();
                    g.gain.value = muteState.muted ? 0 : 1;
                    origConnect.call(g, dest);
                    ctxToGain.set(this.context, g);
                    masterGains.push(g);
                  }
                  var args = Array.prototype.slice.call(arguments);
                  args[0] = g;
                  return origConnect.apply(this, args);
                }
              } catch (_) {}
              return origConnect.apply(this, arguments);
            };
          }
        } catch (_) {}
      } else if (typeof window.__kurisuteSetMuted === 'function') {
        window.__kurisuteSetMuted($mutedJs);
      }
    }
  } catch (e) {}

  // === C. Anti-suspend script ===
  try {
    if (!window.__antiSuspendInstalled) {
      Object.defineProperty(document, 'hidden', { configurable: true, get: function () { return false; } });
      Object.defineProperty(document, 'webkitHidden', { configurable: true, get: function () { return false; } });
      Object.defineProperty(document, 'visibilityState', { configurable: true, get: function () { return 'visible'; } });
      Object.defineProperty(document, 'webkitVisibilityState', { configurable: true, get: function () { return 'visible'; } });
      var stop = function (e) { e.stopImmediatePropagation(); };
      document.addEventListener('visibilitychange', stop, true);
      document.addEventListener('webkitvisibilitychange', stop, true);
      window.addEventListener('blur', stop, true);
      window.addEventListener('focusout', stop, true);
      window.addEventListener('pagehide', stop, true);
      try {
        Object.defineProperty(document, 'hasFocus', { configurable: true, get: function () { return function () { return true; }; } });
      } catch (e2) {}
      window.__antiSuspendInstalled = true;
    }
  } catch (e) {}

  // === C2. Lightweight DMM region-block notice detector ===
  try {
    var rh = location.hostname || '';
    if (rh === 'play.games.dmm.co.jp' || rh === 'osapi.games.dmm.com' || rh === 'www.dmm.co.jp') {
      var checkRegion = function () {
        if (window.__kurisuteRegionReported) return;
        try {
          var txt = (document.body && document.body.innerText) || '';
          if (txt.indexOf('このサービスはお住まいの地域からはご利用になれません') >= 0 ||
              txt.indexOf('not available in your region') >= 0) {
            window.__kurisuteRegionReported = true;
            console.info('$REGION_BLOCKED_MARKER');
          }
        } catch (_) {}
      };
      if (document.readyState === 'loading') {
        document.addEventListener('DOMContentLoaded', function () {
          checkRegion();
          setTimeout(checkRegion, 1500);
        }, { once: true });
      } else {
        checkRegion();
        setTimeout(checkRegion, 1500);
      }
    }
  } catch (e) {}

  // === D. Borderless DMM shell + compatible 16:9 game iframe fit ===
  try {
    var h = location.hostname || '';
    if ($borderlessJs && h === 'play.games.dmm.co.jp' && location.pathname.indexOf('/game/charsapple_x_879635') === 0) {
      if (!window.__crystalBorderlessInstalled) {
        window.__crystalBorderlessInstalled = true;

        function ensureViewportMeta() {
          var head = document.head || document.documentElement;
          if (!head) return;
          var meta = document.querySelector('meta[name="viewport"]');
          if (!meta) {
            meta = document.createElement('meta');
            meta.name = 'viewport';
            head.appendChild(meta);
          }
          meta.content = 'width=device-width, initial-scale=1.0, maximum-scale=1.0, user-scalable=no, viewport-fit=cover';
        }

        function findGameIframe() {
          var byId = document.getElementById('game_frame');
          if (byId) return byId;
          var frames = document.querySelectorAll('iframe');
          for (var i = 0; i < frames.length; i++) {
            var src = frames[i].getAttribute('src') || '';
            if (src.indexOf('mofushippo.com') >= 0 || src.indexOf('osapi.dmm.com') >= 0 || src.indexOf('osapi.games.dmm.com') >= 0 || src.indexOf('charsapple') >= 0) {
              return frames[i];
            }
          }
          return null;
        }

        function applyBorderless() {
          ensureViewportMeta();
          var iframe = findGameIframe();
          if (!iframe) return;
          iframe.classList.add('crystal-game-iframe');
          var parent = iframe.parentElement;
          while (parent && parent !== document.body && parent !== document.documentElement) {
            parent.classList.add('crystal-game-ancestor');
            parent = parent.parentElement;
          }
          if (!document.getElementById('crystal-borderless-style')) {
            var style = document.createElement('style');
            style.id = 'crystal-borderless-style';
            style.textContent =
              'html, body { margin:0 !important; padding:0 !important; width:100% !important; height:100% !important; overflow:hidden !important; background:#0d0f14 !important; }' +
              'body > *:not(.crystal-game-ancestor) { display:none !important; visibility:hidden !important; }' +
              '.crystal-game-ancestor { position:static !important; margin:0 !important; padding:0 !important; width:100% !important; height:100% !important; max-width:none !important; max-height:none !important; border:none !important; background:#0d0f14 !important; }' +
              '.crystal-game-ancestor > *:not(.crystal-game-ancestor):not(.crystal-game-iframe) { display:none !important; }' +
              'iframe.crystal-game-iframe { position:fixed !important; top:0 !important; left:0 !important; right:0 !important; bottom:0 !important; width:100% !important; height:100% !important; min-width:100% !important; min-height:100% !important; margin:0 !important; padding:0 !important; border:0 !important; z-index:999999 !important; background:#0d0f14 !important; display:block !important; visibility:visible !important; }';
            (document.head || document.documentElement).appendChild(style);
          }
        }

        var obs = new MutationObserver(applyBorderless);
        var startObs = function () {
          applyBorderless();
          if (document.body) obs.observe(document.body, { childList: true, subtree: true });
        };
        if (document.readyState === 'loading') {
          document.addEventListener('DOMContentLoaded', startObs, { once: true });
        } else {
          startObs();
        }
        setInterval(applyBorderless, 1500);
      }
    } else if ($borderlessJs && (h === 'osapi.games.dmm.com' || h === 'osapi.dmm.com')) {
      if (!window.__crystalOsapiFitInstalled) {
        window.__crystalOsapiFitInstalled = true;
        var st = document.createElement('style');
        st.textContent =
          'html, body { margin:0 !important; padding:0 !important; width:100% !important; height:100% !important; overflow:hidden !important; background:#0d0f14 !important; }' +
          'iframe { position:fixed !important; top:0 !important; left:0 !important; right:0 !important; bottom:0 !important; width:100% !important; height:100% !important; border:0 !important; margin:0 !important; padding:0 !important; }';
        var addOsapi = function () { (document.head || document.documentElement).appendChild(st); };
        if (document.head || document.documentElement) addOsapi();
        else document.addEventListener('DOMContentLoaded', addOsapi, { once: true });
      }
    } else if ($borderlessJs && (h === 'games.mofushippo.com' || h.endsWith('.cloudfront.net'))) {
      if (!window.__crystalIframeFitInstalled) {
        window.__crystalIframeFitInstalled = true;
        var fitStyle = document.createElement('style');
        fitStyle.id = 'crystal-iframe-fit-style';
        fitStyle.textContent =
          'html, body { margin:0 !important; padding:0 !important; width:100% !important; height:100% !important; overflow:hidden !important; background:#0d0f14 !important; display:flex !important; align-items:center !important; justify-content:center !important; }' +
          '#unity-footer, .webgl-footer { display:none !important; }';
        var addFit = function () {
          var root = document.head || document.documentElement;
          if (root && !document.getElementById('crystal-iframe-fit-style')) {
            root.appendChild(fitStyle);
          }
        };
        if (document.head || document.documentElement) addFit();
        else document.addEventListener('DOMContentLoaded', addFit, { once: true });

        // Dynamic pixel sizing avoids CSS min() unsupported by older Android System WebViews
        var fitUnityCanvas = function () {
          try {
            var docEl = document.documentElement;
            var iw = window.innerWidth || 0;
            var ih = window.innerHeight || 0;
            var cw = (docEl && docEl.clientWidth) || 0;
            var ch = (docEl && docEl.clientHeight) || 0;
            var vw = (iw > 0 && cw > 0) ? Math.min(iw, cw) : (iw || cw);
            var vh = (ih > 0 && ch > 0) ? Math.min(ih, ch) : (ih || ch);
            if (vw < 100 || vh < 100) return;

            var targetW = Math.floor(Math.min(vw, vh * 16 / 9));
            var targetH = Math.floor(Math.min(vh, vw * 9 / 16));
            var canvas = document.getElementById('unity-canvas') || document.querySelector('canvas');
            var container = document.getElementById('unity-container') ||
              document.getElementById('gameContainer') ||
              (canvas ? canvas.parentElement : null);

            if (container && container !== document.body && container !== document.documentElement) {
              container.style.setProperty('width', targetW + 'px', 'important');
              container.style.setProperty('height', targetH + 'px', 'important');
              container.style.setProperty('margin', '0', 'important');
              container.style.setProperty('padding', '0', 'important');
              container.style.setProperty('display', 'flex', 'important');
              container.style.setProperty('align-items', 'center', 'important');
              container.style.setProperty('justify-content', 'center', 'important');
              container.style.setProperty('position', 'relative', 'important');
              container.style.setProperty('left', 'auto', 'important');
              container.style.setProperty('top', 'auto', 'important');
              container.style.setProperty('transform', 'none', 'important');
              container.style.setProperty('overflow', 'hidden', 'important');
              container.style.setProperty('background', '#0d0f14', 'important');
            }
            if (canvas) {
              canvas.style.setProperty('width', '100%', 'important');
              canvas.style.setProperty('height', '100%', 'important');
              canvas.style.setProperty('max-width', 'none', 'important');
              canvas.style.setProperty('max-height', 'none', 'important');
              canvas.style.setProperty('display', 'block', 'important');
              canvas.style.setProperty('background', '#0d0f14', 'important');
            }
          } catch (_) {}
        };

        if (document.readyState === 'loading') {
          document.addEventListener('DOMContentLoaded', fitUnityCanvas, { once: true });
        } else {
          fitUnityCanvas();
        }
        window.addEventListener('resize', fitUnityCanvas);
        window.addEventListener('orientationchange', function () {
          setTimeout(fitUnityCanvas, 150);
          setTimeout(fitUnityCanvas, 450);
        });
        setInterval(fitUnityCanvas, 1500);
      }
    }
  } catch (e) {}

  // === E. Lossless binary Protobuf observer for Tower Helper & Auto-Battle Beta ===
  try {
    var ph = location.hostname || '';
    if (ph === 'games.mofushippo.com' || ph.endsWith('.cloudfront.net')) {
      if (!window.__crystalProtoObserverInstalled) {
        window.__crystalProtoObserverInstalled = true;
        var WATCH_IDS = {
          97: 1,
          101: 1,
          1020: 1,
          1024: 1,
          1025: 1,
          1026: 1,
          1046: 1,
          1068: 1,
          2202: 1,
          3031: 1,
          3033: 1,
          3035: 1,
          3039: 1,
          3051: 1,
          3053: 1,
          3055: 1,
          3075: 1,
          3090: 1
        };

        function readProtoMsgId(u8) {
          if (!u8 || u8.length < 2 || u8[0] !== 8) return 0;
          var r = 0;
          var s = 0;
          var i = 1;
          while (i < u8.length && i < 8) {
            var b = u8[i++];
            r |= (b & 127) << s;
            if (!(b & 128)) return r;
            s += 7;
          }
          return 0;
        }

        function u8ToBase64(u8) {
          var bin = '';
          var chunk = 8192;
          for (var i = 0; i < u8.length; i += chunk) {
            var end = Math.min(u8.length, i + chunk);
            var slice = u8.subarray(i, end);
            bin += String.fromCharCode.apply(null, slice);
          }
          return btoa(bin);
        }

        function emitProtoIfWatched(buf) {
          try {
            var u8 = buf instanceof Uint8Array ? buf : new Uint8Array(buf);
            var msgId = readProtoMsgId(u8);
            if (!WATCH_IDS[msgId]) return;
            var b64 = u8ToBase64(u8);
            if (window.__KurisuteBridge && typeof window.__KurisuteBridge.onProto === 'function') {
              window.__KurisuteBridge.onProto(msgId, b64);
            } else if (window.top && window.top !== window) {
              window.top.postMessage({ __kurisute: true, type: 'proto', msgId: msgId, b64: b64 }, '*');
            } else {
              console.info('$PROTO_CONSOLE_PREFIX' + JSON.stringify({ msgId: msgId, len: u8.length, b64: b64 }));
            }
          } catch (_) {}
        }

        function isGameApi(input) {
          try {
            var target = new URL(input, location.href);
            return target.protocol === 'https:' && (target.hostname === 'mofushippo.com' ||
              target.hostname.endsWith('.mofushippo.com'));
          } catch (_) { return false; }
        }
        var origOpen = XMLHttpRequest.prototype.open;
        var origSend = XMLHttpRequest.prototype.send;
        XMLHttpRequest.prototype.open = function (method, url) {
          this.__crystalUrl = typeof url === 'string' ? url : String(url || '');
          return origOpen.apply(this, arguments);
        };
        XMLHttpRequest.prototype.send = function () {
          if (this.__crystalUrl && isGameApi(this.__crystalUrl)) {
            this.addEventListener('load', function () {
              try {
                if (this.response instanceof ArrayBuffer) {
                  emitProtoIfWatched(this.response);
                } else if (ArrayBuffer.isView(this.response)) {
                  emitProtoIfWatched(new Uint8Array(this.response.buffer, this.response.byteOffset, this.response.byteLength));
                } else if (typeof Blob !== 'undefined' && this.response instanceof Blob && typeof this.response.arrayBuffer === 'function') {
                  this.response.arrayBuffer().then(emitProtoIfWatched).catch(function () {});
                } else if (typeof this.responseText === 'string' && this.responseText.length > 0) {
                  var u8 = new Uint8Array(this.responseText.length);
                  for (var i = 0; i < this.responseText.length; i++) {
                    u8[i] = this.responseText.charCodeAt(i) & 255;
                  }
                  emitProtoIfWatched(u8);
                }
              } catch (_) {}
            });
          }
          return origSend.apply(this, arguments);
        };

        if (typeof window.fetch === 'function') {
          var origFetch = window.fetch.bind(window);
          window.fetch = function (input, init) {
            var url = typeof input === 'string' ? input : (input && (input.url || input.href)) || '';
            var p = origFetch(input, init);
            if (url && isGameApi(url)) {
              p.then(function (resp) {
                try {
                  resp.clone().arrayBuffer().then(emitProtoIfWatched).catch(function () {});
                } catch (_) {}
              }).catch(function () {});
            }
            return p;
          };
        }
      }
    }
  } catch (e) {}
})();
""".trimIndent()
    }
}
