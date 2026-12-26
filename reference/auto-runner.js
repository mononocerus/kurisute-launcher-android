'use strict';

const fs = require('fs');
const os = require('os');
const path = require('path');
const { execFile } = require('child_process');

/**
 * Hybrid Event-Driven + Lightweight Local-Pixel-Sensor Automation Engine.
 * Supports:
 *  - Activity Auto-Push (Easy -> Normal -> Hard, WIN/LOSE detection, retry-on-defeat with consecutive defeat cap)
 *  - Tower Auto-Push (Floors 1..50, auto-chain Next Stage)
 *  - Repeat Battle (counts WINS up to maxWins, auto-refills stamina without overflowing 999, re-locates exact stage)
 */

function resolveOcrScriptPath() {
  const candidates = [
    path.join(process.resourcesPath || '', 'assets', 'ocr-lines.ps1'),
    path.join(__dirname, '..', 'assets', 'ocr-lines.ps1')
  ];
  for (const p of candidates) {
    if (p && fs.existsSync(p)) return p;
  }
  return candidates[1];
}

let cachedStageOcrLang = null;

function runStageLabelOcrOnce(script, pngPath, lang) {
  return new Promise((resolve) => {
    execFile(
      'powershell.exe',
      ['-NoProfile', '-NonInteractive', '-ExecutionPolicy', 'Bypass', '-File', script, '-ImgPath', pngPath, '-Lang', lang],
      { timeout: 6000, windowsHide: true },
      (err, stdout) => {
        if (err || !stdout) { resolve(null); return; }
        try {
          const parsed = JSON.parse(String(stdout).trim());
          if (parsed && parsed.error) { resolve(null); return; }
          const lines = Array.isArray(parsed) ? parsed : (parsed && Array.isArray(parsed.lines) ? parsed.lines : []);
          resolve(lines);
        } catch (_) {
          resolve(null);
        }
      }
    );
  });
}

async function runStageLabelOcr(pngPath) {
  const script = resolveOcrScriptPath();
  if (!fs.existsSync(script)) return [];
  const candidates = cachedStageOcrLang
    ? [cachedStageOcrLang, 'auto', 'zh-Hans-CN', 'ja', 'en-US']
    : ['auto', 'zh-Hans-CN', 'ja', 'en-US'];
  const tried = new Set();
  for (const lang of candidates) {
    if (tried.has(lang)) continue;
    tried.add(lang);
    const lines = await runStageLabelOcrOnce(script, pngPath, lang);
    if (lines !== null) {
      cachedStageOcrLang = lang;
      return lines;
    }
  }
  return [];
}

const COORDS = {
  // Activity difficulty tabs
  tabEasy: { rx: 0.469, ry: 0.160 },
  tabNormal: { rx: 0.572, ry: 0.165 },
  tabHard: { rx: 0.694, ry: 0.160 },
  // Activity 3-slot vertical stage list (rx=0.510 hits title/stamina area, avoiding drop icons)
  slot1: { rx: 0.510, ry: 0.295 },
  slot2: { rx: 0.510, ry: 0.455 },
  slot3: { rx: 0.510, ry: 0.625 },
  // Scroll gestures inside the 3-slot list
  dragUpFrom: { rx: 0.510, ry: 0.680 },
  dragUpTo: { rx: 0.510, ry: 0.180 },
  dragDownFrom: { rx: 0.510, ry: 0.240 },
  dragDownTo: { rx: 0.510, ry: 0.740 },
  stepDragUpFrom: { rx: 0.510, ry: 0.600 },
  stepDragUpTo: { rx: 0.510, ry: 0.420 },
  stepDragDownFrom: { rx: 0.510, ry: 0.340 },
  stepDragDownTo: { rx: 0.510, ry: 0.520 },
  // Stamina "+" button on Activity Stage Select
  selectStaminaPlus: { rx: 0.301, ry: 0.742 },
  // Tower 4-slot vertical list & Start button
  towerSlot1: { rx: 0.680, ry: 0.285 },
  towerSlot2: { rx: 0.680, ry: 0.405 },
  towerSlot3: { rx: 0.680, ry: 0.525 },
  towerSlot4: { rx: 0.680, ry: 0.645 },
  towerDragUpFrom: { rx: 0.680, ry: 0.630 },
  towerDragUpTo: { rx: 0.680, ry: 0.120 },
  towerStartBtn: { rx: 0.819, ry: 0.784 },
  // Battle prep & confirm
  battleWaxSeal: { rx: 0.915, ry: 0.770 },      // Red wax seal "出击"
  battleConfirmCheck: { rx: 0.585, ry: 0.815 }, // Red checkmark button on "出击确认"
  // Story play & skip
  storyPlayBtn: { rx: 0.500, ry: 0.730 },       // Brown "再生" button on "故事再生"
  storySkipBtn: { rx: 0.916, ry: 0.055 },       // Top-right wooden skip icon
  storySkipConfirm: { rx: 0.500, ry: 0.775 },   // Brown "确认" button on "跳过功能"
  // Settlement WIN buttons
  resultNext: { rx: 0.768, ry: 0.500 },         // Next stage "▶▷"
  resultRetry: { rx: 0.686, ry: 0.600 },        // Retry "↻"
  resultExit: { rx: 0.768, ry: 0.600 },         // Exit "<<"
  // Settlement LOSE buttons
  loseGiveUp: { rx: 0.433, ry: 0.815 },         // "放弃"
  loseRetry: { rx: 0.610, ry: 0.815 },          // "再战"
  // Stamina recovery modal ("体力界面")
  staminaSlots: [
    { rx: 0.373, ry: 0.542 }, // Row 1 Col 1 red checkmark
    { rx: 0.548, ry: 0.542 }, // Row 1 Col 2 red checkmark
    { rx: 0.720, ry: 0.542 }  // Row 1 Col 3 red checkmark
  ],
  staminaConfirm: { rx: 0.610, ry: 0.770 },     // Confirm button after selecting potion
  staminaClose: { rx: 0.780, ry: 0.143 },       // Top-right red "X" close button
  // Misc
  rewardClose: { rx: 0.790, ry: 0.605 },
  safeDismiss: { rx: 0.150, ry: 0.200 }
};

const REGIONS = {
  prepPlaque: { rx: 0.045, ry: 0.070, rw: 0.180, rh: 0.130 },     // Top-left wooden "出击准备" plaque
  prepWaxSeal: { rx: 0.865, ry: 0.680, rw: 0.100, rh: 0.160 },    // Bottom-right red wax seal
  modalParchment: { rx: 0.340, ry: 0.420, rw: 0.320, rh: 0.160 }, // Bright parchment center of modal
  confirmRedBtn: { rx: 0.550, ry: 0.785, rw: 0.070, rh: 0.060 },  // Red checkmark button
  storyBrownBtn: { rx: 0.450, ry: 0.705, rw: 0.100, rh: 0.055 },  // Center brown "再生" button
  skipIcon: { rx: 0.898, ry: 0.028, rw: 0.038, rh: 0.055 },       // Top-right skip icon
  skipConfirmBtn: { rx: 0.450, ry: 0.745, rw: 0.100, rh: 0.055 }, // Center brown "确认" button
  winBanner: { rx: 0.375, ry: 0.070, rw: 0.270, rh: 0.160 },      // Golden "WIN!!" OR Purple "LOSE" banner
  resultNextBtn: { rx: 0.725, ry: 0.465, rw: 0.088, rh: 0.070 },  // Brown "▶▷" next-stage button
  staminaCloseX: { rx: 0.755, ry: 0.115, rw: 0.052, rh: 0.068 },       // Top-right red "X" of stamina modal
  staminaGoldRibbon: { rx: 0.430, ry: 0.105, rw: 0.140, rh: 0.075 },   // Top-center cream/gold "23/125" ribbon
  staminaTopParchment: { rx: 0.240, ry: 0.240, rw: 0.520, rh: 0.055 }  // Top parchment strip of stamina modal
};

function sleep(ms) {
  return new Promise((resolve) => setTimeout(resolve, ms));
}

function readVarint(buf, offset) {
  let result = 0;
  let shift = 0;
  let i = offset;
  while (i < buf.length) {
    const b = buf[i++];
    result |= (b & 0x7f) << shift;
    if (!(b & 0x80)) return [result, i];
    shift += 7;
  }
  return [result, i];
}

function extractMsgIdFromBody(bodyText) {
  if (!bodyText || typeof bodyText !== 'string') return null;
  const buf = Buffer.from(bodyText.slice(0, 8), 'latin1');
  if (buf.length >= 2 && buf[0] === 0x08) {
    return readVarint(buf, 1)[0];
  }
  return null;
}

