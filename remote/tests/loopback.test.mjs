import test from 'node:test';
import assert from 'node:assert/strict';
import { createApi } from '../assets/api.js';
import { beginBrowserPairing } from '../assets/pairing.js';
import {
  appCatalogStateFromDerived,
  canOpenCatalogApp,
  canRequestAppOpen,
  deriveAppCatalog,
  deriveRoomStatus,
} from '../assets/domain.js';
import { startSyntheticHub } from './synthetic-hub.mjs';

async function startLoopbackClient() {
  const hub = await startSyntheticHub();
  const nativeFetch = globalThis.fetch;
  let cookieHeader = '';
  const fetchImpl = async (path, init = {}) => {
    const headers = new Headers(init.headers || {});
    if (cookieHeader) headers.set('cookie', cookieHeader);
    if ((init.method || 'GET').toUpperCase() !== 'GET') headers.set('origin', hub.url);
    const response = await nativeFetch(new URL(path, hub.url), { ...init, headers });
    const setCookie = response.headers.get('set-cookie');
    if (setCookie) {
      const match = setCookie.match(/__Host-masach_session=([^;]*)/);
      if (match) cookieHeader = match[1] ? `__Host-masach_session=${match[1]}` : '';
    }
    return response;
  };
  const api = createApi({ fetchImpl });
  return {
    hub,
    api,
    async close() {
      await hub.close();
    },
  };
}

async function pairedSession(api, hub, code) {
  const pending = await beginBrowserPairing(api, { code });
  hub.control.approveLatestClaim();
  for (;;) {
    // eslint-disable-next-line no-await-in-loop
    const status = await api.pollPairingClaim(pending.claimId, pending.pollSecret);
    if (status.status === 'approved') break;
    assert.equal(status.status, 'pending_physical_approval');
  }
  return api.getSession();
}

async function liveCatalog(api, deviceId) {
  const raw = await api.getAppCatalog(deviceId);
  const derived = deriveAppCatalog(raw);
  const state = appCatalogStateFromDerived(derived);
  return { derived, state };
}

test('loopback owner launch uses normalized live catalog, pauses room and isolates rooms', async () => {
  const client = await startLoopbackClient();
  const { hub, api } = client;
  try {
    await pairedSession(api, hub, '48291357');
    const devices = (await api.listDevices()).devices;
    assert.deepEqual(devices.map((device) => device.id).sort(), [
      'dev_synthetic_bedroom', 'dev_synthetic_living',
    ]);
    const living = devices.find((device) => device.id === 'dev_synthetic_living');
    const bedroom = devices.find((device) => device.id === 'dev_synthetic_bedroom');
    assert.equal(deriveRoomStatus(living).kind, 'active');
    assert.equal(deriveRoomStatus(bedroom).kind, 'active');

    const livingCatalog = await liveCatalog(api, living.id);
    const bedroomCatalog = await liveCatalog(api, bedroom.id);
    assert.equal(livingCatalog.derived.status, 'available');
    assert.equal(bedroomCatalog.derived.status, 'available');
    assert.equal(livingCatalog.state.status, 'ready');
    assert.equal(bedroomCatalog.state.status, 'ready');
    assert.equal(canOpenCatalogApp(
      { grantId: living.access.grantId, role: 'room_owner', permissions: ['device.read', 'remote.control', 'remote.open_app'] },
      living, livingCatalog.state, 'com.example.synthetic.settings',
    ), true);
    assert.equal(canRequestAppOpen(
      { grantId: bedroom.access.grantId, role: 'room_owner', permissions: ['device.read', 'remote.control', 'remote.open_app'] },
      bedroom, bedroomCatalog.state, 'com.example.synthetic.settings',
    ), false);
    assert.equal(canRequestAppOpen(
      { grantId: bedroom.access.grantId, role: 'room_owner', permissions: ['device.read', 'remote.control', 'remote.open_app'] },
      bedroom, bedroomCatalog.state, 'com.example.synthetic.maps',
    ), true);

    hub.control.holdNextCommand();
    const firstRequestId = 'app_loopback_living_0001';
    const receipt = await api.submitCommand(living.id, {
      requestId: firstRequestId,
      action: 'openApp',
      params: { packageId: 'com.example.synthetic.settings' },
    });
    assert.equal(receipt.status, 'accepted');
    assert.equal(hub.control.commands().length, 1);
    const duplicateReceipt = await api.submitCommand(living.id, {
      requestId: firstRequestId,
      action: 'openApp',
      params: { packageId: 'com.example.synthetic.settings' },
    });
    assert.equal(duplicateReceipt.requestId, firstRequestId);
    assert.equal(hub.control.commands().length, 1);
    hub.control.completeCommand(firstRequestId);
    const status = await api.getCommandStatus(living.id, firstRequestId);
    assert.equal(status.status, 'applied');
    assert.equal(status.result.outcome, 'app_launched');
    assert.equal(hub.control.commands().filter((cmd) => cmd.action === 'openApp').length, 1);

    const afterLaunch = (await api.listDevices()).devices;
    const livingPaused = afterLaunch.find((device) => device.id === living.id);
    const bedroomStillActive = afterLaunch.find((device) => device.id === bedroom.id);
    assert.equal(livingPaused.state.foreground, 'external_app');
    assert.equal(deriveRoomStatus(livingPaused).kind, 'paused');
    assert.equal(deriveRoomStatus(bedroomStillActive).kind, 'active');
    const freshLivingCatalog = await liveCatalog(api, living.id);
    assert.equal(canRequestAppOpen(
      { grantId: livingPaused.access.grantId, role: 'room_owner', permissions: ['device.read', 'remote.control', 'remote.open_app'] },
      livingPaused, freshLivingCatalog.state, 'com.example.synthetic.settings',
    ), false);
    assert.equal(hub.control.commands().length, 1, 'paused foreground must not launch again');

    await assert.rejects(() => api.submitCommand(bedroom.id, {
      requestId: 'app_loopback_bedroom_bad',
      action: 'openApp',
      params: { packageId: 'com.example.synthetic.settings' },
    }), (err) => {
      assert.equal(err.code, 'conflict');
      assert.equal(err.status, 409);
      return true;
    });

    hub.control.restoreHome(living.id);
    const restored = (await api.listDevices()).devices.find((device) => device.id === living.id);
    assert.equal(deriveRoomStatus(restored).kind, 'active');
    const restoredCatalog = await liveCatalog(api, living.id);
    assert.equal(canRequestAppOpen(
      { grantId: restored.access.grantId, role: 'room_owner', permissions: ['device.read', 'remote.control', 'remote.open_app'] },
      restored, restoredCatalog.state, 'com.example.synthetic.settings',
    ), true);
  } finally {
    await client.close();
  }
});

