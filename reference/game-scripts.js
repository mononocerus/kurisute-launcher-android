'use strict';

// 0. Performance & Power-Saving Optimizer (FPS limiter + DPR cap + live FPS telemetry)
function buildPerfOptimizerSource(perfCfg) {
  const fgFps = Number(perfCfg && perfCfg.fgFps !== undefined ? perfCfg.fgFps : 30);
  const bgFps = Number(perfCfg && perfCfg.bgFps !== undefined ? perfCfg.bgFps : 15);
  const dprScale = Number(perfCfg && perfCfg.dprScale !== undefined ? perfCfg.dprScale : 1.0);

  return `
(function () {
  try {
    const host = location.hostname || '';
    if (!host.endsWith('.cloudfront.net') && host !== 'games.mofushippo.com') return;

    // 1. Lock devicePixelRatio BEFORE Unity creates the WebGL canvas (prevents 2K/4K overdraw on HiDPI laptops)
    const targetDpr = ${dprScale};
    if (targetDpr > 0 && !window.__crystalDprLocked) {
      window.__crystalDprLocked = true;
      try {
        Object.defineProperty(window, 'devicePixelRatio', {
          configurable: true,
          get: function () { return targetDpr; }
        });
      } catch (_) {}
    }

    // 2. Live-adjustable requestAnimationFrame FPS limiter
    if (!window.__crystalPerfInstalled) {
      window.__crystalPerfInstalled = true;
      const state = {
        fgFps: ${fgFps},
        bgFps: ${bgFps},
        isBackground: false,
        ecoManual: false
      };
      window.__crystalPerfState = state;
      window.__crystalUpdatePerf = function (patch) {
        if (!patch || typeof patch !== 'object') return;
        if (patch.fgFps !== undefined) state.fgFps = Number(patch.fgFps) || 0;
        if (patch.bgFps !== undefined) state.bgFps = Number(patch.bgFps) || 15;
        if (patch.isBackground !== undefined) state.isBackground = !!patch.isBackground;
        if (patch.ecoManual !== undefined) state.ecoManual = !!patch.ecoManual;
      };

      const origRAF = window.requestAnimationFrame.bind(window);
      const origCancelRAF = window.cancelAnimationFrame.bind(window);
      const pending = new Map();
      let seqId = 1;
      let lastFrameTime = 0;
      let renderedFrames = 0;
      let lastReportTime = performance.now();

      function currentTargetFps() {
        if (state.ecoManual) return Math.min(state.bgFps || 15, 15);
        if (state.isBackground) return state.bgFps || 15;
        return state.fgFps || 0;
      }

      window.requestAnimationFrame = function (cb) {
        if (typeof cb !== 'function') return origRAF(cb);
        const myId = seqId++;
        const entry = { canceled: false, nativeId: 0 };
        pending.set(myId, entry);

        function step(ts) {
          if (entry.canceled) return;
          const cap = currentTargetFps();
          if (cap > 0) {
            const tol = cap >= 90 ? 0.6 : 1.8;
            const minInterval = (1000 / cap) - tol;
            if (lastFrameTime > 0 && (ts - lastFrameTime) < minInterval) {
              entry.nativeId = origRAF(step);
              return;
            }
          }
          pending.delete(myId);
          lastFrameTime = ts;
          renderedFrames++;
          const elapsed = ts - lastReportTime;
          if (elapsed >= 1500) {
            const fps = Math.round((renderedFrames * 1000) / elapsed);
            renderedFrames = 0;
            lastReportTime = ts;
            console.info('__CRYSTAL_PERF_STATUS__:' + JSON.stringify({
              fps,
              targetFps: cap,
              isBackground: state.isBackground,
              ecoManual: state.ecoManual,
              dpr: window.devicePixelRatio
            }));
          }
          cb(ts);
        }

        entry.nativeId = origRAF(step);
        return myId;
      };

      window.cancelAnimationFrame = function (id) {
        const entry = pending.get(id);
        if (entry) {
          entry.canceled = true;
          origCancelRAF(entry.nativeId);
          pending.delete(id);
        } else {
          origCancelRAF(id);
        }
      };
    } else if (typeof window.__crystalUpdatePerf === 'function') {
      window.__crystalUpdatePerf({ fgFps: ${fgFps}, bgFps: ${bgFps} });
    }
  } catch (e) {}
})();
`;
}

