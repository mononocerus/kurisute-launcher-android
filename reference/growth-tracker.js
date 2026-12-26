'use strict';

const fs = require('fs');
const path = require('path');

/**
 * Character Combat Power Growth Tracker & Analyzer (Exact Protobuf + Official CN Card Names).
 *
 * Verified from lossless MsgId=101 (login baseline) & MsgId=3035/3055 (battle settlement):
 *  - Character block has ID in field 1 (MsgId=101) or field 2 (MsgId=3035/3055), matching /^6\d{5}$/
 *  - Field 13: repeated skill objects { f1: skillId, f4: level }
 *  - Field 15: packed varints (battle growth stats x10): [0]=HP, [2..9]=8 attributes
 *  - Field 16: packed varints (total stats x10): [0]=HP, [2..9]=8 attributes
 *  - Verified power delta formula: deltaPower = round(deltaHP * 1 + deltaAttr8 * 8 + deltaSkillLv * 8)
 */

const BOTTLENECK_ZERO_STREAK = 3;

function readVarint(buf, offset) {
  let result = 0;
  let shift = 0;
  let i = offset;
  while (i < buf.length) {
    const b = buf[i++];
    if (shift < 28) {
      result |= (b & 0x7f) << shift;
    } else {
      result += (b & 0x7f) * Math.pow(2, shift);
    }
    if (!(b & 0x80)) return [result, i];
    shift += 7;
    if (shift > 56) break;
  }
  return [result, i];
}

function unpackVarints(buf) {
  const arr = [];
  let i = 0;
  while (i < buf.length) {
    const [v, ni] = readVarint(buf, i);
    if (ni <= i) break;
    arr.push(v);
    i = ni;
  }
  return arr;
}

function decodeProtoFields(buf, start = 0, end = buf.length) {
  const fields = [];
  let i = start;
  while (i < end) {
    const [tag, ni] = readVarint(buf, i);
    if (ni <= i || ni > end) break;
    i = ni;
    const fn = Math.floor(tag / 8);
    const wt = tag & 7;
    if (wt === 0) {
      const [val, ni2] = readVarint(buf, i);
      if (ni2 > end) break;
      i = ni2;
      fields.push({ fn, wt, val });
    } else if (wt === 2) {
      const [len, ni2] = readVarint(buf, i);
      if (len < 0 || ni2 + len > end) break;
      const sub = buf.subarray(ni2, ni2 + len);
      i = ni2 + len;
      fields.push({ fn, wt, buf: sub });
    } else if (wt === 5) {
      if (i + 4 > end) break;
      fields.push({ fn, wt, val: buf.readUInt32LE(i) });
      i += 4;
    } else if (wt === 1) {
      if (i + 8 > end) break;
      i += 8;
      fields.push({ fn, wt, val: 0 });
    } else {
      break;
    }
  }
  return fields;
}

function isCharIdBuf(buf) {
  if (!buf || buf.length !== 6) return false;
  if (buf[0] !== 54) return false; // '6'
  for (let i = 1; i < 6; i++) {
    if (buf[i] < 48 || buf[i] > 57) return false;
  }
  return true;
}

/**
 * Recursively extract all character stat blocks (6xxxxx) from MsgId=101 or MsgId=3035/3055.
 */
function extractCharacterSnapshots(buf, depth = 0, out = new Map()) {
  if (!buf || buf.length < 8 || depth > 5) return out;
  const fields = decodeProtoFields(buf);

  let charId = null;
  let f15 = null;
  let f16 = null;
  let skillSum = 0;
  let skillCount = 0;

  for (const f of fields) {
    if ((f.fn === 1 || f.fn === 2) && f.wt === 2 && isCharIdBuf(f.buf)) {
      charId = f.buf.toString('ascii');
    } else if (f.fn === 15 && f.wt === 2) {
      f15 = unpackVarints(f.buf);
    } else if (f.fn === 16 && f.wt === 2) {
      f16 = unpackVarints(f.buf);
    } else if (f.fn === 13 && f.wt === 2) {
      const skFields = decodeProtoFields(f.buf);
      const lvField = skFields.find((x) => x.fn === 4 && x.wt === 0);
      if (lvField) {
        skillSum += lvField.val;
        skillCount++;
      }
    }
  }

  if (charId && (f16 && f16.length >= 10)) {
    const hp = (f16[0] || 0) / 10;
    const attrs = [];
    for (let k = 2; k <= 9; k++) attrs.push((f16[k] || 0) / 10);
    out.set(charId, {
      id: charId,
      hp,
      attrs,
      skillSum,
      skillCount,
      growthHp: f15 && f15.length ? (f15[0] || 0) / 10 : 0
    });
    return out;
  }

  for (const f of fields) {
    if (f.wt === 2 && f.buf && f.buf.length >= 12) {
      extractCharacterSnapshots(f.buf, depth + 1, out);
    }
  }
  return out;
}

