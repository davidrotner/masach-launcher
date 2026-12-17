import test from 'node:test';
import assert from 'node:assert/strict';
import {
  PROFILE_COPY_FIELDS,
  activeGrants,
  appCatalogStateFromDerived,
  appsFromProfile,
  buildRoomList,
  canEditProfile,
  canLoadApps,
  canManageGrants,
  canOpenApps,
  canOpenCatalogApp,
  canRequestAppOpen,
  canRevokeGrant,
  canSaveProfile,
  canSendLink,
  canUseRemoteControl,
  canViewUpdates,
  commandOutcome,
  copySourceRooms,
  deriveAppCatalog,
  deriveProfileCopyPreview,
  deriveProfileCopyResult,
  deriveProfileDocument,
  deriveProfileWriteResult,
  deriveRoomStatus,
  deriveUpdateView,
  errorPresentation,
  formatVerificationNumber,
  grantForDevice,
  hasPermission,
  moveProfilePackage,
  profileChangedFields,
  profileDraftFrom,
  rejectionMessageKey,
  toggleProfileHidden,
  updateCommandOutcome,
  updateRejectionKey,
  validateProfileDraft,
} from '../assets/domain.js';
import { MESSAGES, translate } from '../assets/i18n.js';
import { renderAppsCardOnly, renderProfileEditorPanelOnly } from '../assets/ui.js';

function grant(role, extra = {}) {
  const permissions = role === 'room_owner'
    ? ['device.read', 'remote.control', 'remote.open_app', 'link.share', 'profile.read', 'profile.write', 'grant.read', 'grant.revoke', 'update.read', 'update.request']
    : role === 'family_remote'
      ? ['device.read', 'remote.control', 'remote.open_app', 'apps.list_visible']
      : ['link.share'];
  return {
    grantId: `grant_${role}_0001`,
    deviceId: 'dev_synthetic_a',
    room: { id: 'room_a', name: 'סלון' },
    role,
    permissions,
    scope: role === 'guest_share' ? { kind: 'single_link_item', remainingItems: 1, requiresTvApprovalPerItem: true } : { kind: 'room' },
    status: 'active',
    createdAt: '2026-12-16T10:00:00Z',
    expiresAt: null,
    revokedAt: null,
    ...extra,
  };
}

function device(overrides = {}, stateOverrides = {}, capabilitiesOverrides = {}) {
  return {
    id: 'dev_synthetic_a',
    roomId: 'room_a',
    name: 'סלון',
    versions: { versionName: '2.0.0', versionCode: 3, channel: 'stable' },
    lastSeen: '2026-12-16T10:00:00Z',
    availability: 'online',
    state: {
      stateRevision: 1,
      reportedAt: '2026-12-16T10:00:00Z',
      foreground: 'home',
      remote: { status: 'active', acceptingCommands: true, reason: null },
      playback: { status: 'idle', route: null, requestId: null, errorCode: null, firstFrameAt: null, updatedAt: '2026-12-16T10:00:00Z' },
      localApproval: { active: false, kind: null },
      profileRevision: 1,
      capabilities: {
        supportedActions: ['nav.left', 'nav.right', 'nav.up', 'nav.down', 'select', 'back', 'openApp', 'openLink', 'stopPlayback'],
        link: { serviceAppRouting: true, builtInPlayer: true, externalBrowser: true, headPreflight: true, rangePreflight: true },
        updates: { supported: true, modes: ['manual', 'check_notify', 'check_auto_download'], tvOnlyInstallApproval: true },
        profile: { etag: true, revision: true },
      },
      ...stateOverrides,
    },
    capabilities: {
      supportedActions: ['nav.left', 'nav.right', 'nav.up', 'nav.down', 'select', 'back', 'openApp', 'openLink', 'stopPlayback'],
      link: { serviceAppRouting: true, builtInPlayer: true, externalBrowser: true, headPreflight: true, rangePreflight: true },
      updates: { supported: true, modes: ['manual', 'check_notify', 'check_auto_download'], tvOnlyInstallApproval: true },
      profile: { etag: true, revision: true },
      ...capabilitiesOverrides,
    },
    revision: 1,
    access: { grantId: 'grant_room_owner_0001', role: 'room_owner' },
    ...overrides,
  };
}

test('Hebrew and English message keys and placeholders stay in sync', () => {
  const heKeys = Object.keys(MESSAGES.he).sort();
  const enKeys = Object.keys(MESSAGES.en).sort();
  assert.deepEqual(heKeys, enKeys);
  const placeholder = /\{[a-zA-Z]+\}/g;
  for (const key of heKeys) {
    const h = [...MESSAGES.he[key].matchAll(placeholder)].map((m) => m[0]).sort();
    const e = [...MESSAGES.en[key].matchAll(placeholder)].map((m) => m[0]).sort();
    assert.deepEqual(h, e, `placeholder mismatch for ${key}`);
  }
  assert.equal(translate('he', 'rooms.title'), 'החדרים שלי');
  assert.equal(translate('en', 'rooms.title'), 'My rooms');
  assert.equal(translate('xx', 'rooms.title'), 'החדרים שלי');
});

