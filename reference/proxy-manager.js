'use strict';

const { spawn } = require('child_process');
const { net: electronNet } = require('electron');
const fs = require('fs');
const path = require('path');
const net = require('net');
const http = require('http');
const yaml = require('js-yaml');
const { parseSubscriptionContent } = require('./subscription-parser');

const GAME_BYPASS_RULES = 'd1yl2keu90rg3.cloudfront.net,games.mofushippo.com,*.mofushippo.com,localhost,127.0.0.1,<local>';

function findFreePort(startPort) {
  return new Promise((resolve, reject) => {
    const srv = net.createServer();
    srv.unref();
    srv.on('error', () => {
      if (startPort < 65000) resolve(findFreePort(startPort + 1));
      else reject(new Error('找不到可用本地端口'));
    });
    srv.listen(startPort, '127.0.0.1', () => {
      const { port } = srv.address();
      srv.close(() => resolve(port));
    });
  });
}

function httpJsonRequest(port, method, urlPath, bodyObj = null, timeoutMs = 6000) {
  return new Promise((resolve, reject) => {
    const payload = bodyObj ? JSON.stringify(bodyObj) : null;
    const req = http.request({
      hostname: '127.0.0.1',
      port,
      path: urlPath,
      method,
      timeout: timeoutMs,
      headers: payload ? {
        'Content-Type': 'application/json',
        'Content-Length': Buffer.byteLength(payload)
      } : {}
    }, (res) => {
      let data = '';
      res.on('data', chunk => { data += chunk; });
      res.on('end', () => {
        if (res.statusCode >= 200 && res.statusCode < 300) {
          try { resolve(data ? JSON.parse(data) : {}); } catch { resolve({ raw: data }); }
        } else {
          reject(new Error(`HTTP ${res.statusCode}: ${data}`));
        }
      });
    });
    req.on('error', reject);
    req.on('timeout', () => { req.destroy(); reject(new Error('请求超时')); });
    if (payload) req.write(payload);
    req.end();
  });
}

class ProxyManager {
  constructor({ userDataPath, mihomoExePath, configStore, onStatusChange }) {
    this.userDataPath = userDataPath;
    this.mihomoExePath = mihomoExePath;
    this.configStore = configStore;
    this.onStatusChange = onStatusChange || (() => {});

    this.mihomoDir = path.join(userDataPath, 'mihomo');
    this.mihomoProc = null;
    this.mixedPort = null;
    this.controllerPort = null;
    this.gameSession = null;

    // Runtime status
    this.phase = 'direct'; // 'login-proxy' | 'game-direct' | 'manual-proxy' | 'direct'
    this.proxyActive = false;
    this.lastError = '';
    this.mihomoRunning = false;
    this.logs = [];
  }

  attachSession(gameSession) {
    this.gameSession = gameSession;
  }

  _log(msg) {
    const line = `[${new Date().toLocaleTimeString()}] ${msg}`;
    this.logs.push(line);
    if (this.logs.length > 80) this.logs.shift();
    console.log('[ProxyManager]', msg);
  }

  getStatus() {
    const cfg = this.configStore.get().proxy;
    return {
      mode: cfg.mode,
      phase: this.phase,
      proxyActive: this.proxyActive,
      mihomoAvailable: fs.existsSync(this.mihomoExePath),
      mihomoRunning: this.mihomoRunning,
      mixedPort: this.mixedPort,
      selectedNode: cfg.selectedNode,
      autoDisconnectInGame: cfg.autoDisconnectInGame,
      bypassGameDomainDuringLogin: cfg.bypassGameDomainDuringLogin,
      externalEndpoint: `${cfg.externalProtocol}://${cfg.externalHost}:${cfg.externalPort}`,
      lastError: this.lastError,
      logs: this.logs.slice(-20)
    };
  }

  _emit() {
    this.onStatusChange(this.getStatus());
  }