function loadGameNamesFromTable(dataDir) {
  const charMap = new Map();
  const charMapJa = new Map();
  const eventMap = new Map();
  const eventMapJa = new Map();
  try {
    const dir = path.join(dataDir, 'patched-bundles');
    if (!fs.existsSync(dir)) return { charMap, charMapJa, eventMap, eventMapJa };
    const files = fs.readdirSync(dir).filter((f) => /-table-(sc|tw)-.*\.bundle$/i.test(f));
    if (!files.length) return { charMap, charMapJa, eventMap, eventMapJa };
    const raw = fs.readFileSync(path.join(dir, files[0]), 'utf8');

    // 1. Extract 4-digit base character name (both ZH and JA)
    const baseNames = new Map();
    const baseNamesJa = new Map();
    let m;
    const baseRePair = /([^\x00]{1,24})\x00[^\x00]([^\x00]{1,24})\x00\x06(6\d{5})\x00\x04(6\d{3})\x00/g;
    while ((m = baseRePair.exec(raw)) !== null) {
      const jaNm = m[1].replace(/^[\x00-\x1f]+/, '').trim();
      let zhNm = m[2].replace(/^[\x00-\x1f]+/, '').trim();
      if (zhNm === '锻之助之助') zhNm = '锻之助';
      if (zhNm && !/^[0-9.,\-\s]+$/.test(zhNm) && !baseNames.has(m[4])) baseNames.set(m[4], zhNm);
      if (jaNm && !/^[0-9.,\-\s]+$/.test(jaNm) && !/_1$/.test(jaNm) && !baseNamesJa.has(m[4])) baseNamesJa.set(m[4], jaNm);
    }
    const baseRe1 = /([^\x00]{1,24})\x00\x06(6\d{5})\x00\x04(6\d{3})\x00/g;
    while ((m = baseRe1.exec(raw)) !== null) {
      let name = m[1].replace(/^[\x00-\x1f]+/, '').trim();
      if (name === '锻之助之助') name = '锻之助';
      if (name && !/^[0-9.,\-\s]+$/.test(name) && !baseNames.has(m[3])) baseNames.set(m[3], name);
    }
    const baseRe2 = /,(60\d{2})\d{2}\x00\x010\x00\x011\x00+\S+\x00[^\x00]+\x00([^\x00]{1,30})\x00/g;
    while ((m = baseRe2.exec(raw)) !== null) {
      let name = m[2].replace(/^[\x00-\x1f]+/, '').trim();
      if (name === '锻之助之助') name = '锻之助';
      if (name && /^[\u4e00-\u9fffA-Za-z·・]{1,12}$/.test(name) && !baseNames.has(m[1])) baseNames.set(m[1], name);
    }
    const baseRe3 = /\x00\x04(60\d{2})\x00([^\x00]{1,24})\x00/g;
    while ((m = baseRe3.exec(raw)) !== null) {
      const name = m[2].replace(/^[\x00-\x1f]+/, '').trim();
      if (name && /^[\u4e00-\u9fff]{1,8}$/.test(name) && !baseNames.has(m[1])) baseNames.set(m[1], name);
    }

    // 2. Extract 6-digit card title (ZH & JA) and combine as "本名 · 称号"
    const titleRe = /CTitleName(6\d{5})\x00{3}[^\x00]([^\x00]{1,80})\x00[^\x00]([^\x00]{0,120})\x00/g;
    while ((m = titleRe.exec(raw)) !== null) {
      const id = m[1];
      const titleZh = m[2].trim();
      const titleJa = (m[3] || '').trim() || titleZh;
      const baseZh = baseNames.get(id.slice(0, 4));
      const baseJa = baseNamesJa.get(id.slice(0, 4)) || baseZh;
      if (!charMap.has(id)) {
        charMap.set(id, baseZh ? `${baseZh} · ${titleZh}` : titleZh);
      }
      if (!charMapJa.has(id)) {
        charMapJa.set(id, baseJa ? `${baseJa}・${titleJa}` : titleJa);
      }
    }

    // 3. Extract official event names (ZH & JA): Event_6_Name -> 一封圣诞节的来信 / クリスマスに届いた手紙
    const eventRe = /Event_(\d+)_Name\x00{3}[^\x00]([^\x00]{1,80})\x00[^\x00]([^\x00]{0,120})\x00/g;
    while ((m = eventRe.exec(raw)) !== null) {
      const num = parseInt(m[1], 10);
      const nameZh = m[2].trim();
      const nameJa = (m[3] || '').trim() || nameZh;
      if (num > 0 && nameZh && !eventMap.has(num)) eventMap.set(num, nameZh);
      if (num > 0 && nameJa && !eventMapJa.has(num)) eventMapJa.set(num, nameJa);
    }
  } catch (_) {}
  return { charMap, charMapJa, eventMap, eventMapJa };
}