function summarizeTier(list) {
  const cleared = list.filter((s) => s.cleared).length;
  const firstUnclearedIdx = list.findIndex((s) => !s.cleared);
  return {
    total: list.length,
    cleared,
    unlocked: list.length > 0 ? Math.min(list.length, cleared + 1) : 0,
    nextIdx: firstUnclearedIdx,
    nextStage: firstUnclearedIdx >= 0 ? list[firstUnclearedIdx] : null,
    allCleared: list.length > 0 && firstUnclearedIdx < 0,
    stages: list
  };
}

function parseActivityMsg97(bodyText) {
  if (!bodyText || typeof bodyText !== 'string') return null;
  const re = /\x1a[\x09\x0b]\n\x07(\d{7})(\x10\x01)?/g;
  const stages = [];
  let m;
  while ((m = re.exec(bodyText)) !== null) {
    stages.push({ id: m[1], cleared: Boolean(m[2]) });
  }
  if (stages.length === 0) return null;

  const byAct = new Map();
  for (const st of stages) {
    const actCode = st.id.slice(2, 5);
    if (!byAct.has(actCode)) byAct.set(actCode, []);
    byAct.get(actCode).push(st);
  }

  const actCodesDesc = Array.from(byAct.keys()).sort().reverse();
  let chosen = null;
  for (const code of actCodesDesc) {
    const list = byAct.get(code) || [];
    const tiers = {
      easy: summarizeTier(list.filter((s) => s.id.startsWith('51') || s.id.startsWith('96'))),
      normal: summarizeTier(list.filter((s) => s.id.startsWith('52'))),
      hard: summarizeTier(list.filter((s) => s.id.startsWith('53')))
    };
    const allCleared =
      (tiers.easy.total === 0 || tiers.easy.allCleared) &&
      (tiers.normal.total === 0 || tiers.normal.allCleared) &&
      (tiers.hard.total === 0 || tiers.hard.allCleared);
    const candidate = { actCode: code, tiers, allCleared };
    if (!chosen) chosen = candidate;
    if (!allCleared) {
      chosen = candidate;
      break;
    }
  }
  return chosen;
}

// Color classifiers on Electron BGRA bitmap pixels
function isWoodBrown(r, g, b) {
  return r >= 75 && r <= 185 && g >= 38 && g <= 125 && b >= 8 && b <= 75 && (r - g) >= 18 && (g - b) >= 15;
}
function isDeepRed(r, g, b) {
  return r >= 105 && r <= 220 && g <= 65 && b <= 65 && r >= g * 2.0 && r >= b * 2.0;
}
function isParchment(r, g, b) {
  return r >= 220 && g >= 205 && b >= 175 && r >= b + 12;
}
function isCreamArrow(r, g, b) {
  return r >= 180 && g >= 165 && b >= 120 && Math.abs(r - g) <= 30 && r >= b + 15;
}
function isGoldRibbon(r, g, b) {
  return r >= 195 && g >= 135 && g <= 215 && b <= 95 && (r - b) >= 110;
}
function isLosePurple(r, g, b) {
  return r >= 40 && r <= 135 && g <= 55 && b >= 85 && b >= r + 15 && b >= g * 1.9;
}

class AutoRunner {
  constructor({ getGameView, showToast, onStateChange, growthTracker, log }) {
    this.getGameView = getGameView;
    this.showToast = showToast || (() => {});
    this.onStateChange = onStateChange || (() => {});
    this.growthTracker = growthTracker || null;
    this.log = log || ((...args) => console.log('[AutoRunner]', ...args));

    this.running = false;
    this.runToken = 0;
    this.mode = null; // 'activity' | 'activity_sim' | 'repeat'
    this.state = 'IDLE';
    this.statusMessage = '';

    this.wins = 0;
    this.targetWins = 0;
    this.defeats = 0;
    this.consecutiveDefeats = 0;
    this.maxConsecutiveDefeats = 3;
    this.currentTier = '';
    this.currentStageId = '';

    this.activityProgress = null;
    this.towerClearedCount = null; // parsed from MsgId=3090 (0..50)
    this.inSettlement = false;
    this.waiters = [];
    this.staminaPolicy = {
      enabled: false,
      maxLimited: 0,
      maxNormal: 0,
      usedLimited: 0,
      usedNormal: 0
    };
  }

  _initStaminaPolicy({ enabled = false, maxLimitedPots = 0, maxNormalPots = 0 } = {}) {
    const ml = Math.max(0, Number(maxLimitedPots) || 0);
    const mn = Math.max(0, Number(maxNormalPots) || 0);
    this.staminaPolicy = {
      enabled: Boolean(enabled && (ml > 0 || mn > 0)),
      maxLimited: ml,
      maxNormal: mn,
      usedLimited: 0,
      usedNormal: 0
    };
  }

  isRunning() {
    return this.running;
  }

  getState() {
    return {
      running: this.running,
      mode: this.mode,
      state: this.state,
      message: this.statusMessage,
      wins: this.wins,
      targetWins: this.targetWins,
      defeats: this.defeats,
      consecutiveDefeats: this.consecutiveDefeats,
      maxConsecutiveDefeats: this.maxConsecutiveDefeats,
      currentTier: this.currentTier,
      currentStageId: this.currentStageId,
      sessionGrowth: this.growthTracker ? this.growthTracker.getSessionSummary() : null
    };
  }

  broadcastState() {
    try {
      this.onStateChange(this.getState());
    } catch (_) {}
  }

  notify(msg, kind = 'info', ms = 2800) {
    this.statusMessage = msg;
    this.log(msg);
    this.showToast(msg, kind, ms);
    this.broadcastState();
  }

  stop(reason = '已手动停止自动化') {
    if (!this.running) {
      this.statusMessage = reason;
      this.broadcastState();
      return;
    }
    this.running = false;
    this.runToken++;
    this.state = 'IDLE';
    const pending = this.waiters.splice(0, this.waiters.length);
    for (const w of pending) {
      clearTimeout(w.timer);
      w.reject(new Error('STOPPED'));
    }
    this.notify(`[自动] ${reason}`, 'info', 3200);
  }

  emitEvent(name, data = {}) {
    if (!this.running && name !== 'msg97') return;
    for (let i = this.waiters.length - 1; i >= 0; i--) {
      const w = this.waiters[i];
      if (w.predicate(name, data)) {
        clearTimeout(w.timer);
        this.waiters.splice(i, 1);
        w.resolve({ name, data });
      }
    }
  }

  waitFor(predicate, timeoutMs, label = 'event') {
    const token = this.runToken;
    return new Promise((resolve, reject) => {
      if (!this.running || token !== this.runToken) {
        reject(new Error('STOPPED'));
        return;
      }
      const entry = {
        predicate,
        resolve,
        reject,
        timer: setTimeout(() => {
          const idx = this.waiters.indexOf(entry);
          if (idx >= 0) this.waiters.splice(idx, 1);
          reject(new Error(`TIMEOUT:${label}`));
        }, timeoutMs)
      };
      this.waiters.push(entry);
    });
  }

  async repeatUntilEvent(token, { actionFn, predicate, intervalMs = 1400, maxAttempts = 8, label = 'step' }) {
    for (let attempt = 1; attempt <= maxAttempts; attempt++) {
      this.checkAlive(token);
      const waiter = this.waitFor(predicate, intervalMs, `${label}#${attempt}`);
      await actionFn(attempt);
      try {
        return await waiter;
      } catch (e) {
        if (e.message === 'STOPPED') throw e;
        this.log(`[Loop:${label}] attempt ${attempt}/${maxAttempts} waiting...`);
      }
    }
    throw new Error(`TIMEOUT:${label}`);
  }

  onApiResponse(bodyText) {
    const msgId = extractMsgIdFromBody(bodyText);
    if (!msgId) return;

    if (msgId === 97) {
      const parsed = parseActivityMsg97(bodyText);
      if (parsed) {
        this.activityProgress = parsed;
        this.emitEvent('msg97', parsed);
      }
    } else if (msgId === 3090) {
      const ids = bodyText.match(/880\d{4}/g) || [];
      this.towerClearedCount = ids.length;
      this.emitEvent('msg3090', { cleared: ids.length });
    } else if (msgId === 3039) {
      const m = bodyText.match(/(51|52|53|96)\d{5}/);
      if (m) this.currentStageId = m[0];
      this.emitEvent('msg3039', { stageId: m ? m[0] : null });
    } else if (msgId === 3031 || msgId === 3051) {
      this.emitEvent('stage_prepare', { msgId });
    } else if (msgId === 3033 || msgId === 3053) {
      this.emitEvent('stage_entered', { msgId });
    } else if (msgId === 3035 || msgId === 3055) {
      this.emitEvent('stage_settled', { msgId, size: bodyText.length });
    }
  }