  async _fetchOnce(url, useElectronNet, userAgent) {
    const controller = new AbortController();
    const timer = setTimeout(() => controller.abort(), 15000);
    try {
      const fetchFn = (useElectronNet && electronNet && typeof electronNet.fetch === 'function')
        ? electronNet.fetch
        : fetch;
      const resp = await fetchFn(url, {
        signal: controller.signal,
        redirect: 'follow',
        headers: {
          'User-Agent': userAgent,
          'Accept': '*/*'
        }
      });
      const text = await resp.text();
      return { ok: resp.ok, status: resp.status, statusText: resp.statusText, text };
    } finally {
      clearTimeout(timer);
    }
  }

  async _applyParsedSubscription(rawText, sourceUrl = null) {
    const { rawProxies, nodes } = parseSubscriptionContent(rawText);

    const cfg = this.configStore.get().proxy;
    let selectedNode = cfg.selectedNode;
    if (!selectedNode || !nodes.some(n => n.name === selectedNode)) {
      const jp = nodes.find(n => n.isJapan);
      selectedNode = jp ? jp.name : nodes[0].name;
    }

    const patch = {
      rawProxies,
      nodes,
      selectedNode,
      lastSubUpdatedAt: new Date().toISOString()
    };
    if (sourceUrl !== null) patch.subscriptionUrl = sourceUrl;

    this.configStore.update({ proxy: patch });
    this.lastError = '';
    this._log(`订阅解析成功：共 ${nodes.length} 个节点（日本节点 ${nodes.filter(n => n.isJapan).length} 个），默认选中：${selectedNode}`);

    if (this.mihomoRunning) {
      await this.startMihomo();
    }
    this._emit();
    return { count: nodes.length, japanCount: nodes.filter(n => n.isJapan).length, selectedNode, nodes };
  }

  async importRawSubscription(rawText) {
    return this._applyParsedSubscription(rawText, null);
  }

  async fetchSubscription(url) {
    const targetUrl = String(url || '').trim();
    if (!targetUrl || !/^https?:\/\//i.test(targetUrl)) {
      throw new Error('请输入有效的 http:// 或 https:// 机场订阅链接');
    }
    this._log(`正在拉取机场订阅...`);

    const attempts = [
      { net: true, ua: 'ClashforWindows/0.20.39', label: '系统网络+ClashFW' },
      { net: false, ua: 'ClashforWindows/0.20.39', label: '直连+ClashFW' },
      { net: true, ua: 'clash.meta', label: '系统网络+ClashMeta' },
      { net: false, ua: 'mihomo/1.19.36', label: '直连+Mihomo' },
      { net: true, ua: 'v2rayN/6.60', label: '系统网络+v2rayN' },
      { net: false, ua: 'Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/130.0.0.0 Safari/537.36', label: '直连+Chrome' }
    ];

    let lastErr = '';
    for (const att of attempts) {
      try {
        const res = await this._fetchOnce(targetUrl, att.net, att.ua);
        if (res.ok && res.text && res.text.trim()) {
          try {
            const parsed = await this._applyParsedSubscription(res.text, targetUrl);
            this._log(`拉取成功 (${att.label})`);
            return parsed;
          } catch (parseErr) {
            lastErr = `${att.label}: ${parseErr.message}`;
          }
        } else {
          lastErr = `${att.label}: HTTP ${res.status} ${res.statusText || ''}`.trim();
        }
      } catch (err) {
        lastErr = `${att.label}: ${err.message}`;
      }
    }

    const finalMsg = `订阅拉取失败（机场返回限制：${lastErr}）。可点右侧“导入文件”直接导入你 Clash 里的配置文件，或切换“本机端口”模式。`;
    this.lastError = finalMsg;
    this._log(finalMsg);
    this._emit();
    throw new Error(finalMsg);
  }

