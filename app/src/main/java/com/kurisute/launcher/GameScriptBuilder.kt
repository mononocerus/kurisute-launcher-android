package com.kurisute.launcher

import java.util.Locale

/**
 * Builds the document-start JavaScript injected across all WebView frames:
 * A. Smart Android DPR cap (720p baseline * renderScale) + live requestAnimationFrame FPS limiter
 * B. Fallback WebAudio / HTMLMediaElement mute hook
 * C. Anti-suspend visibility override (keeps Unity running while side menu is open)
 * D. Borderless 16:9 CSS & viewport fit for DMM shell, osapi gadget iframe, and Unity WebGL iframe
 */
object GameScriptBuilder {

    const val PERF_CONSOLE_PREFIX = "__CRYSTAL_PERF_STATUS__:"
    const val REGION_BLOCKED_MARKER = "__KURISUTE_REGION_BLOCKED__"

    fun buildCombinedInjectSource(
        fgFps: Int,
        renderScale: Float,
        muted: Boolean,
        borderlessEnabled: Boolean = true
    ): String {
        val safeFps = if (fgFps == 60) 60 else 30
        val safeScale = when {
            renderScale < 0.7f -> 0.6f
            renderScale < 0.9f -> 0.8f
            else -> 1.0f
        }
        val scaleStr = String.format(Locale.US, "%.2f", safeScale)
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
      var dprScale = $scaleStr;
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
              // Use 720p baseline so 1080p/1440p phones stay crisp (1280x720 at 1.0x, 1024x576 at 0.8x)
              // instead of collapsing to blurry 360p when CSS height is ~360px.
              var baseCssH = Math.max(240, Math.min(h, w * 9 / 16));
              var target = Math.min(origDpr, Math.max(0.5, (720 * dprScale) / baseCssH));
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

  // === D. Borderless DMM shell + 16:9 game iframe fit ===
  try {
    if (!$borderlessJs) return;
    var h = location.hostname || '';
    if (h === 'play.games.dmm.co.jp' && location.pathname.indexOf('/game/charsapple_x_879635') === 0) {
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
              'html, body { margin:0 !important; padding:0 !important; width:100vw !important; height:100vh !important; overflow:hidden !important; background:#0d0f14 !important; }' +
              'body > *:not(.crystal-game-ancestor) { display:none !important; visibility:hidden !important; }' +
              '.crystal-game-ancestor { position:static !important; margin:0 !important; padding:0 !important; width:100vw !important; height:100vh !important; max-width:none !important; max-height:none !important; border:none !important; background:#0d0f14 !important; }' +
              '.crystal-game-ancestor > *:not(.crystal-game-ancestor):not(.crystal-game-iframe) { display:none !important; }' +
              'iframe.crystal-game-iframe { position:fixed !important; top:0 !important; left:0 !important; width:100vw !important; height:100vh !important; min-width:100vw !important; min-height:100vh !important; margin:0 !important; padding:0 !important; border:0 !important; z-index:999999 !important; background:#0d0f14 !important; display:block !important; visibility:visible !important; }';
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
      return;
    }

    if (h === 'osapi.games.dmm.com' || h === 'osapi.dmm.com') {
      if (!window.__crystalOsapiFitInstalled) {
        window.__crystalOsapiFitInstalled = true;
        var st = document.createElement('style');
        st.textContent =
          'html, body { margin:0 !important; padding:0 !important; width:100vw !important; height:100vh !important; overflow:hidden !important; background:#0d0f14 !important; }' +
          'iframe { position:fixed !important; inset:0 !important; width:100vw !important; height:100vh !important; border:0 !important; margin:0 !important; padding:0 !important; }';
        var addOsapi = function () { (document.head || document.documentElement).appendChild(st); };
        if (document.head || document.documentElement) addOsapi();
        else document.addEventListener('DOMContentLoaded', addOsapi, { once: true });
      }
      return;
    }

    if (h === 'games.mofushippo.com' || h.endsWith('.cloudfront.net')) {
      if (!window.__crystalIframeFitInstalled) {
        window.__crystalIframeFitInstalled = true;
        var fitStyle = document.createElement('style');
        fitStyle.id = 'crystal-iframe-fit-style';
        fitStyle.textContent =
          'html, body { margin:0 !important; padding:0 !important; width:100vw !important; height:100vh !important; overflow:hidden !important; background:#0d0f14 !important; display:flex !important; align-items:center !important; justify-content:center !important; }' +
          '#unity-container { width:min(100vw, calc(100vh * 16 / 9)) !important; height:min(100vh, calc(100vw * 9 / 16)) !important; margin:0 !important; padding:0 !important; display:flex !important; align-items:center !important; justify-content:center !important; position:relative !important; left:auto !important; top:auto !important; transform:none !important; overflow:hidden !important; background:#0d0f14 !important; }' +
          '#unity-canvas, canvas { width:100% !important; height:100% !important; max-width:none !important; max-height:none !important; display:block !important; background:#0d0f14 !important; }' +
          '#unity-footer, .webgl-footer { display:none !important; }';
        var addFit = function () { (document.head || document.documentElement).appendChild(fitStyle); };
        if (document.head || document.documentElement) addFit();
        else document.addEventListener('DOMContentLoaded', addFit, { once: true });
      }
    }
  } catch (e) {}
})();
""".trimIndent()
    }
}