function formatStageName(stageId, eventNames = null, lang = 'zh') {
  if (!stageId) return lang === 'ja' ? '不明なステージ' : '未知关卡';
  const s = String(stageId);
  if (s.startsWith('51') || s.startsWith('52') || s.startsWith('53') || s.startsWith('96')) {
    const actNum = parseInt(s.slice(2, 5), 10);
    const num = parseInt(s.slice(5), 10) + 1;
    const evName = (eventNames && eventNames.get(actNum)) || (lang === 'ja' ? `イベントE${actNum}` : `活动E${actNum}`);
    if (s.startsWith('51')) return `${evName} Easy 1-${num}`;
    if (s.startsWith('52')) return `${evName} Normal 2-${num}`;
    if (s.startsWith('53')) return `${evName} Hard 3-${num}`;
    return `${evName} ${lang === 'ja' ? 'ストーリー' : '剧情'}-${num}`;
  }
  if (s.startsWith('88')) {
    const floor = parseInt(s.slice(5), 10) + 1;
    return lang === 'ja' ? `塔 第${floor}階` : `爬塔 第${floor}层`;
  }
  return lang === 'ja' ? `ステージ ${s}` : `关卡 ${s}`;
}

function extractStaminaBag(buf, depth = 0, out = new Map()) {
  if (!buf || buf.length < 10 || depth > 4) return out;
  const fields = decodeProtoFields(buf);
  let itemId = null;
  let count = 0;
  const subs = [];
  for (const f of fields) {
    if (f.fn === 1 && f.wt === 2 && f.buf && f.buf.length === 8) {
      const s = f.buf.toString('ascii');
      if (/^241[12]\d{4}$/.test(s)) itemId = s;
    } else if (f.fn === 2 && f.wt === 0) {
      count = f.val;
    } else if (f.wt === 2 && f.buf && f.buf.length >= 10) {
      subs.push(f.buf);
    }
  }
  if (itemId) {
    out.set(itemId, count);
  } else {
    for (const s of subs) extractStaminaBag(s, depth + 1, out);
  }
  return out;
}