test('room status never claims active without home + accepting + no modal', () => {
  assert.equal(deriveRoomStatus(device()).kind, 'active');
  assert.equal(deriveRoomStatus(device({}, { foreground: 'external_app', remote: { status: 'paused', acceptingCommands: false, reason: 'home_not_foreground' } })).kind, 'paused');
  assert.equal(deriveRoomStatus(device({}, { foreground: 'approval_modal', remote: { status: 'approval_modal', acceptingCommands: false, reason: 'approval_modal_active' }, localApproval: { active: true, kind: 'guest_link' } })).kind, 'approval_modal');
  assert.equal(deriveRoomStatus(device({}, { foreground: 'home', remote: { status: 'ended', acceptingCommands: false, reason: 'control_ended' } })).kind, 'ended');
  assert.equal(deriveRoomStatus(device({ availability: 'unavailable' })).kind, 'unavailable');
  const noState = device();
  noState.state = null;
  assert.equal(deriveRoomStatus(noState).kind, 'unknown');
  const pausedPlaying = device({}, {
    foreground: 'builtin_player',
    remote: { status: 'paused', acceptingCommands: false, reason: 'home_not_foreground' },
    playback: { status: 'playing', route: 'built_in_player', requestId: 'req_syn_1', errorCode: null, firstFrameAt: '2026-12-16T10:00:01Z', updatedAt: '2026-12-16T10:00:01Z' },
  });
  const pausedStatus = deriveRoomStatus(pausedPlaying);
  assert.equal(pausedStatus.canControl, false);
  assert.equal(pausedStatus.canStopPlayback, true);
});

test('role permissions gate remote, apps, links, updates, grants', () => {
  const owner = grant('room_owner');
  const family = grant('family_remote');
  const guest = grant('guest_share');
  const activeDevice = device();
  assert.equal(canUseRemoteControl(owner, activeDevice), true);
  const external = { ...activeDevice, state: { ...activeDevice.state, foreground: "external_app" } };
  assert.equal(canUseRemoteControl(owner, external), true);
  assert.equal(canUseRemoteControl(family, external), false);
  assert.equal(canOpenApps(owner, external), false);
  assert.equal(canUseRemoteControl(family, activeDevice), true);
  assert.equal(canOpenApps(owner, activeDevice), true);
  assert.equal(canSendLink(owner, activeDevice), true);
  assert.equal(canSendLink(family, activeDevice), false);
  assert.equal(canViewUpdates(owner, activeDevice), true);
  assert.equal(canViewUpdates(family, activeDevice), false);
  assert.equal(canManageGrants(owner), true);
  assert.equal(canRevokeGrant(family), false);
  assert.equal(canLoadApps(owner), true);
  assert.equal(canLoadApps(family), true);
  assert.equal(canLoadApps(guest), false);
  assert.equal(canSendLink(guest, { availability: null }, { canControl: false }), true);
  assert.equal(canSendLink(grant('guest_share', { scope: { kind: 'single_link_item', remainingItems: 0, requiresTvApprovalPerItem: true } }), null, null), false);
  assert.equal(hasPermission(owner, 'grant.revoke'), true);
  assert.equal(hasPermission(family, 'link.share'), false);
  const paused = device({}, { foreground: 'external_app', remote: { status: 'paused', acceptingCommands: false, reason: 'home_not_foreground' } });
  assert.equal(canUseRemoteControl(owner, paused), false);
  assert.equal(canSendLink(owner, paused), false);
  const updatesOff = device({}, {}, { updates: { supported: false, modes: ['manual'], tvOnlyInstallApproval: true } });
  assert.equal(canViewUpdates(owner, updatesOff), false);
});

test('active grants exclude revoked, expired and malformed rows', () => {
  const now = Date.parse('2026-12-16T10:00:00Z');
  const list = [
    grant('room_owner'),
    grant('family_remote', { status: 'revoked', revokedAt: '2026-12-16T09:00:00Z' }),
    grant('guest_share', { expiresAt: '2026-12-16T09:59:59Z' }),
    grant('guest_share', { expiresAt: '2026-12-16T11:00:00Z' }),
  ];
  const active = activeGrants(list, now);
  assert.equal(active.length, 2);
  assert.equal(active[0].role, 'room_owner');
  assert.equal(active[1].role, 'guest_share');
  assert.equal(grantForDevice({ grants: [list[0]] }, device({ access: { grantId: list[0].grantId, role: 'room_owner' } })).grantId, list[0].grantId);
});