  async startMihomo() {
    const cfg = this.configStore.get().proxy;
    if (!fs.existsSync(this.mihomoExePath)) {
      throw new Error(`未找到内置代理核心：${this.mihomoExePath}`);
    }
    if (!cfg.rawProxies || cfg.rawProxies.length === 0) {
      throw new Error('尚未导入机场订阅节点，请先粘贴订阅链接并点击“拉取订阅”');
    }

    await this.stopMihomo();
    fs.mkdirSync(this.mihomoDir, { recursive: true });

    this.mixedPort = await findFreePort(17890);
    this.controllerPort = await findFreePort(19090);

    const proxyNames = cfg.rawProxies.map(p => p.name);
    const initialNode = proxyNames.includes(cfg.selectedNode) ? cfg.selectedNode : proxyNames[0];

    const mihomoConfig = {
      'mixed-port': this.mixedPort,
      'allow-lan': false,
      'bind-address': '127.0.0.1',
      mode: 'rule',
      'log-level': 'warning',
      'external-controller': `127.0.0.1:${this.controllerPort}`,
      'unified-delay': true,
      'tcp-concurrent': true,
      proxies: cfg.rawProxies,
      'proxy-groups': [
        {
          name: 'DMM',
          type: 'select',
          proxies: proxyNames
        }
      ],
      rules: [
        'DOMAIN,d1yl2keu90rg3.cloudfront.net,DIRECT',
        'DOMAIN-SUFFIX,mofushippo.com,DIRECT',
        'MATCH,DMM'
      ]
    };

    const configPath = path.join(this.mihomoDir, 'config.yaml');
    fs.writeFileSync(configPath, yaml.dump(mihomoConfig, { lineWidth: -1 }), 'utf8');

    this._log(`启动内置代理核心 (端口 ${this.mixedPort}，节点: ${initialNode})`);
    this.lastError = '';

    this.mihomoProc = spawn(this.mihomoExePath, ['-d', this.mihomoDir, '-f', configPath], {
      windowsHide: true,
      stdio: ['ignore', 'pipe', 'pipe']
    });

    this.mihomoProc.stdout.on('data', d => {
      const s = d.toString().trim();
      if (s && /err|fatal|warn/i.test(s)) this._log(`mihomo: ${s.slice(0, 180)}`);
    });
    this.mihomoProc.stderr.on('data', d => {
      const s = d.toString().trim();
      if (s) this._log(`mihomo-err: ${s.slice(0, 180)}`);
    });
    this.mihomoProc.on('exit', (code) => {
      this.mihomoRunning = false;
      this.mihomoProc = null;
      if (code !== null && code !== 0) {
        this._log(`mihomo 退出 (code=${code})`);
      }
      this._emit();
    });

    // Wait for controller API to come online (up to 6s)
    const deadline = Date.now() + 6000;
    let ready = false;
    while (Date.now() < deadline) {
      if (!this.mihomoProc) break;
      try {
        await httpJsonRequest(this.controllerPort, 'GET', '/version', null, 800);
        ready = true;
        break;
      } catch (_) {
        await new Promise(r => setTimeout(r, 200));
      }
    }

    if (!ready) {
      await this.stopMihomo();
      throw new Error('内置代理核心启动超时，请检查订阅节点配置');
    }

    this.mihomoRunning = true;
    // Select initial node
    await this.selectNode(initialNode);
    this._emit();
    return { mixedPort: this.mixedPort, controllerPort: this.controllerPort };
  }

  async stopMihomo() {
    if (this.mihomoProc) {
      const proc = this.mihomoProc;
      this.mihomoProc = null;
      this.mihomoRunning = false;
      try {
        proc.kill();
      } catch (_) {}
      this._log('内置代理核心已停止');
    }
    this.mixedPort = null;
    this.controllerPort = null;
    this._emit();
  }

  async selectNode(nodeName) {
    this.configStore.update({ proxy: { selectedNode: nodeName } });
    if (this.mihomoRunning && this.controllerPort) {
      await httpJsonRequest(this.controllerPort, 'PUT', '/proxies/DMM', { name: nodeName });
      // Close existing keep-alive connections so DMM immediately routes over the newly selected node
      await httpJsonRequest(this.controllerPort, 'DELETE', '/connections').catch(() => {});
      if (this.gameSession && typeof this.gameSession.closeAllConnections === 'function') {
        await this.gameSession.closeAllConnections().catch(() => {});
      }
      this._log(`已切换代理节点: ${nodeName}`);
    }
    this._emit();
  }