function loadStageCostsFromTable(dataDir) {
  const map = new Map(); // stageId -> { stamina, isBoss, tier, num }
  try {
    const dir = path.join(dataDir, 'patched-bundles');
    if (!fs.existsSync(dir)) return map;
    const files = fs.readdirSync(dir).filter((f) => /-table-(sc|tw)-.*\.bundle$/i.test(f));
    if (!files.length) return map;
    const buf = fs.readFileSync(path.join(dir, files[0]));
    const readU16Str = (pos) => {
      if (pos + 2 > buf.length) return ['', buf.length];
      const len = buf.readUInt16BE(pos);
      pos += 2;
      if (pos + len > buf.length) return ['', buf.length];
      return [buf.subarray(pos, pos + len).toString('utf8'), pos + len];
    };
    // Scan activity stage rows: [00 07 5[123]00xxx][00 04 E00x]
    let pos = 0;
    const eMarker = Buffer.from('\x00\x04E0', 'utf8');
    while ((pos = buf.indexOf(eMarker, pos)) !== -1) {
      if (pos >= 9 && buf[pos - 9] === 0 && buf[pos - 8] === 7) {
        const sid = buf.subarray(pos - 7, pos).toString('ascii');
        if (/^5[123]\d{5}$/.test(sid)) {
          let cur = pos - 9;
          const cols = [];
          for (let c = 0; c < 9; c++) {
            const [v, n] = readU16Str(cur);
            cols.push(v);
            cur = n;
          }
          const stamina = parseInt(cols[5], 10);
          if (!Number.isNaN(stamina) && stamina >= 0 && stamina <= 200) {
            map.set(sid, {
              stamina,
              isBoss: cols[4] === '2',
              tier: parseInt(cols[7], 10) || parseInt(sid[1], 10),
              num: parseInt(cols[8], 10) || (parseInt(sid.slice(5), 10) + 1)
            });
          }
        }
      }
      pos += 4;
    }
  } catch (_) {}
  return map;
}

class GrowthTracker {
  constructor({ dataDir, onUpdate }) {
    this.dataDir = dataDir;
    this.filePath = path.join(dataDir, 'growth-stats.json');
    this.onUpdate = onUpdate || (() => {});

    this.charSnapshots = new Map(); // charId -> { id, hp, attrs, skillSum }
    this.staminaBag = new Map();    // itemId (2411xxxx / 2412xxxx) -> count
    this.staminaBagKnown = false;
    this.currentStamina = null;
    this.stageMeta = loadStageCostsFromTable(dataDir);
    const loadedNames = loadGameNamesFromTable(dataDir);
    this.charNames = loadedNames.charMap;
    this.charNamesJa = loadedNames.charMapJa;
    this.eventNames = loadedNames.eventMap;
    this.eventNamesJa = loadedNames.eventMapJa;
    this.currentStageId = '';
    this.records = this._load();

    this.session = {
      mode: '',
      battles: 0,
      chars: {}
    };
  }

  _load() {
    try {
      if (fs.existsSync(this.filePath)) {
        const parsed = JSON.parse(fs.readFileSync(this.filePath, 'utf8'));
        if (Array.isArray(parsed)) return parsed;
      }
    } catch (_) {}
    return [];
  }

  _save() {
    try {
      fs.mkdirSync(path.dirname(this.filePath), { recursive: true });
      const trimmed = this.records.slice(-500);
      fs.writeFileSync(this.filePath, JSON.stringify(trimmed, null, 2), 'utf8');
    } catch (_) {}
  }

  startSession(mode = 'repeat') {
    this.session = {
      mode,
      battles: 0,
      chars: {}
    };
    this._notify();
  }

  _notify() {
    try {
      this.onUpdate(this.getDashboardData());
    } catch (_) {}
  }

  resolveCharName(charId) {
    if (this.charNames.size === 0) {
      const loaded = loadGameNamesFromTable(this.dataDir);
      this.charNames = loaded.charMap;
      this.eventNames = loaded.eventMap;
    }
    const title = this.charNames.get(charId);
    return title ? `${title}` : `角色#${charId}`;
  }

  resolveStageName(stageId, fallbackName) {
    if (this.eventNames.size === 0) {
      const loaded = loadGameNamesFromTable(this.dataDir);
      this.charNames = loaded.charMap;
      this.eventNames = loaded.eventMap;
    }
    return stageId && stageId !== 'unknown' ? formatStageName(stageId, this.eventNames) : (fallbackName || '未知关卡');
  }

  setCurrentStage(stageId) {
    if (stageId) this.currentStageId = String(stageId);
  }