test('multi-room grants keep per-room role and grant separation without fallback borrowing', () => {
  const owner = grant('room_owner', {
    grantId: 'grant_owner_room1', deviceId: 'dev_room1', room: { id: 'room1', name: 'סלון' },
  });
  const family = grant('family_remote', {
    grantId: 'grant_family_room2', deviceId: 'dev_room2', room: { id: 'room2', name: 'חדר שינה' },
  });
  const guest = grant('guest_share', {
    grantId: 'grant_guest_room3', deviceId: 'dev_room3', room: { id: 'room3', name: 'מטבח' },
  });
  const session = { grants: [owner, family, guest] };
  const room1 = device({ id: 'dev_room1', roomId: 'room1', access: { grantId: owner.grantId, role: 'room_owner' } });
  const room2 = device({ id: 'dev_room2', roomId: 'room2', access: { grantId: family.grantId, role: 'family_remote' } });
  const room3 = device({ id: 'dev_room3', roomId: 'room3', access: { grantId: guest.grantId, role: 'guest_share' } });
  assert.equal(grantForDevice(session, room1).grantId, owner.grantId);
  assert.equal(grantForDevice(session, room2).grantId, family.grantId);
  assert.equal(grantForDevice(session, room3).grantId, guest.grantId);
  assert.equal(canUseRemoteControl(grantForDevice(session, room1), room1), true);
  assert.equal(canUseRemoteControl(grantForDevice(session, room2), room2), true);
  assert.equal(canUseRemoteControl(grantForDevice(session, room3), room3), false);
  assert.equal(canSendLink(grantForDevice(session, room2), room2), false);
  assert.equal(canSendLink(grantForDevice(session, room3), room3), true);
  assert.equal(canViewUpdates(grantForDevice(session, room2), room2), false);
  // A stale device access grantId cannot borrow a sibling grant for the same device.
  const staleDevice = device({ id: 'dev_room2', roomId: 'room2', access: { grantId: 'grant_revoked_old', role: 'room_owner' } });
  assert.equal(grantForDevice(session, staleDevice), null);
  // Role mismatch on exact grantId also fails closed.
  const wrongRoleDevice = device({ id: 'dev_room2', roomId: 'room2', access: { grantId: family.grantId, role: 'room_owner' } });
  assert.equal(grantForDevice(session, wrongRoleDevice), null);
});

test('guest room list comes from grant data without inventing online status', () => {
  const room = { id: 'room_x', name: 'מטבח' };
  const guest = grant('guest_share', { deviceId: 'dev_synthetic_guest', room });
  const rooms = buildRoomList({ grants: [guest] }, []);
  assert.equal(rooms.length, 1);
  assert.equal(rooms[0].availability, null);
  assert.equal(rooms[0].state, null);
  assert.equal(rooms[0].name, 'מטבח');
  assert.equal(deriveRoomStatus(rooms[0]).kind, 'unavailable');
});

test('owner profile hides hidden apps; family uses visible labels only', () => {
  const ownerProfile = {
    schemaVersion: 1,
    view: 'owner',
    revision: 17,
    etag: '"masach-profile-v1:17:owner"',
    selectionMode: 'all',
    order: ['com.example.synthetic.settings', 'com.example.synthetic.player', 'com.example.synthetic.hidden'],
    hidden: ['com.example.synthetic.hidden'],
    wallpaperId: 'w',
    motionEnabled: false,
    nickname: '',
    roomName: 'סלון',
  };
  const apps = appsFromProfile(ownerProfile);
  assert.deepEqual(apps.map((a) => a.packageId), ['com.example.synthetic.settings', 'com.example.synthetic.player']);
  assert.equal(apps[0].label, 'Settings');
  const familyProfile = {
    schemaVersion: 1,
    view: 'family_remote',
    revision: 17,
    etag: '"masach-profile-v1:17:family"',
    visibleApps: [{ packageId: 'com.example.synthetic.settings', label: 'הגדרות' }],
  };
  assert.deepEqual(appsFromProfile(familyProfile), [{ packageId: 'com.example.synthetic.settings', label: 'הגדרות' }]);
  assert.deepEqual(appsFromProfile(null), []);
});