// 1. Anti-suspend script: keeps Unity WebGL running smoothly in background / minimized
const ANTI_SUSPEND_SOURCE = `
(function () {
  try {
    if (window.__antiSuspendInstalled) return;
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
  } catch (e) {}
})();
`;

// 2. Borderless mode script for DMM game page: removes white borders, DMM headers, sidebars, footers
function buildBorderlessSource(initialEnabled) {
  return `
(function () {
  try {
    if (location.hostname !== 'play.games.dmm.co.jp' || location.pathname.indexOf('/game/charsapple_x_879635') !== 0) {
      return;
    }
    if (window.__crystalBorderlessInstalled) {
      if (typeof window.__crystalSetBorderless === 'function') {
        window.__crystalSetBorderless(${initialEnabled ? 'true' : 'false'});
      }
      return;
    }
    window.__crystalBorderlessInstalled = true;

    const STYLE_ID = 'crystal-borderless-style';
    let enabled = ${initialEnabled ? 'true' : 'false'};

    function findGameIframe() {
      const byId = document.getElementById('game_frame');
      if (byId) return byId;
      const frames = Array.from(document.querySelectorAll('iframe'));
      return frames.find(f => {
        const src = f.getAttribute('src') || '';
        return src.includes('mofushippo.com') || src.includes('osapi.dmm.com') || src.includes('charsapple');
      }) || null;
    }

    function applyStyles() {
      let style = document.getElementById(STYLE_ID);
      const iframe = findGameIframe();
      if (!enabled || !iframe) {
        if (style) style.remove();
        if (iframe && iframe.dataset.crystalOrigStyle !== undefined) {
          iframe.setAttribute('style', iframe.dataset.crystalOrigStyle);
        }
        return;
      }

      if (iframe.dataset.crystalOrigStyle === undefined) {
        iframe.dataset.crystalOrigStyle = iframe.getAttribute('style') || '';
      }
      iframe.classList.add('crystal-game-iframe');
      let parent = iframe.parentElement;
      while (parent && parent !== document.body && parent !== document.documentElement) {
        parent.classList.add('crystal-game-ancestor');
        parent = parent.parentElement;
      }

      if (!style) {
        style = document.createElement('style');
        style.id = STYLE_ID;
        style.textContent = \`
          html, body {
            margin: 0 !important;
            padding: 0 !important;
            width: 100vw !important;
            height: 100vh !important;
            overflow: hidden !important;
            background: #0d0f14 !important;
          }
          body > *:not(.crystal-game-ancestor):not(#__crystal-trans-overlay):not(#__crystal-game-toast):not(#__crystal-tower-helper):not(#__crystal-quest-helper):not(#__crystal-gacha-modal) {
            display: none !important;
            visibility: hidden !important;
          }
          .crystal-game-ancestor {
            position: static !important;
            margin: 0 !important;
            padding: 0 !important;
            width: 100vw !important;
            height: 100vh !important;
            max-width: none !important;
            max-height: none !important;
            border: none !important;
            background: #0d0f14 !important;
          }
          .crystal-game-ancestor > *:not(.crystal-game-ancestor):not(.crystal-game-iframe) {
            display: none !important;
          }
          iframe.crystal-game-iframe {
            position: fixed !important;
            top: 0 !important;
            left: 0 !important;
            width: 100vw !important;
            height: 100vh !important;
            min-width: 100vw !important;
            min-height: 100vh !important;
            margin: 0 !important;
            padding: 0 !important;
            border: 0 !important;
            z-index: 999999 !important;
            background: #0d0f14 !important;
            display: block !important;
            visibility: visible !important;
          }
        \`;
        (document.head || document.documentElement).appendChild(style);
      }
    }

    window.__crystalSetBorderless = function (val) {
      enabled = !!val;
      applyStyles();
    };

    const obs = new MutationObserver(() => {
      if (enabled) applyStyles();
    });
    const startObs = () => {
      applyStyles();
      if (document.body) {
        obs.observe(document.body, { childList: true, subtree: true });
      }
    };
    if (document.readyState === 'loading') {
      document.addEventListener('DOMContentLoaded', startObs, { once: true });
    } else {
      startObs();
    }
    setInterval(() => { if (enabled) applyStyles(); }, 1500);
  } catch (e) {}
})();
`;
}