  onProtoPacket(msgId, base64Body) {
    if (!base64Body) return;
    let buf;
    try {
      buf = Buffer.from(base64Body, 'base64');
    } catch (_) {
      return;
    }

    if (process.env.KURISUTE_SNIFF === '1' && (msgId === 101 || msgId === 3035 || msgId === 3055)) {
      try {
        const notesDir = path.join(__dirname, '..', '..', 'local_notes');
        fs.writeFileSync(path.join(notesDir, `last-${msgId}.b64`), base64Body, 'utf8');
      } catch (_) {}
    }

    if (msgId === 3039 || msgId === 3053) {
      const m = buf.toString('latin1').match(/(51|52|53|88|96)\d{5}/);
      if (m) this.currentStageId = m[0];
      return;
    }

    // Extract live current stamina from top Field 7 -> f7 (present in 101, 3035, 3055)
    if (msgId === 101 || msgId === 3035 || msgId === 3055) {
      const top = decodeProtoFields(buf);
      for (const f of top) {
        if (f.fn === 7 && f.wt === 2 && f.buf) {
          const sub = decodeProtoFields(f.buf);
          const sf = sub.find((x) => x.fn === 7 && x.wt === 0);
          if (sf) this.currentStamina = sf.val;
        }
      }
    }

    if (msgId === 101 || msgId === 1020) {
      const bag = extractStaminaBag(buf);
      if (bag.size > 0) {
        for (const [itemId, cnt] of bag.entries()) {
          this.staminaBag.set(itemId, cnt);
        }
        this.staminaBagKnown = true;
        if (msgId === 1020 && this.currentStamina !== null) {
          this.currentStamina = Math.min(999, this.currentStamina + 30);
        }
        this._notify();
      }
      if (msgId === 1020) return;
    }

    if (msgId === 101) {
      const snaps = extractCharacterSnapshots(buf);
      for (const [id, snap] of snaps.entries()) {
        this.charSnapshots.set(id, snap);
      }
      return;
    }

    if (msgId === 3035 || msgId === 3055) {
      this._processSettlement(buf);
    }
  }

  _processSettlement(buf) {
    const newSnaps = extractCharacterSnapshots(buf);
    if (newSnaps.size === 0) return;

    const gains = [];
    for (const [charId, snap] of newSnaps.entries()) {
      const prev = this.charSnapshots.get(charId);
      let deltaPower = 0;
      const statsDelta = {};

      if (prev) {
        const dHp = +(snap.hp - prev.hp).toFixed(1);
        let dAttrSum = 0;
        for (let k = 0; k < 8; k++) {
          const da = +((snap.attrs[k] || 0) - (prev.attrs[k] || 0)).toFixed(1);
          if (da > 0) dAttrSum += da;
        }
        const dSkill = Math.max(0, (snap.skillSum || 0) - (prev.skillSum || 0));

        if (dHp > 0) statsDelta.hp = dHp;
        if (dAttrSum > 0) statsDelta.attr = +dAttrSum.toFixed(1);
        if (dSkill > 0) statsDelta.skill = dSkill;

        deltaPower = Math.max(0, Math.round(Math.max(0, dHp) * 1 + dAttrSum * 6.2));
      }

      this.charSnapshots.set(charId, snap);

      if (prev) {
        const charName = this.resolveCharName(charId);
        if (!this.session.chars[charId]) {
          this.session.chars[charId] = {
            charId,
            charName,
            totalDelta: 0,
            battles: 0,
            zeroStreak: 0,
            bottleneck: false
          };
        }
        const entry = this.session.chars[charId];
        entry.charName = charName;
        entry.battles++;
        if (deltaPower > 0) {
          entry.totalDelta += deltaPower;
          entry.zeroStreak = 0;
          entry.bottleneck = false;
        } else {
          entry.zeroStreak++;
          if (entry.zeroStreak >= BOTTLENECK_ZERO_STREAK) {
            entry.bottleneck = true;
          }
        }
        gains.push({
          charId,
          charName,
          deltaPower,
          statsDelta
        });
      }
    }

    if (gains.length > 0) {
      this.session.battles++;
      const stageId = this.currentStageId || 'unknown';
      this.records.push({
        ts: new Date().toISOString(),
        stageId,
        stageName: this.resolveStageName(stageId),
        mode: this.session.mode || 'manual',
        gains
      });
      this._save();
      this._notify();
    }
  }

  getSessionSummary() {
    const list = Object.values(this.session.chars).sort((a, b) => b.totalDelta - a.totalDelta);
    return {
      mode: this.session.mode,
      battles: this.session.battles,
      chars: list
    };
  }

