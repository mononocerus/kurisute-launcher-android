'use strict';

const yaml = require('js-yaml');

const JAPAN_REGEX = /(日本|东京|東京|大阪|埼玉|横滨|名古屋|福冈|jp|japan|tokyo|osaka|🇯🇵|\btyo\b|\bkix\b|\bnrt\b)/i;

function isJapanNode(name) {
  return JAPAN_REGEX.test(String(name || ''));
}

function decodeBase64Flexible(str) {
  const cleaned = String(str || '').trim().replace(/-/g, '+').replace(/_/g, '/');
  const pad = cleaned.length % 4 === 0 ? '' : '='.repeat(4 - (cleaned.length % 4));
  return Buffer.from(cleaned + pad, 'base64').toString('utf8');
}

function parseVmessUri(uri) {
  const b64 = uri.slice('vmess://'.length).trim();
  const obj = JSON.parse(decodeBase64Flexible(b64));
  const proxy = {
    name: obj.ps || `${obj.add}:${obj.port}`,
    type: 'vmess',
    server: obj.add,
    port: Number(obj.port),
    uuid: obj.id,
    alterId: Number(obj.aid || 0),
    cipher: obj.scy || 'auto',
    udp: true
  };
  if (obj.tls === 'tls') {
    proxy.tls = true;
    if (obj.sni || obj.host) proxy.servername = obj.sni || obj.host;
    proxy['skip-cert-verify'] = true;
  }
  if (obj.net === 'ws') {
    proxy.network = 'ws';
    proxy['ws-opts'] = {
      path: obj.path || '/',
      headers: obj.host ? { Host: obj.host } : {}
    };
  } else if (obj.net === 'grpc') {
    proxy.network = 'grpc';
    proxy['grpc-opts'] = { 'grpc-service-name': obj.path || '' };
  }
  return proxy;
}

function parseSsUri(uri) {
  const raw = uri.slice('ss://'.length);
  const hashIdx = raw.indexOf('#');
  const name = hashIdx >= 0 ? decodeURIComponent(raw.slice(hashIdx + 1)) : '';
  const body = hashIdx >= 0 ? raw.slice(0, hashIdx) : raw;
  const queryIdx = body.indexOf('?');
  const mainPart = queryIdx >= 0 ? body.slice(0, queryIdx) : body;

  let cipher, password, server, port;
  if (mainPart.includes('@')) {
    const [userInfo, hostPort] = mainPart.split('@');
    const decodedUser = userInfo.includes(':') ? decodeURIComponent(userInfo) : decodeBase64Flexible(userInfo);
    const colon = decodedUser.indexOf(':');
    cipher = decodedUser.slice(0, colon);
    password = decodedUser.slice(colon + 1);
    const lastColon = hostPort.lastIndexOf(':');
    server = hostPort.slice(0, lastColon).replace(/^\[|\]$/g, '');
    port = Number(hostPort.slice(lastColon + 1));
  } else {
    const decoded = decodeBase64Flexible(mainPart);
    const at = decoded.lastIndexOf('@');
    const userInfo = decoded.slice(0, at);
    const hostPort = decoded.slice(at + 1);
    const colon = userInfo.indexOf(':');
    cipher = userInfo.slice(0, colon);
    password = userInfo.slice(colon + 1);
    const lastColon = hostPort.lastIndexOf(':');
    server = hostPort.slice(0, lastColon).replace(/^\[|\]$/g, '');
    port = Number(hostPort.slice(lastColon + 1));
  }
  if (!server || !port || !cipher) return null;
  return {
    name: name || `${server}:${port}`,
    type: 'ss',
    server,
    port,
    cipher,
    password,
    udp: true
  };
}

function parseTrojanUri(uri) {
  const u = new URL(uri);
  const params = u.searchParams;
  const proxy = {
    name: u.hash ? decodeURIComponent(u.hash.slice(1)) : `${u.hostname}:${u.port}`,
    type: 'trojan',
    server: u.hostname,
    port: Number(u.port || 443),
    password: decodeURIComponent(u.username),
    udp: true,
    'skip-cert-verify': params.get('allowInsecure') === '1' || true
  };
  if (params.get('sni') || params.get('peer')) {
    proxy.sni = params.get('sni') || params.get('peer');
  }
  if (params.get('type') === 'ws') {
    proxy.network = 'ws';
    proxy['ws-opts'] = {
      path: params.get('path') || '/',
      headers: params.get('host') ? { Host: params.get('host') } : {}
    };
  }
  return proxy;
}

