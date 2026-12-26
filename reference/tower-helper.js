'use strict';

const fs = require('fs');
const path = require('path');

/**
 * Live Tower Full-Star Formation Advisor.
 * - Reads current tower Boss floor challenges & all character metadata directly from local game `table` bundle
 *   (auto-adapts to every future tower rotation without needing hot-patches!).
 * - Reads player's owned characters (level + combat power) from lossless MsgId=101 & 3035/3055.
 * - Reads player's per-floor 5-star completion bits from MsgId=3090 so already-full-star floors & satisfied conditions are filtered out!
 */

const JOB_NAMES_LANG = {
  101: { zh: '骑士', ja: 'ナイト', en: 'Knight' },
  102: { zh: '浪人', ja: 'ローニン', en: 'Ronin' },
  103: { zh: '创造', ja: 'クリエイター', en: 'Creator' },
  104: { zh: '佣兵', ja: 'マーセナリー', en: 'Mercenary' },
  105: { zh: '猎人', ja: 'ハンター', en: 'Hunter' },
  106: { zh: '魔导士', ja: 'メイジ', en: 'Mage' },
  107: { zh: '武者', ja: 'モンク', en: 'Monk' },
  108: { zh: '诡计', ja: 'トリックスター', en: 'Trickster' },
  109: { zh: '术法', ja: 'ソーサラー', en: 'Sorcerer' }
};
const JOB_NAMES = Object.fromEntries(Object.entries(JOB_NAMES_LANG).map(([k, v]) => [k, v.zh]));
function getJobLabel(jobId, lang = 'zh') {
  const row = JOB_NAMES_LANG[jobId];
  if (!row) return `Job${jobId}`;
  return row[lang] || row.zh;
}

const JOB_COLORS = {
  101: '#60a5fa',
  102: '#f87171',
  103: '#a78bfa',
  104: '#fb923c',
  105: '#4ade80',
  106: '#38bdf8',
  107: '#facc15',
  108: '#e879f9',
  109: '#2dd4bf'
};

function readVarint(buf, offset) {
  let result = 0, shift = 0, i = offset;
  while (i < buf.length) {
    const b = buf[i++];
    if (shift < 28) result |= (b & 0x7f) << shift;
    else result += (b & 0x7f) * Math.pow(2, shift);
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
      i += 4;
    } else if (wt === 1) {
      i += 8;
    } else break;
  }
  return fields;
}

function isCharIdBuf(buf) {
  if (!buf || buf.length !== 6 || buf[0] !== 54) return false;
  for (let i = 1; i < 6; i++) if (buf[i] < 48 || buf[i] > 57) return false;
  return true;
}

function extractOwnedChars(buf, depth = 0, out = new Map()) {
  if (!buf || buf.length < 8 || depth > 5) return out;
  const fields = decodeProtoFields(buf);
  let charId = null;
  let level = 1;
  let f16 = null;
  for (const f of fields) {
    if ((f.fn === 1 || f.fn === 2) && f.wt === 2 && isCharIdBuf(f.buf)) {
      charId = f.buf.toString('ascii');
    } else if (f.fn === 10 && f.wt === 2) {
      const lvF = decodeProtoFields(f.buf).find((x) => x.fn === 1 && x.wt === 0);
      if (lvF) level = lvF.val;
    } else if (f.fn === 16 && f.wt === 2) {
      f16 = unpackVarints(f.buf);
    }
  }
  if (charId && f16 && f16.length >= 10) {
    const hp = (f16[0] || 0) / 10;
    let attrSum = 0;
    for (let k = 2; k <= 9; k++) attrSum += (f16[k] || 0) / 10;
    // Accurate combat power estimate matching in-game display
    const power = Math.round(hp + attrSum * 8.15);
    out.set(charId, { id: charId, level, power });
    return out;
  }
  for (const f of fields) {
    if (f.wt === 2 && f.buf && f.buf.length >= 12) extractOwnedChars(f.buf, depth + 1, out);
  }
  return out;
}