  onConsoleMessage(message) {
    if (typeof message !== 'string') return;
    if (message.includes('eventId:enter_level_')) {
      this.inSettlement = false;
      this.emitEvent('enter_level_');
    } else if (message.includes('eventId:stage_start')) {
      this.inSettlement = false;
      this.emitEvent('stage_start');
    } else if (message.includes('eventId:stage_end')) {
      this.emitEvent('stage_end');
    } else if (message.includes('eventId:stage_result')) {
      this.inSettlement = true;
      this.emitEvent('stage_result');
    } else if (message.includes('[ActivitySelect] phase=open')) {
      this.inSettlement = false;
      this.emitEvent('activity_select_open');
    }
  }

  async getCanvasViewportRect() {
    const view = this.getGameView();
    if (!view || !view.webContents) throw new Error('GameView unavailable');
    const bounds = view.getBounds();
    try {
      const frames = view.webContents.mainFrame.framesInSubtree;
      for (const f of frames) {
        if (!f.url || !/mofushippo\.com|cloudfront\.net/i.test(f.url)) continue;
        const rect = await f.executeJavaScript(`
          (function(){
            var c = document.querySelector('canvas');
            if (!c) return null;
            var r = c.getBoundingClientRect();
            return { x: r.left, y: r.top, w: r.width, h: r.height };
          })();
        `);
        if (rect && rect.w > 200 && rect.h > 150) {
          return rect;
        }
      }
    } catch (_) {}
    return { x: 0, y: 0, w: bounds.width, h: bounds.height };
  }

  // ==================== Ultra-Fast Local Pixel Sensors (~5ms each) ====================
  async sampleRegionRatios(region, rect) {
    const view = this.getGameView();
    const x = Math.max(0, Math.round(rect.x + rect.w * region.rx));
    const y = Math.max(0, Math.round(rect.y + rect.h * region.ry));
    const width = Math.max(4, Math.round(rect.w * region.rw));
    const height = Math.max(4, Math.round(rect.h * region.rh));
    const img = await view.webContents.capturePage({ x, y, width, height });
    if (img.isEmpty()) return { wood: 0, red: 0, parchment: 0, cream: 0, gold: 0, purple: 0 };
    const bmp = img.toBitmap();
    const totalPixels = Math.floor(bmp.length / 4);
    if (totalPixels <= 0) return { wood: 0, red: 0, parchment: 0, cream: 0, gold: 0, purple: 0 };

    let sampled = 0;
    let wood = 0, red = 0, parchment = 0, cream = 0, gold = 0, purple = 0;
    for (let i = 0; i < bmp.length; i += 8) {
      const b = bmp[i];
      const g = bmp[i + 1];
      const r = bmp[i + 2];
      sampled++;
      if (isWoodBrown(r, g, b)) wood++;
      if (isDeepRed(r, g, b)) red++;
      if (isParchment(r, g, b)) parchment++;
      if (isCreamArrow(r, g, b)) cream++;
      if (isGoldRibbon(r, g, b)) gold++;
      if (isLosePurple(r, g, b)) purple++;
    }
    return {
      wood: wood / sampled,
      red: red / sampled,
      parchment: parchment / sampled,
      cream: cream / sampled,
      gold: gold / sampled,
      purple: purple / sampled
    };
  }

  async detectSettlementOutcomeUi() {
    const rect = await this.getCanvasViewportRect();
    const [banner, nextBtn] = await Promise.all([
      this.sampleRegionRatios(REGIONS.winBanner, rect),
      this.sampleRegionRatios(REGIONS.resultNextBtn, rect)
    ]);
    // LOSE banner: distinctive deep purple + cream letters
    const isLoseVisible = banner.purple > 0.14 && (banner.cream > 0.18 || banner.parchment > 0.18);
    // WIN!! banner: gold/wood ribbon + cream letters (and not purple)
    const isWinVisible = !isLoseVisible && (banner.gold > 0.10 || banner.wood > 0.15) && (banner.cream > 0.18 || banner.parchment > 0.18);
    const hasNextBtn = nextBtn.wood > 0.25;
    return {
      ui: isLoseVisible ? 'LOSE_READY' : (isWinVisible ? 'WIN_READY' : 'NOT_SETTLED'),
      hasNextBtn,
      debug: {
        gold: +banner.gold.toFixed(2),
        purple: +banner.purple.toFixed(2),
        cream: +banner.cream.toFixed(2),
        wood: +banner.wood.toFixed(2),
        nextWood: +nextBtn.wood.toFixed(2)
      }
    };
  }

  async detectUiAfterCardClick() {
    const rect = await this.getCanvasViewportRect();
    const [plaque, seal, modal, redBtn, storyBtn, stamX, stamRib, stamTop] = await Promise.all([
      this.sampleRegionRatios(REGIONS.prepPlaque, rect),
      this.sampleRegionRatios(REGIONS.prepWaxSeal, rect),
      this.sampleRegionRatios(REGIONS.modalParchment, rect),
      this.sampleRegionRatios(REGIONS.confirmRedBtn, rect),
      this.sampleRegionRatios(REGIONS.storyBrownBtn, rect),
      this.sampleRegionRatios(REGIONS.staminaCloseX, rect),
      this.sampleRegionRatios(REGIONS.staminaGoldRibbon, rect),
      this.sampleRegionRatios(REGIONS.staminaTopParchment, rect)
    ]);

    if (stamX.red > 0.30 && (stamTop.parchment > 0.15 || modal.parchment > 0.15 || stamRib.parchment > 0.15 || stamRib.cream > 0.15) && redBtn.red < 0.15) {
      return { ui: 'STAMINA_MODAL', debug: { stamX: +stamX.red.toFixed(2), stamRib: +stamRib.parchment.toFixed(2), stamTop: +stamTop.parchment.toFixed(2), modal: +modal.parchment.toFixed(2) } };
    }
    if (modal.parchment > 0.45 && redBtn.red > 0.30) {
      return { ui: 'BATTLE_CONFIRM', debug: { modal: +modal.parchment.toFixed(2), redBtn: +redBtn.red.toFixed(2) } };
    }
    if (plaque.wood > 0.35 && seal.red > 0.35 && modal.parchment < 0.30) {
      return { ui: 'BATTLE_PREP', debug: { plaque: +plaque.wood.toFixed(2), seal: +seal.red.toFixed(2) } };
    }
    if (modal.parchment > 0.45 && storyBtn.wood > 0.25 && redBtn.red < 0.15 && plaque.wood < 0.30) {
      return { ui: 'STORY_CONFIRM', debug: { modal: +modal.parchment.toFixed(2), storyBtn: +storyBtn.wood.toFixed(2) } };
    }
    return { ui: 'LOADING', debug: { plaque: +plaque.wood.toFixed(2), seal: +seal.red.toFixed(2), modal: +modal.parchment.toFixed(2), redBtn: +redBtn.red.toFixed(2), storyBtn: +storyBtn.wood.toFixed(2), stamX: +stamX.red.toFixed(2) } };
  }

  /**
   * Handle the in-game "体力界面" modal when stamina is insufficient.
   * Eats up to `desiredPots` potions in one visit (strictly respecting the 999 stamina cap and user's limited/normal caps),
   * never touches gems, then closes the modal with the red X button.
   */
  async handleStaminaModal(token, { desiredPots = 1 } = {}) {
    this.checkAlive(token);
    const sp = this.staminaPolicy;
    if (!sp || !sp.enabled) {
      await this.clickNorm(COORDS.staminaClose, 'staminaClose_disabled');
      await sleep(700);
      throw new Error('体力不足（未开启自动吃体力药），已停止');
    }

    const want = Math.max(1, Number(desiredPots) || 1);
    let ateThisVisit = 0;

    for (let step = 0; step < want; step++) {
      this.checkAlive(token);
      const inv = this.growthTracker && typeof this.growthTracker.getStaminaInventory === 'function'
        ? this.growthTracker.getStaminaInventory()
        : { known: false, limitedBatches: [], normalSmallCount: 0, currentStamina: null };

      // Hard 999 stamina overflow guard (stop eating if +30 would overflow 999!)
      if (inv.currentStamina !== null && inv.currentStamina + 30 > 995) {
        this.log(`[Stamina] curStamina=${inv.currentStamina} near 999 cap, stop batch eating (ate ${ateThisVisit})`);
        break;
      }

      let chosenKind = null; // 'limited' | 'normal'
      let slotIdx = -1;

      if (sp.usedLimited < sp.maxLimited && (inv.limitedBatches.length > 0 || !inv.known)) {
        chosenKind = 'limited';
        slotIdx = 0; // Earliest expiring limited potion is always Slot 0
      } else if (sp.usedNormal < sp.maxNormal && (inv.normalSmallCount > 0 || !inv.known)) {
        const normalIdx = inv.known ? inv.limitedBatches.length : 0;
        if (normalIdx >= 0 && normalIdx <= 2) {
          chosenKind = 'normal';
          slotIdx = normalIdx;
        }
      }

      if (!chosenKind || slotIdx < 0 || slotIdx > 2) {
        if (ateThisVisit > 0) break; // Ate at least 1, proceed with what we have
        await this.clickNorm(COORDS.staminaClose, 'staminaClose_cap');
        await sleep(700);
        throw new Error(`体力不足且已达体力药上限（限时 ${sp.usedLimited}/${sp.maxLimited}，普通 ${sp.usedNormal}/${sp.maxNormal}），已停止`);
      }

      const kindLabel = chosenKind === 'limited' ? '限时小鱼干' : '普通小鱼干';
      this.notify(`[体力补充] 使用 ${kindLabel}（${ateThisVisit + 1}/${want}，槽位 ${slotIdx + 1}）...`, 'info', 2500);
      await this.clickNorm(COORDS.staminaSlots[slotIdx], `staminaSlot${slotIdx + 1}`);
      await sleep(800);
      this.checkAlive(token);
      await this.clickNorm(COORDS.staminaConfirm, 'staminaConfirm');
      await sleep(1250);
      this.checkAlive(token);

      if (chosenKind === 'limited') sp.usedLimited++;
      else sp.usedNormal++;
      ateThisVisit++;
    }

    this.notify(`[体力补充] 本次已吃 ${ateThisVisit} 个（累计限时 ${sp.usedLimited}/${sp.maxLimited}，普通 ${sp.usedNormal}/${sp.maxNormal}）`, 'info', 2800);
    await this.clickNorm(COORDS.staminaClose, 'staminaClose_done');
    await sleep(900);
    return ateThisVisit;
  }

