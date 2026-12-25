'use strict';

const fs = require('fs');
const path = require('path');

const R18_RES_BASE = 'https://d1yl2keu90rg3.cloudfront.net/r18/resources/';
const PATCH_SCHEME = 'kurisute-res';
const PATCH_REV = 'v7';
const HAS_JP_OR_CJK = /[\u3040-\u30FF\u4E00-\u9FFF]/;
const HAS_REAL_KANA = /[\u3040-\u309F\u30A1-\u30FA\u30FC-\u30FF]/;

// Unconditional overrides for official dev-draft numbered rows in CN column
const ZH_CN_OVERRIDES = {
  Eq_ArmorType_1: '重装',
  Eq_ArmorType_2: '轻装',
  Eq_ArmorType_3: '法衣',
  Eq_ArmorType_4: '盾',
  Eq_ArmorType_5: '帽子',
  Eq_WeaponType_1: '骑士',
  Eq_WeaponType_2: '浪人',
  Eq_WeaponType_3: '创造',
  Eq_WeaponType_4: '佣兵',
  Eq_WeaponType_5: '猎人',
  Eq_WeaponType_6: '魔导士',
  Eq_WeaponType_7: '武者',
  Eq_WeaponType_8: '诡计',
  Eq_WeaponType_9: '术法',
  // Factually broken or placeholder official CN skill/ability rows
  Skill_10062111_Desc: '【远距离】对选定的敌人造成终末属性魔法伤害（威力：中），并低概率附加“眩晕”状态（中度，仅限本回合）。',
  Skill_10062112_Desc: '【中距离】对选定的敌人造成刺突属性物理伤害（威力：大）。',
  Skill_10062113_Desc: '【中距离】对选定的敌人造成刺突属性物理伤害和冰霜属性魔法伤害（合计威力：超特大）。',
  Skill_10253121_Desc: '【远距离】对敌方全体造成狂热属性魔法伤害（威力：小），并回复我方全体HP。',
  Skill_10093121_Desc: '【远距离】对选定的敌人造成刺突属性物理伤害和冰霜属性魔法伤害（合计威力：超特大）。',
  Ability_10241131_Desc: '攻击时，低概率使自身的物理攻击力提升（小）。※效果持续2回合。'
};

function resolveAssetPath(filename) {
  const candidates = [
    path.join(__dirname, '..', 'assets', filename),
    path.resolve(__dirname, '..', '..', 'src', 'assets', filename)
  ];
  if (process.resourcesPath) {
    candidates.push(path.join(process.resourcesPath, 'app.asar', 'src', 'assets', filename));
  }
  for (const p of candidates) {
    try {
      if (fs.existsSync(p)) return p;
    } catch (_) {}
  }
  return candidates[0];
}

function enrichSkillDescCn(id, cn, jp) {
  if (!/^Skill_.*_Desc$/i.test(id) || !cn || !jp) return cn;
  let out = cn;

  // 1. Prepend missing distance tag 【近距离】/【中距离】/【远距离】 from JP column
  if (!/[【\[](近|中|远|遠)距离[】\]]/.test(out)) {
    const dm = jp.match(/^【(近距離|中距離|遠距離)】/);
    if (dm) {
      const distMap = { '近距離': '近距离', '中距離': '中距离', '遠距離': '远距离' };
      out = `【${distMap[dm[1]]}】${out}`;
    }
  }

  // 2. Sync missing power tier （威力：...） or （合计威力：...） from JP column
  if (!out.includes('威力') && !/[（(](微小|小|中|大|特大|超特大|极大|極大)[）)]/.test(out)) {
    const pm = jp.match(/（(合計)?威力[：:](微小|小|中|大|特大|超特大|極大)）/);
    if (pm) {
      const prefix = pm[1] ? '合计威力：' : '威力：';
      const tier = pm[2] === '極大' ? '极大' : pm[2];
      const tag = `（${prefix}${tier}）`;
      const atkMatch = /(攻击|伤害)/.exec(out);
      if (atkMatch) {
        const idx = atkMatch.index + atkMatch[0].length;
        out = out.slice(0, idx) + tag + out.slice(idx);
      } else {
        const dotIdx = out.indexOf('。');
        if (dotIdx >= 0) {
          out = out.slice(0, dotIdx) + tag + out.slice(dotIdx);
        } else {
          out = out + tag;
        }
      }
    }
  }

  return out;
}

const TARGET_BUNDLES = {
  scene: 'defaultpackage_assets_localresources_scene.bundle',
  table: 'defaultpackage_assets_localresources_table.bundle',
  font: 'defaultpackage_assets_localresources_font.bundle'
};

const FALLBACK_TARGET_FONTS = new Set([
  'FOT-Skip Std B',
  'IBMPlexSansJP-Bold',
  'MaruJP',
  'DARUMADROPONE-REGULAR',
  'IBMPlexSans-Bold'
]);

const BROWSER_UA = 'Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/134.0.0.0 Safari/537.36';

let cachedOpenccTw = null;
function getOpenccTw() {
  if (!cachedOpenccTw) {
    const OpenCC = require('opencc-js');
    cachedOpenccTw = OpenCC.Converter({ from: 'cn', to: 'tw' });
  }
  return cachedOpenccTw;
}

let cachedEnUiDict = null;
function getEnUiDict() {
  if (!cachedEnUiDict) {
    try {
      const dictPath = resolveAssetPath('en-ui-dict.json');
      if (fs.existsSync(dictPath)) {
        cachedEnUiDict = JSON.parse(fs.readFileSync(dictPath, 'utf8'));
      } else {
        cachedEnUiDict = {};
      }
    } catch (e) {
      console.warn('[Localization] Failed to load en-ui-dict.json:', e.message);
      cachedEnUiDict = {};
    }
  }
  return cachedEnUiDict;
}

let cachedZhMissingDict = null;
function getZhMissingDict() {
  if (!cachedZhMissingDict) {
    try {
      const dictPath = resolveAssetPath('zh-missing-dict.json');
      if (fs.existsSync(dictPath)) {
        cachedZhMissingDict = JSON.parse(fs.readFileSync(dictPath, 'utf8'));
      } else {
        cachedZhMissingDict = {};
      }
    } catch (e) {
      console.warn('[Localization] Failed to load zh-missing-dict.json:', e.message);
      cachedZhMissingDict = {};
    }
  }
  return cachedZhMissingDict;
}

let cachedNameGlossary = null;
function getNameGlossary() {
  if (!cachedNameGlossary) {
    const byId = new Map();
    const byTerm = [];
    let aliases = {};
    let entries = [];
    try {
      const glossaryPath = resolveAssetPath('name-glossary.json');
      if (fs.existsSync(glossaryPath)) {
        const raw = JSON.parse(fs.readFileSync(glossaryPath, 'utf8'));
        entries = Array.isArray(raw && raw.entries) ? raw.entries : [];
        aliases = (raw && raw.aliases && typeof raw.aliases === 'object') ? raw.aliases : {};
        for (const item of entries) {
          if (!item || !item.en) continue;
          if (item.id) byId.set(String(item.id), { cn: item.cn || '', jp: item.jp || '', en: item.en });
          byTerm.push({ id: item.id || '', jp: item.jp || '', cn: item.cn || '', en: item.en });
        }
      }
    } catch (e) {
      console.warn('[Localization] Failed to load name-glossary.json:', e.message);
    }
    cachedNameGlossary = { entries, byId, byTerm, aliases };
  }
  return cachedNameGlossary;
}