test('live catalog distinguishes unknown from empty, validates bounds and never uses profile fallback', () => {
  const unknown = deriveAppCatalog({
    protocolVersion: '1.0',
    deviceId: 'dev_synthetic_a',
    availability: 'unknown',
    catalog: null,
  });
  assert.equal(unknown.status, 'unknown');
  assert.deepEqual(unknown.apps, []);
  const empty = deriveAppCatalog({
    protocolVersion: '1.0',
    deviceId: 'dev_synthetic_a',
    availability: 'available',
    catalog: { revision: 2, reportedAt: '2026-12-16T10:00:00Z', visibleApps: [] },
  });
  assert.equal(empty.status, 'available');
  assert.deepEqual(empty.apps, []);
  const available = deriveAppCatalog({
    protocolVersion: '1.0',
    deviceId: 'dev_synthetic_a',
    availability: 'available',
    catalog: {
      revision: 3,
      reportedAt: '2026-12-16T10:00:00Z',
      visibleApps: [
        { packageId: 'com.example.synthetic.settings', label: 'הגדרות' },
        { packageId: 'com.example.synthetic.player', label: 'נגן <בטא> & "' },
      ],
    },
  });
  assert.equal(available.status, 'available');
  assert.deepEqual(available.apps.map((a) => a.packageId), [
    'com.example.synthetic.settings', 'com.example.synthetic.player',
  ]);
  assert.equal(available.revision, 3);
  for (const bad of [
    null,
    {},
    { availability: 'unknown', catalog: { revision: 1, reportedAt: '2026-12-16T10:00:00Z', visibleApps: [] } },
    { availability: 'available', catalog: null },
    { availability: 'available', catalog: { revision: -1, reportedAt: '2026-12-16T10:00:00Z', visibleApps: [] } },
    { availability: 'available', catalog: { revision: 1, reportedAt: 'not-a-date', visibleApps: [] } },
    { availability: 'available', catalog: { revision: 1, reportedAt: '2026-12-16T10:00:00Z', visibleApps: [{ packageId: 'bad id', label: 'x' }] } },
    { availability: 'available', catalog: { revision: 1, reportedAt: '2026-12-16T10:00:00Z', visibleApps: [{ packageId: 'com.example.synthetic.a', label: 'x' }, { packageId: 'com.example.synthetic.a', label: 'y' }] } },
    { availability: 'available', catalog: { revision: 1, reportedAt: '2026-12-16T10:00:00Z', visibleApps: [{ packageId: 'com.example.synthetic.a', label: ' ' }] } },
    { availability: 'available', catalog: { revision: 1, reportedAt: '2026-12-16T10:00:00Z', visibleApps: [{ packageId: 'com.example.synthetic.a', label: 'bad\u0007' }] } },
    { availability: 'available', catalog: { revision: 1, reportedAt: '2026-12-16T10:00:00Z', visibleApps: [{ packageId: 'com.example.synthetic.a', label: 'א'.repeat(129) }] } },
    { availability: 'available', catalog: { revision: 1, reportedAt: '2026-12-16T10:00:00Z', visibleApps: Array.from({ length: 513 }, (_, i) => ({ packageId: `com.example.synthetic.a${i}`, label: `A${i}` })) } },
  ]) {
    assert.equal(deriveAppCatalog(bad).status, 'invalid');
  }
  const owner = grant('room_owner');
  const emptyState = appCatalogStateFromDerived(empty);
  const unknownState = appCatalogStateFromDerived(unknown);
  const availableState = appCatalogStateFromDerived(available);
  assert.equal(emptyState.status, 'ready');
  assert.equal(unknownState.status, 'unknown');
  assert.equal(availableState.status, 'ready');
  assert.deepEqual(availableState.apps.map((a) => a.packageId), [
    'com.example.synthetic.settings', 'com.example.synthetic.player',
  ]);
  const invalidState = appCatalogStateFromDerived(deriveAppCatalog(null));
  assert.equal(invalidState.status, 'error');
  assert.equal(invalidState.apps.length, 0);
  assert.equal(canOpenCatalogApp(owner, device(), available, 'com.example.synthetic.player'), false);
  assert.equal(canOpenCatalogApp(owner, device(), emptyState, 'com.example.synthetic.settings'), false);
  assert.equal(canOpenCatalogApp(owner, device(), unknownState, 'com.example.synthetic.settings'), false);
  assert.equal(canOpenCatalogApp(owner, device(), invalidState, 'com.example.synthetic.player'), false);
  assert.equal(canOpenCatalogApp(owner, device(), availableState, 'com.example.synthetic.player'), true);
  assert.equal(canOpenCatalogApp(owner, device(), availableState, 'com.example.synthetic.hidden'), false);
  const paused = device({}, { foreground: 'external_app', remote: { status: 'paused', acceptingCommands: false, reason: 'home_not_foreground' } });
  assert.equal(canOpenCatalogApp(owner, paused, availableState, 'com.example.synthetic.player'), false);
  const family = grant('family_remote');
  assert.equal(canOpenCatalogApp(family, device(), availableState, 'com.example.synthetic.player'), true);
  assert.equal(canOpenCatalogApp(grant('guest_share'), device(), availableState, 'com.example.synthetic.player'), false);
});

test('app launch gate covers room switching, foreground/modal and pending duplicate guard', () => {
  const owner = grant('room_owner');
  const ownerB = grant('room_owner', { grantId: 'grant_room_owner_b', deviceId: 'dev_synthetic_b' });
  const family = grant('family_remote');
  const deviceA = device();
  const deviceB = device({ id: 'dev_synthetic_b', roomId: 'room_b', name: 'חדר שינה' });
  const livingCatalog = appCatalogStateFromDerived(deriveAppCatalog({
    protocolVersion: '1.0',
    deviceId: 'dev_synthetic_a',
    availability: 'available',
    catalog: {
      revision: 1, reportedAt: '2026-12-16T10:00:00Z',
      visibleApps: [{ packageId: 'com.example.synthetic.player', label: 'נגן' }],
    },
  }));
  const bedroomCatalog = appCatalogStateFromDerived(deriveAppCatalog({
    protocolVersion: '1.0',
    deviceId: 'dev_synthetic_b',
    availability: 'available',
    catalog: {
      revision: 2, reportedAt: '2026-12-16T10:00:00Z',
      visibleApps: [{ packageId: 'com.example.synthetic.maps', label: 'מפות' }],
    },
  }));
  assert.equal(canRequestAppOpen(owner, deviceA, livingCatalog, 'com.example.synthetic.player'), true);
  assert.equal(canRequestAppOpen(owner, deviceA, livingCatalog, 'com.example.synthetic.player', { busy: true }), false);
  assert.equal(canRequestAppOpen(family, deviceA, livingCatalog, 'com.example.synthetic.player'), true);
  assert.equal(canRequestAppOpen(grant('guest_share'), deviceA, livingCatalog, 'com.example.synthetic.player'), false);
  // Switching rooms isolates catalogs: living's package is not launchable in the bedroom.
  assert.equal(canRequestAppOpen(ownerB, deviceB, bedroomCatalog, 'com.example.synthetic.player'), false);
  assert.equal(canRequestAppOpen(ownerB, deviceB, bedroomCatalog, 'com.example.synthetic.maps'), true);
  const paused = device({}, { foreground: 'external_app', remote: { status: 'paused', acceptingCommands: false, reason: 'home_not_foreground' } });
  assert.equal(canRequestAppOpen(owner, paused, livingCatalog, 'com.example.synthetic.player'), false);
  const modal = device({}, {
    foreground: 'approval_modal',
    remote: { status: 'approval_modal', acceptingCommands: false, reason: 'approval_modal_active' },
    localApproval: { active: true, kind: 'guest_link' },
  });
  assert.equal(canRequestAppOpen(owner, modal, livingCatalog, 'com.example.synthetic.player'), false);
  const unavailable = device({ availability: 'unavailable', state: null });
  assert.equal(canRequestAppOpen(owner, unavailable, livingCatalog, 'com.example.synthetic.player'), false);
});