  _calcDesiredPotsForRepeat() {
    const sp = this.staminaPolicy || { maxLimited: 0, maxNormal: 0, usedLimited: 0, usedNormal: 0 };
    const remBudget = Math.max(0, (sp.maxLimited - sp.usedLimited) + (sp.maxNormal - sp.usedNormal));
    if (remBudget <= 0) return 0;
    const inv = this.growthTracker && typeof this.growthTracker.getStaminaInventory === 'function'
      ? this.growthTracker.getStaminaInventory()
      : { currentStamina: null };
    const cur = (inv && inv.currentStamina !== null) ? inv.currentStamina : 0;
    const maxSafe = Math.max(1, Math.floor(Math.max(0, 990 - cur) / 30));
    return Math.max(1, Math.min(remBudget, maxSafe));
  }

  /**
   * Read the 3 visible stage label strips on the Activity Stage Select screen via tiny-rect OCR.
   */
  async readVisibleStageSlots() {
    const view = this.getGameView();
    if (!view || !view.webContents) return [];
    const rect = await this.getCanvasViewportRect();
    const cropRect = {
      x: Math.round(rect.x + rect.w * 0.435),
      y: Math.round(rect.y + rect.h * 0.215),
      width: Math.max(40, Math.round(rect.w * 0.180)),
      height: Math.max(80, Math.round(rect.h * 0.500))
    };
    const img = await view.webContents.capturePage(cropRect);
    const tmpFile = path.join(os.tmpdir(), `kurisute-slots-${Date.now()}.png`);
    try {
      fs.writeFileSync(tmpFile, img.toPNG());
      const lines = await runStageLabelOcr(tmpFile);
      const slots = [
        { slotIdx: 0, text: '', stageNum: null, isBoss: false },
        { slotIdx: 1, text: '', stageNum: null, isBoss: false },
        { slotIdx: 2, text: '', stageNum: null, isBoss: false }
      ];
      for (const ln of lines) {
        const cy = (Number(ln.y) || 0) + (Number(ln.h) || 0) / 2;
        const idx = cy < 0.33 ? 0 : (cy < 0.66 ? 1 : 2);
        const t = String(ln.text || '').trim();
        slots[idx].text = (slots[idx].text + ' ' + t).trim();
        const m = t.match(/([123])\s*[-–—ー一−‐‑·・.]\s*(\d{1,2})/);
        if (m) slots[idx].stageNum = parseInt(m[2], 10);
        if (/\bboss\b/i.test(t)) slots[idx].isBoss = true;
      }
      this.log('[StageOCR]', JSON.stringify(slots));
      return slots;
    } catch (_) {
      return [];
    } finally {
      try { fs.unlinkSync(tmpFile); } catch (_) {}
    }
  }

  /**
   * Closed-loop stage locator on Activity Stage Select:
   * - Fast path: if target is the last stage of its tier (e.g. Easy/Hard final Boss), scroll straight to bottom & click Slot 3.
   * - General path: uses tiny-rect OCR on the 3 visible slots to find exact X-Y or Boss adjacent to X-(Y-1).
   */
  async locateAndClickActivityStage(token, targetStageId) {
    const s = String(targetStageId || '');
    const slotCoords = [COORDS.slot1, COORDS.slot2, COORDS.slot3];
    const meta = this.growthTracker && typeof this.growthTracker.getStageMeta === 'function'
      ? this.growthTracker.getStageMeta(s)
      : null;

    // 1. Ensure correct difficulty tab
    const tierTab = s.startsWith('51') ? COORDS.tabEasy : (s.startsWith('52') ? COORDS.tabNormal : (s.startsWith('53') ? COORDS.tabHard : null));
    const tierKey = s.startsWith('51') ? 'easy' : (s.startsWith('52') ? 'normal' : (s.startsWith('53') ? 'hard' : null));
    if (tierTab) {
      await this.clickNorm(tierTab, `reselect_${tierKey}`);
      await sleep(900);
      this.checkAlive(token);
    }

    // 2. Check fast path: final stage of tier (e.g., Easy last Boss or Hard last Boss)
    const tierInfo = (tierKey && this.activityProgress && this.activityProgress[tierKey]) ? this.activityProgress[tierKey] : null;
    const targetNum = (meta && meta.num) || (s.length >= 7 ? parseInt(s.slice(5), 10) + 1 : 0);
    const isBoss = Boolean(meta && meta.isBoss);
    const stages = (tierInfo && tierInfo.stages) || [];
    const lastStage = stages.length ? stages[stages.length - 1] : null;
    const isLastOfTier = Boolean(lastStage && lastStage.id === s);

    if (isLastOfTier || !targetNum) {
      this.notify('[重复战斗] 定位到本难度最后一关，滑到底部重新进入...', 'busy', 2500);
      if (stages.length >= 3 || !stages.length) {
        for (let i = 0; i < 6; i++) {
          await this.dragNorm(COORDS.dragUpFrom, COORDS.dragUpTo, 10, 240, 'refindScrollBottom');
          await sleep(260);
          this.checkAlive(token);
        }
        await sleep(800);
        await this.clickNorm(COORDS.slot3, 'refindLastSlot3');
      } else {
        await this.clickNorm(slotCoords[Math.max(0, stages.length - 1)], 'refindLastSlot');
      }
      return;
    }

    // 3. General closed-loop OCR finder for any mid-tier stage (X-Y or mid-tier Boss)
    const totalCount = stages.length || 20;
    const startFromBottom = targetNum > totalCount / 2;
    this.notify(`[重复战斗] 正在精准定位关卡 ${isBoss ? 'Boss' : targetNum}...`, 'busy', 2800);
    for (let i = 0; i < 6; i++) {
      if (startFromBottom) await this.dragNorm(COORDS.dragUpFrom, COORDS.dragUpTo, 10, 230, 'refindInitBottom');
      else await this.dragNorm(COORDS.dragDownFrom, COORDS.dragDownTo, 10, 230, 'refindInitTop');
      await sleep(240);
      this.checkAlive(token);
    }
    await sleep(750);

    for (let attempt = 0; attempt < 14; attempt++) {
      this.checkAlive(token);
      const visible = await this.readVisibleStageSlots();

      if (!isBoss) {
        const hit = visible.find((v) => v.stageNum === targetNum);
        if (hit) {
          this.notify(`[重复战斗] 已定位到目标关卡（槽位 ${hit.slotIdx + 1}），点击进入...`, 'info', 2500);
          await this.clickNorm(slotCoords[hit.slotIdx], `refindHitSlot${hit.slotIdx + 1}`);
          return;
        }
      } else {
        // Mid-tier Boss: immediately after (targetNum - 1) OR immediately before (targetNum + 1)
        const bossSlot = visible.find((v, idx) => {
          if (!v.isBoss) return false;
          const prev = idx > 0 ? visible[idx - 1] : null;
          const next = idx < 2 ? visible[idx + 1] : null;
          return (prev && prev.stageNum === targetNum - 1) || (next && next.stageNum === targetNum + 1);
        });
        if (bossSlot) {
          this.notify(`[重复战斗] 已定位到目标 Boss（槽位 ${bossSlot.slotIdx + 1}），点击进入...`, 'info', 2500);
          await this.clickNorm(slotCoords[bossSlot.slotIdx], `refindBossSlot${bossSlot.slotIdx + 1}`);
          return;
        }
      }

      // Decide scroll direction from visible stage numbers
      const nums = visible.map((v) => v.stageNum).filter((n) => n !== null);
      const avgNum = nums.length ? (nums.reduce((a, b) => a + b, 0) / nums.length) : (startFromBottom ? totalCount : 1);
      if (avgNum > targetNum) {
        await this.dragNorm(COORDS.stepDragDownFrom, COORDS.stepDragDownTo, 8, 220, 'refindStepDown');
      } else {
        await this.dragNorm(COORDS.stepDragUpFrom, COORDS.stepDragUpTo, 8, 220, 'refindStepUp');
      }
      await sleep(650);
    }
    throw new Error(`未能在选关列表定位到原关卡 (${s})`);
  }