// 3. Inside DMM osapi gadget iframe & Unity WebGL iframe: lock exact 16:9 canvas without ghosting
const GAME_IFRAME_FIT_SOURCE = `
(function () {
  try {
    const host = location.hostname || '';
    if (host === 'osapi.games.dmm.com') {
      if (window.__crystalOsapiFitInstalled) return;
      window.__crystalOsapiFitInstalled = true;
      const st = document.createElement('style');
      st.textContent = \`
        html, body { margin: 0 !important; padding: 0 !important; width: 100vw !important; height: 100vh !important; overflow: hidden !important; background: #0d0f14 !important; }
        iframe { position: fixed !important; inset: 0 !important; width: 100vw !important; height: 100vh !important; border: 0 !important; margin: 0 !important; padding: 0 !important; }
      \`;
      const add = () => (document.head || document.documentElement).appendChild(st);
      if (document.head || document.documentElement) add();
      else document.addEventListener('DOMContentLoaded', add, { once: true });
      return;
    }

    if (host !== 'games.mofushippo.com' && !host.endsWith('.cloudfront.net')) return;
    if (window.__crystalIframeFitInstalled) return;
    window.__crystalIframeFitInstalled = true;
    const style = document.createElement('style');
    style.id = 'crystal-iframe-fit-style';
    style.textContent = \`
      html, body {
        margin: 0 !important;
        padding: 0 !important;
        width: 100vw !important;
        height: 100vh !important;
        overflow: hidden !important;
        background: #0d0f14 !important;
        display: flex !important;
        align-items: center !important;
        justify-content: center !important;
      }
      #unity-container {
        width: min(100vw, calc(100vh * 16 / 9)) !important;
        height: min(100vh, calc(100vw * 9 / 16)) !important;
        margin: 0 !important;
        padding: 0 !important;
        display: flex !important;
        align-items: center !important;
        justify-content: center !important;
        position: relative !important;
        left: auto !important;
        top: auto !important;
        transform: none !important;
        overflow: hidden !important;
        background: #0d0f14 !important;
      }
      #unity-canvas, canvas {
        width: 100% !important;
        height: 100% !important;
        max-width: none !important;
        max-height: none !important;
        display: block !important;
        background: #0d0f14 !important;
      }
      #unity-footer, .webgl-footer {
        display: none !important;
      }
    \`;
    const inject = () => (document.head || document.documentElement).appendChild(style);
    if (document.head || document.documentElement) inject();
    else document.addEventListener('DOMContentLoaded', inject, { once: true });
  } catch (e) {}
})();
`;