  queryStats({ charQuery = '', stageQuery = '' } = {}) {
    const cq = String(charQuery || '').trim().toLowerCase();
    const sq = String(stageQuery || '').trim().toLowerCase();

    const byChar = new Map();
    const byStage = new Map();
    const recent = [];

    for (const rec of this.records) {
      const stageDisplay = this.resolveStageName(rec.stageId, rec.stageName);
      if (sq && !stageDisplay.toLowerCase().includes(sq) && !rec.stageId.toLowerCase().includes(sq)) {
        continue;
      }
      let matchedAny = false;
      const filteredGains = [];

      for (const g of rec.gains || []) {
        const displayName = this.resolveCharName(g.charId) || g.charName;
        const displayNameJa = (this.charNamesJa && this.charNamesJa.get(String(g.charId))) || displayName;
        const stageDisplayJa = rec.stageId ? formatStageName(rec.stageId, this.eventNamesJa, 'ja') : stageDisplay;
        if (cq && !displayName.toLowerCase().includes(cq) && !displayNameJa.toLowerCase().includes(cq) && !g.charId.toLowerCase().includes(cq) && !stageDisplay.toLowerCase().includes(cq)) {
          continue;
        }
        matchedAny = true;
        filteredGains.push({ ...g, charName: displayName, charNameJa: displayNameJa });

        if (!byChar.has(g.charId)) {
          byChar.set(g.charId, {
            charId: g.charId,
            charName: displayName,
            charNameJa: displayNameJa,
            totalDelta: 0,
            battles: 0,
            zeroStreak: 0,
            bottleneck: false,
            history: []
          });
        }
        const c = byChar.get(g.charId);
        c.charName = displayName;
        c.charNameJa = displayNameJa;
        c.battles++;
        c.history.push({
          ts: rec.ts,
          stageName: stageDisplay,
          stageNameJa: stageDisplayJa,
          deltaPower: Number(g.deltaPower || 0)
        });
        if (g.deltaPower > 0) {
          c.totalDelta += g.deltaPower;
          c.zeroStreak = 0;
          c.bottleneck = false;
        } else {
          c.zeroStreak++;
          if (c.zeroStreak >= BOTTLENECK_ZERO_STREAK) c.bottleneck = true;
        }
      }

      if (!matchedAny) continue;

      recent.push({
        ts: rec.ts,
        stageName: stageDisplay,
        stageNameJa: rec.stageId ? formatStageName(rec.stageId, this.eventNamesJa, 'ja') : stageDisplay,
        gains: filteredGains
      });
    }

    const chars = Array.from(byChar.values())
      .map((c) => ({
        charId: c.charId,
        charName: c.charName,
        charNameJa: c.charNameJa || c.charName,
        totalDelta: c.totalDelta,
        battles: c.battles,
        bottleneck: c.bottleneck,
        zeroStreak: c.zeroStreak,
        history: c.history.slice(-30).reverse()
      }))
      .sort((a, b) => b.totalDelta - a.totalDelta);

    return {
      totalRecords: recent.length,
      chars,
      recent: recent.slice(-30).reverse()
    };
  }

  getStageMeta(stageId) {
    if (!stageId) return null;
    if (this.stageMeta.size === 0) this.stageMeta = loadStageCostsFromTable(this.dataDir);
    return this.stageMeta.get(String(stageId)) || null;
  }

  getStaminaInventory() {
    const limitedBatches = [];
    let limitedTotal = 0;
    let normalSmallCount = 0;
    for (const [id, cnt] of this.staminaBag.entries()) {
      if (cnt <= 0) continue;
      if (id.startsWith('2412')) {
        limitedBatches.push({ id, count: cnt });
        limitedTotal += cnt;
      } else if (id === '24110001') {
        normalSmallCount = cnt;
      }
    }
    limitedBatches.sort((a, b) => a.id.localeCompare(b.id));
    return {
      known: this.staminaBagKnown,
      limitedTotal,
      limitedBatches,
      normalSmallCount,
      currentStamina: this.currentStamina
    };
  }

  getDashboardData(filter = {}) {
    return {
      session: this.getSessionSummary(),
      stats: this.queryStats(filter),
      staminaInventory: this.getStaminaInventory()
    };
  }

  clearRecords() {
    this.records = [];
    this._save();
    this._notify();
    return this.getDashboardData();
  }
}

module.exports = { GrowthTracker, formatStageName, extractCharacterSnapshots, loadGameNamesFromTable };