test('catalog labels render as escaped plain text and unknown/empty states are distinct', () => {
  const owner = grant('room_owner');
  const baseState = {
    lang: 'he',
    appCatalogs: {},
    appsFeedback: null,
  };
  const malicious = '<img src=x onerror="alert(1)"> & "quoted"';
  const stateWithApp = {
    ...baseState,
    appCatalogs: {
      dev_synthetic_a: {
        status: 'ready',
        apps: [{ packageId: 'com.example.synthetic.player', label: malicious }],
        revision: 1,
        reportedAt: '2026-12-16T10:00:00Z',
      },
    },
  };
  const html = renderAppsCardOnly(stateWithApp, device(), owner);
  assert.equal(html.includes('<img'), false);
  assert.equal(html.includes('&lt;img src=x onerror=&quot;alert(1)&quot;&gt; &amp; &quot;quoted&quot;'), true);
  assert.equal(html.includes('data-action="app-open"'), true);
  const unknownHtml = renderAppsCardOnly({
    ...baseState,
    appCatalogs: { dev_synthetic_a: { status: 'unknown', apps: [], error: null } },
  }, device(), owner);
  const emptyHtml = renderAppsCardOnly({
    ...baseState,
    appCatalogs: { dev_synthetic_a: { status: 'ready', apps: [], error: null } },
  }, device(), owner);
  assert.match(unknownHtml, /אינה ידועה כרגע/);
  assert.match(emptyHtml, /אין יישומים גלויים/);
  assert.notEqual(unknownHtml, emptyHtml);
  const busyHtml = renderAppsCardOnly({ ...stateWithApp, appsBusy: true }, device(), owner);
  assert.match(busyHtml, /data-action="app-open"[^>]*disabled/);
  const idleHtml = renderAppsCardOnly(stateWithApp, device(), owner);
  assert.equal(/data-action="app-open"[^>]*disabled/.test(idleHtml), false);
});

test('command outcomes map dispositions and rejections without claiming playback', () => {
  assert.equal(commandOutcome({ status: 'pending', action: 'select' }).key, 'cmd.pending');
  assert.equal(commandOutcome({ status: 'applied', action: 'nav.left', result: { outcome: 'navigated', handedOff: false } }).key, 'cmd.applied');
  assert.equal(commandOutcome({ status: 'applied', action: 'openLink', result: { disposition: 'built_in_player_opening' } }).key, 'link.applied.player');
  assert.equal(commandOutcome({ status: 'applied', action: 'openLink', result: { disposition: 'external_browser_handoff' } }).key, 'link.applied.browser');
  assert.equal(commandOutcome({ status: 'applied', action: 'openLink', result: { disposition: 'service_app_handoff' } }).key, 'link.applied.service');
  assert.equal(commandOutcome({ status: 'applied', action: 'openApp', result: { outcome: 'app_launched' } }).key, 'cmd.applied.app');
  assert.equal(commandOutcome({ status: 'rejected', action: 'openApp', rejection: { code: 'package_not_available' } }).key, 'rejection.package_not_available');
  assert.equal(commandOutcome({ status: 'rejected', action: 'select', rejection: { code: 'unknown_code' } }).key, 'rejection.unknown');
  assert.equal(commandOutcome({ status: 'unknown', action: 'openLink' }, { link: true }).key, 'link.unknown');
  assert.equal(rejectionMessageKey('link_forbidden_target'), 'rejection.link_forbidden_target');
});

test('update view only reports verified while online, fresh and matching expected version', () => {
  const baseState = {
    schemaVersion: 1,
    revision: 5,
    updatedAt: '2026-12-16T10:00:00Z',
    installPolicy: 'tv_physical_remote_only',
    installed: { versionName: '1.2.0', versionCode: 3, channel: 'stable' },
    autoUpdate: { mode: 'manual', updatedAt: '2026-12-16T10:00:00Z' },
    lastCheck: { status: 'succeeded', checkedAt: '2026-12-16T10:00:00Z', errorCode: null },
    availableUpdate: null,
    download: { status: 'none', bytesDownloaded: 0, totalBytes: null, verifiedSha256: null, startedAt: null, completedAt: null, errorCode: null },
    install: { status: 'verified', approvalPolicy: 'tv_physical_remote_only', requestedVersionCode: 3, approvedAt: null, installerOpenedAt: null, verifiedVersionCode: 3, verifiedAt: null, errorCode: null },
    verification: { status: 'verified', expectedVersionCode: 3, reportedVersionCode: 3, verifiedAt: null },
  };
  const live = deriveUpdateView({ availability: 'online', lastSeen: '2026-12-16T10:00:00Z', stale: false, state: baseState });
  assert.equal(live.verificationVerified, true);
  assert.equal(live.installVerified, true);
  assert.equal(live.verificationKey, 'updates.verification.verified');

  const stale = deriveUpdateView({ availability: 'unavailable', lastSeen: '2026-12-16T09:00:00Z', stale: true, state: baseState });
  assert.equal(stale.verificationVerified, false);
  assert.equal(stale.installVerified, false);
  assert.equal(stale.verificationKey, 'updates.verification.stale');
  assert.equal(stale.installStatusKey, 'updates.verification.stale');
  assert.equal(stale.downloadReady, false);

  const mismatch = structuredClone(baseState);
  mismatch.verification.reportedVersionCode = 2;
  const res = deriveUpdateView({ availability: 'online', stale: false, state: mismatch });
  assert.equal(res.verificationVerified, false);
  assert.equal(res.installVerified, false);
  assert.equal(res.verificationKey, 'updates.verification.unverified');

  const onlineFlagStale = deriveUpdateView({ availability: 'online', stale: true, state: baseState });
  assert.equal(onlineFlagStale.verificationVerified, false);

  const empty = deriveUpdateView({ availability: 'unavailable', lastSeen: null, stale: true, state: null });
  assert.equal(empty.hasState, false);
  assert.equal(empty.verificationVerified, false);
});