// 4. Read-only lossless binary observer for game Protobuf responses (MsgId 101/3035/3055/3039/3053)
const GAME_PROTO_OBSERVER_SOURCE = `
(function () {
  try {
    const host = location.hostname || '';
    if (host !== 'games.mofushippo.com' && !host.endsWith('.cloudfront.net')) return;
    if (window.__crystalProtoObserverInstalled) return;
    window.__crystalProtoObserverInstalled = true;

    const WATCH_IDS = { 101: 1, 1020: 1, 1024: 1, 1025: 1, 1026: 1, 1046: 1, 1068: 1, 3035: 1, 3055: 1, 3039: 1, 3053: 1 };
    function readMsgId(u8) {
      if (!u8 || u8.length < 2 || u8[0] !== 8) return 0;
      let r = 0, s = 0, i = 1;
      while (i < u8.length && i < 8) {
        const b = u8[i++];
        r |= (b & 127) << s;
        if (!(b & 128)) return r;
        s += 7;
      }
      return 0;
    }
    function toBase64(u8) {
      let bin = '';
      const chunk = 8192;
      for (let i = 0; i < u8.length; i += chunk) {
        bin += String.fromCharCode.apply(null, u8.subarray(i, i + chunk));
      }
      return btoa(bin);
    }
    function emitIfWatched(buf) {
      try {
        const u8 = buf instanceof Uint8Array ? buf : new Uint8Array(buf);
        const msgId = readMsgId(u8);
        if (!WATCH_IDS[msgId]) return;
        console.info('__CRYSTAL_PROTO__:' + JSON.stringify({ msgId, len: u8.length, b64: toBase64(u8) }));
      } catch (_) {}
    }

    const origOpen = XMLHttpRequest.prototype.open;
    const origSend = XMLHttpRequest.prototype.send;
    XMLHttpRequest.prototype.open = function (method, url) {
      this.__crystalUrl = typeof url === 'string' ? url : String(url || '');
      return origOpen.apply(this, arguments);
    };
    XMLHttpRequest.prototype.send = function () {
      if (this.__crystalUrl && this.__crystalUrl.indexOf('games.mofushippo.com/game') !== -1) {
        this.addEventListener('load', function () {
          try {
            if (this.response instanceof ArrayBuffer) {
              emitIfWatched(this.response);
            } else if (typeof this.responseText === 'string' && this.responseText.length > 0) {
              const u8 = new Uint8Array(this.responseText.length);
              for (let i = 0; i < this.responseText.length; i++) u8[i] = this.responseText.charCodeAt(i) & 0xff;
              emitIfWatched(u8);
            }
          } catch (_) {}
        });
      }
      return origSend.apply(this, arguments);
    };

    if (typeof window.fetch === 'function') {
      const origFetch = window.fetch.bind(window);
      window.fetch = function (input, init) {
        const url = typeof input === 'string' ? input : (input && input.url) || '';
        const p = origFetch(input, init);
        if (url.indexOf('games.mofushippo.com/game') !== -1) {
          p.then((resp) => {
            try {
              resp.clone().arrayBuffer().then(emitIfWatched).catch(() => {});
            } catch (_) {}
          }).catch(() => {});
        }
        return p;
      };
    }
  } catch (e) {}
})();
`;

function buildCombinedInjectSource({ borderlessEnabled, performance }) {
  return [
    buildPerfOptimizerSource(performance || {}),
    ANTI_SUSPEND_SOURCE,
    buildBorderlessSource(borderlessEnabled),
    GAME_IFRAME_FIT_SOURCE,
    GAME_PROTO_OBSERVER_SOURCE
  ].join('\n;\n');
}

// Build floating toast directly inside gameView so it is NEVER covered by WebContentsView
function buildGameToastScript(message, kind = 'info', durationMs = 2800) {
  const payload = JSON.stringify({ message: String(message || ''), kind, durationMs });
  return `
(function () {
  try {
    var d = ${payload};
    var existing = document.getElementById('__crystal-game-toast');
    if (existing) existing.remove();
    if (window.__crystalGameToastTimer) {
      clearTimeout(window.__crystalGameToastTimer);
      window.__crystalGameToastTimer = null;
    }
    if (!d.message) return;

    var border = d.kind === 'error' ? 'rgba(239,68,68,0.85)' : (d.kind === 'busy' ? 'rgba(59,130,246,0.9)' : 'rgba(59,130,246,0.65)');
    var color = d.kind === 'error' ? '#fecaca' : '#f8fafc';
    var el = document.createElement('div');
    el.id = '__crystal-game-toast';
    el.textContent = d.message;
    el.style.cssText =
      'position:fixed;top:12px;left:50%;transform:translateX(-50%);z-index:2147483647;' +
      'background:rgba(15,23,42,0.94);color:' + color + ';border:1px solid ' + border + ';' +
      'border-radius:999px;padding:6px 16px;font-size:12px;font-weight:500;' +
      'font-family:"Microsoft YaHei UI","Segoe UI",system-ui,sans-serif;' +
      'box-shadow:0 4px 16px rgba(0,0,0,0.55);pointer-events:none;white-space:nowrap;' +
      'max-width:86vw;overflow:hidden;text-overflow:ellipsis;';
    (document.body || document.documentElement).appendChild(el);
    if (d.durationMs > 0) {
      window.__crystalGameToastTimer = setTimeout(function () {
        try { el.remove(); } catch (_) {}
      }, d.durationMs);
    }
  } catch (e) {}
})();
`;
}