function isStoryRow(id, cn, jp) {
  if (/^(Main|Guide\d*|Cstory|EvStory|CharStory|RoleStory|Story\d*|Plot|SubStory|EventStory|Date|Bond|CG|HStory)_/i.test(id)) return true;
  if (/^(Main|Guide\d*|Cstory|EvStory|Story)\d/i.test(id)) return true;
  if (/^\d{7,}$/.test(id)) return true;
  if (!/^(UI|Skill|Ability|Quest|Item|Store|MSkill|Base|Eq|Buff|Pack|Help|Err|Event|Friend|Tips|Stage|Shop|Gacha|Task|Mission|Battle|Role|Hero|Char|Team|Mail|Sign|Check|Login|Setting|Common|Confirm|Cancel|Return|Quit|Start|Title|Rank|Arena|Tower|Boss|Map|Chapter)/i.test(id)) {
    const sample = cn || jp || '';
    if (sample.length > 55 || /[「」『』“”]/.test(sample)) return true;
  }
  return false;
}

function maskPlaceholders(text) {
  const tokens = [];
  const masked = text.replace(/(<[^>]+>|\{\d+(?::[^}]+)?\}|\\n|\r?\n)/g, (m) => {
    const idx = tokens.length;
    tokens.push(m);
    return `[[T${idx}]]`;
  });
  return { masked, tokens };
}

function unmaskPlaceholders(text, tokens) {
  let out = text;
  for (let i = 0; i < tokens.length; i++) {
    const re = new RegExp(`\\[\\s*\\[\\s*T\\s*${i}\\s*\\]\\s*\\]`, 'gi');
    out = out.replace(re, tokens[i]);
  }
  return out;
}

async function googleTranslateSimple(text, sl, tl) {
  const urls = [
    `https://clients5.google.com/translate_a/t?client=dict-chrome-ex&sl=${sl}&tl=${tl}&q=${encodeURIComponent(text)}`,
    `https://translate.googleapis.com/translate_a/t?client=dict-chrome-ex&sl=${sl}&tl=${tl}&q=${encodeURIComponent(text)}`
  ];
  for (const url of urls) {
    try {
      const resp = await fetch(url, {
        headers: { 'User-Agent': BROWSER_UA },
        signal: AbortSignal.timeout(4000)
      });
      if (!resp.ok) continue;
      const data = JSON.parse(await resp.text());
      if (Array.isArray(data)) {
        if (typeof data[0] === 'string') return data[0];
        if (Array.isArray(data[0]) && typeof data[0][0] === 'string') return data[0][0];
      }
    } catch (_) {}
  }
  throw new Error('Google translate unavailable');
}

async function incrementalTranslatePairs(pairs, sl, tl, attemptedSet = null) {
  const results = {};
  if (!pairs || pairs.length === 0) return results;

  // Deduplicate by source text and cap at 40 unique texts per boot so startup stays fast
  const bySrc = new Map();
  for (const { id, src } of pairs) {
    if (!src || !HAS_JP_OR_CJK.test(src) || /^ERR\d+$/.test(src)) continue;
    if (attemptedSet && attemptedSet.has(`${tl}:${id}`)) continue;
    if (!bySrc.has(src)) {
      if (bySrc.size >= 40) continue;
      bySrc.set(src, []);
    }
    bySrc.get(src).push(id);
  }
  if (bySrc.size === 0) return results;

  const entries = [...bySrc.entries()].map(([src, ids]) => {
    if (attemptedSet) {
      for (const id of ids) attemptedSet.add(`${tl}:${id}`);
    }
    const m = maskPlaceholders(src);
    return { src, ids, masked: m.masked, tokens: m.tokens };
  });

  const batches = [];
  let cur = [];
  let curLen = 0;
  for (const e of entries) {
    if (cur.length > 0 && (cur.length >= 12 || curLen + e.masked.length + 1 > 700)) {
      batches.push(cur);
      cur = [];
      curLen = 0;
    }
    cur.push(e);
    curLen += e.masked.length + 1;
  }
  if (cur.length > 0) batches.push(cur);

  // Run batches in parallel with concurrency 4
  let cursor = 0;
  async function worker() {
    while (true) {
      const idx = cursor++;
      if (idx >= batches.length) break;
      const b = batches[idx];
      try {
        const joined = b.map(e => e.masked).join('\n');
        const out = await googleTranslateSimple(joined, sl, tl);
        const split = out.split('\n');
        if (split.length !== b.length) continue;
        for (let i = 0; i < b.length; i++) {
          const tr = unmaskPlaceholders(String(split[i] || '').trim(), b[i].tokens);
          if (!tr) continue;
          if (tl === 'en' && HAS_JP_OR_CJK.test(tr)) continue;
          for (const id of b[i].ids) results[id] = tr;
        }
      } catch (_) {}
    }
  }
  await Promise.all(Array.from({ length: Math.min(4, batches.length) }, () => worker()));
  return results;
}

// ============ Text Normalization & Live Language Index (Route 1) ============
function stripMarkup(s) {
  return String(s || '')
    .replace(/<[^>]+>/g, '')
    .replace(/\{\d+(?::[^}]+)?\}/g, '')
    .replace(/\\n|\r?\n/g, '')
    .trim();
}