  async testNodeDelay(nodeName) {
    if (!this.mihomoRunning || !this.controllerPort) {
      await this.startMihomo();
    }
    const encoded = encodeURIComponent(nodeName);
    const res = await httpJsonRequest(
      this.controllerPort,
      'GET',
      `/proxies/${encoded}/delay?timeout=5000&url=${encodeURIComponent('https://www.dmm.co.jp/favicon.ico')}`,
      null,
      6500
    );
    return res.delay || -1;
  }

  async testExternalProxy() {
    const cfg = this.configStore.get().proxy;
    return new Promise((resolve) => {
      const socket = net.createConnection({ host: cfg.externalHost, port: Number(cfg.externalPort), timeout: 3000 });
      socket.on('connect', () => {
        socket.destroy();
        resolve({ ok: true, message: `端口 ${cfg.externalHost}:${cfg.externalPort} 连接成功` });
      });
      socket.on('timeout', () => {
        socket.destroy();
        resolve({ ok: false, message: `连接 ${cfg.externalHost}:${cfg.externalPort} 超时，请确认代理软件已启动` });
      });
      socket.on('error', (err) => {
        resolve({ ok: false, message: `无法连接 ${cfg.externalHost}:${cfg.externalPort} (${err.code || err.message})` });
      });
    });
  }

  async enableLoginProxy(reason = '登录阶段') {
    if (!this.gameSession) return;
    const cfg = this.configStore.get().proxy;
    this.lastError = '';

    if (cfg.mode === 'direct') {
      await this.switchToDirect('当前为直连模式');
      return;
    }

    try {
      let proxyRules = '';
      if (cfg.mode === 'mihomo') {
        if (!cfg.rawProxies || cfg.rawProxies.length === 0) {
          this.lastError = '尚未配置机场订阅节点，当前以直连打开（请在右侧“代理设置”中导入订阅）';
          await this.switchToDirect('未配置订阅，暂用直连');
          return;
        }
        if (!this.mihomoRunning) {
          await this.startMihomo();
        }
        proxyRules = `http=127.0.0.1:${this.mixedPort};https=127.0.0.1:${this.mixedPort}`;
      } else if (cfg.mode === 'external') {
        const proto = cfg.externalProtocol === 'socks5' ? 'socks5' : 'http';
        proxyRules = `${proto}://${cfg.externalHost}:${cfg.externalPort}`;
      }

      const proxyConfig = {
        mode: 'fixed_servers',
        proxyRules,
        proxyBypassRules: cfg.bypassGameDomainDuringLogin ? GAME_BYPASS_RULES : 'localhost,127.0.0.1,<local>'
      };

      await this.gameSession.setProxy(proxyConfig);
      this.proxyActive = true;
      this.phase = reason === '手动开启代理' ? 'manual-proxy' : 'login-proxy';
      this._log(`已启用代理 (${reason}): ${proxyRules}`);
      this._emit();
    } catch (e) {
      this.lastError = e.message;
      this._log(`启用代理失败: ${e.message}`);
      await this.gameSession.setProxy({ mode: 'direct' });
      this.proxyActive = false;
      this.phase = 'direct';
      this._emit();
    }
  }

  async switchToDirect(reason = '已进入游戏') {
    if (!this.gameSession) return;
    await this.gameSession.setProxy({ mode: 'direct' });
    this.proxyActive = false;
    this.phase = reason.includes('游戏') ? 'game-direct' : 'direct';
    // Stop built-in mihomo when disconnecting in-game so 0 proxy process/traffic remains
    if (this.mihomoRunning) {
      await this.stopMihomo();
    }
    this._log(`已切换为直连 (${reason})`);
    this._emit();
  }

  async onGameEntered() {
    const cfg = this.configStore.get().proxy;
    if (cfg.autoDisconnectInGame && this.proxyActive && this.phase !== 'manual-proxy') {
      await this.switchToDirect('检测到已进入游戏本体，自动断开代理');
    }
  }

  async onDmmAuthDetected() {
    const cfg = this.configStore.get().proxy;
    if (cfg.mode !== 'direct' && !this.proxyActive) {
      await this.enableLoginProxy('检测到 DMM 登录/鉴权页面');
    }
  }

  async dispose() {
    await this.stopMihomo();
  }
}

module.exports = { ProxyManager };