function formatChallengeCondition(condStr, lang = 'zh') {
  const parts = String(condStr || '').split(',').map((x) => parseInt(x.trim(), 10)).filter((n) => !Number.isNaN(n));
  if (!parts.length) return { raw: condStr, text: condStr, jobIds: [] };
  const type = parts[0];
  if (type === 1) {
    const text = lang === 'ja'
      ? `${parts[1]} ターン以内にクリア`
      : (lang === 'en' ? `Clear within ${parts[1]} turns` : `${parts[1]} 回合以内通关`);
    return { raw: condStr, text, jobIds: [] };
  }
  if (type === 2) {
    const text = parts[1] === 0
      ? (lang === 'ja' ? '誰も戦闘不能にならずにクリア' : (lang === 'en' ? 'Clear with 0 KOs' : '无人战斗不能的情况下通过'))
      : (lang === 'ja' ? `戦闘不能 ${parts[1]} 名以下でクリア` : (lang === 'en' ? `Clear with ≤ ${parts[1]} KOs` : `战斗不能角色数 ${parts[1]} 名以下`));
    return { raw: condStr, text, jobIds: [] };
  }
  if (type === 3) {
    const jobIds = parts.slice(1).filter((id) => JOB_NAMES_LANG[id]);
    const names = jobIds.map((id) => getJobLabel(id, lang)).join(lang === 'en' ? ' / ' : '・');
    const text = lang === 'ja'
      ? `【${names}】のみで編成してクリア`
      : (lang === 'en' ? `Clear with [${names}] only` : `只编成【${names}】的角色通过`);
    return { raw: condStr, text, jobIds };
  }
  if (type === 4) {
    const text = parts[1] === 0
      ? (lang === 'ja' ? '必殺技を使用せずにクリア' : (lang === 'en' ? 'Clear without Ultimates' : '不使用必杀技通关'))
      : (lang === 'ja' ? `必殺技使用 ${parts[1]} 回以下でクリア` : (lang === 'en' ? `Use Ultimates ≤ ${parts[1]} times` : `必杀技使用次数 ${parts[1]} 次以下`));
    return { raw: condStr, text, jobIds: [] };
  }
  return { raw: condStr, text: condStr, jobIds: [] };
}

function loadTableMetadata(dataDir) {
  const charsMeta = new Map(); // charId -> { id, baseName, title, rarity, jobId, jobName }
  const bossFloors = new Map(); // floorNumber (5,10..50) -> { floor, stageId, conditions: [...] }

  try {
    const dir = path.join(dataDir, 'patched-bundles');
    if (!fs.existsSync(dir)) return { charsMeta, bossFloors };
    const files = fs.readdirSync(dir).filter((f) => /-table-(sc|tw)-.*\.bundle$/i.test(f));
    if (!files.length) return { charsMeta, bossFloors };
    const raw = fs.readFileSync(path.join(dir, files[0]), 'utf8');

    // 1. Base names (4-digit -> CN & JA names)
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

    // 2. Card titles (6-digit -> CN & JA titles)
    const cardTitles = new Map();
    const cardTitlesJa = new Map();
    const titleRe = /CTitleName(6\d{5})\x00{3}[^\x00]([^\x00]{1,80})\x00[^\x00]([^\x00]{0,120})\x00/g;
    while ((m = titleRe.exec(raw)) !== null) {
      if (!cardTitles.has(m[1])) cardTitles.set(m[1], m[2].trim());
      if (m[3] && m[3].trim() && !cardTitlesJa.has(m[1])) cardTitlesJa.set(m[1], m[3].trim());
    }

    // 3. Character master table: Rarity & WeaponID (1..9 => jobId 101..109)
    const roleRe = /CTitleName(6\d{5})\x00\x04(6\d{3})\x00\x01([1-5])\x00\x01\d\x00\x02\d{2}\x00\x01([1-9])\x00/g;
    while ((m = roleRe.exec(raw)) !== null) {
      const id = m[1];
      const baseCode = m[2];
      const rarity = parseInt(m[3], 10);
      const jobId = 100 + parseInt(m[4], 10);
      const baseName = baseNames.get(baseCode) || '';
      const baseNameJa = baseNamesJa.get(baseCode) || baseName;
      const title = cardTitles.get(id) || id;
      const titleJa = cardTitlesJa.get(id) || title;
      charsMeta.set(id, {
        id,
        baseName,
        title,
        displayName: baseName ? `${baseName} · ${title}` : title,
        displayNameJa: baseNameJa ? `${baseNameJa}・${titleJa}` : titleJa,
        rarity,
        jobId,
        jobName: JOB_NAMES[jobId] || `职业${jobId}`,
        jobColor: JOB_COLORS[jobId] || '#94a3b8'
      });
    }

    // 4. Tower Boss floors: pick latest tower table section (e.g. Tower_v3 or highest Tower_vN)
    let searchStart = 0;
    const towerVerRe = /Tower_v(\d+)/g;
    let maxVer = -1;
    let maxVerIdx = -1;
    while ((m = towerVerRe.exec(raw)) !== null) {
      const v = parseInt(m[1], 10);
      if (v >= maxVer) {
        maxVer = v;
        maxVerIdx = m.index;
      }
    }
    if (maxVerIdx >= 0) searchStart = maxVerIdx;

    const sub = raw.slice(searchStart);
    const bossRe = /\x07(88001\d\d)\x00(?:[^\x00]*\x00){10,18}\x0fBattle_TOWER_01\x00\nBosspass01\x00.([^\x00]+)/g;
    while ((m = bossRe.exec(sub)) !== null) {
      const stageId = m[1];
      const floor = parseInt(stageId.slice(5), 10) + 1;
      if (floor < 1 || floor > 50 || bossFloors.has(floor)) continue;
      const conds = m[2].split(';').filter(Boolean).map(formatChallengeCondition);
      bossFloors.set(floor, { floor, stageId, conditions: conds });
    }
  } catch (_) {}

  return { charsMeta, bossFloors };
}