// Build in-place full-screen translation overlay injected onto gameView mainFrame
function buildTranslationOverlayScript(items, lang) {
  const count = items.length;
  const hint = lang === 'en'
    ? `Translated ${count} lines (saved) · F8 / Click: Original · F7: Delete & Retry`
    : `已译 ${count} 处（默认已保存）· 按 F8 / 点击恢复原文 · 按 F7 删除重译`;
  const payload = JSON.stringify({ items, hint });
  return `
(function () {
  try {
    var toast = document.getElementById('__crystal-game-toast');
    if (toast) toast.remove();
    var existing = document.getElementById('__crystal-trans-overlay');
    if (existing) existing.remove();
    var data = ${payload};
    var root = document.createElement('div');
    root.id = '__crystal-trans-overlay';
    root.style.cssText = 'position:fixed;inset:0;z-index:2147483647;background:rgba(10,14,22,0.22);cursor:pointer;font-family:"Microsoft YaHei UI","Segoe UI",system-ui,sans-serif;user-select:none;';

    var banner = document.createElement('div');
    banner.textContent = data.hint;
    banner.style.cssText = 'position:fixed;top:10px;left:50%;transform:translateX(-50%);background:rgba(15,23,42,0.94);color:#93c5fd;border:1px solid rgba(59,130,246,0.7);border-radius:999px;padding:5px 15px;font-size:12px;box-shadow:0 4px 14px rgba(0,0,0,0.5);pointer-events:none;white-space:nowrap;';
    root.appendChild(banner);

    var vh = window.innerHeight || 720;
    for (var i = 0; i < data.items.length; i++) {
      var it = data.items[i];
      var tag = document.createElement('div');
      var lc = Math.max(1, it.lineCount || 1);
      var pxLineH = Math.max(12, Math.round((it.h / lc) * vh));
      var fontSize = Math.max(12, Math.min(20, Math.round(pxLineH * 0.74)));
      var leftPct = Math.max(0.5, Math.min(88, it.x * 100));
      var topPct = Math.max(1, Math.min(94, it.y * 100));
      tag.textContent = it.translated;
      if (lc >= 2) {
        var boxW = Math.min(86, Math.max(it.w * 100, 20));
        var boxMinH = Math.max(24, Math.round(it.h * vh));
        tag.style.cssText =
          'position:fixed;' +
          'left:' + leftPct.toFixed(2) + '%;' +
          'top:' + topPct.toFixed(2) + '%;' +
          'width:' + boxW.toFixed(2) + '%;' +
          'min-height:' + boxMinH + 'px;' +
          'display:flex;align-items:flex-start;' +
          'padding:5px 9px;box-sizing:border-box;' +
          'font-size:' + fontSize + 'px;line-height:1.38;font-weight:500;' +
          'color:#f8fafc;background:rgba(15,20,32,0.93);' +
          'border:1px solid rgba(96,165,250,0.62);border-radius:6px;' +
          'box-shadow:0 3px 10px rgba(0,0,0,0.58);' +
          'word-break:break-word;pointer-events:none;';
      } else {
        tag.style.cssText =
          'position:fixed;' +
          'left:' + leftPct.toFixed(2) + '%;' +
          'top:' + topPct.toFixed(2) + '%;' +
          'min-width:' + Math.min(52, it.w * 100).toFixed(2) + '%;' +
          'max-width:52%;' +
          'min-height:' + Math.max(18, pxLineH) + 'px;' +
          'display:inline-flex;align-items:center;' +
          'padding:2px 6px;box-sizing:border-box;' +
          'font-size:' + fontSize + 'px;line-height:1.25;font-weight:500;' +
          'color:#f8fafc;background:rgba(15,20,32,0.92);' +
          'border:1px solid rgba(96,165,250,0.6);border-radius:5px;' +
          'box-shadow:0 2px 8px rgba(0,0,0,0.55);' +
          'word-break:break-word;pointer-events:none;';
      }
      root.appendChild(tag);
    }

    var close = function () {
      try { root.remove(); } catch (_) {}
      window.removeEventListener('keydown', onKey, true);
    };
    var onKey = function (e) {
      if (e.key === 'Escape') { close(); e.preventDefault(); }
    };
    root.addEventListener('click', close);
    window.addEventListener('keydown', onKey, true);
    (document.body || document.documentElement).appendChild(root);
  } catch (e) {}
})();
`;
}

module.exports = {
  ANTI_SUSPEND_SOURCE,
  buildBorderlessSource,
  buildCombinedInjectSource,
  buildGameToastScript,
  buildTranslationOverlayScript
};