  async detectStorySkipUi() {
    const rect = await this.getCanvasViewportRect();
    const [skipIcon, modal, confirmBtn] = await Promise.all([
      this.sampleRegionRatios(REGIONS.skipIcon, rect),
      this.sampleRegionRatios(REGIONS.modalParchment, rect),
      this.sampleRegionRatios(REGIONS.skipConfirmBtn, rect)
    ]);
    if (modal.parchment > 0.45 && confirmBtn.wood > 0.25) {
      return { ui: 'SKIP_CONFIRM', debug: { modal: +modal.parchment.toFixed(2), confirmBtn: +confirmBtn.wood.toFixed(2) } };
    }
    if (skipIcon.wood > 0.15 && skipIcon.cream > 0.15) {
      return { ui: 'SKIP_BTN', debug: { wood: +skipIcon.wood.toFixed(2), cream: +skipIcon.cream.toFixed(2) } };
    }
    return { ui: 'LOADING', debug: { skipW: +skipIcon.wood.toFixed(2), skipC: +skipIcon.cream.toFixed(2), modal: +modal.parchment.toFixed(2) } };
  }

  async waitForVisual(token, detectorFn, targetUis, { intervalMs = 450, timeoutMs = 15000, label = 'visual', dismissAfterMs = 0 } = {}) {
    const allowed = Array.isArray(targetUis) ? targetUis : [targetUis];
    const startTime = Date.now();
    const deadline = startTime + timeoutMs;
    let lastDismissAt = 0;
    let lastDebug = null;
    while (Date.now() < deadline) {
      this.checkAlive(token);
      const res = await detectorFn();
      lastDebug = res.debug;
      if (allowed.includes(res.ui)) {
        this.log(`[Sensor:${label}] HIT ${res.ui}`, JSON.stringify(res.debug));
        return res;
      }
      // Auto-dismiss transient overlays (e.g. Player Rank-Up modal) if target banner hasn't appeared yet
      const now = Date.now();
      if (dismissAfterMs > 0 && (now - startTime) >= dismissAfterMs && (now - lastDismissAt) >= 1800) {
        lastDismissAt = now;
        this.log(`[Sensor:${label}] dismissing possible rank-up / overlay popup...`);
        await this.clickNorm(COORDS.safeDismiss, 'autoDismissOverlay');
      }
      await sleep(intervalMs);
    }
    this.log(`[Sensor:${label}] TIMEOUT lastDebug=`, JSON.stringify(lastDebug));
    throw new Error(`TIMEOUT:visual_${label}`);
  }

  async clickNorm(pt, label = '') {
    const view = this.getGameView();
    if (!view || !view.webContents) throw new Error('GameView unavailable');
    const rect = await this.getCanvasViewportRect();
    const x = Math.round(rect.x + rect.w * pt.rx);
    const y = Math.round(rect.y + rect.h * pt.ry);
    this.log(`CLICK ${label} (${pt.rx}, ${pt.ry}) => px(${x}, ${y})`);
    view.webContents.sendInputEvent({ type: 'mouseMove', x, y });
    await sleep(40);
    view.webContents.sendInputEvent({ type: 'mouseDown', x, y, button: 'left', clickCount: 1 });
    await sleep(60);
    view.webContents.sendInputEvent({ type: 'mouseUp', x, y, button: 'left', clickCount: 1 });
  }

  async dragNorm(fromPt, toPt, steps = 10, durationMs = 260, label = '') {
    const view = this.getGameView();
    if (!view || !view.webContents) throw new Error('GameView unavailable');
    const rect = await this.getCanvasViewportRect();
    const x1 = Math.round(rect.x + rect.w * fromPt.rx);
    const y1 = Math.round(rect.y + rect.h * fromPt.ry);
    const x2 = Math.round(rect.x + rect.w * toPt.rx);
    const y2 = Math.round(rect.y + rect.h * toPt.ry);
    this.log(`DRAG ${label} (${fromPt.rx},${fromPt.ry})->(${toPt.rx},${toPt.ry})`);
    view.webContents.sendInputEvent({ type: 'mouseMove', x: x1, y: y1 });
    await sleep(30);
    view.webContents.sendInputEvent({ type: 'mouseDown', x: x1, y: y1, button: 'left', clickCount: 1 });
    const stepDelay = Math.max(15, Math.floor(durationMs / steps));
    for (let i = 1; i <= steps; i++) {
      const t = i / steps;
      const cx = Math.round(x1 + (x2 - x1) * t);
      const cy = Math.round(y1 + (y2 - y1) * t);
      view.webContents.sendInputEvent({ type: 'mouseMove', x: cx, y: cy, button: 'left' });
      await sleep(stepDelay);
    }
    view.webContents.sendInputEvent({ type: 'mouseUp', x: x2, y: y2, button: 'left', clickCount: 1 });
  }

  checkAlive(token) {
    if (!this.running || token !== this.runToken) throw new Error('STOPPED');
  }

  async clickLoseRetryAndContinue(token) {
    let directBattleLoad = false;
    const watchDirect = this.waitFor((n) => n === 'msg3039' || n === 'stage_entered' || n === 'stage_start', 10000, 'lose_retry_direct')
      .then(() => { directBattleLoad = true; })
      .catch(() => {});

    for (let attempt = 1; attempt <= 5; attempt++) {
      this.checkAlive(token);
      await this.clickNorm(COORDS.loseRetry, `loseRetry#${attempt}`);
      await sleep(1500);
      if (directBattleLoad) break;
      const nextUi = await this.detectUiAfterCardClick();
      if (nextUi.ui === 'BATTLE_PREP' || nextUi.ui === 'BATTLE_CONFIRM') {
        break;
      }
      const outcome = await this.detectSettlementOutcomeUi();
      if (outcome.ui !== 'LOSE_READY') break;
    }
    void watchDirect;
    return directBattleLoad;
  }

  async clickLoseGiveUp(token) {
    for (let attempt = 1; attempt <= 5; attempt++) {
      this.checkAlive(token);
      await this.clickNorm(COORDS.loseGiveUp, `loseGiveUp#${attempt}`);
      await sleep(1400);
      const outcome = await this.detectSettlementOutcomeUi();
      if (outcome.ui !== 'LOSE_READY') return;
    }
  }