class TowerHelper {
  constructor({ dataDir }) {
    this.dataDir = dataDir;
    this.charsMeta = new Map();
    this.bossFloors = new Map();
    this.ownedChars = new Map(); // charId -> { id, level, power }
    this.floorStars = new Map(); // stageId -> { starCount, bits: [1,1,1,1,0] }
    this.reloadTable();
  }

  reloadTable() {
    const { charsMeta, bossFloors } = loadTableMetadata(this.dataDir);
    if (charsMeta.size > 0) this.charsMeta = charsMeta;
    if (bossFloors.size > 0) this.bossFloors = bossFloors;
  }

  onProtoPacket(msgId, base64Body) {
    if (!base64Body) return;
    let buf;
    try {
      buf = Buffer.from(base64Body, 'base64');
    } catch (_) {
      return;
    }
    if (msgId === 101 || msgId === 3035 || msgId === 3055) {
      const found = extractOwnedChars(buf);
      for (const [id, info] of found.entries()) {
        const prev = this.ownedChars.get(id);
        this.ownedChars.set(id, {
          id,
          level: info.level || (prev ? prev.level : 1),
          power: info.power || (prev ? prev.power : 0)
        });
      }
    }
  }

  onTowerProgressBody(bodyText) {
    if (!bodyText || typeof bodyText !== 'string') return;
    // Parse Boss floor star bits from MsgId=3090:
    // e.g. \n\x078800109\x10\x04\x18\x01...\x05\x01\x01\x01\x01\x00
    const re = /\n\x07(88001\d\d)(?:\x10([\x00-\x05]))?\x18\x01(?:.{0,4}\x05([\x00\x01]{5}))?/g;
    let m;
    while ((m = re.exec(bodyText)) !== null) {
      const stageId = m[1];
      const starCount = m[2] !== undefined ? m[2].charCodeAt(0) : 0;
      const bits = m[3] ? Array.from(m[3]).map((ch) => ch.charCodeAt(0)) : null;
      this.floorStars.set(stageId, { starCount, bits });
    }
  }

  getOverlayPayload(lang = 'zh') {
    if (this.charsMeta.size === 0 || this.bossFloors.size === 0) {
      this.reloadTable();
    }

    const ownedList = [];
    for (const [id, own] of this.ownedChars.entries()) {
      const meta = this.charsMeta.get(id);
      if (!meta) continue;
      ownedList.push({
        id,
        name: lang === 'ja' ? (meta.displayNameJa || meta.displayName) : meta.displayName,
        rarity: meta.rarity,
        jobId: meta.jobId,
        jobName: getJobLabel(meta.jobId, lang),
        jobColor: meta.jobColor,
        level: own.level,
        power: own.power
      });
    }
    ownedList.sort((a, b) => b.power - a.power);

    const floors = [];
    const sortedFloors = Array.from(this.bossFloors.values()).sort((a, b) => a.floor - b.floor);

    for (const f of sortedFloors) {
      const prog = this.floorStars.get(f.stageId);
      const bits = prog && prog.bits ? prog.bits : null;
      const starsEarned = prog ? prog.starCount : 0;
      const totalStars = f.conditions.length;

      // Skip already full-star floors!
      if (prog && starsEarned >= totalStars && totalStars > 0) continue;

      const conditions = f.conditions.map((c, idx) => {
        const loc = formatChallengeCondition(c.raw, lang);
        return {
          text: loc.text,
          jobIds: loc.jobIds,
          done: bits ? Boolean(bits[idx]) : false
        };
      });

      const missingConditions = conditions.filter((c) => !c.done);
      // Collect job restrictions (from missing conditions first, fallback to any condition on this floor)
      const jobCond = missingConditions.find((c) => c.jobIds.length > 0) || conditions.find((c) => c.jobIds.length > 0);
      const requiredJobIds = jobCond ? jobCond.jobIds : [];

      const recommendedChars = requiredJobIds.length > 0
        ? ownedList.filter((c) => requiredJobIds.includes(c.jobId))
        : ownedList.slice(0, 12);

      floors.push({
        floor: f.floor,
        stageId: f.stageId,
        starsEarned,
        totalStars,
        hasJobLimit: requiredJobIds.length > 0,
        requiredJobNames: requiredJobIds.map((id) => getJobLabel(id, lang)),
        missingConditions,
        allConditions: conditions,
        recommendedChars
      });
    }

    return {
      lang,
      ownedCount: ownedList.length,
      floors
    };
  }
}