test('update command statuses and errors map to honest messages', () => {
  assert.equal(updateCommandOutcome({ status: 'acknowledged' }).key, 'updates.commandAcknowledged');
  assert.equal(updateCommandOutcome({ status: 'rejected', rejectionCode: 'update_busy' }).key, 'updates.rejection.update_busy');
  assert.equal(updateCommandOutcome({ status: 'unknown' }).key, 'updates.commandUnknown');
  assert.equal(updateRejectionKey('download_not_needed'), 'updates.rejection.download_not_needed');
  const err = errorPresentation({ code: 'rate_limited', retryAfter: 12, supportCode: 'SUP-ABC123' });
  assert.equal(err.key, 'error.rate_limited');
  assert.equal(err.vars.seconds, 12);
  assert.equal(err.supportCode, 'SUP-ABC123');
  const unsafe = errorPresentation({ code: 'invalid_request', supportCode: 'not-a-code' });
  assert.equal(unsafe.supportCode, null);
  assert.equal(errorPresentation({ code: 'no_such' }).key, 'error.generic');
  assert.equal(formatVerificationNumber('307914'), '307 914');
});

test('owner profile document validation, draft reorder/hide and field diffs', () => {
  const ownerDoc = {
    schemaVersion: 1,
    view: 'owner',
    revision: 17,
    etag: '"masach-profile-v1:17:owner"',
    selectionMode: 'all',
    order: ['com.example.synthetic.settings', 'com.example.synthetic.player', 'com.example.synthetic.hidden'],
    hidden: ['com.example.synthetic.hidden'],
    wallpaperId: 'wallpaper_synthetic_01',
    motionEnabled: false,
    nickname: 'כינוי',
    roomName: 'סלון',
  };
  const parsed = deriveProfileDocument(ownerDoc);
  assert.equal(parsed.status, 'valid');
  assert.equal(parsed.etag, ownerDoc.etag);
  for (const bad of [
    null,
    { ...ownerDoc, view: 'family_remote' },
    { ...ownerDoc, etag: '"masach-profile-v1:16:owner"' },
    { ...ownerDoc, hidden: ['com.example.synthetic.notordered'] },
    { ...ownerDoc, roomName: '' },
    { ...ownerDoc, nickname: 'x'.repeat(33) },
    { ...ownerDoc, wallpaperId: 'Bad Space' },
    { ...ownerDoc, order: [...ownerDoc.order, ...ownerDoc.order] },
  ]) {
    assert.equal(deriveProfileDocument(bad).status, 'invalid');
  }
  const draft = profileDraftFrom(ownerDoc);
  const shown = toggleProfileHidden(draft, 'com.example.synthetic.hidden');
  assert.deepEqual(shown.hidden, []);
  assert.deepEqual(draft.hidden, ['com.example.synthetic.hidden'], 'draft helpers are pure');
  const hiddenAgain = toggleProfileHidden(shown, 'com.example.synthetic.settings');
  assert.deepEqual(hiddenAgain.hidden, ['com.example.synthetic.settings']);
  const moved = moveProfilePackage(draft, 'com.example.synthetic.player', 1);
  assert.deepEqual(moved.order, [
    'com.example.synthetic.settings', 'com.example.synthetic.hidden', 'com.example.synthetic.player',
  ]);
  assert.deepEqual(moved.hidden, ['com.example.synthetic.hidden']);
  assert.equal(moveProfilePackage(draft, 'com.example.synthetic.settings', -1), null);
  assert.equal(moveProfilePackage(draft, 'com.example.synthetic.hidden', 1), null);
  assert.deepEqual(profileChangedFields(profileDraftFrom(ownerDoc), draft), []);
  assert.deepEqual(profileChangedFields(profileDraftFrom(ownerDoc), shown), ['hidden']);
  assert.deepEqual(validateProfileDraft(draft), { ok: true, key: null });
  assert.equal(validateProfileDraft({ ...draft, roomName: '' }).key, 'profile.invalidRoomName');
  assert.equal(validateProfileDraft({ ...draft, nickname: 'x'.repeat(33) }).key, 'profile.invalidNickname');
  assert.equal(validateProfileDraft({ ...draft, wallpaperId: 'bad id' }).key, 'profile.invalidWallpaper');
});