  // ==================== Complete Stage after clicking Card ====================
  async handleOpenedStage(token, { chainNextFn = null, alreadyLoadingBattle = false, retryOnDefeat = false, maxConsecutiveDefeats = 3 } = {}) {
    if (!alreadyLoadingBattle) {
      this.state = 'WAIT_AFTER_CARD';
      const firstUi = await this.waitForVisual(
        token,
        () => this.detectUiAfterCardClick(),
        ['BATTLE_PREP', 'BATTLE_CONFIRM', 'STORY_CONFIRM'],
        { intervalMs: 450, timeoutMs: 15000, label: 'after_card' }
      );

      if (firstUi.ui === 'STORY_CONFIRM') {
        this.state = 'STORY_CONFIRM';
        this.notify('[自动推关] 检测到剧情确认框，点击进入...', 'busy', 3000);
        const waitEntered = this.waitFor((n) => n === 'stage_entered', 30000, 'story_3033');
        const ev = await this.repeatUntilEvent(token, {
          actionFn: () => this.clickNorm(COORDS.storyPlayBtn, 'storyPlayBtn'),
          predicate: (n) => n === 'msg3039' || n === 'stage_prepare' || n === 'stage_entered',
          intervalMs: 1300,
          maxAttempts: 6,
          label: 'story_play'
        });
        if (ev.name !== 'stage_entered') {
          await waitEntered;
        } else {
          waitEntered.catch(() => {});
        }

        this.state = 'WAIT_STORY_SKIP';
        this.notify('[自动推关] 等待剧情跳过按钮出现...', 'busy', 3000);
        await this.waitForVisual(token, () => this.detectStorySkipUi(), ['SKIP_BTN', 'SKIP_CONFIRM'], {
          intervalMs: 450,
          timeoutMs: 20000,
          label: 'story_skip_btn'
        });

        this.state = 'SKIP_STORY';
        let alreadyReturnedToSelect = false;
        const watchEarlyReturn = this.waitFor((n) => n === 'activity_select_open', 20000, 'story_early_return')
          .then(() => { alreadyReturnedToSelect = true; })
          .catch(() => {});
        await this.clickNorm(COORDS.storySkipBtn, 'storySkipBtn');
        await this.waitForVisual(token, () => this.detectStorySkipUi(), ['SKIP_CONFIRM'], {
          intervalMs: 400,
          timeoutMs: 8000,
          label: 'story_skip_confirm'
        });
        await sleep(300);
        await this.repeatUntilEvent(token, {
          actionFn: () => this.clickNorm(COORDS.storySkipConfirm, 'storySkipConfirm'),
          predicate: (n) => n === 'stage_settled' || n === 'activity_select_open',
          intervalMs: 1400,
          maxAttempts: 5,
          label: 'story_skip_confirm_click'
        });

        await sleep(1800);
        this.checkAlive(token);
        if (!alreadyReturnedToSelect) {
          this.state = 'CLOSE_STORY_REWARD';
          await this.repeatUntilEvent(token, {
            actionFn: () => this.clickNorm(COORDS.rewardClose, 'rewardClose'),
            predicate: (n) => n === 'activity_select_open' || n === 'msg97',
            intervalMs: 1400,
            maxAttempts: 8,
            label: 'close_story_reward'
          });
          await sleep(1200);
        }
        void watchEarlyReturn;
        return { kind: 'story', outcome: 'win', chained: false };
      }

      if (firstUi.ui === 'BATTLE_PREP') {
        this.state = 'BATTLE_PREP';
        for (let stamTry = 0; stamTry < 6; stamTry++) {
          this.notify('[自动推关] 检测到「出击准备」，点击右下角「出击」...', 'busy', 3000);
          await this.clickNorm(COORDS.battleWaxSeal, 'battleWaxSeal');
          const afterSeal = await this.waitForVisual(token, () => this.detectUiAfterCardClick(), ['BATTLE_CONFIRM', 'STAMINA_MODAL'], {
            intervalMs: 400,
            timeoutMs: 10000,
            label: 'battle_confirm_modal'
          });
          if (afterSeal.ui === 'STAMINA_MODAL') {
            await this.handleStaminaModal(token);
            continue;
          }
          break;
        }
      }

      this.state = 'BATTLE_CONFIRM';
      this.notify('[自动推关] 检测到「出击确认」，点击红勾开始战斗...', 'busy', 3000);
      await this.repeatUntilEvent(token, {
        actionFn: () => this.clickNorm(COORDS.battleConfirmCheck, 'battleConfirmCheck'),
        predicate: (n) => n === 'msg3039' || n === 'stage_prepare' || n === 'stage_entered' || n === 'stage_start',
        intervalMs: 1400,
        maxAttempts: 6,
        label: 'battle_confirm_check'
      });
    }

    // Zero-screenshot wait during auto-battle until stage_result!
    this.state = 'IN_BATTLE';
    this.notify('[自动推关] 自动战斗中（静默等待结算）...', 'busy', 4000);
    await this.waitFor((n) => n === 'stage_result', 300000, 'battle_stage_result');

    // Visually detect WIN!! vs LOSE banner (auto-dismiss Rank-Up popup if it blocks WIN!!), then wait extra 1.5s buffer!
    this.state = 'WAIT_SETTLEMENT_BANNER';
    const outcomeRes = await this.waitForVisual(token, () => this.detectSettlementOutcomeUi(), ['WIN_READY', 'LOSE_READY'], {
      intervalMs: 450,
      timeoutMs: 18000,
      dismissAfterMs: 3500,
      label: 'settlement_banner'
    });
    await sleep(1500);
    this.checkAlive(token);

    // ---- DEFEAT BRANCH ----
    if (outcomeRes.ui === 'LOSE_READY') {
      this.defeats++;
      this.consecutiveDefeats++;
      this.broadcastState();
      if (retryOnDefeat && this.consecutiveDefeats < maxConsecutiveDefeats) {
        this.notify(`[自动推关] 检测到战败 (${this.consecutiveDefeats}/${maxConsecutiveDefeats})，点击「再战」...`, 'info', 3000);
        const directBattleLoad = await this.clickLoseRetryAndContinue(token);
        return { kind: 'battle', outcome: 'lose_retry', chained: true, directBattleLoad };
      }
      this.notify(`[自动推关] 检测到战败 (${this.consecutiveDefeats}/${maxConsecutiveDefeats})，点击「放弃」并停止...`, 'error', 3500);
      await this.clickLoseGiveUp(token);
      return { kind: 'battle', outcome: 'lose_stop', chained: false };
    }

    // ---- VICTORY BRANCH ----
    this.wins++;
    this.consecutiveDefeats = 0;
    this.broadcastState();

    const settledCheck = await this.detectSettlementOutcomeUi();
    const hasNextButton = Boolean(settledCheck.hasNextBtn || outcomeRes.hasNextBtn);
    this.log('[Sensor:settlement_next_btn]', JSON.stringify({ hasNextButton, debug: settledCheck.debug }));

    if (chainNextFn && chainNextFn() && hasNextButton) {
      this.state = 'CHAIN_NEXT';
      this.notify('[自动推关] 战斗胜利，点击「下一关」...', 'busy', 3000);
      let directBattleLoad = false;
      const watchDirect = this.waitFor((n) => n === 'msg3039' || n === 'stage_entered' || n === 'stage_start', 10000, 'next_direct_load')
        .then(() => { directBattleLoad = true; })
        .catch(() => {});

      let leftSettlement = false;
      for (let attempt = 1; attempt <= 5; attempt++) {
        this.checkAlive(token);
        await this.clickNorm(COORDS.resultNext, `resultNext#${attempt}`);
        await sleep(1600);
        if (directBattleLoad) {
          leftSettlement = true;
          break;
        }
        const nextUi = await this.detectUiAfterCardClick();
        if (nextUi.ui === 'STAMINA_MODAL') {
          await this.handleStaminaModal(token);
          continue;
        }
        if (nextUi.ui === 'BATTLE_PREP' || nextUi.ui === 'BATTLE_CONFIRM' || nextUi.ui === 'STORY_CONFIRM') {
          this.log(`[Loop:chain_next] entered ${nextUi.ui} on attempt ${attempt}`);
          leftSettlement = true;
          break;
        }
        const stillWin = await this.detectSettlementOutcomeUi();
        if (stillWin.ui !== 'WIN_READY') {
          leftSettlement = true;
          break;
        }
      }
      void watchDirect;
      if (!leftSettlement) throw new Error('TIMEOUT:click_next_stage');
      return { kind: 'battle', outcome: 'win', chained: true, directBattleLoad };
    }

    this.state = 'EXIT_BATTLE';
    this.notify('[自动推关] 战斗胜利，点击「返回」...', 'busy', 3000);
    await this.repeatUntilEvent(token, {
      actionFn: () => this.clickNorm(COORDS.resultExit, 'resultExit'),
      predicate: (n) => n === 'activity_select_open' || n === 'msg97',
      intervalMs: 1500,
      maxAttempts: 6,
      label: 'exit_battle'
    });
    await sleep(1200);
    return { kind: 'battle', outcome: 'win', chained: false };
  }