function normalizeLookupText(s) {
  return stripMarkup(s)
    .replace(/[\s\u3000・･\-—_.,!！?？:：;；/／\\()（）【】「」『』\[\]…‥。、"'“”‘’~〜～]+/g, '')
    .toLowerCase();
}

function makeBigrams(norm) {
  const set = new Set();
  for (let i = 0; i + 1 < norm.length; i++) {
    set.add(norm.slice(i, i + 2));
  }
  return set;
}

function readLanguageRowsFromTableBundle(rawTableBuf) {
  const bundle = readUnityFS(rawTableBuf);
  const node = bundle.nodes[0];
  const sf = parseSerializedFile(node.bytes);
  const buf = node.bytes;
  for (const obj of sf.objects) {
    if (obj.classID !== 49) continue;
    const nLen = buf.readUInt32LE(obj.offset);
    if (nLen <= 0 || nLen > 128) continue;
    const name = buf.toString('utf8', obj.offset + 4, obj.offset + 4 + nLen);
    if (name !== 'Language') continue;
    const nameBlockLen = (4 + nLen + 3) & ~3;
    const dataLen = buf.readUInt32LE(obj.offset + nameBlockLen);
    const dataBytes = buf.subarray(obj.offset + nameBlockLen + 4, obj.offset + nameBlockLen + 4 + dataLen);
    return parseGameTable(dataBytes);
  }
  return null;
}

function buildLanguageIndexFromTableBundle(rawTableBuf) {
  const table = readLanguageRowsFromTableBundle(rawTableBuf);
  if (!table) return { entries: [], bigramMap: new Map() };
  const fieldNames = table.rows[2] || [];
  const idCol = fieldNames.indexOf('ID');
  const cnCol = fieldNames.indexOf('CN');
  const jpCol = fieldNames.indexOf('JP');
  if (idCol < 0 || jpCol < 0) return { entries: [], bigramMap: new Map() };

  const entries = [];
  const bigramMap = new Map();
  for (let r = 4; r < table.rows.length; r++) {
    const row = table.rows[r];
    const id = row[idCol] || '';
    const jp = row[jpCol] || '';
    const cn = cnCol >= 0 ? (row[cnCol] || '') : '';
    const jpClean = stripMarkup(jp);
    const cnClean = stripMarkup(cn);
    const jpNorm = normalizeLookupText(jpClean);
    if (!jpNorm || jpNorm.length < 3 || /^err\d+$/.test(jpNorm)) continue;
    const jpBigrams = makeBigrams(jpNorm);
    const idx = entries.length;
    entries.push({ id, cn, jp, jpClean, cnClean, jpNorm, jpBigrams });
    for (const bg of jpBigrams) {
      let arr = bigramMap.get(bg);
      if (!arr) {
        arr = [];
        bigramMap.set(bg, arr);
      }
      arr.push(idx);
    }
  }
  return { entries, bigramMap };
}

// ============ Minimal UnityFS Reader & Uncompressed Writer ============
function readCString(buf, off) {
  let end = off;
  while (end < buf.length && buf[end] !== 0) end++;
  return { str: buf.toString('utf8', off, end), next: end + 1 };
}

function lz4DecodeBlock(src, outSize) {
  const dst = Buffer.allocUnsafe(outSize);
  let sp = 0;
  let dp = 0;
  while (sp < src.length) {
    const token = src[sp++];
    let litLen = token >>> 4;
    if (litLen === 15) {
      let b;
      do { b = src[sp++]; litLen += b; } while (b === 255);
    }
    if (litLen > 0) {
      src.copy(dst, dp, sp, sp + litLen);
      sp += litLen;
      dp += litLen;
    }
    if (sp >= src.length) break;
    const offset = src[sp] | (src[sp + 1] << 8);
    sp += 2;
    let matchLen = (token & 0x0f) + 4;
    if ((token & 0x0f) === 15) {
      let b;
      do { b = src[sp++]; matchLen += b; } while (b === 255);
    }
    let mp = dp - offset;
    for (let i = 0; i < matchLen; i++) {
      dst[dp++] = dst[mp++];
    }
  }
  return dst;
}

function readUnityFS(rawBuf) {
  const magicOff = rawBuf.indexOf(Buffer.from('UnityFS\0', 'latin1'));
  if (magicOff < 0) throw new Error('UnityFS header not found');
  const prefix = Buffer.from(rawBuf.subarray(0, magicOff));
  const buf = rawBuf.subarray(magicOff);

  let p = 0;
  const sig = readCString(buf, p); p = sig.next;
  const version = buf.readUInt32BE(p); p += 4;
  const unityVer = readCString(buf, p); p = unityVer.next;
  const genVer = readCString(buf, p); p = genVer.next;
  p += 8; // totalSize
  const cInfoSize = buf.readUInt32BE(p); p += 4;
  const uInfoSize = buf.readUInt32BE(p); p += 4;
  const flags = buf.readUInt32BE(p); p += 4;

  if (version >= 7) p = (p + 15) & ~15;
  const compType = flags & 0x3f;
  const infoAtEnd = (flags & 0x80) !== 0;
  const infoRaw = infoAtEnd
    ? buf.subarray(buf.length - cInfoSize)
    : buf.subarray(p, p + cInfoSize);
  const info = (compType === 2 || compType === 3)
    ? lz4DecodeBlock(infoRaw, uInfoSize)
    : infoRaw;

  let q = 16; // skip 16-byte hash
  const blockCount = info.readInt32BE(q); q += 4;
  const blocks = [];
  let totalUncomp = 0;
  for (let i = 0; i < blockCount; i++) {
    const usize = info.readUInt32BE(q);
    const csize = info.readUInt32BE(q + 4);
    const bflags = info.readUInt16BE(q + 8);
    q += 10;
    blocks.push({ usize, csize, bflags });
    totalUncomp += usize;
  }

  let dataPos = infoAtEnd ? p : (p + cInfoSize);
  if (flags & 0x200) dataPos = (dataPos + 15) & ~15;

  const data = Buffer.allocUnsafe(totalUncomp);
  let dp = 0;
  for (const b of blocks) {
    const bc = b.bflags & 0x3f;
    if (bc === 0) {
      buf.copy(data, dp, dataPos, dataPos + b.csize);
      dp += b.csize;
    } else if (bc === 2 || bc === 3) {
      const dec = lz4DecodeBlock(buf.subarray(dataPos, dataPos + b.csize), b.usize);
      dec.copy(data, dp);
      dp += b.usize;
    } else {
      throw new Error(`Unsupported UnityFS block compression: ${bc}`);
    }
    dataPos += b.csize;
  }

  const nodeCount = info.readInt32BE(q); q += 4;
  const nodes = [];
  for (let i = 0; i < nodeCount; i++) {
    const offset = Number(info.readBigInt64BE(q)); q += 8;
    const size = Number(info.readBigInt64BE(q)); q += 8;
    const nflags = info.readUInt32BE(q); q += 4;
    const name = readCString(info, q); q = name.next;
    nodes.push({
      name: name.str,
      flags: nflags,
      bytes: Buffer.from(data.subarray(offset, offset + size))
    });
  }

  return {
    prefix,
    version,
    unityVer: unityVer.str,
    genVer: genVer.str,
    flags,
    nodes
  };
}

function writeUnityFS(bundle) {
  const dataParts = [];
  const nodeMeta = [];
  let offset = 0;
  for (const n of bundle.nodes) {
    dataParts.push(n.bytes);
    nodeMeta.push({ name: n.name, flags: n.flags, offset, size: n.bytes.length });
    offset += n.bytes.length;
  }
  const allData = Buffer.concat(dataParts, offset);

  // Split into 128KB uncompressed blocks (standard UnityFS chunking)
  const CHUNK = 131072;
  const blockCount = Math.max(1, Math.ceil(allData.length / CHUNK));
  const blocksBuf = Buffer.alloc(4 + blockCount * 10);
  blocksBuf.writeInt32BE(blockCount, 0);
  let bp = 4;
  let rem = allData.length;
  for (let i = 0; i < blockCount; i++) {
    const sz = Math.min(CHUNK, rem);
    rem -= sz;
    blocksBuf.writeUInt32BE(sz, bp);
    blocksBuf.writeUInt32BE(sz, bp + 4);
    blocksBuf.writeUInt16BE(0x0040, bp + 8); // uncompressed streamed block
    bp += 10;
  }

  const nodeParts = [];
  const nodeCntBuf = Buffer.alloc(4);
  nodeCntBuf.writeInt32BE(nodeMeta.length, 0);
  nodeParts.push(nodeCntBuf);
  for (const nm of nodeMeta) {
    const nameBuf = Buffer.from(nm.name + '\0', 'utf8');
    const rec = Buffer.alloc(20 + nameBuf.length);
    rec.writeBigInt64BE(BigInt(nm.offset), 0);
    rec.writeBigInt64BE(BigInt(nm.size), 8);
    rec.writeUInt32BE(nm.flags, 16);
    nameBuf.copy(rec, 20);
    nodeParts.push(rec);
  }
  const infoBuf = Buffer.concat([Buffer.alloc(16), blocksBuf, ...nodeParts]);

  // Build UnityFS header (uncompressed blocksInfo at start, 16-byte aligned)
  const sigBuf = Buffer.from('UnityFS\0', 'latin1');
  const uvBuf = Buffer.from(bundle.unityVer + '\0', 'utf8');
  const gvBuf = Buffer.from(bundle.genVer + '\0', 'utf8');
  const headerRawLen = sigBuf.length + 4 + uvBuf.length + gvBuf.length + 8 + 4 + 4 + 4;
  const headerPaddedLen = bundle.version >= 7 ? ((headerRawLen + 15) & ~15) : headerRawLen;
  const afterInfo = headerPaddedLen + infoBuf.length;
  const dataStart = (afterInfo + 15) & ~15;
  const dataPadLen = dataStart - afterInfo;
  const totalSize = dataStart + allData.length;

  const header = Buffer.alloc(headerPaddedLen);
  let hp = 0;
  sigBuf.copy(header, hp); hp += sigBuf.length;
  header.writeUInt32BE(bundle.version, hp); hp += 4;
  uvBuf.copy(header, hp); hp += uvBuf.length;
  gvBuf.copy(header, hp); hp += gvBuf.length;
  header.writeBigInt64BE(BigInt(totalSize), hp); hp += 8;
  header.writeUInt32BE(infoBuf.length, hp); hp += 4;
  header.writeUInt32BE(infoBuf.length, hp); hp += 4;
  // flags: 0x40 (kBlocksAndDirectoryInfoCombined) | 0x200 (kBlockInfoNeedPaddingAtStart), compression=0 (none)
  header.writeUInt32BE(0x240, hp);

  return Buffer.concat([
    bundle.prefix,
    header,
    infoBuf,
    Buffer.alloc(dataPadLen),
    allData
  ]);
}

// ============ Unity SerializedFile v22 Reader & Rebuilder ============
function parseSerializedFile(buf) {
  let p = 0;
  const metaSize = buf.readUInt32BE(p); p += 4;
  const fileSize = buf.readUInt32BE(p); p += 4;
  const version = buf.readUInt32BE(p); p += 4;
  const dataOffset = buf.readUInt32BE(p); p += 4;
  const endian = buf[p]; p += 4;
  let actualFileSize = fileSize;
  let actualDataOffset = dataOffset;
  if (version >= 22) {
    p += 4; // actualMetaSize
    actualFileSize = Number(buf.readBigInt64BE(p)); p += 8;
    actualDataOffset = Number(buf.readBigInt64BE(p)); p += 8;
    p += 8; // unknown
  }
  const le = endian === 0;
  const u32 = (o) => le ? buf.readUInt32LE(o) : buf.readUInt32BE(o);
  const i32 = (o) => le ? buf.readInt32LE(o) : buf.readInt32BE(o);
  const i64 = (o) => le ? buf.readBigInt64LE(o) : buf.readBigInt64BE(o);

  const unityVer = readCString(buf, p); p = unityVer.next;
  p += 4; // targetPlatform
  const enableTypeTree = buf[p++] !== 0;
  const typeCount = i32(p); p += 4;
  const types = [];
  for (let i = 0; i < typeCount; i++) {
    const classID = i32(p); p += 4;
    p += 3; // isStripped + scriptTypeIndex
    if (classID === 114) p += 16;
    p += 16; // oldTypeHash
    if (enableTypeTree) {
      const nodeCnt = i32(p); p += 4;
      const strBufSize = i32(p); p += 4;
      p += nodeCnt * (version >= 19 ? 32 : 24) + strBufSize;
      if (version >= 21) {
        const depCnt = i32(p); p += 4;
        p += depCnt * 4;
      }
    }
    types.push({ classID });
  }

  const objCount = i32(p); p += 4;
  const objects = [];
  for (let i = 0; i < objCount; i++) {
    p = (p + 3) & ~3;
    const entryMetaOffset = p;
    const pathID = i64(p); p += 8;
    const byteStartOffset = p;
    const byteStart = version >= 22 ? Number(i64(p)) : u32(p);
    p += (version >= 22 ? 8 : 4);
    const byteSizeOffset = p;
    const byteSize = u32(p); p += 4;
    const typeID = i32(p); p += 4;
    objects.push({
      pathID,
      entryMetaOffset,
      byteStartOffset,
      byteSizeOffset,
      byteStart,
      offset: actualDataOffset + byteStart,
      size: byteSize,
      classID: types[typeID] ? types[typeID].classID : -1
    });
  }

  return {
    version,
    le,
    actualFileSize,
    actualDataOffset,
    objects
  };
}

function rebuildSerializedFile(origBuf, sf, replacements) {
  const headerAndMeta = Buffer.from(origBuf.subarray(0, sf.actualDataOffset));
  const payloadParts = [];
  let relPos = 0;

  for (const obj of sf.objects) {
    // Unity requires 8-byte alignment between serialized object payloads
    const pad = (8 - (relPos & 7)) & 7;
    if (pad > 0) {
      payloadParts.push(Buffer.alloc(pad));
      relPos += pad;
    }
    const newData = replacements.get(obj.pathID) || origBuf.subarray(obj.offset, obj.offset + obj.size);
    const newStart = relPos;
    const newSize = newData.length;

    if (sf.version >= 22) {
      if (sf.le) headerAndMeta.writeBigInt64LE(BigInt(newStart), obj.byteStartOffset);
      else headerAndMeta.writeBigInt64BE(BigInt(newStart), obj.byteStartOffset);
    } else {
      if (sf.le) headerAndMeta.writeUInt32LE(newStart, obj.byteStartOffset);
      else headerAndMeta.writeUInt32BE(newStart, obj.byteStartOffset);
    }

    if (sf.le) headerAndMeta.writeUInt32LE(newSize, obj.byteSizeOffset);
    else headerAndMeta.writeUInt32BE(newSize, obj.byteSizeOffset);

    payloadParts.push(newData);
    relPos += newSize;
  }

  const totalSize = sf.actualDataOffset + relPos;
  if (sf.version >= 22) {
    headerAndMeta.writeBigInt64BE(BigInt(totalSize), 24);
  } else {
    headerAndMeta.writeUInt32BE(totalSize, 4);
  }

  return Buffer.concat([headerAndMeta, ...payloadParts], totalSize);
}

// ============ Bundle-Specific Patchers ============

// 1. Scene bundle: switch GameConfig.languageType (0 = Simplified CN, 3 = Traditional CN)
function patchSceneBundle(rawBuf, langEnumValue) {
  const bundle = readUnityFS(rawBuf);
  let patched = 0;
  for (const node of bundle.nodes) {
    if (!/^(?:level\d+|BuildPlayer-[^./]+)$/.test(node.name)) continue;
    const b = node.bytes;
    for (let i = 8; i + 24 <= b.length; i += 4) {
      if (b.readUInt32LE(i) !== 10001) continue;
      const server = b.readUInt32LE(i - 8);
      const resource = b.readUInt32LE(i - 4);
      const lang = b.readUInt32LE(i + 4);
      const payment = b.readUInt32LE(i + 8);
      const variant = b.readUInt32LE(i + 12);
      const ssl = b.readUInt32LE(i + 16);
      if (server <= 3 && resource <= 2 && lang <= 3 && payment <= 1 && variant <= 1 && ssl <= 1) {
        b.writeUInt32LE(langEnumValue, i + 4);
        patched++;
      }
    }
  }
  if (!patched) throw new Error('GameConfig.languageType not found in scene.bundle');
  return writeUnityFS(bundle);
}

// 2. Font bundle: Unity WebGL ignores m_FallbackFonts, so directly replace the embedded TTF/OTF
//    m_FontData of the JP UI fonts with the game's own built-in full-coverage SC font (TIEJILITI,
//    which covers 3438/3438 = 100% of all CN chars + ASCII + Hiragana/Katakana + Traditional)!
function findEmbeddedSfntOffset(objBuf) {
  for (let i = 64; i + 256 < objBuf.length; i += 4) {
    const tag = objBuf.readUInt32BE(i);
    if (tag === 0x00010000 || tag === 0x4f54544f) {
      const nt = objBuf.readUInt16BE(i + 4);
      if (nt >= 6 && nt <= 48 && i + 12 + nt * 16 < objBuf.length) {
        for (let t = 0; t < nt; t++) {
          if (objBuf.toString('latin1', i + 12 + t * 16, i + 16 + t * 16) === 'cmap') {
            return i;
          }
        }
      }
    }
  }
  return -1;
}

function extractFontDataParts(objBuf) {
  const fOff = findEmbeddedSfntOffset(objBuf);
  if (fOff < 4) return null;
  const declaredLen = objBuf.readUInt32LE(fOff - 4);
  if (declaredLen <= 1024 || fOff + declaredLen > objBuf.length) return null;
  const alignedEnd = (fOff + declaredLen + 3) & ~3;
  if (alignedEnd > objBuf.length) return null;
  return {
    prefix: objBuf.subarray(0, fOff - 4),
    fontBytes: objBuf.subarray(fOff, fOff + declaredLen),
    tail: objBuf.subarray(alignedEnd)
  };
}

function patchFontBundle(rawBuf) {
  const bundle = readUnityFS(rawBuf);
  const node = bundle.nodes[0];
  const sf = parseSerializedFile(node.bytes);
  const buf = node.bytes;

  const fontsByName = new Map();
  const fontObjs = [];
  for (const obj of sf.objects) {
    if (obj.classID !== 128) continue;
    const nLen = buf.readUInt32LE(obj.offset);
    if (nLen <= 0 || nLen > 128) continue;
    const name = buf.toString('utf8', obj.offset + 4, obj.offset + 4 + nLen);
    fontsByName.set(name, obj);
    fontObjs.push({ name, obj });
  }

  // Prefer TIEJILITI (100% 3438/3438 CN + JP kana + ASCII); fallback to KingnamypeYuanmoSC-Regular
  const donorObj = fontsByName.get('TIEJILITI') || fontsByName.get('KingnamypeYuanmoSC-Regular');
  if (!donorObj) {
    throw new Error('Built-in SC donor font not found in font.bundle');
  }
  const donorParts = extractFontDataParts(buf.subarray(donorObj.offset, donorObj.offset + donorObj.size));
  if (!donorParts) {
    throw new Error('Failed to parse donor font m_FontData');
  }

  const donorFontBytes = donorParts.fontBytes;
  const donorPadLen = (4 - (donorFontBytes.length & 3)) & 3;
  const donorLenBuf = Buffer.alloc(4);
  donorLenBuf.writeUInt32LE(donorFontBytes.length, 0);
  const donorPadBuf = donorPadLen > 0 ? Buffer.alloc(donorPadLen) : Buffer.alloc(0);

  const replacements = new Map();
  for (const { name, obj } of fontObjs) {
    if (!FALLBACK_TARGET_FONTS.has(name) && name !== 'KingnamypeYuanmoSC-Regular') continue;
    const origObj = buf.subarray(obj.offset, obj.offset + obj.size);
    const parts = extractFontDataParts(origObj);
    if (!parts) continue;
    replacements.set(
      obj.pathID,
      Buffer.concat([parts.prefix, donorLenBuf, donorFontBytes, donorPadBuf, parts.tail])
    );
  }

  if (replacements.size === 0) {
    return rawBuf;
  }
  node.bytes = rebuildSerializedFile(buf, sf, replacements);
  return writeUnityFS(bundle);
}

// 3. Table bundle: patch Language TextAsset
//    - Fill empty CN cells from JP so newer DMM-only entries never show blank/error
//    - Optionally convert CN cells via OpenCC (style === 'tw')
function parseGameTable(bytes) {
  const count = bytes.readUInt32BE(0);
  const columns = bytes.readUInt32BE(4);
  const rows = [];
  let p = 8;
  while (p < bytes.length) {
    const row = new Array(columns);
    for (let c = 0; c < columns; c++) {
      const len = bytes.readInt16BE(p);
      row[c] = len > 0 ? bytes.toString('utf8', p + 2, p + 2 + len) : '';
      p += 2 + len;
    }
    rows.push(row);
  }
  return { count, columns, rows };
}

function serializeGameTable({ count, columns, rows }) {
  const parts = [];
  const head = Buffer.alloc(8);
  head.writeUInt32BE(count, 0);
  head.writeUInt32BE(columns, 4);
  parts.push(head);
  for (let r = 0; r < rows.length; r++) {
    const row = rows[r];
    for (let c = 0; c < columns; c++) {
      let s = row[c] || '';
      let b = s ? Buffer.from(s, 'utf8') : Buffer.alloc(0);
      if (b.length > 32767) b = b.subarray(0, 32767);
      const cell = Buffer.allocUnsafe(2 + b.length);
      cell.writeInt16BE(b.length, 0);
      if (b.length > 0) b.copy(cell, 2);
      parts.push(cell);
    }
  }
  return Buffer.concat(parts);
}

function patchTableBundle(rawBuf, style = 'sc', { autoCache = null } = {}) {
  const bundle = readUnityFS(rawBuf);
  const node = bundle.nodes[0];
  const sf = parseSerializedFile(node.bytes);
  const buf = node.bytes;

  const isEnUi = style === 'en-ui';
  const convertTw = style === 'tw' ? getOpenccTw() : null;
  const enDict = isEnUi ? getEnUiDict() : null;
  const zhMissingDict = !isEnUi ? getZhMissingDict() : null;
  const autoZh = (autoCache && autoCache.zh) ? autoCache.zh : {};
  const autoEn = (autoCache && autoCache.en) ? autoCache.en : {};
  const replacements = new Map();

  for (const obj of sf.objects) {
    if (obj.classID !== 49) continue;
    const nLen = buf.readUInt32LE(obj.offset);
    if (nLen <= 0 || nLen > 128) continue;
    const name = buf.toString('utf8', obj.offset + 4, obj.offset + 4 + nLen);
    if (name !== 'Language') continue;

    const nameBlockLen = (4 + nLen + 3) & ~3;
    const dataLen = buf.readUInt32LE(obj.offset + nameBlockLen);
    const dataBytes = buf.subarray(obj.offset + nameBlockLen + 4, obj.offset + nameBlockLen + 4 + dataLen);
    const table = parseGameTable(dataBytes);
    const fieldNames = table.rows[2] || [];
    const idCol = fieldNames.indexOf('ID');
    const cnCol = fieldNames.indexOf('CN');
    const jpCol = fieldNames.indexOf('JP');

    if (isEnUi) {
      // English mode: keep GameConfig=JP (zero font/SDK risk), replace non-story UI rows & character names in JP col
      // Story dialogue rows stay in original Japanese for reference + F8 manual translation!
      if (idCol < 0 || jpCol < 0) continue;
      const glossary = getNameGlossary();
      let replacedCount = 0;
      let glossaryCount = 0;
      for (let r = 4; r < table.rows.length; r++) {
        const row = table.rows[r];
        const id = row[idCol];
        if (!id) continue;
        const gHit = glossary.byId.get(id);
        const enText = (gHit && gHit.en) ? gHit.en : (enDict[id] || autoEn[id]);
        if (enText) {
          row[jpCol] = enText;
          replacedCount++;
          if (gHit && gHit.en) glossaryCount++;
        }
      }
      console.log(`[Localization] Applied ${replacedCount} English UI rows (${glossaryCount} curated names, story kept in JP)`);
    } else {
      if (cnCol < 0) continue;
      let filledMissing = 0;
      let overridden = 0;
      let enrichedSkills = 0;
      for (let r = 4; r < table.rows.length; r++) {
        const row = table.rows[r];
        const id = idCol >= 0 ? (row[idCol] || '') : '';
        let val = row[cnCol] || '';
        const jpVal = jpCol >= 0 ? (row[jpCol] || '') : '';
        if (id && Object.prototype.hasOwnProperty.call(ZH_CN_OVERRIDES, id)) {
          val = ZH_CN_OVERRIDES[id];
          overridden++;
        } else {
          if (!val || HAS_REAL_KANA.test(val)) {
            const patch = id ? (zhMissingDict[id] || autoZh[id]) : null;
            if (patch) {
              val = patch;
              filledMissing++;
            } else if (!val && jpVal) {
              val = jpVal;
            }
          }
          if (id && val && jpVal) {
            const enriched = enrichSkillDescCn(id, val, jpVal);
            if (enriched !== val) {
              val = enriched;
              enrichedSkills++;
            }
          }
        }
        if (val && convertTw) {
          val = convertTw(val);
        }
        row[cnCol] = val;
      }
      console.log(`[Localization] Patched Chinese table (${style}), filled ${filledMissing} missing/JP rows, overridden ${overridden} class/armor rows, enriched ${enrichedSkills} skill descs`);
    }

    const newData = serializeGameTable(table);
    const padLen = (4 - (newData.length & 3)) & 3;
    const prefixName = buf.subarray(obj.offset, obj.offset + nameBlockLen);
    const lenBuf = Buffer.alloc(4);
    lenBuf.writeUInt32LE(newData.length, 0);
    replacements.set(obj.pathID, Buffer.concat([prefixName, lenBuf, newData, Buffer.alloc(padLen)]));
    break;
  }

  if (replacements.size === 0) return rawBuf;
  node.bytes = rebuildSerializedFile(buf, sf, replacements);
  return writeUnityFS(bundle);
}

// ============ YooAsset Manifest Parser ============
function parseManifestHashes(manifestBuf) {
  const result = {};
  for (const [kind, name] of Object.entries(TARGET_BUNDLES)) {
    const marker = Buffer.from(name, 'latin1');
    const idx = manifestBuf.indexOf(marker);
    if (idx < 0) continue;
    const end = idx + marker.length;
    if (end + 38 > manifestBuf.length) continue;
    const hashLen = manifestBuf.readUInt16LE(end + 4);
    if (hashLen !== 32) continue;
    const hash = manifestBuf.toString('latin1', end + 6, end + 38);
    if (/^[0-9a-f]{32}$/.test(hash)) {
      result[kind] = hash;
    }
  }
  return result;
}

// ============ Runtime Service ============
class LocalizationPatcher {
  constructor({ dataDir, configStore }) {
    this.cacheDir = path.join(dataDir, 'patched-bundles');
    this.manifestCacheFile = path.join(this.cacheDir, 'manifest-hashes.json');
    this.autoUiCacheFile = path.join(this.cacheDir, 'auto-ui-cache.json');
    this.configStore = configStore;
    this.hashes = {}; // { scene: '<md5>', table: '<md5>', font: '<md5>' }
    this.hashToKind = new Map();
    this.inFlight = new Map();
    this.autoCache = { zh: {}, en: {} };
    this.liveIndex = null;
    this.liveIndexHash = null;
    this.liveIndexPromise = null;
    this.attemptedIncremental = new Set();
    this._loadCachedHashes();
    this._loadAutoCache();
    this._pruneObsoleteBundles();
  }

  _pruneObsoleteBundles() {
    try {
      if (!fs.existsSync(this.cacheDir)) return;
      const activeHashes = new Set(Object.values(this.hashes).filter(Boolean));
      let removed = 0;
      for (const f of fs.readdirSync(this.cacheDir)) {
        if (!f.endsWith('.bundle')) continue;
        let stale = false;
        const revMatch = /-v(\d+)\.bundle$/i.exec(f);
        if (revMatch && `v${revMatch[1]}` !== PATCH_REV) {
          stale = true;
        }
        if (!stale && activeHashes.size > 0) {
          const hashMatch = /(?:^|-)([0-9a-f]{32})(?:-|\.bundle$)/i.exec(f);
          if (hashMatch && !activeHashes.has(hashMatch[1])) {
            stale = true;
          }
        }
        if (stale) {
          try {
            fs.unlinkSync(path.join(this.cacheDir, f));
            removed++;
          } catch (_) {}
        }
      }
      if (removed > 0) {
        console.log(`[Localization] Cleaned up ${removed} obsolete cached bundle(s)`);
      }
    } catch (_) {}
  }

  _loadAutoCache() {
    try {
      if (fs.existsSync(this.autoUiCacheFile)) {
        const saved = JSON.parse(fs.readFileSync(this.autoUiCacheFile, 'utf8'));
        if (saved && typeof saved === 'object') {
          this.autoCache.zh = (saved.zh && typeof saved.zh === 'object') ? saved.zh : {};
          this.autoCache.en = (saved.en && typeof saved.en === 'object') ? saved.en : {};
        }
      }
    } catch (_) {}
  }

  _saveAutoCache() {
    try {
      fs.mkdirSync(this.cacheDir, { recursive: true });
      const tmp = this.autoUiCacheFile + '.tmp';
      fs.writeFileSync(tmp, JSON.stringify(this.autoCache, null, 2), 'utf8');
      fs.renameSync(tmp, this.autoUiCacheFile);
    } catch (_) {}
  }

  _saveRawTableBundle(hash, rawBuf) {
    try {
      fs.mkdirSync(this.cacheDir, { recursive: true });
      // Remove stale raw-table-*.bundle files when the game updates
      for (const f of fs.readdirSync(this.cacheDir)) {
        if (f.startsWith('raw-table-') && f.endsWith('.bundle') && f !== `raw-table-${hash}.bundle`) {
          try { fs.unlinkSync(path.join(this.cacheDir, f)); } catch (_) {}
        }
      }
      const rawPath = path.join(this.cacheDir, `raw-table-${hash}.bundle`);
      if (!fs.existsSync(rawPath)) {
        const tmp = rawPath + '.tmp';
        fs.writeFileSync(tmp, rawBuf);
        fs.renameSync(tmp, rawPath);
      }
    } catch (_) {}
  }

  _setLiveIndexFromBuffer(hash, rawBuf) {
    try {
      this.liveIndex = buildLanguageIndexFromTableBundle(rawBuf);
      this.liveIndexHash = hash;
      console.log(`[Localization] Live Language index ready (${this.liveIndex.entries.length} rows, hash=${String(hash || '').slice(0, 8)})`);
    } catch (e) {
      console.warn('[Localization] Failed to build live Language index:', e.message);
    }
  }

  async ensureLiveLanguageIndex() {
    const hash = this.hashes.table;
    if (!hash) return null;
    if (this.liveIndex && this.liveIndexHash === hash) return this.liveIndex;
    if (this.liveIndexPromise) return this.liveIndexPromise;

    this.liveIndexPromise = (async () => {
      try {
        fs.mkdirSync(this.cacheDir, { recursive: true });
        const rawPath = path.join(this.cacheDir, `raw-table-${hash}.bundle`);
        let rawBuf = null;
        if (fs.existsSync(rawPath)) {
          rawBuf = fs.readFileSync(rawPath);
        } else {
          const resp = await fetch(R18_RES_BASE + hash + '.bundle', {
            headers: { 'User-Agent': BROWSER_UA },
            signal: AbortSignal.timeout(30000)
          });
          if (!resp.ok) throw new Error(`HTTP ${resp.status}`);
          rawBuf = Buffer.from(await resp.arrayBuffer());
          this._saveRawTableBundle(hash, rawBuf);
        }
        this._setLiveIndexFromBuffer(hash, rawBuf);
        return this.liveIndex;
      } catch (e) {
        console.warn('[Localization] Could not refresh live Language index:', e.message);
        return this.liveIndex;
      } finally {
        this.liveIndexPromise = null;
      }
    })();

    return this.liveIndexPromise;
  }

  matchOfficialText(ocrText) {
    if (!this.liveIndex || !this.liveIndex.entries.length) return { matched: false };
    const qNorm = normalizeLookupText(ocrText);
    if (qNorm.length < 4) return { matched: false };
    const qBigrams = makeBigrams(qNorm);
    if (qBigrams.size === 0) return { matched: false };

    const counts = new Map();
    const { bigramMap, entries } = this.liveIndex;
    for (const bg of qBigrams) {
      const list = bigramMap.get(bg);
      if (!list) continue;
      for (let i = 0; i < list.length; i++) {
        const idx = list[i];
        counts.set(idx, (counts.get(idx) || 0) + 1);
      }
    }
    if (counts.size === 0) return { matched: false };

    const topCandidates = [...counts.entries()]
      .sort((a, b) => b[1] - a[1])
      .slice(0, 30);

    let best = null;
    for (const [idx, shared] of topCandidates) {
      const c = entries[idx];
      const lenRatio = qNorm.length / c.jpNorm.length;
      const denomDice = qBigrams.size + c.jpBigrams.size;
      const dice = denomDice > 0 ? (2 * shared) / denomDice : 0;
      const minBigrams = Math.min(qBigrams.size, c.jpBigrams.size);
      const containment = minBigrams > 0 ? shared / minBigrams : 0;

      let matched = false;
      if (qNorm.length < 8) {
        // Short labels require near-exact match so banners like 期間限定 / 毎日ガチャ never snap to wrong items
        matched = dice >= 0.90 && Math.abs(qNorm.length - c.jpNorm.length) <= 1;
      } else {
        const normalRatioOk = lenRatio >= 0.55 && lenRatio <= 1.55 && dice >= 0.62;
        // Allow OCR snippet to snap upward to a longer full official sentence, never downward to a tiny 3-char label
        const partialSnippetOk = c.jpNorm.length >= qNorm.length * 0.85 && c.jpNorm.length <= qNorm.length * 2.5 && containment >= 0.80;
        matched = normalRatioOk || partialSnippetOk;
      }
      if (!matched) continue;

      const score = dice * 0.7 + containment * 0.3;
      if (!best || score > best.score) {
        best = {
          matched: true,
          id: c.id,
          jp: c.jpClean,
          cn: c.cnClean,
          score,
          dice,
          containment
        };
      }
    }

    return best || { matched: false };
  }

  async _syncIncrementalUiTranslations(rawBuf, style) {
    try {
      const table = readLanguageRowsFromTableBundle(rawBuf);
      if (!table) return;
      const fieldNames = table.rows[2] || [];
      const idCol = fieldNames.indexOf('ID');
      const cnCol = fieldNames.indexOf('CN');
      const jpCol = fieldNames.indexOf('JP');
      if (idCol < 0 || jpCol < 0) return;

      if (style === 'en-ui') {
        const glossary = getNameGlossary();
        const enDict = getEnUiDict();
        const missingJa = [];
        const missingZh = [];
        for (let r = 4; r < table.rows.length; r++) {
          const row = table.rows[r];
          const id = row[idCol];
          if (!id || glossary.byId.has(id) || enDict[id] || this.autoCache.en[id]) continue;
          const cn = cnCol >= 0 ? (row[cnCol] || '') : '';
          const jp = row[jpCol] || '';
          if (isStoryRow(id, cn, jp)) continue;
          if (cn && !HAS_REAL_KANA.test(cn) && HAS_JP_OR_CJK.test(cn)) {
            missingZh.push({ id, src: cn });
          } else if (jp && HAS_JP_OR_CJK.test(jp)) {
            missingJa.push({ id, src: jp });
          }
        }
        const [addedZh, addedJa] = await Promise.all([
          incrementalTranslatePairs(missingZh, 'zh-CN', 'en', this.attemptedIncremental),
          incrementalTranslatePairs(missingJa, 'ja', 'en', this.attemptedIncremental)
        ]);
        const merged = { ...addedZh, ...addedJa };
        const addedCount = Object.keys(merged).length;
        if (addedCount > 0) {
          Object.assign(this.autoCache.en, merged);
          this._saveAutoCache();
          console.log(`[Localization] Auto-translated ${addedCount} new EN UI rows`);
        }
      } else {
        const zhMissingDict = getZhMissingDict();
        const missing = [];
        for (let r = 4; r < table.rows.length; r++) {
          const row = table.rows[r];
          const id = row[idCol];
          if (!id || zhMissingDict[id] || this.autoCache.zh[id]) continue;
          const cn = cnCol >= 0 ? (row[cnCol] || '') : '';
          const jp = row[jpCol] || '';
          if ((!cn && jp) || (cn && HAS_REAL_KANA.test(cn))) {
            const src = (cn && HAS_REAL_KANA.test(cn)) ? cn : jp;
            if (src && HAS_JP_OR_CJK.test(src) && !/^ERR\d+$/.test(src)) {
              missing.push({ id, src });
            }
          }
        }
        const added = await incrementalTranslatePairs(missing, 'ja', 'zh-CN', this.attemptedIncremental);
        const addedCount = Object.keys(added).length;
        if (addedCount > 0) {
          Object.assign(this.autoCache.zh, added);
          this._saveAutoCache();
          console.log(`[Localization] Auto-translated ${addedCount} new missing ZH rows`);
        }
      }
    } catch (e) {
      console.warn('[Localization] Incremental UI auto-translate skipped:', e.message);
    }
  }

  _loadCachedHashes() {
    try {
      if (fs.existsSync(this.manifestCacheFile)) {
        const saved = JSON.parse(fs.readFileSync(this.manifestCacheFile, 'utf8'));
        if (saved && typeof saved === 'object') {
          this._setHashes(saved);
        }
      }
    } catch (_) {}
  }

  _setHashes(map) {
    let changed = false;
    for (const [kind, hash] of Object.entries(map || {})) {
      if (TARGET_BUNDLES[kind] && typeof hash === 'string' && /^[0-9a-f]{32}$/.test(hash)) {
        if (this.hashes[kind] !== hash) {
          this.hashes[kind] = hash;
          changed = true;
        }
      }
    }
    this.hashToKind.clear();
    for (const [kind, hash] of Object.entries(this.hashes)) {
      this.hashToKind.set(hash, kind);
    }
    if (changed) {
      try {
        fs.mkdirSync(this.cacheDir, { recursive: true });
        fs.writeFileSync(this.manifestCacheFile, JSON.stringify(this.hashes, null, 2), 'utf8');
      } catch (_) {}
      this._pruneObsoleteBundles();
    }
  }

  async refreshManifest() {
    try {
      const verResp = await fetch(R18_RES_BASE + 'DefaultPackage.version', {
        headers: { 'User-Agent': BROWSER_UA },
        signal: AbortSignal.timeout(10000)
      });
      if (!verResp.ok) return this.hashes;
      const version = (await verResp.text()).trim();
      if (!/^[\w.-]{1,64}$/.test(version)) return this.hashes;

      const manResp = await fetch(R18_RES_BASE + `DefaultPackage_${version}.bytes`, {
        headers: { 'User-Agent': BROWSER_UA },
        signal: AbortSignal.timeout(15000)
      });
      if (!manResp.ok) return this.hashes;
      const manBuf = Buffer.from(await manResp.arrayBuffer());
      const found = parseManifestHashes(manBuf);
      if (Object.keys(found).length > 0) {
        this._setHashes(found);
        console.log('[Localization] Manifest hashes ready:', this.hashes);
      }
    } catch (e) {
      console.warn('[Localization] Manifest refresh skipped:', e.message);
    }
    return this.hashes;
  }

  getMode() {
    const mode = this.configStore.get().appLanguage;
    if (mode === 'en' || mode === 'orig') return mode;
    return 'zh';
  }

  getChineseStyle() {
    const cfg = this.configStore.get();
    return cfg.zhStyle === 'tw' ? 'tw' : 'sc';
  }

  getPatchedRedirectUrl(origUrl) {
    if (!origUrl || !origUrl.startsWith(R18_RES_BASE)) return null;
    const file = origUrl.slice(R18_RES_BASE.length).split('?')[0];
    const m = /^([0-9a-f]{32})\.bundle$/.exec(file);
    if (!m) return null;
    const hash = m[1];
    const kind = this.hashToKind.get(hash);
    if (!kind) return null;

    // ALWAYS route all 3 bundles (scene/table/font) through kurisute-res:// in every mode
    // so distinct ETags / Last-Modified headers prevent UnityCache from serving stale CN bundles!
    const mode = this.getMode();
    let style = 'orig';
    if (mode === 'zh') {
      style = kind === 'font' ? 'sc' : this.getChineseStyle();
    } else if (mode === 'en') {
      style = kind === 'table' ? 'en-ui' : 'orig';
    }
    return `${PATCH_SCHEME}://bundle/?kind=${kind}&style=${style}&hash=${hash}&u=${encodeURIComponent(origUrl)}`;
  }

  async _getOrBuildPatchedBundle(kind, style, hash, origUrl) {
    fs.mkdirSync(this.cacheDir, { recursive: true });
    const cacheKey = style === 'orig'
      ? `raw-${kind}-${hash}.bundle`
      : (kind === 'font' ? `${hash}-font-${PATCH_REV}.bundle` : `${hash}-${kind}-${style}-${PATCH_REV}.bundle`);
    const cachePath = path.join(this.cacheDir, cacheKey);

    if (fs.existsSync(cachePath)) {
      return fs.readFileSync(cachePath);
    }

    if (this.inFlight.has(cacheKey)) {
      return this.inFlight.get(cacheKey);
    }

    const work = (async () => {
      const t0 = Date.now();
      const resp = await fetch(origUrl, {
        headers: { 'User-Agent': BROWSER_UA },
        signal: AbortSignal.timeout(45000)
      });
      if (!resp.ok) throw new Error(`Upstream bundle HTTP ${resp.status}`);
      const rawBuf = Buffer.from(await resp.arrayBuffer());

      let outBuf = rawBuf;
      if (style === 'orig') {
        if (kind === 'table') {
          this._saveRawTableBundle(hash, rawBuf);
          this._setLiveIndexFromBuffer(hash, rawBuf);
        }
        console.log(`[Localization] Cached unmodified ${kind} (orig) in ${Date.now() - t0}ms -> ${(outBuf.length / 1024 / 1024).toFixed(2)} MB`);
      } else if (kind === 'scene') {
        outBuf = patchSceneBundle(rawBuf, style === 'tw' ? 3 : 0);
      } else if (kind === 'font') {
        outBuf = patchFontBundle(rawBuf);
      } else if (kind === 'table') {
        this._saveRawTableBundle(hash, rawBuf);
        this._setLiveIndexFromBuffer(hash, rawBuf);
        await this._syncIncrementalUiTranslations(rawBuf, style);
        outBuf = patchTableBundle(rawBuf, style, { autoCache: this.autoCache });
      }

      const tmpPath = cachePath + '.tmp';
      fs.writeFileSync(tmpPath, outBuf);
      fs.renameSync(tmpPath, cachePath);
      if (style !== 'orig') {
        console.log(`[Localization] Patched ${kind} (${style}) in ${Date.now() - t0}ms -> ${(outBuf.length / 1024 / 1024).toFixed(2)} MB`);
      }
      return outBuf;
    })();

    this.inFlight.set(cacheKey, work);
    try {
      return await work;
    } finally {
      this.inFlight.delete(cacheKey);
    }
  }

  attachSession(gameSession) {
    // Register custom protocol handler for patched bundles
    gameSession.protocol.handle(PATCH_SCHEME, async (request) => {
      try {
        const parsed = new URL(request.url);
        const kind = parsed.searchParams.get('kind');
        const style = parsed.searchParams.get('style') || 'sc';
        const hash = parsed.searchParams.get('hash') || '';
        const origUrl = parsed.searchParams.get('u');
        if (!origUrl || !TARGET_BUNDLES[kind]) {
          return new Response('Invalid bundle request', { status: 400 });
        }
        const buf = await this._getOrBuildPatchedBundle(kind, style, hash, origUrl);
        const reqOrigin = request.headers.get('origin');
        const etag = `"kurisute-${kind}-${style}-${PATCH_REV}-${hash}"`;
        const tsMap = {
          sc: 1798000001000,
          tw: 1798000002000,
          'en-ui': 1798000003000,
          orig: 1798000004000
        };
        const lastMod = new Date(tsMap[style] || 1798000004000).toUTCString();
        const headers = {
          'Content-Type': 'application/octet-stream',
          'Content-Length': String(buf.length),
          'Access-Control-Allow-Origin': reqOrigin || '*',
          ...(reqOrigin ? { 'Access-Control-Allow-Credentials': 'true', 'Vary': 'Origin' } : {}),
          'Access-Control-Expose-Headers': 'ETag, Content-Length, Last-Modified',
          'ETag': etag,
          'Last-Modified': lastMod,
          'Cache-Control': 'no-cache'
        };
        if (request.method === 'HEAD') {
          return new Response(null, { status: 200, headers });
        }
        return new Response(buf, { status: 200, headers });
      } catch (e) {
        console.error('[Localization] Protocol handler error:', e.message);
        return new Response(String(e.message || e), { status: 502 });
      }
    });

    // Keep manifest hashes fresh whenever the game itself fetches a new manifest version
    gameSession.webRequest.onCompleted(
      { urls: [R18_RES_BASE + 'DefaultPackage_*.bytes'] },
      () => {
        this.refreshManifest().catch(() => {});
      }
    );
  }
}

module.exports = {
  PATCH_SCHEME,
  R18_RES_BASE,
  LocalizationPatcher,
  readUnityFS,
  writeUnityFS,
  parseSerializedFile,
  patchSceneBundle,
  patchFontBundle,
  patchTableBundle,
  parseManifestHashes,
  buildLanguageIndexFromTableBundle,
  normalizeLookupText,
  getNameGlossary
};