test('loopback family session can launch only its visible room catalog', async () => {
  const client = await startLoopbackClient();
  const { hub, api } = client;
  try {
    const session = await pairedSession(api, hub, '11112222');
    assert.deepEqual(session.grants.map((grant) => [grant.deviceId, grant.role]), [
      ['dev_synthetic_bedroom', 'family_remote'],
    ]);
    const devices = (await api.listDevices()).devices;
    assert.deepEqual(devices.map((device) => device.id), ['dev_synthetic_bedroom']);
    const bedroom = devices[0];
    const grant = session.grants[0];
    const { state } = await liveCatalog(api, bedroom.id);
    assert.equal(state.status, 'ready');
    assert.equal(canRequestAppOpen(grant, bedroom, state, 'com.example.synthetic.maps'), true);
    assert.equal(canRequestAppOpen(grant, bedroom, state, 'com.example.synthetic.settings'), false);
    assert.equal(canRequestAppOpen(grant, bedroom, state, 'com.example.synthetic.maps', { busy: true }), false);

    await api.submitCommand(bedroom.id, {
      requestId: 'app_loopback_family_0001',
      action: 'openApp',
      params: { packageId: 'com.example.synthetic.maps' },
    });
    const status = await api.getCommandStatus(bedroom.id, 'app_loopback_family_0001');
    assert.equal(status.status, 'applied');
    assert.equal(hub.control.commands().length, 1);
    const paused = (await api.listDevices()).devices[0];
    assert.equal(deriveRoomStatus(paused).kind, 'paused');
    const fresh = await liveCatalog(api, bedroom.id);
    assert.equal(canRequestAppOpen(grant, paused, fresh.state, 'com.example.synthetic.maps'), false);
    assert.equal(hub.control.commands().length, 1);
  } finally {
    await client.close();
  }
});

test('loopback guest session has no live catalog or app-control authority', async () => {
  const client = await startLoopbackClient();
  const { hub, api } = client;
  try {
    const session = await pairedSession(api, hub, '33334444');
    assert.deepEqual(session.grants.map((grant) => grant.role), ['guest_share']);
    const grant = session.grants[0];
    await assert.rejects(() => api.listDevices(), (err) => err.code === 'forbidden' && err.status === 403);
    await assert.rejects(() => api.getAppCatalog('dev_synthetic_living'), (err) => (
      err.code === 'forbidden' && err.status === 403
    ));
    const fakeReady = { status: 'ready', apps: [{ packageId: 'com.example.synthetic.settings' }], error: null };
    assert.equal(canRequestAppOpen(grant, { id: 'dev_synthetic_living', availability: 'online' }, fakeReady, 'com.example.synthetic.settings'), false);
    await assert.rejects(() => api.submitCommand('dev_synthetic_living', {
      requestId: 'app_loopback_guest_0001',
      action: 'openApp',
      params: { packageId: 'com.example.synthetic.settings' },
    }), (err) => err.code === 'forbidden' && err.status === 403);
    assert.equal(hub.control.commands().length, 0);
  } finally {
    await client.close();
  }
});