  // ==================== Mode 1: Activity Auto-Push ====================
  async startActivityPush(options = {}) {
    if (this.running) {
      this.stop('停止当前自动化');
      return;
    }
    const simulateFromFirst = Boolean(options.simulateFromFirst);
    const maxStages = Number(options.maxStages) || 3;
    const retryOnDefeat = Boolean(options.retryOnDefeat);
    const maxConsecutiveDefeats = Math.max(1, Number(options.maxConsecutiveDefeats) || 3);

    this.running = true;
    const token = ++this.runToken;
    this.mode = simulateFromFirst ? 'activity_sim' : 'activity';
    this.wins = 0;
    this.targetWins = 0;
    this.defeats = 0;
    this.consecutiveDefeats = 0;
    this.maxConsecutiveDefeats = maxConsecutiveDefeats;
    this._initStaminaPolicy({
      enabled: Boolean(options.autoUseStamina),
      maxLimitedPots: options.maxLimitedPots,
      maxNormalPots: options.maxNormalPots
    });
    if (this.growthTracker) this.growthTracker.startSession('activity');

    const label = simulateFromFirst
      ? `活动模拟验证（前 ${maxStages} 关）`
      : '活动自动过关（Easy → Normal → Hard）';
    this.notify(`[自动] 启动：${label}（Alt+0 急停）`, 'info', 3500);

    const tierMeta = [
      { key: 'easy', name: 'Easy', tab: COORDS.tabEasy },
      { key: 'normal', name: 'Normal', tab: COORDS.tabNormal },
      { key: 'hard', name: 'Hard', tab: COORDS.tabHard }
    ];

    try {
      let stepIndex = 0;
      let chainedTierKey = null;
      let chainedRemainingInTier = 0;
      let nextAlreadyLoading = false;

      while (this.running && token === this.runToken) {
        const prog = this.activityProgress;
        if (!prog || !prog.tiers) {
          this.stop('尚未捕获到活动关卡表（请先点一下活动界面刷新列表再启动）');
          return;
        }
        if (simulateFromFirst && stepIndex >= maxStages) {
          this.stop(`模拟验证完成（已推进 ${stepIndex} 关）`);
          return;
        }

        let currentTierKey = chainedTierKey;
        if (!chainedTierKey) {
          this.state = 'SELECTING_STAGE';
          let slotPt = COORDS.slot3;

          if (simulateFromFirst) {
            currentTierKey = 'easy';
            this.currentTier = 'Easy';
            await this.clickNorm(COORDS.tabEasy, 'tabEasy');
            await sleep(500);
            this.checkAlive(token);
            for (let i = 0; i < 4; i++) {
              await this.dragNorm(COORDS.dragDownFrom, COORDS.dragDownTo, 10, 260, 'scrollToTop');
              await sleep(320);
              this.checkAlive(token);
            }
            slotPt = stepIndex === 0 ? COORDS.slot1 : (stepIndex === 1 ? COORDS.slot2 : COORDS.slot3);
          } else {
            const targetTier = tierMeta.find((tm) => {
              const t = prog.tiers[tm.key];
              return t && t.total > 0 && !t.allCleared;
            });
            if (!targetTier) {
              this.stop(`活动 E${prog.actCode} 全部难度（Easy/Normal/Hard）已通关！`);
              return;
            }
            currentTierKey = targetTier.key;
            this.currentTier = targetTier.name;
            const t = prog.tiers[targetTier.key];
            chainedRemainingInTier = Math.max(0, t.total - t.cleared);

            await this.clickNorm(targetTier.tab, `tab_${targetTier.name}`);
            await sleep(600);
            this.checkAlive(token);

            const unlocked = t.unlocked;
            if (unlocked === 1) {
              this.notify(`[自动推关][${targetTier.name}] 第 1 关，点击 Slot 1...`, 'busy', 2500);
              slotPt = COORDS.slot1;
            } else if (unlocked === 2) {
              this.notify(`[自动推关][${targetTier.name}] 第 2 关，点击 Slot 2...`, 'busy', 2500);
              slotPt = COORDS.slot2;
            } else {
              this.notify(`[自动推关][${targetTier.name}] 已通 ${t.cleared}/${t.total} 关，上滑进入 Slot 3...`, 'busy', 2500);
              for (let i = 0; i < 4; i++) {
                await this.dragNorm(COORDS.dragUpFrom, COORDS.dragUpTo, 10, 260, 'scrollToBottom');
                await sleep(320);
                this.checkAlive(token);
              }
              slotPt = COORDS.slot3;
            }
          }

          await sleep(1200);
          this.checkAlive(token);
          await this.clickNorm(slotPt, 'stageCard');
        }

        const canChainNext = !simulateFromFirst && (currentTierKey === 'normal' || currentTierKey === 'hard');
        const alreadyLoading = nextAlreadyLoading;
        nextAlreadyLoading = false;

        const res = await this.handleOpenedStage(token, {
          alreadyLoadingBattle: alreadyLoading,
          retryOnDefeat,
          maxConsecutiveDefeats,
          chainNextFn: canChainNext
            ? () => {
                chainedRemainingInTier--;
                return chainedRemainingInTier > 0;
              }
            : null
        });

        if (res.outcome === 'lose_stop') {
          this.stop(`战败已停止（连败 ${this.consecutiveDefeats}/${maxConsecutiveDefeats}）`);
          return;
        }
        if (res.outcome === 'lose_retry') {
          chainedTierKey = currentTierKey;
          nextAlreadyLoading = Boolean(res.directBattleLoad);
          continue;
        }

        stepIndex++;
        if (res.chained) {
          chainedTierKey = currentTierKey;
          nextAlreadyLoading = Boolean(res.directBattleLoad);
        } else {
          chainedTierKey = null;
          chainedRemainingInTier = 0;
        }
      }
    } catch (e) {
      if (e.message !== 'STOPPED') {
        this.log('ActivityPush error:', e.message);
        this.stop(`自动化中止：${e.message}`);
      }
    }
  }

  // ==================== Mode 2: Tower Auto-Push (Floors 1..50, Chain Next Stage) ====================
  async startTowerPush(options = {}) {
    if (this.running) {
      this.stop('停止当前自动化');
      return;
    }
    const retryOnDefeat = Boolean(options.retryOnDefeat);
    const maxConsecutiveDefeats = Math.max(1, Number(options.maxConsecutiveDefeats) || 3);
    const totalFloors = 50;

    this.running = true;
    const token = ++this.runToken;
    this.mode = 'tower';
    this.wins = 0;
    this.targetWins = 0;
    this.defeats = 0;
    this.consecutiveDefeats = 0;
    this.maxConsecutiveDefeats = maxConsecutiveDefeats;
    this.currentTier = '爬塔';
    this._initStaminaPolicy({
      enabled: Boolean(options.autoUseStamina),
      maxLimitedPots: options.maxLimitedPots,
      maxNormalPots: options.maxNormalPots
    });
    if (this.growthTracker) this.growthTracker.startSession('tower');

    this.notify('[自动] 启动：爬塔自动推关（Alt+0 急停）', 'info', 3500);

    try {
      let alreadyInChain = false;
      let nextAlreadyLoading = false;

      while (this.running && token === this.runToken) {
        if (!alreadyInChain) {
          const cleared = this.towerClearedCount;
          if (cleared !== null && cleared >= totalFloors) {
            this.stop(`爬塔全部 ${totalFloors} 层已通关！`);
            return;
          }
          this.state = 'SELECTING_TOWER_FLOOR';
          let slotPt = COORDS.towerSlot4;
          if (cleared === 0) {
            this.notify('[爬塔推关] 第 1 层，选择 Slot 1...', 'busy', 2500);
            slotPt = COORDS.towerSlot1;
          } else if (cleared === 1) {
            this.notify('[爬塔推关] 第 2 层，选择 Slot 2...', 'busy', 2500);
            slotPt = COORDS.towerSlot2;
          } else if (cleared === 2) {
            this.notify('[爬塔推关] 第 3 层，选择 Slot 3...', 'busy', 2500);
            slotPt = COORDS.towerSlot3;
          } else {
            const label = cleared !== null ? `已通 ${cleared}/${totalFloors} 层，` : '';
            this.notify(`[爬塔推关] ${label}上滑触底选择最新层...`, 'busy', 2500);
            for (let i = 0; i < 6; i++) {
              await this.dragNorm(COORDS.towerDragUpFrom, COORDS.towerDragUpTo, 10, 220, 'towerScrollBottom');
              await sleep(260);
              this.checkAlive(token);
            }
            slotPt = COORDS.towerSlot4;
          }

          await sleep(1100);
          this.checkAlive(token);
          await this.clickNorm(slotPt, 'towerFloorSlot');
          await sleep(500);
          this.checkAlive(token);
          await this.clickNorm(COORDS.towerStartBtn, 'towerStartBtn');
        }

        const alreadyLoading = nextAlreadyLoading;
        nextAlreadyLoading = false;

        // Tower stages are pure battle: always chain "Next Stage" as long as Fig 3 ("▶▷") exists!
        const res = await this.handleOpenedStage(token, {
          alreadyLoadingBattle: alreadyLoading,
          retryOnDefeat,
          maxConsecutiveDefeats,
          chainNextFn: () => true
        });

        if (res.outcome === 'lose_stop') {
          this.stop(`爬塔战败已停止（连败 ${this.consecutiveDefeats}/${maxConsecutiveDefeats}）`);
          return;
        }
        if (res.outcome === 'lose_retry') {
          alreadyInChain = true;
          nextAlreadyLoading = Boolean(res.directBattleLoad);
          continue;
        }
        if (res.chained) {
          alreadyInChain = true;
          nextAlreadyLoading = Boolean(res.directBattleLoad);
        } else {
          // No more "Next Stage" button => reached top of tower!
          this.stop(`爬塔自动推关已完成（本次胜利 ${this.wins} 层）！`);
          return;
        }
      }
    } catch (e) {
      if (e.message !== 'STOPPED') {
        this.log('TowerPush error:', e.message);
        this.stop(`爬塔推关中止：${e.message}`);
      }
    }
  }