test('profile copy preview and result validation fail closed on malformed or mismatched data', () => {
  const preview = {
    protocolVersion: '1.0',
    sourceDeviceId: 'dev_synthetic_a',
    targetDeviceId: 'dev_synthetic_b',
    sourceRevision: 17,
    targetRevision: 18,
    sourceEtag: '"masach-profile-v1:17:owner"',
    targetEtag: '"masach-profile-v1:18:owner"',
    fields: ['order', 'hidden'],
    current: {
      schemaVersion: 1,
      selectionMode: 'selected',
      order: ['com.example.synthetic.maps', 'com.example.synthetic.music', 'com.example.synthetic.gallery'],
      hidden: ['com.example.synthetic.gallery'],
      wallpaperId: 'wallpaper_synthetic_02',
      motionEnabled: false,
      nickname: '',
      roomName: 'חדר שינה',
    },
    proposed: {
      schemaVersion: 1,
      selectionMode: 'selected',
      order: ['com.example.synthetic.gallery', 'com.example.synthetic.maps', 'com.example.synthetic.music'],
      hidden: [],
      wallpaperId: 'wallpaper_synthetic_02',
      motionEnabled: false,
      nickname: '',
      roomName: 'חדר שינה',
    },
    changedFields: ['order', 'hidden'],
    sharedPackageIds: ['com.example.synthetic.gallery'],
    missingFromTargetPackageIds: ['com.example.synthetic.settings', 'com.example.synthetic.player'],
    preservedTargetOnlyPackageIds: ['com.example.synthetic.maps', 'com.example.synthetic.music'],
    requiresExplicitConfirmation: true,
  };
  const valid = deriveProfileCopyPreview(preview);
  assert.equal(valid.status, 'valid');
  assert.equal(valid.data.requiresExplicitConfirmation, true);
  assert.deepEqual(valid.data.missingFromTargetPackageIds, preview.missingFromTargetPackageIds);
  for (const mutate of [
    (p) => { p.sourceEtag = '"masach-profile-v1:16:owner"'; },
    (p) => { p.requiresExplicitConfirmation = false; },
    (p) => { p.changedFields = ['order']; },
    (p) => { p.changedFields = ['wallpaperId']; },
    (p) => { p.missingFromTargetPackageIds = ['com.example.synthetic.gallery']; },
    (p) => { p.preservedTargetOnlyPackageIds = ['com.example.synthetic.maps']; },
    (p) => { p.fields = []; },
    (p) => { p.sourceDeviceId = p.targetDeviceId; },
    (p) => { p.proposed.hidden = ['com.example.synthetic.notordered']; },
  ]) {
    const bad = structuredClone(preview);
    mutate(bad);
    assert.equal(deriveProfileCopyPreview(bad).status, 'invalid');
  }
  const result = {
    protocolVersion: '1.0',
    sourceDeviceId: 'dev_synthetic_a',
    targetDeviceId: 'dev_synthetic_b',
    applied: true,
    revision: 19,
    etag: '"masach-profile-v1:19:owner"',
    fields: ['order', 'hidden'],
    copiedPackageIds: ['com.example.synthetic.gallery'],
    missingFromTargetPackageIds: ['com.example.synthetic.settings'],
    preservedTargetOnlyPackageIds: ['com.example.synthetic.maps'],
  };
  assert.equal(deriveProfileCopyResult(result).valid, true);
  assert.equal(deriveProfileCopyResult({ ...result, applied: false }).valid, false);
  assert.equal(deriveProfileCopyResult({ ...result, etag: '"masach-profile-v1:18:owner"' }).valid, false);
  assert.equal(deriveProfileWriteResult({
    protocolVersion: '1.0', deviceId: 'dev_synthetic_b', applied: true, revision: 19,
    etag: '"masach-profile-v1:19:owner"',
  }).valid, true);
  assert.equal(deriveProfileWriteResult({
    protocolVersion: '1.0', deviceId: 'dev_synthetic_b', applied: true, revision: 19,
    etag: '"masach-profile-v1:18:owner"',
  }).valid, false);
});

test('owner-only edit/copy permissions and copy source rooms exclude family and guest', () => {
  const ownerA = grant('room_owner', { grantId: 'grant_owner_a', deviceId: 'dev_room_a', room: { id: 'room_a', name: 'סלון' } });
  const ownerB = grant('room_owner', { grantId: 'grant_owner_b', deviceId: 'dev_room_b', room: { id: 'room_b', name: 'חדר שינה' } });
  const familyB = grant('family_remote', { grantId: 'grant_family_b', deviceId: 'dev_room_c', room: { id: 'room_c', name: 'מטבח' } });
  const guestA = grant('guest_share', { grantId: 'grant_guest_a', deviceId: 'dev_room_a', room: { id: 'room_a', name: 'סלון' } });
  const deviceA = device({ id: 'dev_room_a', access: { grantId: ownerA.grantId, role: 'room_owner' } });
  const deviceB = device({ id: 'dev_room_b', access: { grantId: ownerB.grantId, role: 'room_owner' } });
  const deviceC = device({ id: 'dev_room_c', access: { grantId: familyB.grantId, role: 'family_remote' } });
  const session = { grants: [ownerA, ownerB, familyB, guestA] };
  assert.equal(canEditProfile(ownerA), true);
  assert.equal(canEditProfile(familyB), false);
  assert.equal(canEditProfile(guestA), false);
  assert.equal(canEditProfile({ ...ownerA, permissions: ['profile.read'] }), false);
  const sources = copySourceRooms(session, [deviceA, deviceB, deviceC], 'dev_room_b');
  assert.deepEqual(sources.map((d) => d.id), ['dev_room_a']);
  assert.deepEqual(copySourceRooms(session, [deviceA, deviceB, deviceC], 'dev_room_c'), []);
  assert.equal(canSaveProfile(ownerA, deviceA), true);
  const modal = device({ id: 'dev_room_a' }, {
    foreground: 'approval_modal',
    remote: { status: 'approval_modal', acceptingCommands: false, reason: 'approval_modal_active' },
    localApproval: { active: true, kind: 'screenshot' },
  });
  assert.equal(canSaveProfile(ownerA, modal), false);
  assert.equal(canSaveProfile(ownerA, { ...deviceA, availability: 'unavailable', state: null }), false);
  assert.equal(PROFILE_COPY_FIELDS.includes('order'), true);
  assert.equal(PROFILE_COPY_FIELDS.includes('grantId'), false);
});