function parseVlessUri(uri) {
  const u = new URL(uri);
  const params = u.searchParams;
  const security = params.get('security') || '';
  const proxy = {
    name: u.hash ? decodeURIComponent(u.hash.slice(1)) : `${u.hostname}:${u.port}`,
    type: 'vless',
    server: u.hostname,
    port: Number(u.port || 443),
    uuid: decodeURIComponent(u.username),
    udp: true,
    tls: security === 'tls' || security === 'reality',
    'skip-cert-verify': true
  };
  if (params.get('flow')) proxy.flow = params.get('flow');
  if (params.get('sni')) proxy.servername = params.get('sni');
  if (params.get('fp')) proxy['client-fingerprint'] = params.get('fp');
  if (security === 'reality') {
    proxy['reality-opts'] = {
      'public-key': params.get('pbk') || '',
      'short-id': params.get('sid') || ''
    };
  }
  if (params.get('type') === 'ws') {
    proxy.network = 'ws';
    proxy['ws-opts'] = {
      path: params.get('path') || '/',
      headers: params.get('host') ? { Host: params.get('host') } : {}
    };
  } else if (params.get('type') === 'grpc') {
    proxy.network = 'grpc';
    proxy['grpc-opts'] = { 'grpc-service-name': params.get('serviceName') || '' };
  }
  return proxy;
}

function parseHysteria2Uri(uri) {
  const normalized = uri.replace(/^hy2:\/\//i, 'hysteria2://');
  const u = new URL(normalized);
  const params = u.searchParams;
  const proxy = {
    name: u.hash ? decodeURIComponent(u.hash.slice(1)) : `${u.hostname}:${u.port}`,
    type: 'hysteria2',
    server: u.hostname,
    port: Number(u.port || 443),
    password: decodeURIComponent(u.username),
    'skip-cert-verify': params.get('insecure') === '1' || true
  };
  if (params.get('sni')) proxy.sni = params.get('sni');
  if (params.get('obfs')) {
    proxy.obfs = params.get('obfs');
    if (params.get('obfs-password')) proxy['obfs-password'] = params.get('obfs-password');
  }
  return proxy;
}

function parseUriLines(text) {
  const lines = text.split(/\r?\n/).map(l => l.trim()).filter(Boolean);
  const proxies = [];
  for (const line of lines) {
    try {
      let p = null;
      if (line.startsWith('vmess://')) p = parseVmessUri(line);
      else if (line.startsWith('ss://')) p = parseSsUri(line);
      else if (line.startsWith('trojan://')) p = parseTrojanUri(line);
      else if (line.startsWith('vless://')) p = parseVlessUri(line);
      else if (line.startsWith('hysteria2://') || line.startsWith('hy2://')) p = parseHysteria2Uri(line);
      if (p && p.server && p.port) proxies.push(p);
    } catch (_) {
      // Skip malformed line
    }
  }
  return proxies;
}

function deduplicateNames(proxies) {
  const seen = new Map();
  return proxies.map((p, idx) => {
    let base = String(p.name || `节点-${idx + 1}`).trim() || `节点-${idx + 1}`;
    const count = seen.get(base) || 0;
    seen.set(base, count + 1);
    const uniqueName = count === 0 ? base : `${base} (${count + 1})`;
    return { ...p, name: uniqueName };
  });
}

function parseSubscriptionContent(rawText) {
  const text = String(rawText || '').trim();
  if (!text) throw new Error('订阅返回内容为空');

  let proxies = [];
  // 1. Try Clash/Mihomo YAML
  try {
    const doc = yaml.load(text);
    if (doc && typeof doc === 'object' && Array.isArray(doc.proxies) && doc.proxies.length > 0) {
      proxies = doc.proxies.filter(p => p && p.name && p.type && p.server);
    }
  } catch (_) {}

  // 2. Try raw URI list
  if (proxies.length === 0) {
    proxies = parseUriLines(text);
  }

  // 3. Try Base64-decoded URI list
  if (proxies.length === 0) {
    try {
      const decoded = decodeBase64Flexible(text);
      proxies = parseUriLines(decoded);
    } catch (_) {}
  }

  if (proxies.length === 0) {
    throw new Error('未能解析出有效节点（支持 Clash YAML 和 Base64/v2ray/SS/Trojan/VLESS/Hysteria2 订阅）');
  }

  const deduped = deduplicateNames(proxies);
  // Sort: Japan nodes first, keep original relative order
  deduped.sort((a, b) => {
    const aj = isJapanNode(a.name) ? 0 : 1;
    const bj = isJapanNode(b.name) ? 0 : 1;
    return aj - bj;
  });

  const summaries = deduped.map(p => ({
    name: p.name,
    type: p.type,
    server: p.server,
    port: p.port,
    isJapan: isJapanNode(p.name)
  }));

  return { rawProxies: deduped, nodes: summaries };
}

module.exports = { parseSubscriptionContent, isJapanNode };