  // ==================== Mode 3: Repeat Current Battle (Runs until stamina & potion budget exhausted) ====================
  async startRepeatBattle(options = {}) {
    if (this.running) {
      this.stop('停止重复战斗');
      return;
    }
    const maxConsecutiveDefeats = Math.max(1, Number(options.maxConsecutiveDefeats) || 3);

    this.running = true;
    const token = ++this.runToken;
    this.mode = 'repeat';
    this.wins = 0;
    this.targetWins = 0;
    this.defeats = 0;
    this.consecutiveDefeats = 0;
    this.maxConsecutiveDefeats = maxConsecutiveDefeats;
    this.currentTier = '';
    const repMaxLim = Math.max(0, Number(options.maxLimitedPots) || 0);
    const repMaxNor = Math.max(0, Number(options.maxNormalPots) || 0);
    this._initStaminaPolicy({
      enabled: repMaxLim > 0 || repMaxNor > 0,
      maxLimitedPots: repMaxLim,
      maxNormalPots: repMaxNor
    });
    if (this.growthTracker) this.growthTracker.startSession('repeat');

    this.notify(`[重复战斗] 已启动：限时药 ${repMaxLim} / 普通药 ${repMaxNor}，最大连败 ${maxConsecutiveDefeats} 次（Alt+0 急停）`, 'info', 3500);

    try {
      // Allow starting directly from Battle Prep (Fig 1) or Battle Confirm (Fig 4) screen!
      if (!this.inSettlement) {
        const initUi = await this.detectUiAfterCardClick();
        if (initUi.ui === 'BATTLE_PREP') {
          this.state = 'BATTLE_PREP';
          for (let stamTry = 0; stamTry < 6; stamTry++) {
            this.notify('[重复战斗] 检测到「出击准备」，自动点击「出击」...', 'busy', 2800);
            await this.clickNorm(COORDS.battleWaxSeal, 'battleWaxSeal');
            const afterSeal = await this.waitForVisual(token, () => this.detectUiAfterCardClick(), ['BATTLE_CONFIRM', 'STAMINA_MODAL'], {
              intervalMs: 400,
              timeoutMs: 10000,
              label: 'repeat_init_confirm'
            });
            if (afterSeal.ui === 'STAMINA_MODAL') {
              const desiredPots = this._calcDesiredPotsForRepeat();
              await this.handleStaminaModal(token, { desiredPots });
              continue;
            }
            break;
          }
          await this.repeatUntilEvent(token, {
            actionFn: () => this.clickNorm(COORDS.battleConfirmCheck, 'battleConfirmCheck'),
            predicate: (n) => n === 'msg3039' || n === 'stage_prepare' || n === 'stage_entered' || n === 'stage_start',
            intervalMs: 1400,
            maxAttempts: 6,
            label: 'repeat_init_start'
          });
        } else if (initUi.ui === 'BATTLE_CONFIRM') {
          this.state = 'BATTLE_CONFIRM';
          this.notify('[重复战斗] 检测到「出击确认」，自动点击红勾开始战斗...', 'busy', 2800);
          await this.repeatUntilEvent(token, {
            actionFn: () => this.clickNorm(COORDS.battleConfirmCheck, 'battleConfirmCheck'),
            predicate: (n) => n === 'msg3039' || n === 'stage_prepare' || n === 'stage_entered' || n === 'stage_start',
            intervalMs: 1400,
            maxAttempts: 6,
            label: 'repeat_init_start'
          });
        }
      }

      while (this.running && token === this.runToken) {
        this.state = 'IN_BATTLE';
        if (!this.inSettlement) {
          await this.waitFor((n) => n === 'stage_result', 300000, 'repeat_stage_result');
        }
        this.inSettlement = false;
        const outcomeRes = await this.waitForVisual(token, () => this.detectSettlementOutcomeUi(), ['WIN_READY', 'LOSE_READY'], {
          intervalMs: 450,
          timeoutMs: 18000,
          dismissAfterMs: 3500,
          label: 'repeat_settlement_banner'
        });
        await sleep(1500);
        this.checkAlive(token);

        if (outcomeRes.ui === 'LOSE_READY') {
          this.defeats++;
          this.consecutiveDefeats++;
          this.broadcastState();
          if (this.consecutiveDefeats >= maxConsecutiveDefeats) {
            this.notify(`[重复战斗] 连续战败达上限 (${this.consecutiveDefeats}/${maxConsecutiveDefeats})，点击「放弃」...`, 'error', 3500);
            await this.clickLoseGiveUp(token);
            this.stop(`连续战败达上限 (${this.consecutiveDefeats}/${maxConsecutiveDefeats})，已停止（本次已胜 ${this.wins} 场）`);
            return;
          }
          this.notify(`[重复战斗] 战败 (${this.consecutiveDefeats}/${maxConsecutiveDefeats})，点击「再战」...`, 'info', 3000);
          await this.clickLoseRetryAndContinue(token);
          continue;
        }

        // Victory! Always retry until stamina & potion budget exhausted
        this.wins++;
        this.consecutiveDefeats = 0;
        this.broadcastState();

        const repeatStageId = this.currentStageId || (this.growthTracker && this.growthTracker.currentStageId) || '';
        this.notify(`[重复战斗] 已胜利 ${this.wins} 场，点击「再来一遍」...`, 'busy', 3000);
        let enteredNext = false;
        try {
          await this.repeatUntilEvent(token, {
            actionFn: async () => {
              await this.clickNorm(COORDS.resultRetry, 'resultRetry');
            },
            predicate: (n) => n === 'msg3039' || n === 'stage_prepare' || n === 'stage_entered' || n === 'stage_start',
            intervalMs: 2200,
            maxAttempts: 2,
            label: 'retry_battle'
          });
          enteredNext = true;
        } catch (retryErr) {
          if (retryErr.message === 'STOPPED') throw retryErr;
          // Hit "体力不足，请先进行体力恢复" toast on WIN!! screen!
          const sp = this.staminaPolicy;
          const hasBudget = sp && sp.enabled && (sp.usedLimited < sp.maxLimited || sp.usedNormal < sp.maxNormal);
          if (!hasBudget) {
            await this.clickNorm(COORDS.resultExit, 'resultExit_done').catch(() => {});
            this.stop(`体力与体力药已用完，重复战斗完成（共胜利 ${this.wins} 场，失败 ${this.defeats} 场）`);
            return;
          }
          if (!repeatStageId || !/^5[123]\d{5}$/.test(repeatStageId)) {
            this.stop(`体力不足，无法自动定位非活动关卡（已胜 ${this.wins} 场）`);
            return;
          }

          this.notify('[重复战斗] 体力不足，返回选关界面补药并重新进关...', 'info', 3500);
          await this.repeatUntilEvent(token, {
            actionFn: () => this.clickNorm(COORDS.resultExit, 'resultExit_for_stamina'),
            predicate: (n) => n === 'activity_select_open' || n === 'msg97',
            intervalMs: 1500,
            maxAttempts: 6,
            label: 'exit_for_stamina'
          });
          await sleep(1100);
          this.checkAlive(token);

          // Open stamina modal via "+" button on Stage Select
          await this.clickNorm(COORDS.selectStaminaPlus, 'selectStaminaPlus');
          await this.waitForVisual(token, () => this.detectUiAfterCardClick(), ['STAMINA_MODAL'], {
            intervalMs: 400,
            timeoutMs: 8000,
            label: 'open_stamina_from_select'
          });
          const desiredPots = this._calcDesiredPotsForRepeat();
          await this.handleStaminaModal(token, { desiredPots });

          // Re-locate exact stage and enter Battle Prep -> Confirm -> Battle!
          await this.locateAndClickActivityStage(token, repeatStageId);
          const afterRe = await this.waitForVisual(token, () => this.detectUiAfterCardClick(), ['BATTLE_PREP', 'BATTLE_CONFIRM'], {
            intervalMs: 450,
            timeoutMs: 12000,
            label: 'refind_after_card'
          });
          if (afterRe.ui === 'BATTLE_PREP') {
            await this.clickNorm(COORDS.battleWaxSeal, 'refind_battleWaxSeal');
            await this.waitForVisual(token, () => this.detectUiAfterCardClick(), ['BATTLE_CONFIRM'], {
              intervalMs: 400,
              timeoutMs: 10000,
              label: 'refind_battle_confirm'
            });
          }
          await this.repeatUntilEvent(token, {
            actionFn: () => this.clickNorm(COORDS.battleConfirmCheck, 'refind_battleConfirmCheck'),
            predicate: (n) => n === 'msg3039' || n === 'stage_prepare' || n === 'stage_entered' || n === 'stage_start',
            intervalMs: 1400,
            maxAttempts: 6,
            label: 'refind_start_battle'
          });
          enteredNext = true;
        }
        if (!enteredNext) throw new Error('TIMEOUT:retry_battle');
      }
    } catch (e) {
      if (e.message !== 'STOPPED') {
        this.log('RepeatBattle error:', e.message);
        this.stop(`重复战斗中止：${e.message}`);
      }
    }
  }
}

module.exports = { AutoRunner, COORDS, parseActivityMsg97 };