test('profile editor renders escapted owner rows, diff preview and explicit copy confirmation', () => {
  const ownerA = grant('room_owner', {
    grantId: 'grant_owner_a', deviceId: 'dev_synthetic_a',
    room: { id: 'room_a', name: 'סלון' },
  });
  const ownerB = grant('room_owner', {
    grantId: 'grant_owner_b', deviceId: 'dev_synthetic_b',
    room: { id: 'room_b', name: 'חדר שינה' },
    permissions: ['device.read', 'profile.read', 'profile.write'],
  });
  const deviceA = device({
    id: 'dev_synthetic_a',
    access: { grantId: ownerA.grantId, role: 'room_owner' },
  });
  const deviceB = device({
    id: 'dev_synthetic_b',
    name: 'חדר שינה',
    access: { grantId: ownerB.grantId, role: 'room_owner' },
  });
  const profileA = {
    schemaVersion: 1, view: 'owner', revision: 17,
    etag: '"masach-profile-v1:17:owner"',
    selectionMode: 'all',
    order: ['com.example.synthetic.player', 'com.example.synthetic.settings'],
    hidden: [],
    wallpaperId: 'wallpaper_synthetic_01',
    motionEnabled: false, nickname: 'כינוי', roomName: 'סלון',
  };
  const preview = {
    status: 'valid',
    data: {
      protocolVersion: '1.0',
      sourceDeviceId: 'dev_synthetic_a',
      targetDeviceId: 'dev_synthetic_b',
      sourceRevision: 17, targetRevision: 18,
      sourceEtag: '"masach-profile-v1:17:owner"',
      targetEtag: '"masach-profile-v1:18:owner"',
      fields: ['order', 'hidden'],
      current: profileDraftFrom({
        ...profileA, order: ['com.example.synthetic.maps'], hidden: [],
      }),
      proposed: profileDraftFrom({
        ...profileA, order: ['com.example.synthetic.player'], hidden: [],
      }),
      changedFields: ['order'],
      sharedPackageIds: [],
      missingFromTargetPackageIds: ['com.example.synthetic.player'],
      preservedTargetOnlyPackageIds: ['com.example.synthetic.maps'],
      requiresExplicitConfirmation: true,
    },
  };
  const state = {
    lang: 'he',
    gate: 'session',
    screen: 'edit',
    activeDeviceId: 'dev_synthetic_b',
    session: { grants: [ownerA, ownerB] },
    devices: [deviceA, deviceB],
    appCatalogs: {
      dev_synthetic_a: {
        status: 'ready', revision: 1, reportedAt: '2026-12-16T10:00:00Z',
        apps: [{ packageId: 'com.example.synthetic.player', label: '<img src=x onerror=alert(1)>' }],
      },
      dev_synthetic_b: { status: 'ready', revision: 2, reportedAt: '2026-12-16T10:00:00Z', apps: [] },
    },
    profileEditor: {
      status: 'ready',
      profile: profileA,
      etag: profileA.etag,
      revision: 17,
      draft: profileDraftFrom(profileA),
      dirty: false,
      busy: false,
      error: null,
      feedback: null,
      conflict: null,
      copy: {
        sourceDeviceId: 'dev_synthetic_a',
        fields: { order: true, hidden: true, selectionMode: false, motionEnabled: false, wallpaperId: false, roomName: false, nickname: false },
        preview,
        loading: false,
        busy: false,
        feedback: null,
      },
    },
  };
  const html = renderProfileEditorPanelOnly(state, deviceB, ownerB);
  assert.equal(html.includes('<img'), false);
  assert.equal(html.includes('data-action="edit-move-up"'), true);
  assert.equal(html.includes('data-action="edit-toggle-hidden"'), true);
  assert.equal(html.includes('data-testid="copy-preview"'), true);
  assert.equal(html.includes('data-action="copy-confirm"'), true);
  assert.equal(html.includes('com.example.synthetic.player'), true);
  assert.equal(html.includes('data-action="edit-save"'), true);
  // Family member gets only the owner-only denial, no profile rows or copy UI.
  const family = grant('family_remote');
  const denied = renderProfileEditorPanelOnly(state, deviceB, family);
  assert.match(denied, /רק בעל החדר/);
  assert.equal(denied.includes('data-action="edit-save"'), false);
  assert.equal(denied.includes('data-testid="copy-preview"'), false);
});

