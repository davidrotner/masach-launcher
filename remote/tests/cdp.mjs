// Minimal Chrome DevTools Protocol harness using Node's built-in WebSocket.
// Used only by offline browser tests; no npm dependencies.

import { spawn } from 'node:child_process';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';

export async function launchChrome({ headless = true, extraArgs = [] } = {}) {
  const userDataDir = fs.mkdtempSync(path.join(os.tmpdir(), 'masach-chrome-'));
  const chromeBin = process.env.CHROME_BIN || 'google-chrome';
  const args = [
    '--no-sandbox',
    '--disable-gpu',
    '--disable-dev-shm-usage',
    '--no-first-run',
    '--no-default-browser-check',
    '--disable-extensions',
    '--disable-background-networking',
    '--disable-component-update',
    '--disable-sync',
    '--metrics-recording-only',
    '--mute-audio',
    '--hide-scrollbars',
    '--remote-debugging-port=0',
    `--user-data-dir=${userDataDir}`,
    ...(headless ? ['--headless=new'] : []),
    ...extraArgs,
    'about:blank',
  ];
  const proc = spawn(chromeBin, args, { stdio: ['ignore', 'ignore', 'pipe'] });
  let stderr = '';
  const wsUrl = await new Promise((resolve, reject) => {
    const timer = setTimeout(() => reject(new Error(`Chrome did not start: ${stderr.slice(-1000)}`)), 20000);
    proc.stderr.on('data', (chunk) => {
      stderr += chunk.toString();
      const match = stderr.match(/DevTools listening on (ws:\/\/[^\s]+)/);
      if (match) {
        clearTimeout(timer);
        resolve(match[1]);
      }
    });
    proc.on('exit', (code) => {
      clearTimeout(timer);
      reject(new Error(`Chrome exited early (${code}): ${stderr.slice(-1000)}`));
    });
  });

  const ws = new WebSocket(wsUrl);
  await new Promise((resolve, reject) => {
    ws.addEventListener('open', resolve);
    ws.addEventListener('error', reject);
  });

  let nextId = 1;
  const pending = new Map();
  const listeners = new Map();
  const errors = [];

  ws.addEventListener('message', (event) => {
    const msg = JSON.parse(event.data);
    if (msg.id && pending.has(msg.id)) {
      const { resolve, reject } = pending.get(msg.id);
      pending.delete(msg.id);
      if (msg.error) reject(new Error(`${msg.error.message} (${msg.error.code})`));
      else resolve(msg.result);
      return;
    }
    if (msg.method) {
      const list = listeners.get(msg.method);
      if (list) for (const fn of list) fn(msg.params || {});
    }
  });

  function send(method, params = {}, sessionId = undefined) {
    const id = nextId++;
    const payload = { id, method, params };
    if (sessionId) payload.sessionId = sessionId;
    return new Promise((resolve, reject) => {
      pending.set(id, { resolve, reject });
      ws.send(JSON.stringify(payload));
    });
  }

  function on(method, fn) {
    if (!listeners.has(method)) listeners.set(method, []);
    listeners.get(method).push(fn);
  }

  async function newPage() {
    const { targetId } = await send('Target.createTarget', { url: 'about:blank' });
    const { sessionId } = await send('Target.attachToTarget', { targetId, flatten: true });
    await send('Page.enable', {}, sessionId);
    await send('Runtime.enable', {}, sessionId);
    await send('Log.enable', {}, sessionId);
    await send('Network.enable', {}, sessionId);
    const pageErrors = [];
    on('Runtime.exceptionThrown', (params) => {
      if (params?.exceptionDetails?.text) pageErrors.push(params.exceptionDetails.text);
    });
    on('Log.entryAdded', (params) => {
      const entry = params?.entry;
      if (entry && entry.level === 'error' && !/Failed to load resource/.test(entry.text || '')) {
        pageErrors.push(entry.text);
      }
    });
    on('Runtime.consoleAPICalled', (params) => {
      if (params?.type === 'error') pageErrors.push('console.error');
      if (params?.type === 'log' || params?.type === 'info' || params?.type === 'debug') {
        // Tests assert the app does not log; flag any console output.
        pageErrors.push(`console.${params.type}`);
      }
    });

    async function evaluate(expression) {
      const result = await send('Runtime.evaluate', {
        expression,
        returnByValue: true,
        awaitPromise: true,
        userGesture: true,
      }, sessionId);
      if (result.exceptionDetails) {
        const desc = result.exceptionDetails.exception?.description
          || result.exceptionDetails.text
          || 'Evaluation failed';
        throw new Error(desc);
      }
      return result.result?.value;
    }

    async function waitFor(expression, { timeout = 7000, interval = 80, label = expression } = {}) {
      const started = Date.now();
      let lastError = null;
      while (Date.now() - started < timeout) {
        try {
          // eslint-disable-next-line no-await-in-loop
          const value = await evaluate(expression);
          if (value) return value;
        } catch (err) {
          lastError = err;
        }
        // eslint-disable-next-line no-await-in-loop
        await new Promise((resolve) => setTimeout(resolve, interval));
      }
      let body = '';
      try { body = await evaluate('document.body ? document.body.innerText.slice(0, 1200) : ""'); } catch { /* ignore */ }
      throw new Error(`waitFor timeout (${label}): ${lastError ? lastError.message : ''}\nBODY:\n${body}`);
    }

    async function navigate(url) {
      await send('Page.navigate', { url }, sessionId);
      await waitFor('document.readyState === "complete"', { timeout: 10000, label: 'page load' });
    }

    async function setViewport(width, height, { mobile = false } = {}) {
      await send('Emulation.setDeviceMetricsOverride', {
        width,
        height,
        deviceScaleFactor: 1,
        mobile,
      }, sessionId);
    }

    async function screenshot(filePath, { fullPage = false } = {}) {
      const params = { format: 'png', fromSurface: true };
      if (fullPage) {
        const metrics = await send('Page.getLayoutMetrics', {}, sessionId);
        const size = metrics.cssContentSize || metrics.contentSize;
        params.captureBeyondViewport = true;
        params.clip = { x: 0, y: 0, width: Math.ceil(size.width), height: Math.ceil(size.height), scale: 1 };
      }
      const { data } = await send('Page.captureScreenshot', params, sessionId);
      fs.mkdirSync(path.dirname(filePath), { recursive: true });
      fs.writeFileSync(filePath, Buffer.from(data, 'base64'));
    }

    async function click(selector) {
      return evaluate(`(() => { const el = document.querySelector(${JSON.stringify(selector)}); if (!el) throw new Error('missing '+${JSON.stringify(selector)}); if (el.disabled) throw new Error('disabled '+${JSON.stringify(selector)}); el.click(); return true; })()`);
    }

    async function fill(selector, value) {
      return evaluate(`(() => { const el = document.querySelector(${JSON.stringify(selector)}); if (!el) throw new Error('missing '+${JSON.stringify(selector)}); el.focus(); el.value = ${JSON.stringify(value)}; el.dispatchEvent(new Event('input', { bubbles: true })); return el.value; })()`);
    }

    return {
      evaluate, waitFor, navigate, setViewport, screenshot, click, fill,
      errors: pageErrors, send,
    };
  }

  return {
    process: proc,
    send,
    newPage,
    errors,
    async close() {
      try { await send('Browser.close'); } catch { /* ignore */ }
      try { ws.close(); } catch { /* ignore */ }
      try { proc.kill('SIGKILL'); } catch { /* ignore */ }
      try { fs.rmSync(userDataDir, { recursive: true, force: true }); } catch { /* ignore */ }
    },
  };
}
