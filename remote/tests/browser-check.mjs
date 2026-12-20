// Offline synthetic API + real DOM test in headless Chrome.
// Run: node tests/browser-check.mjs
// Optional: MASACH_QA_DIR=/tmp/... writes screenshots for local visual review.

import assert from 'node:assert/strict';
import fs from 'node:fs';
import path from 'node:path';
import { startSyntheticHub } from './synthetic-hub.mjs';
import { launchChrome } from './cdp.mjs';

const QA_DIR = process.env.MASACH_QA_DIR || null;
let stepCount = 0;

async function step(name, fn) {
  const started = Date.now();
  try {
    await fn();
    stepCount += 1;
    console.log(`ok ${stepCount} - ${name} (${Date.now() - started}ms)`);
    if (QA_DIR && globalThis.qaPage) {
      const qp = globalThis.qaPage;
      const base = path.join(QA_DIR, `step-${String(stepCount).padStart(2, '0')}`);
      await qp.evaluate('window.scrollTo(0, 0)');
      await qp.screenshot(`${base}-top.png`).catch(() => {});
      await qp.evaluate('window.scrollTo(0, document.documentElement.scrollHeight)');
      await qp.screenshot(`${base}-end.png`).catch(() => {});
      await qp.evaluate('window.scrollTo(0, 0)');
    }
  } catch (err) {
    console.error(`not ok - ${name}`);
    throw err;
  }
}

async function waitForNode(fn, label = 'node state', timeout = 5000) {
  const started = Date.now();
  while (Date.now() - started < timeout) {
    if (fn()) return;
    await new Promise((resolve) => setTimeout(resolve, 60));
  }
  throw new Error(`Node wait timeout: ${label}`);
}