function buildTowerOverlayScript(payload, lang = 'zh') {
  const txt = lang === 'ja' ? {
    title: '🎯 塔フルスター編成検索',
    limitPrefix: ' · 限定:',
    donePrefix: '達成済：',
    recNoLimit: '高戦力おすすめキャラ（この階は職業制限なし）',
    noMatch: '条件に一致するキャラがいません',
    loginHint: 'ゲームにログインすると所持キャラを読み込みます',
    lang
  } : (lang === 'en' ? {
    title: '🎯 Tower Full-Star Helper',
    limitPrefix: ' · Only: ',
    donePrefix: 'Cleared: ',
    recNoLimit: 'Top Power Characters (No Job Restriction)',
    noMatch: 'No owned characters match this job restriction',
    loginHint: 'Log in to the game first to load owned characters',
    lang
  } : {
    title: '🎯 爬塔满星编队查询',
    limitPrefix: ' · 限:',
    donePrefix: '已达成：',
    recNoLimit: '高战力推荐角色（本层无职业限制）',
    noMatch: '当前账号暂无符合该职业的角色',
    loginHint: '请先登录进入游戏加载角色数据',
    lang
  });
  const dataJson = JSON.stringify({ ...(payload || { ownedCount: 0, floors: [] }), txt });
  return `
(function () {
  try {
    var existing = document.getElementById('__crystal-tower-helper');
    if (existing) { existing.remove(); return; }
    var data = ${dataJson};
    var txt = data.txt || {};
    var isJa = txt.lang === 'ja';
    var isEn = txt.lang === 'en';
    var root = document.createElement('div');
    root.id = '__crystal-tower-helper';
    root.style.cssText =
      'position:fixed;left:12px;top:12px;z-index:2147483647;width:340px;max-height:78vh;' +
      'display:flex;flex-direction:column;background:rgba(13,17,26,0.94);color:#f1f5f9;' +
      'border:1px solid rgba(96,165,250,0.55);border-radius:10px;box-shadow:0 8px 28px rgba(0,0,0,0.65);' +
      'font-family:"Microsoft YaHei",system-ui,sans-serif;font-size:12px;overflow:hidden;';

    var head = document.createElement('div');
    head.style.cssText =
      'display:flex;align-items:center;justify-content:space-between;padding:8px 10px;' +
      'background:rgba(30,41,59,0.85);border-bottom:1px solid rgba(51,65,85,0.8);cursor:move;';
    head.innerHTML = '<strong style="font-size:13px;color:#93c5fd;">' + txt.title + '</strong>' +
      '<button id="__cth-close" style="background:none;border:none;color:#94a3b8;font-size:15px;cursor:pointer;padding:0 4px;">✕</button>';
    root.appendChild(head);

    var ctrl = document.createElement('div');
    ctrl.style.cssText = 'padding:8px 10px;border-bottom:1px solid rgba(30,41,59,0.9);';
    var sel = document.createElement('select');
    sel.style.cssText =
      'width:100%;padding:5px 8px;border-radius:6px;background:#0f172a;color:#f8fafc;' +
      'border:1px solid #334155;font-size:12px;outline:none;';
    data.floors.forEach(function (f, i) {
      var opt = document.createElement('option');
      opt.value = String(i);
      var tag = f.hasJobLimit ? (txt.limitPrefix + f.requiredJobNames.join('/')) : '';
      opt.textContent = isJa
        ? ('第 ' + f.floor + ' 階 (' + f.starsEarned + '/' + f.totalStars + '★' + tag + ')')
        : (isEn ? ('Floor ' + f.floor + ' (' + f.starsEarned + '/' + f.totalStars + '★' + tag + ')') : ('第 ' + f.floor + ' 层 (' + f.starsEarned + '/' + f.totalStars + '★' + tag + ')'));
      sel.appendChild(opt);
    });
    ctrl.appendChild(sel);
    root.appendChild(ctrl);

    var body = document.createElement('div');
    body.style.cssText = 'padding:8px 10px;overflow-y:auto;flex:1;display:flex;flex-direction:column;gap:8px;';
    root.appendChild(body);

    function renderFloor(idx) {
      var f = data.floors[idx];
      if (!f) return;
      var missTitle = isJa
        ? ('未達成ミッション（残り ' + f.missingConditions.length + ' 件）')
        : (isEn ? ('Missing Star Conditions (' + f.missingConditions.length + ' left)') : ('未达成满星条件（共缺 ' + f.missingConditions.length + ' 项）'));
      var html = '<div><div style="font-size:11px;color:#94a3b8;margin-bottom:4px;">' + missTitle + '</div>';
      f.missingConditions.forEach(function (c) {
        var hi = c.jobIds && c.jobIds.length ? 'color:#fde047;font-weight:600;' : 'color:#fca5a5;';
        html += '<div style="padding:3px 6px;margin-bottom:3px;border-radius:4px;background:rgba(239,68,68,0.12);border:1px solid rgba(239,68,68,0.3);font-size:11px;' + hi + '">☆ ' + c.text + '</div>';
      });
      var doneList = f.allConditions.filter(function (c) { return c.done; });
      if (doneList.length) {
        html += '<div style="font-size:10px;color:#64748b;margin-top:4px;">' + txt.donePrefix + doneList.map(function (c) { return '★' + c.text; }).join(' / ') + '</div>';
      }
      html += '</div>';

      var recHdr = f.hasJobLimit
        ? (isJa ? ('職業条件に一致する所持キャラ（' + f.recommendedChars.length + ' 名・戦力順）') : (isEn ? ('Matching Owned Characters (' + f.recommendedChars.length + ', by Power)') : ('符合职业限制的自有角色（' + f.recommendedChars.length + ' 名，按战力降序）')))
        : txt.recNoLimit;
      html += '<div><div style="font-size:11px;color:#94a3b8;margin-bottom:4px;">' + recHdr + '</div>';
      if (!f.recommendedChars.length) {
        html += '<div style="color:#94a3b8;font-size:11px;">' + (data.ownedCount ? txt.noMatch : txt.loginHint) + '</div>';
      } else {
        f.recommendedChars.forEach(function (ch) {
          var stars = '★'.repeat(ch.rarity || 1);
          html += '<div style="display:flex;justify-content:space-between;align-items:center;padding:5px 7px;margin-bottom:4px;border-radius:6px;background:rgba(30,41,59,0.75);border:1px solid rgba(51,65,85,0.65);">' +
            '<div style="min-width:0;flex:1;margin-right:6px;">' +
              '<div style="color:#f8fafc;font-weight:500;white-space:nowrap;overflow:hidden;text-overflow:ellipsis;">' + ch.name + '</div>' +
              '<div style="font-size:10px;color:#94a3b8;margin-top:2px;">' +
                '<span style="color:#facc15;margin-right:5px;">' + stars + '</span>' +
                '<span style="color:' + ch.jobColor + ';font-weight:600;margin-right:5px;">[' + ch.jobName + ']</span>' +
                '<span>Lv.' + ch.level + '</span>' +
              '</div>' +
            '</div>' +
            '<div style="color:#4ade80;font-weight:700;font-size:12px;white-space:nowrap;">' + ch.power + '</div>' +
          '</div>';
        });
      }
      html += '</div>';
      body.innerHTML = html;
    }

    sel.addEventListener('change', function () { renderFloor(Number(sel.value) || 0); });
    renderFloor(0);

    // Drag support
    var dragging = false, sx = 0, sy = 0, ox = 12, oy = 12;
    head.addEventListener('mousedown', function (e) {
      if (e.target && e.target.id === '__cth-close') return;
      dragging = true; sx = e.clientX; sy = e.clientY;
      var r = root.getBoundingClientRect(); ox = r.left; oy = r.top;
    });
    window.addEventListener('mousemove', function (e) {
      if (!dragging) return;
      root.style.left = Math.max(4, ox + (e.clientX - sx)) + 'px';
      root.style.top = Math.max(4, oy + (e.clientY - sy)) + 'px';
    });
    window.addEventListener('mouseup', function () { dragging = false; });

    (document.body || document.documentElement).appendChild(root);
    document.getElementById('__cth-close').addEventListener('click', function () { root.remove(); });
  } catch (e) {}
})();
`;
}

module.exports = { TowerHelper, buildTowerOverlayScript, loadTableMetadata };
