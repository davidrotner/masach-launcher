import test from 'node:test';
import assert from 'node:assert/strict';
import { renderApp } from '../assets/ui.js';

function pairState(extra = {}) {
  return {
    lang: 'he',
    gate: 'pair-form',
    pairCode: '',
    pairSubmitting: false,
    gateNotice: null,
    gateError: null,
    ...extra,
  };
}

test('mirroring trial link is rendered only when configured enabled', () => {
  const off = renderApp(pairState(), { now: () => 0 });
  assert.equal(off.includes('/mirroring-trial/safari/sender.html'), false);
  assert.equal(off.includes('mirroring-link'), false);

  const offExplicit = renderApp(pairState({ mirroringEnabled: false }), { now: () => 0 });
  assert.equal(offExplicit.includes('/mirroring-trial/safari/sender.html'), false);

  const onHe = renderApp(pairState({ mirroringEnabled: true }), { now: () => 0 });
  assert.match(onHe, /<a class="mirroring-link" href="\/mirroring-trial\/safari\/sender.html"[^>]*>/);
  assert.match(onHe, /שידור מסך מהטלפון/);

  const onEn = renderApp(pairState({ lang: 'en', mirroringEnabled: true }), { now: () => 0 });
  assert.match(onEn, /Mirror from phone/);
});