async function main() {
  const hub = await startSyntheticHub();
  const chrome = await launchChrome();
  let page;
  try {
    page = await chrome.newPage();
    globalThis.qaPage = page;
    await page.setViewport(390, 844, { mobile: true });
    await page.navigate(`${hub.url}/`);
    await page.waitFor('document.querySelector("[data-gate=pair-form]") !== null', { label: 'pair gate' });

    await step('pair gate is Hebrew RTL, same-origin, no stored secrets, large targets', async () => {
      const info = await page.evaluate(`(() => {
        const buttons = [...document.querySelectorAll('button, input, .input')].filter((el) => !el.hidden && el.offsetParent !== null);
        const heights = buttons.map((el) => el.getBoundingClientRect().height);
        const resources = performance.getEntriesByType('resource').map((r) => r.name);
        return {
          lang: document.documentElement.lang,
          dir: document.documentElement.dir,
          h1: document.querySelector('h1').textContent.trim(),
          title: document.title,
          cookie: document.cookie,
          storage: Object.keys(localStorage),
          minHeight: Math.min(...heights),
          resources,
          scripts: [...document.scripts].map((s) => s.src),
          overflow: document.documentElement.scrollWidth > window.innerWidth + 1,
        };
      })()`);
      assert.equal(info.lang, 'he');
      assert.equal(info.dir, 'rtl');
      assert.equal(info.h1, 'חיבור לטלוויזיה');
      assert.match(info.title, /מסך/);
      assert.equal(info.cookie, '');
      assert.deepEqual(info.storage, []);
      assert.ok(info.minHeight >= 43.5, `min target height ${info.minHeight}`);
      assert.equal(info.overflow, false);
      for (const res of info.resources) assert.ok(res.startsWith(hub.url), `external resource: ${res}`);
      for (const src of info.scripts) assert.ok(src.startsWith(hub.url), `external script: ${src}`);
      assert.equal(hub.control.requests.some((r) => r.path.includes('tv')), false);
    });

    if (QA_DIR) await page.screenshot(path.join(QA_DIR, '01-pair-390.png'));

    await step('invalid pairing code is rejected locally without request or echo', async () => {
      await page.fill('#pair-code-input', '1234');
      await page.click('button[type=submit]');
      await page.waitFor('document.querySelector(".feedback--error") !== null', { label: 'code error' });
      const err = await page.evaluate('document.querySelector(".feedback--error").textContent');
      assert.match(err, /8 ספרות/);
      assert.equal(err.includes('1234'), false);
      assert.equal(hub.control.requests.some((r) => r.path === '/v1/pairings/claim'), false);
    });

    await step('wrong 8-digit code shows generic pairing error, never echoes code', async () => {
      await page.fill('#pair-code-input', '99999999');
      await page.click('button[type=submit]');
      await page.waitFor('document.querySelector(".feedback--error") && document.querySelector(".feedback--error").textContent.includes("הצימוד נכשל")', { label: 'pair failed' });
      const feedback = await page.evaluate('document.querySelector(".feedback--error").textContent');
      assert.equal(feedback.includes('99999999'), false);
      const log = hub.control.requests.find((r) => r.path === '/v1/pairings/claim');
      assert.equal(log.status, 400);
    });

    await step('browser pairing sends proof and waits for the TV decision', async () => {
      await page.fill('#pair-code-input', '48291357');
      await page.click('button[type=submit]');
      await page.waitFor('document.querySelector("[data-gate=pair-pending]") !== null', { label: 'pending gate' });
      const claim = hub.control.lastClaim;
      assert.ok(claim);
      assert.equal(claim.status, 'pending_physical_approval');
      const pendingView = await page.evaluate(`(() => ({
        text: document.body.textContent,
        html: document.body.innerHTML,
      }))()`);
      assert.equal(pendingView.text.includes('48291357'), false);
      assert.equal(pendingView.html.includes(claim.pollSecret), false);
      await waitForNode(() => hub.control.requests.some((r) => r.path.endsWith('/status')));
      assert.equal(hub.control.hasDecisionPathBeenCalled(), false);
      const paths = hub.control.requests.map((r) => r.path);
      assert.ok(paths.some((p) => p.startsWith('/v1/pairings/challenges')));
      assert.ok(paths.some((p) => p === '/v1/pairings/claim'));
      assert.ok(paths.some((p) => p.endsWith('/status')));
      assert.equal(paths.some((p) => p.includes('/v1/tv')), false);
      if (QA_DIR) await page.screenshot(path.join(QA_DIR, '02-pair-pending-390.png'));
      hub.control.approveLatestClaim();
    });

    await step('physical approval yields session, rooms picker with two rooms and clear active state', async () => {
      await page.waitFor('document.querySelector("[data-screen=rooms]") !== null', { timeout: 10000, label: 'rooms screen' });
      await page.waitFor('document.querySelectorAll(".room-card").length === 2');
      assert.equal(await page.evaluate('location.pathname'), '/');
      const rooms = await page.evaluate(`(() => ({
        cards: [...document.querySelectorAll('.room-card')].map((c) => ({
          name: c.querySelector('.room-card__name').textContent.trim(),
          active: c.getAttribute('data-active'),
          current: c.getAttribute('aria-current'),
          height: c.getBoundingClientRect().height,
        })),
        storage: Object.keys(localStorage),
        cookie: document.cookie,
      }))()`);
      assert.equal(rooms.cards.length, 2);
      assert.deepEqual(rooms.cards.map((c) => c.name).sort(), ['חדר שינה', 'סלון'].sort());
      assert.ok(rooms.cards.every((c) => c.active === 'false' && c.current === null));
      assert.ok(rooms.cards.every((c) => c.height >= 44));
      assert.deepEqual(rooms.storage, []);
      assert.equal(rooms.cookie, '');
    });

    await step('room selection sets unmistakable active marker; profile hides hidden app', async () => {
      await page.click('[data-device-id="dev_synthetic_living"]');
      await page.waitFor('document.querySelector("[data-screen=remote]") !== null');
      await page.waitFor('document.querySelector("[data-slot=room-status]")?.getAttribute("data-status-kind") === "active"');
      await page.waitFor('document.querySelector("[data-package-id]") !== null');
      const view = await page.evaluate(`(() => ({
        h1: document.querySelector('h1').textContent.trim(),
        apps: [...new Set([...document.querySelectorAll('[data-package-id]')].map((b) => b.getAttribute('data-package-id')))],
        dpadEnabled: [...document.querySelectorAll('.dpad-btn, [data-command=back]')].every((b) => !b.disabled),
        linkDisabled: document.querySelector('#link-send-btn').disabled,
        linkValue: document.querySelector('#link-input').value,
        activeText: document.querySelector('.room-heading').textContent,
      }))()`);
      assert.equal(view.h1, 'סלון');
      // 2.0 wheel layout: preview, link and typing live behind "more".
      assert.ok(await page.evaluate('document.querySelector("[data-slot=home-preview] #screenshot-request-btn").offsetWidth > 0'));
      assert.deepEqual(view.apps, [
        'com.example.synthetic.settings',
        'com.example.synthetic.player',
        'com.example.synthetic.gallery',
      ]);
      assert.equal(view.dpadEnabled, true);
      assert.equal(view.linkDisabled, false);
      assert.equal(view.linkValue, '');
      assert.match(view.activeText, /סלון/);
      if (QA_DIR) await page.screenshot(path.join(QA_DIR, '03-room-owner-390.png'));
    });

    await step('accessible D-pad keeps physical left/right in RTL and ignores key repeat', async () => {
      const geometry = await page.evaluate(`(() => {
        const rect = (cmd) => {
          const el = document.querySelector('[data-command="' + cmd + '"]');
          const r = el.getBoundingClientRect();
          return { x: r.x + r.width / 2, y: r.y + r.height / 2, w: r.width, h: r.height, label: el.getAttribute('aria-label') };
        };
        const left = rect('nav.left');
        const right = rect('nav.right');
        const up = rect('nav.up');
        const down = rect('nav.down');
        const center = rect('select');
        const ev = new KeyboardEvent('keydown', { key: 'Enter', repeat: true, bubbles: true, cancelable: true });
        const btn = document.querySelector('[data-command="nav.left"]');
        btn.focus();
        const dispatchResult = btn.dispatchEvent(ev);
        return { left, right, up, down, center, repeatPrevented: ev.defaultPrevented, dispatchResult };
      })()`);
      assert.ok(geometry.left.x < geometry.center.x && geometry.center.x < geometry.right.x);
      assert.ok(geometry.up.y < geometry.center.y && geometry.center.y < geometry.down.y);
      assert.equal(geometry.left.label, 'שמאלה');
      assert.equal(geometry.right.label, 'ימינה');
      assert.ok(geometry.left.w >= 44 && geometry.left.h >= 44);
      assert.equal(geometry.repeatPrevented, true);
    });

    await step('D-pad command uses closed action, CSRF, Origin, cookie and reaches applied', async () => {
      await page.click('[data-command="nav.left"]');
      await waitForNode(() => hub.control.lastCommand()?.status === 'applied', 'nav command applied');
      const cmd = hub.control.lastCommand();
      assert.equal(cmd.action, 'nav.left');
      assert.deepEqual(cmd.params, {});
      assert.match(cmd.requestId, /^[A-Za-z0-9][A-Za-z0-9._-]{7,127}$/);
      const req = hub.control.requests.find((r) => r.path === '/v1/devices/dev_synthetic_living/commands' && r.method === 'POST' && r.status === 202);
      assert.ok(req);
      assert.equal(req.origin, hub.url);
      assert.equal(req.csrfPresent, true);
      assert.equal(req.cookiePresent, true);
    });

    await step('invalid private link is blocked client-side without a command or URL echo', async () => {
      await page.fill('#link-input', 'https://192.168.1.10/video.mp4');
      await page.click('#link-send-btn');
      await page.waitFor('document.querySelector("[data-slot=link-feedback] .feedback--error") !== null');
      const feedback = await page.evaluate('document.querySelector("[data-slot=link-feedback]").textContent');
      assert.match(feedback, /פרטית/);
      assert.equal(feedback.includes('192.168.1.10'), false);
      assert.equal(hub.control.commands().length, 1);
      assert.equal(await page.evaluate('document.querySelector("#link-input").value'), 'https://192.168.1.10/video.mp4');
    });

    await step('manual paste sends openLink with selected mode, honest player outcome, clears draft', async () => {
      await page.fill('#link-input', 'https://media.example.com/videos/synthetic.mp4');
      await page.evaluate(`(() => { const r = document.querySelector('input[name="link-mode"][value="player"]'); r.click(); })()`);
      await page.click('#link-send-btn');
      await waitForNode(() => hub.control.lastCommand()?.status === 'applied' && hub.control.lastCommand()?.action === 'openLink', 'openLink applied');
      const cmd = hub.control.lastCommand();
      assert.equal(cmd.action, 'openLink');
      assert.deepEqual(cmd.params, { url: 'https://media.example.com/videos/synthetic.mp4', openMode: 'player' });
      await page.waitFor('document.querySelector("[data-slot=link-feedback]").textContent.includes("הנגן המובנה נפתח")');
      const state = await page.evaluate(`(() => ({
        feedback: document.querySelector('[data-slot=link-feedback]').textContent,
        input: document.querySelector('#link-input').value,
        status: document.querySelector('[data-slot=room-status]').getAttribute('data-status-kind'),
        playbackClaim: document.body.textContent.includes('מתנגן בנגן המובנה'),
      }))()`);
      assert.equal(state.feedback.includes('media.example.com'), false);
      assert.equal(state.input, '');
      assert.equal(state.status, 'active');
      assert.equal(state.playbackClaim, false);
    });

    await step('pending external-browser link reports waiting, then handoff and paused state', async () => {
      hub.control.holdNextCommand();
      await page.fill('#link-input', 'https://www.example.org/watch?v=synthetic123');
      await page.evaluate(`(() => { const r = document.querySelector('input[name="link-mode"][value="browser"]'); r.click(); })()`);
      await page.click('#link-send-btn');
      await waitForNode(() => hub.control.lastCommand()?.status === 'pending', 'held command');
      await page.waitFor('document.querySelector("[data-slot=link-feedback]").textContent.includes("ממתין")');
      const waiting = await page.evaluate('document.querySelector("[data-slot=link-feedback]").textContent');
      assert.equal(waiting.includes('example.org'), false);
      const pendingCommand = hub.control.lastCommand();
      hub.control.completeCommand(pendingCommand.requestId);
      await page.waitFor('document.querySelector("[data-slot=link-feedback]").textContent.includes("דפדפן החיצוני")', { timeout: 8000 });
      await page.waitFor('document.querySelector("[data-slot=room-status]").getAttribute("data-status-kind") === "paused"', { timeout: 8000 });
      const view = await page.evaluate(`(() => ({
        feedback: document.querySelector('[data-slot=link-feedback]').textContent,
        statusText: document.querySelector('[data-slot=room-status]').textContent,
        dpadDisabled: [...document.querySelectorAll('.dpad-btn, [data-command=back]')].every((b) => b.disabled),
        linkDisabled: document.querySelector('#link-send-btn').disabled,
      }))()`);
      assert.match(view.feedback, /הדפדפן אינו נשלט/);
      assert.match(view.statusText, /השליטה הושהתה/);
      assert.equal(view.dpadDisabled, true);
      assert.equal(view.linkDisabled, true);
    });

    await step('Home-on-TV refresh restores active state; app launch uses approved package and pauses', async () => {
      hub.control.restoreHome('dev_synthetic_living');
      await page.evaluate('document.dispatchEvent(new Event("visibilitychange"))');
      await page.waitFor('document.querySelector("[data-slot=room-status]").getAttribute("data-status-kind") === "active"', { timeout: 8000 });
      await page.click('[data-package-id="com.example.synthetic.settings"]');
      await waitForNode(() => hub.control.lastCommand()?.action === 'openApp' && hub.control.lastCommand()?.status === 'applied', 'openApp applied');
      const cmd = hub.control.lastCommand();
      assert.deepEqual(cmd.params, { packageId: 'com.example.synthetic.settings' });
      await page.waitFor('document.querySelector("[data-slot=apps-feedback]").textContent.includes("היישום נפתח")');
      await page.waitFor('document.querySelector("[data-slot=room-status]").getAttribute("data-status-kind") === "paused"', { timeout: 8000 });
    });

    await step('paired TV returns Home before launching another visible app', async () => {
      const tv = hub.control.state.devices.dev_synthetic_living;
      tv.pairedHome = true;
      tv.state.foreground = 'external_app';
      tv.state.remote = { status: 'active', acceptingCommands: true, reason: null };
      await page.evaluate('document.dispatchEvent(new Event("visibilitychange"))');
      await page.waitFor('document.querySelector("[data-action=go-home]") && !document.querySelector(".app-btn").disabled');
      await page.waitFor('document.querySelectorAll(".volume-row [data-action=volume]").length === 3', { timeout: 8000 });
      await page.waitFor('!document.querySelector("[data-volume=up]").disabled', { timeout: 8000 });
      await page.click('[data-volume=up]');
      await page.click('[data-volume=mute]');
      await waitForNode(() => (hub.control.state.volumeKeys || []).join() === 'up,mute', 'volume keys sent');
      assert.ok(await page.evaluate('document.querySelector(".app-btn__icon")?.src.startsWith("data:image/png")'));
      await page.click('[data-package-id="com.example.synthetic.gallery"]');
      await waitForNode(() => hub.control.lastCommand()?.params?.packageId === 'com.example.synthetic.gallery'
        && hub.control.lastCommand()?.status === 'applied', 'switch apps via Home');
      delete tv.pairedHome;
    });

    await step('stopPlayback is available while paused only for built-in playing state', async () => {
      hub.control.setPlaying('dev_synthetic_living');
      await page.evaluate('document.dispatchEvent(new Event("visibilitychange"))');
      await page.waitFor('document.querySelector("[data-action=stop-playback]") !== null', { timeout: 8000 });
      const statusText = await page.evaluate('document.querySelector("[data-slot=room-status]").textContent');
      assert.match(statusText, /מתנגן בנגן המובנה/);
      await page.click('[data-action=stop-playback]');
      await waitForNode(() => hub.control.lastCommand()?.action === 'stopPlayback' && hub.control.lastCommand()?.status === 'applied', 'stop applied');
      await page.waitFor('document.querySelector("[data-slot=remote-feedback]").textContent.includes("הניגון נעצר")');
      hub.control.restoreHome('dev_synthetic_living');
      await page.evaluate('document.dispatchEvent(new Event("visibilitychange"))');
      await page.waitFor('document.querySelector("[data-slot=room-status]").getAttribute("data-status-kind") === "active"', { timeout: 8000 });
    });

    await step('offline paired owner can wake from room card without re-pairing', async () => {
      const tv = hub.control.state.devices.dev_synthetic_living;
      tv.pairedHome = true;
      tv.availability = 'unavailable';
      tv.state = null;
      await page.click('[data-action=switch-room]');
      await page.evaluate('document.dispatchEvent(new Event("visibilitychange"))');
      await page.waitFor('document.querySelector("[data-wake=true]")');
      await page.click('[data-wake=true]');
      await page.waitFor('document.querySelector("[data-slot=room-status]")?.dataset.statusKind === "active" && !document.querySelector(".app-btn")?.disabled');
      assert.equal(tv.availability, 'online');
      delete tv.pairedHome;
    });

    await step('switching room clears link draft and prior room data; active marker persists', async () => {
      await page.fill('#link-input', 'https://example.com/draft');
      await page.click('[data-action=switch-room]');
      await page.waitFor('document.querySelector("[data-screen=rooms]") !== null');
      const rooms = await page.evaluate(`(() => [...document.querySelectorAll('.room-card')].map((c) => ({
        id: c.getAttribute('data-device-id'), active: c.getAttribute('data-active'), current: c.getAttribute('aria-current'),
        flag: c.querySelector('.active-flag')?.textContent.trim() || null,
      })))()`);
      assert.equal(rooms.filter((r) => r.active === 'true').length, 1);
      assert.equal(rooms.find((r) => r.active === 'true').id, 'dev_synthetic_living');
      assert.equal(rooms.find((r) => r.active === 'true').flag, 'החדר הפעיל');
      assert.equal(rooms.find((r) => r.active === 'true').current, 'true');
      await page.click('[data-device-id="dev_synthetic_bedroom"]');
      await page.waitFor('document.querySelector("[data-screen=remote]")');
      await page.waitFor('document.querySelector("h1").textContent.trim() === "חדר שינה"');
      await page.waitFor('document.querySelector("[data-package-id]") !== null');
      const view = await page.evaluate(`(() => ({
        h1: document.querySelector('h1').textContent.trim(),
        linkValue: document.querySelector('#link-input').value,
        linkFeedback: document.querySelector('[data-slot=link-feedback]').textContent,
        apps: [...new Set([...document.querySelectorAll('[data-package-id]')].map((b) => b.getAttribute('data-package-id')))],
      }))()`);
      assert.equal(view.h1, 'חדר שינה');
      assert.equal(view.linkValue, '');
      assert.equal(view.linkFeedback.trim(), '');
      assert.deepEqual(view.apps, ['com.example.synthetic.maps', 'com.example.synthetic.music']);
    });

    await step('rejected and unknown commands show honest outcomes with no automatic retry', async () => {
      const postCount = () => hub.control.requests.filter((r) => r.method === 'POST' && r.path === '/v1/devices/dev_synthetic_bedroom/commands' && r.status === 202).length;
      const before = postCount();
      hub.control.rejectNextCommand('approval_modal_active');
      await page.click('[data-command="select"]');
      await waitForNode(() => hub.control.lastCommand()?.status === 'rejected', 'rejected command');
      await page.waitFor('document.querySelector("[data-slot=remote-feedback]").textContent.includes("חלון אישור פתוח")');
      assert.equal(postCount(), before + 1);
      assert.equal(hub.control.lastCommand().action, 'select');

      const beforeUnknown = postCount();
      hub.control.unknownNextCommand();
      await page.click('[data-command="nav.down"]');
      await waitForNode(() => hub.control.lastCommand()?.status === 'unknown', 'unknown command');
      await page.waitFor('document.querySelector("[data-slot=remote-feedback]").textContent.includes("לא התקבל אישור")');
      await new Promise((resolve) => setTimeout(resolve, 600));
      assert.equal(postCount(), beforeUnknown + 1, 'unknown must not trigger automatic retry');
      assert.equal(hub.control.lastCommand().action, 'nav.down');
    });

    await step('English toggle updates document language/direction and all tabs', async () => {
      await page.click('[data-action=switch-lang]');
      await page.waitFor('document.documentElement.lang === "en"');
      const info = await page.evaluate(`(() => ({
        lang: document.documentElement.lang, dir: document.documentElement.dir,
        tabs: [...document.querySelectorAll('.tab')].map((t) => t.textContent.trim()),
        send: document.querySelector('#link-send-btn').textContent,
        storage: Object.keys(localStorage),
      }))()`);
      assert.equal(info.lang, 'en');
      assert.equal(info.dir, 'ltr');
      assert.deepEqual(info.tabs, ['Remote', 'Edit', 'Updates', 'Access']);
      assert.equal(info.send.trim(), 'Send to חדר שינה');
      assert.deepEqual(info.storage, ['masach.lang']);
      await page.click('[data-action=switch-lang]');
      await page.waitFor('document.documentElement.lang === "he"');
    });

    await step('owner updates screen: mode, check, download are requests only, no install action', async () => {
      await page.click('[data-action=nav-updates]');
      await page.waitFor('document.querySelector("[data-testid=updates-panel]") !== null', { timeout: 8000 });
      await page.waitFor('document.querySelector("[data-testid=updates-panel]").textContent.includes("1.2.0")', { timeout: 8000 });
      const initial = await page.evaluate(`(() => ({
        text: document.querySelector('[data-testid=updates-panel]').textContent,
        buttons: [...document.querySelectorAll('button')].map((b) => b.textContent.trim()),
        installAction: document.querySelector('[data-update-action=install]') !== null,
      }))()`);
      assert.match(initial.text, /1\.1\.0/);
      assert.match(initial.text, /1\.2\.0/);
      assert.match(initial.text, /tv-v1\.2\.0/);
      assert.match(initial.text, /לא מאומת/);
      assert.equal(initial.text.includes('מאומת מול דיווח הטלוויזיה'), false);
      assert.equal(initial.installAction, false);
      assert.equal(initial.buttons.some((b) => /התקן|install/i.test(b)), false);

      await page.evaluate(`(() => { document.querySelector('input[name="update-mode"][value="check_auto_download"]').click(); })()`);
      await waitForNode(() => hub.control.lastUpdateCommand()?.action === 'setMode' && hub.control.lastUpdateCommand()?.mode === 'check_auto_download', 'setMode command');
      await waitForNode(() => hub.control.state.updates.dev_synthetic_bedroom.state.autoUpdate.mode === 'check_auto_download', 'server mode');
      await page.waitFor('document.querySelector("[data-slot=updates-feedback]").textContent.includes("אינו אישור שהעדכון הושלם")', { timeout: 8000 });
      await page.waitFor('document.querySelector(\'input[name="update-mode"][value="check_auto_download"]\').checked === true', { timeout: 8000 });

      await page.click('[data-update-action=check]');
      await waitForNode(() => hub.control.lastUpdateCommand()?.action === 'check', 'check command');
      await page.waitFor('document.querySelector("[data-slot=updates-feedback]").textContent.includes("אינו אישור שהעדכון הושלם")', { timeout: 8000 });

      await page.click('[data-update-action=requestDownload]');
      await waitForNode(() => hub.control.lastUpdateCommand()?.action === 'requestDownload', 'download command');
      await page.waitFor('document.querySelector("[data-slot=updates-feedback]").textContent.includes("אינו אישור שהעדכון הושלם")', { timeout: 8000 });
      await waitForNode(() => hub.control.state.updates.dev_synthetic_bedroom.state.download.status === 'downloading', 'download status');
      await page.waitFor('document.querySelector("[data-testid=updates-panel]").textContent.includes("בהורדה")', { timeout: 8000 });
      const updateReq = hub.control.requests.find((r) => r.path === '/v1/devices/dev_synthetic_bedroom/updates/commands' && r.method === 'POST' && r.status === 202);
      assert.ok(updateReq);
      assert.equal(updateReq.origin, hub.url);
      assert.equal(updateReq.csrfPresent, true);
    });

    await step('offline/stale update state never shows verified or up-to-date claims', async () => {
      hub.control.setScenarioOfflineUpdateUnavailable();
      await page.evaluate('document.dispatchEvent(new Event("visibilitychange"))');
      await page.waitFor('document.querySelector("[data-testid=updates-panel]").textContent.includes("הנתונים אינם מעודכנים")', { timeout: 8000 });
      const text = await page.evaluate('document.querySelector("[data-testid=updates-panel]").textContent');
      assert.match(text, /לא מאומת — אין דיווח חי/);
      assert.equal(text.includes('מאומת מול דיווח הטלוויזיה'), false);
      assert.equal(text.includes('מעודכן'), false);
      assert.equal(await page.evaluate('document.querySelector("[data-update-action=check]").disabled'), true);
    });

    await step('owner grants list and revocation use DELETE with CSRF and confirmation dialog', async () => {
      await page.click('[data-action=switch-room]');
      await page.waitFor('document.querySelector("[data-screen=rooms]") !== null');
      await page.click('[data-device-id="dev_synthetic_living"]');
      await page.waitFor('document.querySelector("[data-screen=remote]")');
      await page.click('[data-action=nav-trust]');
      await page.waitFor('document.querySelector("[data-testid=trust-panel]") !== null');
      await page.waitFor('document.querySelectorAll(".grant-card").length >= 3', { timeout: 8000 });
      const before = await page.evaluate('document.querySelectorAll(".grant-card").length');
      assert.equal(before, 3);
      await page.evaluate(`(() => {
        const card = document.querySelector('.grant-card[data-grant-id="grant_syn_family_a"]');
        const btn = card.querySelector('[data-action="grant-revoke"]');
        btn.click();
      })()`);
      await page.waitFor('document.querySelector("#confirm-dialog[open]") !== null');
      const dialogText = await page.evaluate('document.querySelector("#confirm-dialog").textContent');
      assert.match(dialogText, /לבטל את ההרשאה/);
      await page.click('#confirm-ok');
      await waitForNode(() => hub.control.state.grantsCatalog.dev_synthetic_living.find((g) => g.grantId === 'grant_syn_family_a')?.status === 'revoked', 'revoked on server');
      await page.waitFor('document.querySelector("[data-slot=trust-feedback]").textContent.includes("ההרשאה בוטלה")', { timeout: 8000 });
      const revReq = hub.control.requests.find((r) => r.method === 'DELETE' && r.path === '/v1/devices/dev_synthetic_living/grants/grant_syn_family_a');
      assert.ok(revReq);
      assert.equal(revReq.status, 200);
      assert.equal(revReq.csrfPresent, true);
      assert.equal(revReq.origin, hub.url);
      await page.waitFor('document.querySelector(\'.grant-card[data-grant-id="grant_syn_family_a"]\').textContent.includes("בוטלה")', { timeout: 8000 });
      assert.equal(await page.evaluate('document.querySelector(\'.grant-card[data-grant-id="grant_syn_family_a"] [data-action="grant-revoke"]\') === null'), true);
    });

    await step('layout stays within viewport and targets stay >=44px at 390/768/1280/1920', async () => {
      for (const [width, height] of [[390, 844], [768, 1024], [1280, 900], [1920, 1080]]) {
        // eslint-disable-next-line no-await-in-loop
        await page.setViewport(width, height, { mobile: width <= 390 });
        // eslint-disable-next-line no-await-in-loop
        const check = await page.evaluate(`(() => {
          const els = [...document.querySelectorAll('button, input, .segment, .mode-option, .room-card, .app-btn')]
            .filter((el) => el.offsetParent !== null && !el.hidden);
          const small = els.map((el) => ({ tag: el.tagName, cls: el.className, h: el.getBoundingClientRect().height, w: el.getBoundingClientRect().width }))
            .filter((r) => r.h < 43.5 || r.w < 43.5);
          return {
            overflow: document.documentElement.scrollWidth > window.innerWidth + 1,
            small,
            scrollWidth: document.documentElement.scrollWidth,
            innerWidth: window.innerWidth,
          };
        })()`);
        assert.equal(check.overflow, false, `overflow at ${width}: ${check.scrollWidth} > ${check.innerWidth}`);
        assert.deepEqual(check.small, [], `small targets at ${width}`);
        if (QA_DIR && width === 390) await page.screenshot(path.join(QA_DIR, '04-trust-390.png'));
        if (QA_DIR && width === 1280) await page.screenshot(path.join(QA_DIR, '05-trust-1280.png'));
      }
      await page.setViewport(390, 844, { mobile: true });
    });

    await step('logout ends only the current session and clears local state', async () => {
      const grantDeletesBefore = hub.control.requests.filter((r) => r.method === 'DELETE' && r.path.includes('/grants/')).length;
      await page.click('footer details summary');
      await page.click('[data-action=logout]');
      await page.waitFor('document.querySelector("#confirm-dialog[open]") !== null');
      const text = await page.evaluate('document.querySelector("#confirm-dialog").textContent');
      assert.match(text, /לנתק את השלט/);
      assert.match(text, /להישאר מחוברים/);
      await page.click('#confirm-ok');
      await page.waitFor('document.querySelector("[data-gate=pair-form]") !== null', { timeout: 10000 });
      const notice = await page.evaluate('document.querySelector("[data-gate=pair-form]").textContent');
      assert.match(notice, /התנתקת/);
      const logoutReq = hub.control.requests.find((r) => r.method === 'DELETE' && r.path === '/v1/session');
      assert.ok(logoutReq, 'missing DELETE /v1/session');
      assert.equal(logoutReq.status, 200);
      assert.equal(logoutReq.csrfPresent, true);
      assert.equal(logoutReq.origin, hub.url);
      const grantDeletes = hub.control.requests.filter((r) => r.method === 'DELETE' && r.path.includes('/grants/'));
      assert.equal(grantDeletes.length, grantDeletesBefore, 'logout must not revoke grants');
      assert.equal(await page.evaluate('document.querySelector("[data-screen=rooms]") === null'), true);
      assert.equal(await page.evaluate('document.querySelector("[data-screen=remote]") === null'), true);
    });

    await step('family remote: visible apps only, no updates/link, explicit server logout', async () => {
      hub.control.reset();
      await page.navigate(`${hub.url}/`);
      await page.waitFor('document.querySelector("[data-gate=pair-form]") !== null');
      await page.fill('#pair-code-input', '11112222');
      await page.click('button[type=submit]');
      await page.waitFor('document.querySelector("[data-gate=pair-pending]") !== null');
      hub.control.approveLatestClaim();
      await page.waitFor('document.querySelector("[data-screen=rooms]") !== null', { timeout: 10000 });
      await page.waitFor('document.querySelectorAll(".room-card").length === 1');
      const rooms = await page.evaluate(`(() => [...document.querySelectorAll('.room-card')].map((c) => c.textContent))()`);
      assert.equal(rooms.length, 1);
      assert.match(rooms[0], /חדר שינה/);
      assert.match(rooms[0], /שלט משפחתי/);
      await page.click('[data-device-id="dev_synthetic_bedroom"]');
      await page.waitFor('document.querySelector("[data-screen=remote]") !== null');
      await page.waitFor('document.querySelector("[data-package-id]") !== null');
      const view = await page.evaluate(`(() => ({
        tabs: [...document.querySelectorAll('.tab')].map((t) => t.textContent.trim()),
        linkDisabled: document.querySelector('#link-input').disabled,
        sendDisabled: document.querySelector('#link-send-btn').disabled,
        intro: document.querySelector('.link-card').textContent,
        apps: [...new Set([...document.querySelectorAll('[data-package-id]')].map((b) => b.textContent.trim()))],
      }))()`);
      assert.deepEqual(view.tabs, ['שלט', 'מכשירים']);
      assert.equal(view.linkDisabled, true);
      assert.equal(view.sendDisabled, true);
      assert.match(view.intro, /אינה זמינה בשלט משפחתי/);
      assert.equal(view.apps.length, 2);
      assert.equal(view.apps.some((label) => label.includes('מפות')), true);
      assert.equal(view.apps.some((label) => label.includes('מוזיקה')), true);
      await page.click('[data-action=nav-trust]');
      await page.waitFor('document.querySelector("[data-testid=trust-panel]") !== null');
      const trust = await page.evaluate('document.querySelector("[data-testid=trust-panel]").textContent');
      assert.match(trust, /רק בעל החדר יכול/);
      assert.equal(await page.evaluate('document.querySelectorAll(".grant-card").length'), 0);
      const deletesBefore = hub.control.requests.filter((r) => r.method === 'DELETE').length;
      await page.click('footer details summary');
      await page.click('[data-action=logout]');
      await page.waitFor('document.querySelector("#confirm-dialog[open]") !== null');
      const dialog = await page.evaluate('document.querySelector("#confirm-dialog").textContent');
      assert.match(dialog, /לנתק את השלט/);
      assert.match(dialog, /לסרוק קוד חדש/);
      await page.click('#confirm-ok');
      await page.waitFor('document.querySelector("[data-gate=pair-form]") !== null', { timeout: 10000 });
      const loggedOut = await page.evaluate('document.querySelector("[data-gate=pair-form]").textContent');
      assert.match(loggedOut, /התנתקת/);
      const newDeletes = hub.control.requests.filter((r) => r.method === 'DELETE').slice(deletesBefore);
      assert.equal(newDeletes.length, 1);
      assert.equal(newDeletes[0].path, '/v1/session');
      assert.equal(newDeletes[0].status, 200);
      assert.equal(newDeletes[0].csrfPresent, true);
      assert.equal(newDeletes[0].origin, hub.url);
    });

    await step('guest share: no app list or D-pad, pending physical approval, single-item exhaustion', async () => {
      hub.control.reset();
      await page.navigate(`${hub.url}/`);
      await page.waitFor('document.querySelector("[data-gate=pair-form]") !== null');
      await page.fill('#pair-code-input', '33334444');
      await page.click('button[type=submit]');
      await page.waitFor('document.querySelector("[data-gate=pair-pending]") !== null');
      hub.control.approveLatestClaim();
      await page.waitFor('document.querySelector("[data-screen=rooms]") !== null', { timeout: 10000 });
      await page.waitFor('document.querySelectorAll(".room-card").length === 1');
      const rooms = await page.evaluate('document.querySelector(".room-card").textContent');
      assert.match(rooms, /גישת אורח/);
      assert.match(rooms, /סלון/);
      await page.click('[data-device-id="dev_synthetic_living"]');
      await page.waitFor('document.querySelector("[data-screen=remote]") !== null');
      const guestView = await page.evaluate(`(() => ({
        dpad: document.querySelectorAll('[data-command]').length,
        tabs: document.querySelectorAll('.tab').length,
        inputDisabled: document.querySelector('#link-input').disabled,
        intro: document.querySelector('.link-card').textContent,
        status: document.querySelector('[data-slot=room-status]').textContent,
      }))()`);
      assert.equal(guestView.dpad, 0);
      assert.equal(guestView.tabs, 0);
      assert.equal(guestView.inputDisabled, false);
      assert.match(guestView.intro, /אישור פיזי/);
      assert.match(guestView.status, /גישת אורח אינה חושפת מצב/);
      hub.control.holdNextCommand();
      await page.fill('#link-input', 'https://media.example.com/videos/guest.mp4');
      await page.click('#link-send-btn');
      await waitForNode(() => hub.control.lastCommand()?.status === 'pending', 'guest link pending');
      await page.waitFor('document.querySelector("[data-slot=link-feedback]").textContent.includes("אשרו או דחו")');
      const cmd = hub.control.lastCommand();
      assert.equal(cmd.role, 'guest_share');
      assert.equal(cmd.action, 'openLink');
      assert.equal(cmd.params.approvalMode, undefined);
      hub.control.completeCommand(cmd.requestId);
      await page.waitFor('document.querySelector("[data-slot=link-feedback]").textContent.includes("הנגן המובנה נפתח")', { timeout: 8000 });
      await page.waitFor('document.querySelector("#link-send-btn").disabled === true', { timeout: 8000 });
      const exhausted = await page.evaluate('document.querySelector(".link-card").textContent');
      assert.match(exhausted, /לא נותר פריט בהרשאת האורח/);
      const paths = hub.control.requests.map((r) => r.path);
      assert.equal(paths.includes('/v1/devices'), false, 'guest must not list devices');
      assert.equal(paths.some((p) => p.endsWith('/profile')), false, 'guest must not load profile');
      assert.equal(paths.some((p) => p.endsWith('/apps')), false, 'guest must not load live app catalog');
    });

    await step('no uncaught page errors or console output during all flows', async () => {
      assert.deepEqual(page.errors, []);
    });

    console.log(`\nBrowser check passed: ${stepCount} steps against ${hub.url}`);
  } finally {
    await chrome.close();
    await hub.close();
  }
}

main().catch((err) => {
  console.error(err);
  process.exitCode = 1;
});
