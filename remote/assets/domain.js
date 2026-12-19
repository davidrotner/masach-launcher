// Pure domain helpers shared by the UI and the offline tests.
// Everything here is derived only from contract responses; missing values stay
// unknown/unavailable and are never replaced with optimistic defaults.

export const PROTOCOL_VERSION = '1.0';

export const ROLE_PERMISSIONS = Object.freeze({
  room_owner: [
    'device.read', 'remote.control', 'remote.open_app', 'link.share',
    'profile.read', 'profile.write', 'grant.read', 'grant.revoke',
    'update.read', 'update.request', 'transfer.create',
  ],
  family_remote: ['device.read', 'remote.control', 'remote.open_app', 'apps.list_visible'],
  guest_share: ['link.share'],
});

const KNOWN_REJECTIONS = new Set([
  'not_foreground', 'approval_modal_active', 'expired', 'stale_instance',
  'out_of_order', 'action_not_supported', 'package_not_available',
  'link_invalid', 'link_forbidden_target', 'approval_rejected',
  'approval_expired', 'handoff_not_controllable', 'control_paused',
  'device_busy', 'invalid_params', 'duplicate_conflict',
]);

const KNOWN_UPDATE_REJECTIONS = new Set([
  'update_busy', 'download_not_needed', 'update_unavailable', 'mode_invalid',
  'not_supported', 'approval_modal_active', 'control_paused', 'expired',
  'stale_instance', 'out_of_order', 'cancelled',
]);

const KNOWN_UPDATE_ERRORS = new Set([
  'network_unavailable', 'no_space', 'verification_failed', 'wrong_channel',
  'cancelled', 'server_error', 'not_supported', 'signature_mismatch',
  'version_not_higher', 'verification_timeout',
]);

const KNOWN_ERROR_CODES = new Set([
  'network', 'unauthenticated', 'session_expired', 'pairing_failed',
  'pairing_conflict', 'forbidden', 'host_not_allowed', 'origin_not_allowed',
  'csrf_invalid', 'csrf_missing', 'not_found', 'method_not_allowed', 'conflict',
  'control_paused', 'approval_modal_active', 'update_busy', 'request_id_reused',
  'profile_conflict', 'profile_locked', 'precondition_required',
  'payload_too_large', 'unsupported_media_type', 'rate_limited',
  'device_unavailable', 'no_live_connection', 'protocol_version_mismatch',
  'not_supported', 'field_not_active',
  'internal_error', 'invalid_response', 'crypto_unavailable',
]);

export function roleLabelKey(role) {
  return `roles.${role}`;
}

export function isActiveGrant(grant, nowMs = Date.now()) {
  if (!grant || grant.status !== 'active' || grant.revokedAt) return false;
  if (grant.expiresAt) {
    const t = Date.parse(grant.expiresAt);
    if (Number.isFinite(t) && t <= nowMs) return false;
  }
  return true;
}

export function activeGrants(grants, nowMs = Date.now()) {
  return (Array.isArray(grants) ? grants : []).filter((grant) => isActiveGrant(grant, nowMs));
}

export function grantPermissions(grant) {
  if (Array.isArray(grant?.permissions)) return grant.permissions;
  if (grant?.role && ROLE_PERMISSIONS[grant.role]) return ROLE_PERMISSIONS[grant.role];
  return [];
}

export function hasPermission(grant, permission) {
  return grantPermissions(grant).includes(permission);
}

export function grantForDevice(session, device) {
  const grants = activeGrants(session?.grants);
  if (!device) return null;
  const access = device.access || {};
  if (access.grantId) {
    const exact = grants.find((grant) => grant.grantId === access.grantId);
    if (!exact) return null;
    if (access.role && exact.role !== access.role) return null;
    if (exact.deviceId !== device.id) return null;
    return exact;
  }
  if (access.role) {
    return grants.find((grant) => grant.deviceId === device.id && grant.role === access.role) || null;
  }
  return grants.find((grant) => grant.deviceId === device.id) || null;
}

export function buildRoomList(session, devices) {
  const list = Array.isArray(devices) ? devices.slice() : [];
  for (const grant of activeGrants(session?.grants)) {
    if (grant.role !== 'guest_share') continue;
    if (list.some((device) => device.id === grant.deviceId)) continue;
    list.push({
      id: grant.deviceId,
      roomId: grant.room?.id,
      name: grant.room?.name,
      versions: null,
      lastSeen: null,
      availability: null,
      state: null,
      capabilities: null,
      revision: 0,
      access: { grantId: grant.grantId, role: grant.role },
    });
  }
  return list;
}

export function guestGrantForDevice(session, deviceId) {
  return activeGrants(session?.grants).find(
    (grant) => grant.deviceId === deviceId && grant.role === 'guest_share',
  ) || null;
}

export function deriveRoomStatus(device) {
  if (!device || device.availability !== 'online') {
    return { kind: 'unavailable', canControl: false, canStopPlayback: false };
  }
  const st = device.state;
  if (!st) {
    return { kind: 'unknown', canControl: false, canStopPlayback: false };
  }
  const online = true;
  const playback = st.playback || {};
  const supportsStop = Array.isArray(device.capabilities?.supportedActions)
    ? device.capabilities.supportedActions.includes('stopPlayback')
    : Array.isArray(st.capabilities?.supportedActions)
      && st.capabilities.supportedActions.includes('stopPlayback');
  const canStopPlayback = online && supportsStop && playback.status === 'playing';

  if (st.localApproval?.active || st.foreground === 'approval_modal'
    || st.remote?.status === 'approval_modal') {
    return { kind: 'approval_modal', canControl: false, canStopPlayback };
  }
  if (st.remote?.status === 'ended' || st.remote?.reason === 'control_ended') {
    return { kind: 'ended', canControl: false, canStopPlayback: false };
  }
  if (st.foreground === 'external_app' && st.remote?.status === 'active'
    && st.remote.acceptingCommands === true) {
    return { kind: 'active', canControl: false, navigationOnly: true, canStopPlayback };
  }
  if (st.remote?.status === 'paused' || !st.remote?.acceptingCommands
    || st.foreground !== 'home') {
    return { kind: 'paused', canControl: false, canStopPlayback };
  }
  if (st.remote?.status === 'active' && st.remote.acceptingCommands === true) {
    return { kind: 'active', canControl: true, canStopPlayback };
  }
  return { kind: 'paused', canControl: false, canStopPlayback };
}

export function canUseRemoteControl(grant, device, roomStatus = deriveRoomStatus(device)) {
  if (!grant || !hasPermission(grant, 'remote.control')) return false;
  if (roomStatus.navigationOnly) return grant.role === 'room_owner';
  if (!roomStatus.canControl) return false;
  return true;
}

export function homeMode(grant, device) {
  if (!device?.pairedHome || grant?.role !== 'room_owner' || !hasPermission(grant, 'remote.control')) return null;
  const rs = deriveRoomStatus(device);
  if (device.state?.localField) return null;
  if (rs.navigationOnly) return 'home';
  if (rs.kind === 'unavailable' || (rs.kind === 'paused' && ['unknown', 'screen_off'].includes(device.state?.foreground))) return 'wake';
  return null;
}

export function canOpenApps(grant, device, roomStatus = deriveRoomStatus(device)) {
  if (!grant || !hasPermission(grant, 'remote.open_app')) return false;
  if (!roomStatus.canControl) return false;
  const actions = device?.capabilities?.supportedActions || device?.state?.capabilities?.supportedActions;
  return Array.isArray(actions) ? actions.includes('openApp') : true;
}

export function canShareLink(grant) {
  return Boolean(grant && hasPermission(grant, 'link.share'));
}

export function guestScopeExhausted(grant) {
  if (!grant || grant.role !== 'guest_share') return false;
  if (grant.scope?.kind === 'single_link_item') {
    return typeof grant.scope.remainingItems === 'number' && grant.scope.remainingItems <= 0;
  }
  return false;
}

export function canSendLink(grant, device, roomStatus) {
  if (!canShareLink(grant)) return false;
  if (grant.role === 'guest_share') {
    if (guestScopeExhausted(grant)) return false;
    // Guests have no device.read; the hub and TV remain authoritative.
    return true;
  }
  if (!grant || !hasPermission(grant, 'link.share')) return false;
  if (!device || device.availability !== 'online') return false;
  const status = roomStatus || deriveRoomStatus(device);
  if (!status.canControl) return false;
  const actions = device?.capabilities?.supportedActions || device?.state?.capabilities?.supportedActions;
  if (Array.isArray(actions) && !actions.includes('openLink')) return false;
  return true;
}

export function canViewUpdates(grant, device) {
  if (!grant || grant.role !== 'room_owner') return false;
  if (!hasPermission(grant, 'update.read')) return false;
  const updates = device?.capabilities?.updates || device?.state?.capabilities?.updates;
  return updates ? updates.supported === true : true;
}

export function canManageGrants(grant) {
  return Boolean(grant && grant.role === 'room_owner'
    && hasPermission(grant, 'grant.read') && hasPermission(grant, 'grant.revoke'));
}

export function canRevokeGrant(grant) {
  return Boolean(grant && grant.role === 'room_owner' && hasPermission(grant, 'grant.revoke'));
}

export function canLoadApps(grant) {
  if (!grant) return false;
  if (!hasPermission(grant, 'remote.open_app')) return false;
  if (grant.role === 'family_remote') return hasPermission(grant, 'apps.list_visible');
  return grant.role === 'room_owner' && (hasPermission(grant, 'profile.read')
    || hasPermission(grant, 'apps.list_visible'));
}

export function friendlyPackageName(packageId) {
  const parts = String(packageId || '').split('.').filter(Boolean);
  const last = parts[parts.length - 1] || String(packageId || '');
  return last
    .split(/[_-]+/)
    .filter(Boolean)
    .map((word) => (word.length ? word[0].toUpperCase() + word.slice(1) : word))
    .join(' ') || String(packageId || '');
}

export const PROFILE_COPY_FIELDS = Object.freeze([
  'selectionMode', 'order', 'hidden', 'wallpaperId', 'motionEnabled', 'roomName', 'nickname',
]);

const PROFILE_PACKAGE_PATTERN = /^[A-Za-z][A-Za-z0-9_]*(\.[A-Za-z][A-Za-z0-9_]*)+$/;
const PROFILE_CONTROL_PATTERN = /[\u0000-\u001F\u007F]/;
const PROFILE_OWNER_ETAG_PATTERN = /^"masach-profile-v1:(\d+):owner"$/;
const PROFILE_WALLPAPER_PATTERN = /^[a-z0-9][a-z0-9_-]{0,63}$/;

function validPackageList(value, maxItems = 512) {
  if (!Array.isArray(value) || value.length > maxItems) return false;
  const seen = new Set();
  for (const item of value) {
    if (typeof item !== 'string' || item.length > 255 || !PROFILE_PACKAGE_PATTERN.test(item)) return false;
    if (seen.has(item)) return false;
    seen.add(item);
  }
  return true;
}

function validProfileEditable(value) {
  if (!value || typeof value !== 'object' || Array.isArray(value)) return false;
  if (value.schemaVersion !== 1) return false;
  if (!['all', 'selected'].includes(value.selectionMode)) return false;
  if (!validPackageList(value.order) || !validPackageList(value.hidden)) return false;
  const order = new Set(value.order);
  if (!value.hidden.every((pkg) => order.has(pkg))) return false;
  if (typeof value.wallpaperId !== 'string' || !PROFILE_WALLPAPER_PATTERN.test(value.wallpaperId)) return false;
  if (typeof value.motionEnabled !== 'boolean') return false;
  if (typeof value.nickname !== 'string' || [...value.nickname].length > 32
    || PROFILE_CONTROL_PATTERN.test(value.nickname)) return false;
  if (typeof value.roomName !== 'string') return false;
  const roomChars = [...value.roomName];
  if (roomChars.length < 1 || roomChars.length > 64 || PROFILE_CONTROL_PATTERN.test(value.roomName)) return false;
  return true;
}

function ownerEtagMatches(etag, revision) {
  if (typeof etag !== 'string') return false;
  const match = PROFILE_OWNER_ETAG_PATTERN.exec(etag);
  return Boolean(match) && Number(match[1]) === revision;
}

function invalidProfileResult() {
  return Object.freeze({ status: 'invalid', profile: null, revision: null, etag: null });
}

export function deriveProfileDocument(response) {
  if (!response || typeof response !== 'object' || Array.isArray(response)) return invalidProfileResult();
  if (response.view !== 'owner') return invalidProfileResult();
  if (!Number.isInteger(response.revision) || response.revision < 0) return invalidProfileResult();
  if (!ownerEtagMatches(response.etag, response.revision)) return invalidProfileResult();
  if (!validProfileEditable(response)) return invalidProfileResult();
  const profile = Object.freeze({
    schemaVersion: 1,
    view: 'owner',
    revision: response.revision,
    etag: response.etag,
    selectionMode: response.selectionMode,
    order: Object.freeze([...response.order]),
    hidden: Object.freeze([...response.hidden]),
    wallpaperId: response.wallpaperId,
    motionEnabled: response.motionEnabled,
    nickname: response.nickname,
    roomName: response.roomName,
  });
  return Object.freeze({ status: 'valid', profile, revision: response.revision, etag: response.etag });
}

export function profileDraftFrom(profile) {
  if (!profile || typeof profile !== 'object') return null;
  return {
    schemaVersion: 1,
    selectionMode: profile.selectionMode,
    order: Array.isArray(profile.order) ? profile.order.slice() : [],
    hidden: Array.isArray(profile.hidden) ? profile.hidden.slice() : [],
    wallpaperId: profile.wallpaperId,
    motionEnabled: Boolean(profile.motionEnabled),
    nickname: profile.nickname || '',
    roomName: profile.roomName || '',
  };
}

export function cloneProfileDraft(draft) {
  return profileDraftFrom(draft);
}

export function profileDraftEquals(a, b) {
  if (!a || !b) return false;
  return a.schemaVersion === b.schemaVersion
    && a.selectionMode === b.selectionMode
    && a.wallpaperId === b.wallpaperId
    && Boolean(a.motionEnabled) === Boolean(b.motionEnabled)
    && a.nickname === b.nickname
    && a.roomName === b.roomName
    && JSON.stringify(a.order || []) === JSON.stringify(b.order || [])
    && JSON.stringify(a.hidden || []) === JSON.stringify(b.hidden || []);
}

export function profileChangedFields(current, draft) {
  if (!current || !draft) return [];
  const changed = [];
  for (const field of PROFILE_COPY_FIELDS) {
    if (field === 'order' || field === 'hidden') {
      if (JSON.stringify(current[field] || []) !== JSON.stringify(draft[field] || [])) changed.push(field);
    } else if (current[field] !== draft[field]) {
      changed.push(field);
    }
  }
  return changed;
}

export function validateProfileDraft(draft) {
  if (!draft || typeof draft !== 'object') return { ok: false, key: 'profile.invalidDraft' };
  if (!validProfileEditable({ ...draft, schemaVersion: 1 })) {
    if (typeof draft.roomName !== 'string' || [...draft.roomName].length < 1
      || [...draft.roomName].length > 64 || PROFILE_CONTROL_PATTERN.test(draft.roomName || '')) {
      return { ok: false, key: 'profile.invalidRoomName' };
    }
    if (typeof draft.nickname !== 'string' || [...draft.nickname].length > 32
      || PROFILE_CONTROL_PATTERN.test(draft.nickname || '')) {
      return { ok: false, key: 'profile.invalidNickname' };
    }
    if (typeof draft.wallpaperId !== 'string' || !PROFILE_WALLPAPER_PATTERN.test(draft.wallpaperId)) {
      return { ok: false, key: 'profile.invalidWallpaper' };
    }
    return { ok: false, key: 'profile.invalidDraft' };
  }
  return { ok: true, key: null };
}

export function toggleProfileHidden(draft, packageId) {
  if (!draft || !Array.isArray(draft.order) || !draft.order.includes(packageId)) return null;
  const hidden = new Set(draft.hidden || []);
  if (hidden.has(packageId)) hidden.delete(packageId);
  else hidden.add(packageId);
  return {
    ...cloneProfileDraft(draft),
    hidden: draft.order.filter((pkg) => hidden.has(pkg)),
  };
}

export function moveProfilePackage(draft, packageId, direction) {
  if (!draft || !Array.isArray(draft.order) || ![-1, 1].includes(direction)) return null;
  const index = draft.order.indexOf(packageId);
  if (index < 0) return null;
  const targetIndex = index + direction;
  if (targetIndex < 0 || targetIndex >= draft.order.length) return null;
  const order = draft.order.slice();
  [order[index], order[targetIndex]] = [order[targetIndex], order[index]];
  const hidden = new Set(draft.hidden || []);
  return {
    ...cloneProfileDraft(draft),
    order,
    hidden: order.filter((pkg) => hidden.has(pkg)),
  };
}

export function deriveProfileWriteResult(response) {
  if (!response || typeof response !== 'object' || Array.isArray(response)) return { valid: false };
  if (response.protocolVersion !== '1.0' || response.applied !== true) return { valid: false };
  if (typeof response.deviceId !== 'string' || !response.deviceId) return { valid: false };
  if (!Number.isInteger(response.revision) || response.revision < 1) return { valid: false };
  if (!ownerEtagMatches(response.etag, response.revision)) return { valid: false };
  return { valid: true, deviceId: response.deviceId, revision: response.revision, etag: response.etag };
}

function invalidCopyResult() {
  return Object.freeze({ status: 'invalid', data: null });
}

export function deriveProfileCopyPreview(response) {
  if (!response || typeof response !== 'object' || Array.isArray(response)) return invalidCopyResult();
  if (response.protocolVersion !== '1.0') return invalidCopyResult();
  if (typeof response.sourceDeviceId !== 'string' || typeof response.targetDeviceId !== 'string'
    || !response.sourceDeviceId || !response.targetDeviceId
    || response.sourceDeviceId === response.targetDeviceId) return invalidCopyResult();
  if (!Number.isInteger(response.sourceRevision) || response.sourceRevision < 0
    || !Number.isInteger(response.targetRevision) || response.targetRevision < 0) return invalidCopyResult();
  if (!ownerEtagMatches(response.sourceEtag, response.sourceRevision)
    || !ownerEtagMatches(response.targetEtag, response.targetRevision)) return invalidCopyResult();
  if (!Array.isArray(response.fields) || response.fields.length < 1 || response.fields.length > 7
    || new Set(response.fields).size !== response.fields.length
    || !response.fields.every((field) => PROFILE_COPY_FIELDS.includes(field))) return invalidCopyResult();
  if (!validProfileEditable(response.current) || !validProfileEditable(response.proposed)) return invalidCopyResult();
  if (!Array.isArray(response.changedFields) || response.changedFields.length > 7
    || new Set(response.changedFields).size !== response.changedFields.length
    || !response.changedFields.every((field) => response.fields.includes(field))) return invalidCopyResult();
  const computedChanged = profileChangedFields(response.current, response.proposed)
    .filter((field) => response.fields.includes(field));
  if (JSON.stringify(computedChanged) !== JSON.stringify(response.changedFields)) return invalidCopyResult();
  for (const key of ['sharedPackageIds', 'missingFromTargetPackageIds', 'preservedTargetOnlyPackageIds']) {
    if (!validPackageList(response[key])) return invalidCopyResult();
  }
  const shared = new Set(response.sharedPackageIds);
  const missing = new Set(response.missingFromTargetPackageIds);
  const preserved = new Set(response.preservedTargetOnlyPackageIds);
  if ([...shared].some((pkg) => missing.has(pkg) || preserved.has(pkg))
    || [...missing].some((pkg) => preserved.has(pkg))) return invalidCopyResult();
  const targetOrder = new Set(response.current.order);
  if ([...shared].some((pkg) => !targetOrder.has(pkg))) return invalidCopyResult();
  const expectedPreserved = response.current.order.filter((pkg) => !shared.has(pkg));
  if (JSON.stringify([...preserved]) !== JSON.stringify(expectedPreserved)) return invalidCopyResult();
  if (response.requiresExplicitConfirmation !== true) return invalidCopyResult();
  return Object.freeze({
    status: 'valid',
    data: Object.freeze({
      protocolVersion: '1.0',
      sourceDeviceId: response.sourceDeviceId,
      targetDeviceId: response.targetDeviceId,
      sourceRevision: response.sourceRevision,
      targetRevision: response.targetRevision,
      sourceEtag: response.sourceEtag,
      targetEtag: response.targetEtag,
      fields: Object.freeze([...response.fields]),
      current: profileDraftFrom(response.current),
      proposed: profileDraftFrom(response.proposed),
      changedFields: Object.freeze([...response.changedFields]),
      sharedPackageIds: Object.freeze([...response.sharedPackageIds]),
      missingFromTargetPackageIds: Object.freeze([...response.missingFromTargetPackageIds]),
      preservedTargetOnlyPackageIds: Object.freeze([...response.preservedTargetOnlyPackageIds]),
      requiresExplicitConfirmation: true,
    }),
  });
}

export function deriveProfileCopyResult(response) {
  if (!response || typeof response !== 'object' || Array.isArray(response)) return { valid: false };
  if (response.protocolVersion !== '1.0' || response.applied !== true) return { valid: false };
  if (typeof response.sourceDeviceId !== 'string' || typeof response.targetDeviceId !== 'string') return { valid: false };
  if (!Number.isInteger(response.revision) || response.revision < 1) return { valid: false };
  if (!ownerEtagMatches(response.etag, response.revision)) return { valid: false };
  if (!Array.isArray(response.fields) || response.fields.length < 1
    || !response.fields.every((field) => PROFILE_COPY_FIELDS.includes(field))) return { valid: false };
  for (const key of ['copiedPackageIds', 'missingFromTargetPackageIds', 'preservedTargetOnlyPackageIds']) {
    if (!validPackageList(response[key])) return { valid: false };
  }
  return {
    valid: true,
    sourceDeviceId: response.sourceDeviceId,
    targetDeviceId: response.targetDeviceId,
    revision: response.revision,
    etag: response.etag,
    fields: response.fields,
    copiedPackageIds: response.copiedPackageIds,
    missingFromTargetPackageIds: response.missingFromTargetPackageIds,
    preservedTargetOnlyPackageIds: response.preservedTargetOnlyPackageIds,
  };
}

export function canEditProfile(grant) {
  return Boolean(grant && grant.role === 'room_owner'
    && hasPermission(grant, 'profile.read')
    && hasPermission(grant, 'profile.write'));
}

export function canCopyFromRoom(grant) {
  return Boolean(grant && grant.role === 'room_owner' && hasPermission(grant, 'profile.read'));
}

export function copySourceRooms(session, devices, targetDeviceId) {
  const rooms = buildRoomList(session, devices);
  const target = rooms.find((device) => device.id === targetDeviceId);
  const targetGrant = target ? grantForDevice(session, target) : null;
  if (!target || !canEditProfile(targetGrant)) return [];
  return rooms.filter((device) => {
    if (!device || device.id === targetDeviceId) return false;
    const grant = grantForDevice(session, device);
    return Boolean(grant && canCopyFromRoom(grant));
  });
}

export function canSaveProfile(grant, device) {
  if (!canEditProfile(grant)) return false;
  if (!device || device.availability !== 'online' || !device.state) return false;
  const st = device.state;
  if (st.localApproval?.active || st.foreground === 'approval_modal'
    || st.remote?.status === 'approval_modal') return false;
  return true;
}

export function appsFromProfile(profile) {
  if (!profile || typeof profile !== 'object') return [];
  if (Array.isArray(profile.visibleApps)) {
    return profile.visibleApps
      .filter((app) => app && typeof app.packageId === 'string')
      .map((app) => ({
        packageId: app.packageId,
        label: typeof app.label === 'string' && app.label.trim()
          ? app.label
          : friendlyPackageName(app.packageId),
        ...(typeof app.icon === 'string' ? { icon: app.icon } : {}),
      }));
  }
  if (profile.view === 'family_remote') return [];
  const labels = profile.labels && typeof profile.labels === 'object' ? profile.labels : {};
  const hidden = new Set(Array.isArray(profile.hidden) ? profile.hidden : []);
  const order = Array.isArray(profile.order) ? profile.order : [];
  return order
    .filter((pkg) => typeof pkg === 'string' && !hidden.has(pkg))
    .map((pkg) => ({
      packageId: pkg,
      label: typeof labels[pkg] === 'string' && labels[pkg].trim()
        ? labels[pkg]
        : friendlyPackageName(pkg),
    }));
}

const CATALOG_PACKAGE_PATTERN = /^[A-Za-z][A-Za-z0-9_]*(\.[A-Za-z][A-Za-z0-9_]*)+$/;
const CATALOG_CONTROL_PATTERN = /[\u0000-\u001F\u007F]/;

export function deriveAppCatalog(response) {
  const invalid = Object.freeze({ status: 'invalid', apps: [], revision: null, reportedAt: null });
  if (!response || typeof response !== 'object' || Array.isArray(response)) return invalid;
  if (response.availability === 'unknown') {
    if (response.catalog !== null) return invalid;
    return Object.freeze({ status: 'unknown', apps: [], revision: null, reportedAt: null });
  }
  if (response.availability !== 'available') return invalid;
  const catalog = response.catalog;
  if (!catalog || typeof catalog !== 'object' || Array.isArray(catalog)) return invalid;
  if (!Number.isInteger(catalog.revision) || catalog.revision < 0 || catalog.revision > 2147483647) return invalid;
  if (typeof catalog.reportedAt !== 'string' || !Number.isFinite(Date.parse(catalog.reportedAt))) return invalid;
  if (!Array.isArray(catalog.visibleApps) || catalog.visibleApps.length > 512) return invalid;
  const seen = new Set();
  const apps = [];
  for (const app of catalog.visibleApps) {
    if (!app || typeof app !== 'object' || Array.isArray(app)) return invalid;
    const { packageId, label } = app;
    if (typeof packageId !== 'string' || packageId.length > 255
      || !CATALOG_PACKAGE_PATTERN.test(packageId) || seen.has(packageId)) return invalid;
    if (typeof label !== 'string' || !label.trim() || [...label].length > 128
      || CATALOG_CONTROL_PATTERN.test(label)) return invalid;
    seen.add(packageId);
    const icon = typeof app.icon === 'string' && app.icon.length <= 24576
      && /^data:image\/png;base64,[A-Za-z0-9+/]+={0,2}$/.test(app.icon) ? app.icon : null;
    apps.push(icon ? { packageId, label, icon } : { packageId, label });
  }
  return Object.freeze({
    status: 'available',
    apps: Object.freeze(apps),
    revision: catalog.revision,
    reportedAt: catalog.reportedAt,
  });
}

export function appCatalogStateFromDerived(parsed) {
  if (parsed?.status === 'unknown') {
    return Object.freeze({
      status: 'unknown',
      apps: Object.freeze([]),
      error: null,
      revision: null,
      reportedAt: null,
    });
  }
  if (parsed?.status !== 'available' || !Array.isArray(parsed.apps)) {
    return Object.freeze({
      status: 'error',
      apps: Object.freeze([]),
      error: Object.freeze({ key: 'remote.appsError' }),
      revision: null,
      reportedAt: null,
    });
  }
  return Object.freeze({
    status: 'ready',
    apps: parsed.apps,
    error: null,
    revision: parsed.revision,
    reportedAt: parsed.reportedAt,
  });
}

export function canOpenCatalogApp(grant, device, catalog, packageId,
  roomStatus = deriveRoomStatus(device)) {
  if (typeof packageId !== 'string' || !packageId) return false;
  if (!canOpenApps(grant, device, roomStatus)) return false;
  if (!catalog || catalog.status !== 'ready' || !Array.isArray(catalog.apps)) return false;
  return catalog.apps.some((app) => app.packageId === packageId);
}

export function canRequestAppOpen(grant, device, catalog, packageId, {
  roomStatus = deriveRoomStatus(device),
  busy = false,
} = {}) {
  if (busy) return false;
  return canOpenCatalogApp(grant, device, catalog, packageId, roomStatus);
}

export const LOCAL_FIELD_TOKENS = Object.freeze(['nickname']);
export const LOCAL_FIELD_TEXT_MAX = 32;
const LOCAL_FIELD_ID_PATTERN = /^[A-Za-z0-9][A-Za-z0-9._-]{7,127}$/;
const LOCAL_FIELD_CONTROL_PATTERN = /[\u0000-\u001F\u007F]/;
const SCREENSHOT_MAX_BYTES = 4194304;
const SCREENSHOT_MAX_DIMENSION = 4096;
const SCREENSHOT_BASE64_PATTERN = /^[A-Za-z0-9+/]+={0,2}$/;
const SCREENSHOT_SHA_PATTERN = /^[0-9a-f]{64}$/;

function parsedLocalFieldCapability(caps) {
  if (!caps || typeof caps !== 'object' || Array.isArray(caps)) return null;
  const lft = caps.localFieldTyping;
  if (!lft || typeof lft !== 'object' || Array.isArray(lft) || lft.supported !== true) return null;
  const actions = caps.supportedActions;
  if (!Array.isArray(actions) || !actions.includes('field.type')) return null;
  if (!Array.isArray(lft.fieldTokens) || !lft.fieldTokens.length
    || !lft.fieldTokens.every((token) => LOCAL_FIELD_TOKENS.includes(token))) return null;
  if (!lft.fieldTokens.includes('nickname')) return null;
  if (!Number.isInteger(lft.maxTextLength) || lft.maxTextLength < 1 || lft.maxTextLength > LOCAL_FIELD_TEXT_MAX) return null;
  return Object.freeze({
    supported: true,
    fieldTokens: Object.freeze([...lft.fieldTokens]),
    maxTextLength: lft.maxTextLength,
  });
}

export function localFieldCapability(device) {
  const unsupported = Object.freeze({ supported: false, fieldTokens: [], maxTextLength: 0 });
  const caps = device?.state?.capabilities || device?.capabilities;
  const parsed = parsedLocalFieldCapability(caps);
  return parsed || unsupported;
}

export function validLocalFieldFocus(device) {
  const lf = device?.state?.localField;
  if (!lf || typeof lf !== 'object' || Array.isArray(lf)) return null;
  if (!LOCAL_FIELD_TOKENS.includes(lf.token)) return null;
  if (typeof lf.focusId !== 'string' || !LOCAL_FIELD_ID_PATTERN.test(lf.focusId)) return null;
  return { token: lf.token, focusId: lf.focusId };
}

export function canTypeInLocalField(grant, device, roomStatus = deriveRoomStatus(device)) {
  if (!grant || grant.role !== 'room_owner' || !hasPermission(grant, 'remote.control')) return false;
  if (!device || device.availability !== 'online' || !device.state) return false;
  if (!roomStatus || roomStatus.kind !== 'active' || !roomStatus.canControl) return false;
  const cap = localFieldCapability(device);
  if (!cap.supported) return false;
  const focus = validLocalFieldFocus(device);
  if (!focus) return false;
  return cap.fieldTokens.includes(focus.token);
}

export function validateLocalFieldText(text, maxTextLength = LOCAL_FIELD_TEXT_MAX) {
  if (typeof text !== 'string') return { ok: false, key: 'field.invalidText' };
  if (LOCAL_FIELD_CONTROL_PATTERN.test(text)) return { ok: false, key: 'field.invalidText' };
  const limit = Math.min(LOCAL_FIELD_TEXT_MAX, Number.isInteger(maxTextLength) && maxTextLength > 0 ? maxTextLength : LOCAL_FIELD_TEXT_MAX);
  if ([...text].length > limit) return { ok: false, key: 'field.tooLong' };
  return { ok: true, key: null };
}

function parsedScreenshotCapability(caps) {
  if (!caps || typeof caps !== 'object' || Array.isArray(caps)) return null;
  const shot = caps.homeScreenshot;
  if (!shot || typeof shot !== 'object' || Array.isArray(shot) || shot.supported !== true) return null;
  if (shot.format !== 'png' || typeof shot.requiresPhysicalApprovalPerCapture !== 'boolean' || shot.homeWindowOnly !== true) return null;
  for (const [key, max] of [['maxBytes', SCREENSHOT_MAX_BYTES], ['maxWidth', SCREENSHOT_MAX_DIMENSION], ['maxHeight', SCREENSHOT_MAX_DIMENSION]]) {
    if (!Number.isInteger(shot[key]) || shot[key] < 1 || shot[key] > max) return null;
  }
  return Object.freeze({
    supported: true,
    format: 'png',
    maxBytes: shot.maxBytes,
    maxWidth: shot.maxWidth,
    maxHeight: shot.maxHeight,
    requiresPhysicalApprovalPerCapture: shot.requiresPhysicalApprovalPerCapture,
    homeWindowOnly: true,
  });
}

export function homeScreenshotCapability(device) {
  const unsupported = Object.freeze({ supported: false, format: 'png', maxBytes: 0, maxWidth: 0, maxHeight: 0 });
  const caps = device?.state?.capabilities || device?.capabilities;
  return parsedScreenshotCapability(caps) || unsupported;
}

export function canRequestScreenshot(grant, device, roomStatus = deriveRoomStatus(device)) {
  if (!grant || grant.role !== 'room_owner' || !hasPermission(grant, 'remote.control')) return false;
  if (!device || device.availability !== 'online' || !device.state) return false;
  if (!roomStatus || roomStatus.kind !== 'active' || !roomStatus.canControl) return false;
  return homeScreenshotCapability(device).supported;
}

const SCREENSHOT_STATUSES = new Set([
  'pending_approval', 'ready', 'delivered', 'rejected', 'expired', 'cancelled', 'failed',
]);
export const SCREENSHOT_REJECTION_CODES = new Set([
  'approval_rejected', 'approval_expired', 'delivery_expired', 'protected_content',
  'not_foreground', 'external_app', 'capture_failed', 'unsupported', 'invalid_request',
  'expired', 'cancelled', 'stale_instance', 'out_of_order',
]);

function validScreenshotImageMeta(image) {
  if (!image || typeof image !== 'object' || Array.isArray(image)) return null;
  if (image.mimeType !== 'image/png') return null;
  if (!Number.isInteger(image.bytes) || image.bytes < 1 || image.bytes > SCREENSHOT_MAX_BYTES) return null;
  if (!Number.isInteger(image.width) || image.width < 1 || image.width > SCREENSHOT_MAX_DIMENSION) return null;
  if (!Number.isInteger(image.height) || image.height < 1 || image.height > SCREENSHOT_MAX_DIMENSION) return null;
  if (typeof image.sha256 !== 'string' || !SCREENSHOT_SHA_PATTERN.test(image.sha256)) return null;
  if (typeof image.capturedAt !== 'string' || !Number.isFinite(Date.parse(image.capturedAt))) return null;
  return Object.freeze({
    mimeType: image.mimeType,
    bytes: image.bytes,
    width: image.width,
    height: image.height,
    sha256: image.sha256,
    capturedAt: image.capturedAt,
  });
}

function validScreenshotRejection(rejection) {
  if (!rejection || typeof rejection !== 'object' || Array.isArray(rejection)) return null;
  if (!SCREENSHOT_REJECTION_CODES.has(rejection.code)) return null;
  if (typeof rejection.retryable !== 'boolean') return null;
  return Object.freeze({ code: rejection.code, retryable: rejection.retryable });
}

export function deriveScreenshotStatus(response, { deviceId = null, requestId = null } = {}) {
  const invalid = Object.freeze({ valid: false, status: null, image: null, rejection: null });
  if (!response || typeof response !== 'object' || Array.isArray(response)) return invalid;
  if (response.protocolVersion !== '1.0') return invalid;
  if (typeof response.deviceId !== 'string' || !response.deviceId) return invalid;
  if (typeof response.requestId !== 'string' || !response.requestId) return invalid;
  if (deviceId && response.deviceId !== deviceId) return invalid;
  if (requestId && response.requestId !== requestId) return invalid;
  if (!SCREENSHOT_STATUSES.has(response.status)) return invalid;
  if (typeof response.acceptedAt !== 'string' || !Number.isFinite(Date.parse(response.acceptedAt))) return invalid;
  if (typeof response.expiresAt !== 'string' || !Number.isFinite(Date.parse(response.expiresAt))) return invalid;
  const completed = response.completedAt;
  if (completed !== null && (typeof completed !== 'string' || !Number.isFinite(Date.parse(completed)))) return invalid;
  const image = response.image === null ? null : validScreenshotImageMeta(response.image);
  if (response.image !== null && !image) return invalid;
  const rejection = response.rejection === null ? null : validScreenshotRejection(response.rejection);
  if (response.rejection !== null && !rejection) return invalid;
  if (response.status === 'pending_approval') {
    if (completed !== null || image !== null || rejection !== null) return invalid;
  } else if (response.status === 'ready') {
    if (completed === null || image === null || rejection !== null) return invalid;
  } else if (response.status === 'delivered') {
    if (completed === null || image !== null || rejection !== null) return invalid;
  } else if (completed === null || image !== null || rejection === null) {
    return invalid;
  }
  return Object.freeze({
    valid: true,
    deviceId: response.deviceId,
    requestId: response.requestId,
    status: response.status,
    acceptedAt: response.acceptedAt,
    expiresAt: response.expiresAt,
    completedAt: completed,
    image,
    rejection,
  });
}

export function screenshotRejectionKey(code) {
  return SCREENSHOT_REJECTION_CODES.has(code)
    ? `screenshot.rejection.${code}`
    : 'screenshot.rejection.unknown';
}

export function deriveScreenshotContent(response, { deviceId = null, requestId = null } = {}) {
  const invalid = Object.freeze({ valid: false, image: null });
  if (!response || typeof response !== 'object' || Array.isArray(response)) return invalid;
  if (response.protocolVersion !== '1.0' || response.mimeType !== 'image/png') return invalid;
  if (typeof response.deviceId !== 'string' || !response.deviceId) return invalid;
  if (typeof response.requestId !== 'string' || !response.requestId) return invalid;
  if (deviceId && response.deviceId !== deviceId) return invalid;
  if (requestId && response.requestId !== requestId) return invalid;
  if (!Number.isInteger(response.bytes) || response.bytes < 1 || response.bytes > SCREENSHOT_MAX_BYTES) return invalid;
  if (!Number.isInteger(response.width) || response.width < 1 || response.width > SCREENSHOT_MAX_DIMENSION) return invalid;
  if (!Number.isInteger(response.height) || response.height < 1 || response.height > SCREENSHOT_MAX_DIMENSION) return invalid;
  if (typeof response.sha256 !== 'string' || !SCREENSHOT_SHA_PATTERN.test(response.sha256)) return invalid;
  if (typeof response.capturedAt !== 'string' || !Number.isFinite(Date.parse(response.capturedAt))) return invalid;
  const b64 = response.imageBase64;
  if (typeof b64 !== 'string' || b64.length < 8 || b64.length > 5592408
    || !SCREENSHOT_BASE64_PATTERN.test(b64)) return invalid;
  const padding = b64.endsWith('==') ? 2 : b64.endsWith('=') ? 1 : 0;
  const decodedBytes = Math.floor((b64.length * 3) / 4) - padding;
  if (decodedBytes !== response.bytes) return invalid;
  return Object.freeze({
    valid: true,
    image: Object.freeze({
      mimeType: 'image/png',
      bytes: response.bytes,
      width: response.width,
      height: response.height,
      sha256: response.sha256,
      capturedAt: response.capturedAt,
      dataUrl: `data:image/png;base64,${b64}`,
    }),
  });
}

export function rejectionMessageKey(code) {
  return KNOWN_REJECTIONS.has(code) ? `rejection.${code}` : 'rejection.unknown';
}

export function commandOutcome(statusObj, options = {}) {
  const status = statusObj?.status;
  const action = statusObj?.action;
  if (status === 'pending') {
    return { tone: 'pending', key: 'cmd.pending' };
  }
  if (status === 'applied') {
    if (action === 'openLink') {
      const disposition = statusObj?.result?.disposition;
      if (disposition === 'built_in_player_opening') {
        return { tone: 'ok', key: 'link.applied.player' };
      }
      if (disposition === 'service_app_handoff') {
        return { tone: 'ok', key: 'link.applied.service' };
      }
      if (disposition === 'external_browser_handoff') {
        return { tone: 'ok', key: 'link.applied.browser' };
      }
      return { tone: 'ok', key: 'link.applied.generic' };
    }
    if (action === 'openApp' || statusObj?.result?.outcome === 'app_launched') {
      return { tone: 'ok', key: 'cmd.applied.app' };
    }
    if (action === 'stopPlayback' || statusObj?.result?.outcome === 'playback_stopped') {
      return { tone: 'ok', key: 'cmd.applied.stop' };
    }
    if (action === 'field.type' || statusObj?.result?.outcome === 'field_typed') {
      return { tone: 'ok', key: 'field.applied' };
    }
    return { tone: 'ok', key: 'cmd.applied' };
  }
  if (status === 'rejected') {
    const code = statusObj?.rejection?.code;
    return { tone: 'error', key: rejectionMessageKey(code), code };
  }
  if (status === 'expired') {
    return { tone: 'error', key: options.link ? 'rejection.expired' : 'cmd.expired' };
  }
  if (status === 'cancelled') {
    return { tone: 'warn', key: 'cmd.cancelled' };
  }
  if (status === 'unknown') {
    return { tone: 'warn', key: options.link ? 'link.unknown' : 'cmd.unknown' };
  }
  return { tone: 'error', key: 'cmd.unknown' };
}

export function updateRejectionKey(code) {
  return KNOWN_UPDATE_REJECTIONS.has(code)
    ? `updates.rejection.${code}`
    : 'updates.commandRejected';
}

export function updateErrorKey(code) {
  return KNOWN_UPDATE_ERRORS.has(code) ? `updates.error.${code}` : 'error.generic';
}

export function errorPresentation(error, langNowMs = Date.now()) {
  const code = error?.code || 'generic';
  const key = KNOWN_ERROR_CODES.has(code) ? `error.${code}` : 'error.generic';
  const vars = {};
  if (code === 'rate_limited') {
    const retry = Number(error?.retryAfter);
    vars.seconds = Number.isFinite(retry) && retry > 0 ? Math.ceil(retry) : 30;
  }
  const supportCode = typeof error?.supportCode === 'string' && /^SUP-[A-Z0-9]{6}$/.test(error.supportCode)
    ? error.supportCode
    : null;
  return { key, vars, supportCode };
}

export function deriveUpdateView(response) {
  const availability = response?.availability || 'unavailable';
  const lastSeen = response?.lastSeen || null;
  const staleFlag = response?.stale === true;
  const state = response?.state || null;
  const live = availability === 'online' && !staleFlag && Boolean(state);
  const effectiveStale = !live;
  if (!state) {
    return {
      hasState: false,
      live: false,
      stale: true,
      availability,
      lastSeen,
      state: null,
      verificationVerified: false,
      verificationKey: 'updates.verification.stale',
      installVerified: false,
      downloadReady: false,
    };
  }
  const verification = state.verification || {};
  const verificationVerified = live
    && verification.status === 'verified'
    && verification.expectedVersionCode != null
    && verification.expectedVersionCode === verification.reportedVersionCode;
  const verificationKey = !live
    ? 'updates.verification.stale'
    : verificationVerified
      ? 'updates.verification.verified'
      : verification.status === 'awaiting_report'
        ? 'updates.verification.awaiting_report'
        : 'updates.verification.unverified';
  const installVerified = Boolean(
    verificationVerified
    && state.install?.status === 'verified'
    && state.install?.approvalPolicy === 'tv_physical_remote_only',
  );
  const installStatusKey = state.install?.status === 'verified' && !installVerified
    ? 'updates.verification.stale'
    : `updates.installStatus.${state.install?.status || 'idle'}`;
  const downloadStatusKey = `updates.downloadStatus.${state.download?.status || 'none'}`;
  const downloadReady = live && state.download?.status === 'ready';
  return {
    hasState: true,
    live,
    stale: effectiveStale,
    availability,
    lastSeen,
    state,
    verificationVerified,
    verificationKey,
    installVerified,
    installStatusKey,
    downloadStatusKey,
    downloadReady,
  };
}

export function updateCommandOutcome(statusObj) {
  const status = statusObj?.status;
  if (status === 'pending') return { tone: 'pending', key: 'updates.commandPending' };
  if (status === 'acknowledged') return { tone: 'ok', key: 'updates.commandAcknowledged' };
  if (status === 'rejected') {
    return { tone: 'error', key: updateRejectionKey(statusObj?.rejectionCode) };
  }
  if (status === 'expired') return { tone: 'error', key: 'updates.commandExpired' };
  if (status === 'cancelled') return { tone: 'warn', key: 'updates.commandCancelled' };
  return { tone: 'warn', key: 'updates.commandUnknown' };
}

export function scopeLabelKey(scope) {
  return scope?.kind === 'single_link_item' ? 'trust.scope.single' : 'trust.scope.room';
}

export function formatVerificationNumber(value) {
  const digits = String(value || '').replace(/\D/g, '').slice(0, 6);
  return digits.length === 6 ? `${digits.slice(0, 3)} ${digits.slice(3)}` : digits;
}

/* -------------------------------------------------------------------------- */
/* 2.2 JPEG/PNG image + gated MP4 video transfers (fail-closed client)        */
/* -------------------------------------------------------------------------- */

export const IMAGE_TRANSFER_MAX_BYTES = 26214400;
export const VIDEO_TRANSFER_MAX_BYTES = 524288000;
export const IMAGE_TRANSFER_MAX_PIXELS = 50000000;
export const IMAGE_TRANSFER_MAX_CHUNK_BYTES = 4194304;
export const IMAGE_TRANSFER_HEADER_BYTES = 1048576;
export const IMAGE_TRANSFER_MEDIA_TYPES = Object.freeze(['image/jpeg', 'image/png']);
export const VIDEO_TRANSFER_MEDIA_TYPES = Object.freeze(['video/mp4']);
export const TRANSFER_MEDIA_TYPES = Object.freeze(['image/jpeg', 'image/png', 'video/mp4']);
const TRANSFER_KIND_BY_MEDIA_TYPE = Object.freeze({
  'image/jpeg': 'image',
  'image/png': 'image',
  'video/mp4': 'video',
});
const TRANSFER_MAX_BYTES_BY_MEDIA_TYPE = Object.freeze({
  'image/jpeg': IMAGE_TRANSFER_MAX_BYTES,
  'image/png': IMAGE_TRANSFER_MAX_BYTES,
  'video/mp4': VIDEO_TRANSFER_MAX_BYTES,
});

const TRANSFER_ID_PATTERN = /^[A-Za-z0-9][A-Za-z0-9._-]{7,127}$/;
const TRANSFER_SHA_PATTERN = /^[0-9a-f]{64}$/;
const TRANSFER_REASON_PATTERN = /^[a-z0-9_]{1,64}$/;
const TRANSFER_STATES = new Set([
  'created', 'uploading', 'verifying', 'ready_for_target', 'rejected', 'expired', 'cancelled',
]);
const TRANSFER_COMPLETE_STATES = new Set(['verifying', 'ready_for_target', 'rejected', 'expired']);
const HEIC_BRANDS = new Set(['heic', 'heix', 'hevc', 'hevx', 'heim', 'heis', 'hevm', 'hevs', 'mif1', 'msf1']);
const ISO_MEDIA_BRANDS = new Set([
  'isom', 'iso2', 'iso5', 'iso6', 'mp41', 'mp42', 'mp71', 'avc1', 'm4v ', 'dash', 'msdh', 'msix',
  'qt  ',
]);
const VIDEO_EXTENSIONS = new Set(['mp4', 'm4v', 'mov', 'avi', 'mkv', 'webm', '3gp']);
const HEIC_EXTENSIONS = new Set(['heic', 'heif']);
const HEIC_TYPES = new Set(['image/heic', 'image/heif', 'image/heic-sequence', 'image/heif-sequence']);
const MP4_ALLOWED_BRANDS = new Set([
  'isom', 'iso2', 'iso3', 'iso4', 'iso5', 'iso6', 'iso7', 'iso8', 'iso9',
  'mp41', 'mp42', 'mp71', 'avc1', 'avc3', 'M4V ', 'maxi',
]);
const MP4_PLAYLIST_BRANDS = new Set(['dash', 'msdh', 'msix']);
const MP4_UNSAFE_BRANDS = new Set([
  'qt  ', 'mqt ', 'heic', 'heix', 'heim', 'heis', 'hevc', 'hevx', 'mif1', 'msf1',
  'avif', 'avis', 'M4A ', 'M4B ', 'M4P ', '3gp4', '3gp5', '3gp6', '3g2a', 'f4v ', 'isml',
]);
const JPEG_SOF_MARKERS = new Set([
  0xC0, 0xC1, 0xC2, 0xC3, 0xC5, 0xC6, 0xC7, 0xC9, 0xCA, 0xCB, 0xCD, 0xCE, 0xCF,
]);

export function transferKindForMediaType(mediaType) {
  return Object.prototype.hasOwnProperty.call(TRANSFER_KIND_BY_MEDIA_TYPE, mediaType)
    ? TRANSFER_KIND_BY_MEDIA_TYPE[mediaType] : null;
}

export function transferMaxBytesForMediaType(mediaType) {
  return Object.prototype.hasOwnProperty.call(TRANSFER_MAX_BYTES_BY_MEDIA_TYPE, mediaType)
    ? TRANSFER_MAX_BYTES_BY_MEDIA_TYPE[mediaType] : null;
}

function transferValidTimestamp(value) {
  return typeof value === 'string' && value.length <= 40 && Number.isFinite(Date.parse(value));
}

function transferPositiveInt(value) {
  return Number.isInteger(value) && value >= 0 && value <= Number.MAX_SAFE_INTEGER;
}

function isUint8Array(value) {
  return value instanceof Uint8Array
    || (value && typeof value === 'object' && typeof value.byteLength === 'number'
      && typeof value.length === 'number' && value.BYTES_PER_ELEMENT === 1);
}

export function imageTransferCapability(device) {
  const unsupported = Object.freeze({ supported: false, images: false, video: false });
  const caps = device?.state?.capabilities || device?.capabilities;
  const t = caps && typeof caps === 'object' ? caps.transfers : null;
  if (!t || typeof t !== 'object' || Array.isArray(t)) return unsupported;
  const images = t.images === true;
  return Object.freeze({
    supported: t.supported === true && images,
    images,
    video: t.video === true,
  });
}

export function videoTransferCapability(device) {
  const unsupported = Object.freeze({ supported: false, video: false });
  const caps = device?.state?.capabilities || device?.capabilities;
  const t = caps && typeof caps === 'object' ? caps.transfers : null;
  if (!t || typeof t !== 'object' || Array.isArray(t)) return unsupported;
  const video = t.video === true;
  return Object.freeze({
    supported: t.supported === true && video,
    video,
  });
}

export function guestImageTransferEligible(grant) {
  if (!grant || grant.role !== 'guest_share') return false;
  const scope = grant.scope;
  return Boolean(
    scope && typeof scope === 'object' && !Array.isArray(scope)
    && scope.kind === 'single_link_item'
    && scope.remainingItems === 1
    && scope.requiresTvApprovalPerItem === true,
  );
}

export function canStartImageTransfer(grant, device) {
  if (!grant) return false;
  if (grant.role === 'room_owner') {
    return hasPermission(grant, 'transfer.create') && imageTransferCapability(device).supported;
  }
  if (grant.role === 'guest_share') return guestImageTransferEligible(grant);
  return false;
}

export function canStartVideoTransfer(grant, device) {
  if (!grant || grant.role !== 'room_owner') return false;
  return hasPermission(grant, 'transfer.create') && videoTransferCapability(device).supported;
}

export function mediaSelectionPolicy(grant, device) {
  const none = Object.freeze({ allowImages: false, allowVideo: false });
  if (!grant) return none;
  if (grant.role === 'room_owner') {
    if (!hasPermission(grant, 'transfer.create')) return none;
    const allowImages = imageTransferCapability(device).supported;
    const allowVideo = videoTransferCapability(device).supported;
    if (!allowImages && !allowVideo) return none;
    return Object.freeze({ allowImages, allowVideo });
  }
  if (grant.role === 'guest_share') {
    if (!guestImageTransferEligible(grant)) return none;
    return Object.freeze({ allowImages: true, allowVideo: false });
  }
  return none;
}

export function canStartMediaTransfer(grant, device, mediaType) {
  if (mediaType === 'video/mp4') return canStartVideoTransfer(grant, device);
  return canStartImageTransfer(grant, device);
}

export function canOpenMediaPanel(grant, device, mediaState = null) {
  if (!grant) return false;
  if (grant.role === 'room_owner') {
    const active = Boolean(mediaState && mediaState.transferId);
    return canStartImageTransfer(grant, device)
      || canStartVideoTransfer(grant, device)
      || active;
  }
  if (grant.role === 'guest_share') {
    const scope = grant.scope;
    return Boolean(scope && typeof scope === 'object' && !Array.isArray(scope)
      && scope.kind === 'single_link_item'
      && scope.requiresTvApprovalPerItem === true);
  }
  return false;
}

export function sniffImageHeader(headerBytes) {
  if (!headerBytes) return 'other';
  const bytes = isUint8Array(headerBytes)
    ? headerBytes
    : (ArrayBuffer.isView(headerBytes)
      ? new Uint8Array(headerBytes.buffer, headerBytes.byteOffset, headerBytes.byteLength)
      : (headerBytes instanceof ArrayBuffer ? new Uint8Array(headerBytes) : null));
  if (!bytes) return 'other';
  const len = bytes.length;
  if (len >= 8 && bytes[0] === 0x89 && bytes[1] === 0x50 && bytes[2] === 0x4E && bytes[3] === 0x47
    && bytes[4] === 0x0D && bytes[5] === 0x0A && bytes[6] === 0x1A && bytes[7] === 0x0A) {
    return 'image/png';
  }
  if (len >= 3 && bytes[0] === 0xFF && bytes[1] === 0xD8 && bytes[2] === 0xFF) {
    return 'image/jpeg';
  }
  if (len >= 12
    && bytes[4] === 0x66 && bytes[5] === 0x74 && bytes[6] === 0x79 && bytes[7] === 0x70) {
    let brand = '';
    for (let i = 8; i < 12; i += 1) brand += String.fromCharCode(bytes[i]);
    const normalized = brand.toLowerCase();
    if (HEIC_BRANDS.has(normalized)) return 'heic';
    if (normalized === 'avif' || normalized === 'avis') return 'avif';
    if (ISO_MEDIA_BRANDS.has(normalized) || ISO_MEDIA_BRANDS.has(brand)) return 'video';
    return 'video';
  }
  return 'other';
}

function fileExtension(name) {
  const value = typeof name === 'string' ? name.trim().toLowerCase() : '';
  const dot = value.lastIndexOf('.');
  return dot >= 0 ? value.slice(dot + 1) : '';
}

export function classifyImageSelection({ fileName = '', declaredType = '', headerBytes } = {}) {
  const ext = fileExtension(fileName);
  const rawDeclared = typeof declaredType === 'string' ? declaredType.trim().toLowerCase().split(';')[0].trim() : '';
  const declared = rawDeclared === 'image/jpg' ? 'image/jpeg' : rawDeclared;
  if (HEIC_TYPES.has(declared) || HEIC_EXTENSIONS.has(ext)) {
    return Object.freeze({ ok: false, reason: 'heic', key: 'media.error.heic' });
  }
  if (declared.startsWith('video/') || VIDEO_EXTENSIONS.has(ext)) {
    return Object.freeze({ ok: false, reason: 'video', key: 'media.error.video' });
  }
  const sniffed = sniffImageHeader(headerBytes);
  if (sniffed === 'heic') return Object.freeze({ ok: false, reason: 'heic', key: 'media.error.heic' });
  if (sniffed === 'video') return Object.freeze({ ok: false, reason: 'video', key: 'media.error.video' });
  if (sniffed !== 'image/jpeg' && sniffed !== 'image/png') {
    return Object.freeze({ ok: false, reason: 'format', key: 'media.error.format' });
  }
  if (declared && declared !== 'application/octet-stream' && declared !== 'image/*'
    && declared !== sniffed) {
    return Object.freeze({ ok: false, reason: 'mime_mismatch', key: 'media.error.mimeMismatch' });
  }
  return Object.freeze({ ok: true, mediaType: sniffed, key: null });
}

export function parseImageDimensions(mediaType, headerBytes) {
  const invalid = Object.freeze({ ok: false, reason: 'format', key: 'media.error.format' });
  if (!isUint8Array(headerBytes)) {
    if (!headerBytes || typeof headerBytes !== 'object') return invalid;
  }
  const bytes = isUint8Array(headerBytes)
    ? headerBytes
    : new Uint8Array(headerBytes);
  const bounded = bytes.length > IMAGE_TRANSFER_HEADER_BYTES
    ? bytes.subarray(0, IMAGE_TRANSFER_HEADER_BYTES)
    : bytes;
  if (mediaType === 'image/png') {
    if (bounded.length < 24 || bounded[0] !== 0x89 || bounded[1] !== 0x50
      || bounded[2] !== 0x4E || bounded[3] !== 0x47 || bounded[4] !== 0x0D
      || bounded[5] !== 0x0A || bounded[6] !== 0x1A || bounded[7] !== 0x0A) return invalid;
    if (bounded[8] !== 0 || bounded[9] !== 0 || bounded[10] !== 0 || bounded[11] !== 13
      || bounded[12] !== 0x49 || bounded[13] !== 0x48 || bounded[14] !== 0x44 || bounded[15] !== 0x52) {
      return invalid;
    }
    const width = ((bounded[16] << 24) | (bounded[17] << 16) | (bounded[18] << 8) | bounded[19]) >>> 0;
    const height = ((bounded[20] << 24) | (bounded[21] << 16) | (bounded[22] << 8) | bounded[23]) >>> 0;
    if (!Number.isInteger(width) || !Number.isInteger(height) || width < 1 || height < 1) return invalid;
    return Object.freeze({ ok: true, width, height, key: null });
  }
  if (mediaType === 'image/jpeg') {
    if (bounded.length < 4 || bounded[0] !== 0xFF || bounded[1] !== 0xD8) return invalid;
    let index = 2;
    while (index < bounded.length) {
      if (bounded[index] !== 0xFF) return invalid;
      while (index < bounded.length && bounded[index] === 0xFF) index += 1;
      if (index >= bounded.length) return invalid;
      const marker = bounded[index];
      index += 1;
      if (marker === 0xD9 || marker === 0xDA) return invalid;
      if (marker === 0x01 || (marker >= 0xD0 && marker <= 0xD7)) continue;
      if (index + 2 > bounded.length) return invalid;
      const segmentLength = (bounded[index] << 8) | bounded[index + 1];
      if (segmentLength < 2) return invalid;
      if (JPEG_SOF_MARKERS.has(marker)) {
        if (segmentLength < 7 || index + 7 > bounded.length) return invalid;
        const height = (bounded[index + 3] << 8) | bounded[index + 4];
        const width = (bounded[index + 5] << 8) | bounded[index + 6];
        if (width < 1 || height < 1) return invalid;
        return Object.freeze({ ok: true, width, height, key: null });
      }
      if (index + segmentLength > bounded.length) return invalid;
      index += segmentLength;
    }
    return invalid;
  }
  return invalid;
}

export function validateImageSelection({
  fileName = '',
  declaredType = '',
  sizeBytes,
  headerBytes,
  maxBytes = IMAGE_TRANSFER_MAX_BYTES,
  maxPixels = IMAGE_TRANSFER_MAX_PIXELS,
} = {}) {
  if (!Number.isInteger(sizeBytes) || sizeBytes < 1) {
    return Object.freeze({ ok: false, reason: 'empty', key: 'media.error.empty' });
  }
  const limitBytes = Number.isInteger(maxBytes) && maxBytes > 0 ? maxBytes : IMAGE_TRANSFER_MAX_BYTES;
  if (sizeBytes > limitBytes) {
    return Object.freeze({ ok: false, reason: 'too_large', key: 'media.error.tooLarge' });
  }
  const classified = classifyImageSelection({ fileName, declaredType, headerBytes });
  if (!classified.ok) return classified;
  const dimensions = parseImageDimensions(classified.mediaType, headerBytes);
  if (!dimensions.ok) return dimensions;
  const limitPixels = Number.isInteger(maxPixels) && maxPixels > 0 ? maxPixels : IMAGE_TRANSFER_MAX_PIXELS;
  if (!Number.isInteger(dimensions.width * dimensions.height)
    || dimensions.width * dimensions.height > limitPixels) {
    return Object.freeze({ ok: false, reason: 'too_many_pixels', key: 'media.error.pixels' });
  }
  return Object.freeze({
    ok: true,
    kind: 'image',
    mediaType: classified.mediaType,
    sizeBytes,
    width: dimensions.width,
    height: dimensions.height,
    key: null,
  });
}

function asciiBrand(bytes, offset) {
  return String.fromCharCode(bytes[offset], bytes[offset + 1], bytes[offset + 2], bytes[offset + 3]);
}

export function parseMp4Header(headerBytes) {
  const bytes = isUint8Array(headerBytes)
    ? headerBytes
    : (ArrayBuffer.isView(headerBytes)
      ? new Uint8Array(headerBytes.buffer, headerBytes.byteOffset, headerBytes.byteLength)
      : (headerBytes instanceof ArrayBuffer ? new Uint8Array(headerBytes) : null));
  const invalid = Object.freeze({ ok: false, reason: 'format' });
  if (!bytes || bytes.length < 20) return invalid;
  if (bytes[4] !== 0x66 || bytes[5] !== 0x74 || bytes[6] !== 0x79 || bytes[7] !== 0x70) {
    return invalid;
  }
  const size = ((bytes[0] << 24) | (bytes[1] << 16) | (bytes[2] << 8) | bytes[3]) >>> 0;
  if (size < 20 || size > bytes.length || (size - 16) % 4 !== 0) return invalid;
  const major = asciiBrand(bytes, 8);
  if (MP4_PLAYLIST_BRANDS.has(major)) return Object.freeze({ ok: false, reason: 'playlist' });
  if (MP4_UNSAFE_BRANDS.has(major) || !MP4_ALLOWED_BRANDS.has(major)) {
    return Object.freeze({ ok: false, reason: 'container' });
  }
  for (let offset = 16; offset < size; offset += 4) {
    const brand = asciiBrand(bytes, offset);
    if (MP4_PLAYLIST_BRANDS.has(brand)) return Object.freeze({ ok: false, reason: 'playlist' });
    if (MP4_UNSAFE_BRANDS.has(brand) || !MP4_ALLOWED_BRANDS.has(brand)) {
      return Object.freeze({ ok: false, reason: 'container' });
    }
  }
  return Object.freeze({ ok: true, major, size });
}

export function classifyVideoSelection({ fileName = '', declaredType = '', headerBytes } = {}) {
  const ext = fileExtension(fileName);
  const rawDeclared = typeof declaredType === 'string' ? declaredType.trim().toLowerCase().split(';')[0].trim() : '';
  const declared = rawDeclared === 'application/mp4' ? 'video/mp4' : rawDeclared;
  if (HEIC_TYPES.has(declared) || HEIC_EXTENSIONS.has(ext)) {
    return Object.freeze({ ok: false, reason: 'heic', key: 'media.error.heic' });
  }
  if (ext === 'avif' || ext === 'mov' || ext === 'qt' || ext === '3gp' || ext === '3g2'
    || (VIDEO_EXTENSIONS.has(ext) && ext !== 'mp4' && ext !== 'm4v')) {
    return Object.freeze({ ok: false, reason: 'video_format', key: 'media.error.videoFormat' });
  }
  if (declared && declared.startsWith('video/') && declared !== 'video/mp4') {
    return Object.freeze({ ok: false, reason: 'video_format', key: 'media.error.videoFormat' });
  }
  if (declared && declared !== 'video/mp4' && declared !== 'application/octet-stream'
    && declared !== 'video/*') {
    return Object.freeze({ ok: false, reason: 'format', key: 'media.error.videoFormat' });
  }
  const sniffed = sniffImageHeader(headerBytes);
  if (sniffed === 'heic') {
    return Object.freeze({ ok: false, reason: 'heic', key: 'media.error.heic' });
  }
  if (sniffed === 'avif') {
    return Object.freeze({ ok: false, reason: 'video_format', key: 'media.error.videoFormat' });
  }
  if (sniffed === 'image/jpeg' || sniffed === 'image/png') {
    return Object.freeze({ ok: false, reason: 'video_format', key: 'media.error.videoFormat' });
  }
  const parsed = parseMp4Header(headerBytes);
  if (!parsed.ok) {
    const reason = parsed.reason === 'playlist' || parsed.reason === 'container'
      ? 'video_format' : 'format';
    return Object.freeze({ ok: false, reason, key: 'media.error.videoFormat' });
  }
  return Object.freeze({ ok: true, kind: 'video', mediaType: 'video/mp4', key: null });
}

export function validateVideoSelection({
  fileName = '',
  declaredType = '',
  sizeBytes,
  headerBytes,
  maxBytes = VIDEO_TRANSFER_MAX_BYTES,
} = {}) {
  if (!Number.isInteger(sizeBytes) || sizeBytes < 1) {
    return Object.freeze({ ok: false, reason: 'empty', key: 'media.error.empty' });
  }
  const limitBytes = Number.isInteger(maxBytes) && maxBytes > 0 ? maxBytes : VIDEO_TRANSFER_MAX_BYTES;
  if (sizeBytes > limitBytes) {
    return Object.freeze({ ok: false, reason: 'too_large', key: 'media.error.videoTooLarge' });
  }
  const classified = classifyVideoSelection({ fileName, declaredType, headerBytes });
  if (!classified.ok) return classified;
  return Object.freeze({
    ok: true,
    kind: 'video',
    mediaType: 'video/mp4',
    sizeBytes,
    width: null,
    height: null,
    key: null,
  });
}

function looksLikeVideoSelection({ fileName = '', declaredType = '', headerBytes } = {}) {
  const ext = fileExtension(fileName);
  const rawDeclared = typeof declaredType === 'string' ? declaredType.trim().toLowerCase().split(';')[0].trim() : '';
  if (VIDEO_EXTENSIONS.has(ext) || HEIC_EXTENSIONS.has(ext) || ext === 'avif') return true;
  if (rawDeclared.startsWith('video/') || HEIC_TYPES.has(rawDeclared) || rawDeclared === 'application/mp4') {
    return true;
  }
  const sniffed = sniffImageHeader(headerBytes);
  return sniffed === 'video' || sniffed === 'heic' || sniffed === 'avif';
}

export function validateMediaSelection({
  fileName = '',
  declaredType = '',
  sizeBytes,
  headerBytes,
  allowImages = true,
  allowVideo = false,
} = {}) {
  if (!allowImages && !allowVideo) {
    return Object.freeze({ ok: false, reason: 'unsupported', key: 'media.error.unsupported' });
  }
  if (allowVideo && (!allowImages || looksLikeVideoSelection({ fileName, declaredType, headerBytes }))) {
    return validateVideoSelection({ fileName, declaredType, sizeBytes, headerBytes });
  }
  return validateImageSelection({ fileName, declaredType, sizeBytes, headerBytes });
}

export function bytesToHex(data) {
  const bytes = data instanceof Uint8Array ? data : new Uint8Array(data || []);
  let hex = '';
  for (const byte of bytes) hex += byte.toString(16).padStart(2, '0');
  return hex;
}

export async function sha256Hex(bytes, subtle = globalThis.crypto?.subtle) {
  if (!subtle || typeof subtle.digest !== 'function') {
    const err = new Error('crypto_unavailable');
    err.code = 'crypto_unavailable';
    throw err;
  }
  const data = bytes instanceof Uint8Array
    ? bytes
    : (bytes instanceof ArrayBuffer ? new Uint8Array(bytes) : new Uint8Array(bytes || []));
  const digest = await subtle.digest('SHA-256', data);
  return bytesToHex(new Uint8Array(digest));
}

export function planChunkRange(offset, total, maxChunkBytes) {
  if (!Number.isInteger(offset) || offset < 0
    || !Number.isInteger(total) || total < 1 || offset > total) {
    return Object.freeze({ ok: false, key: 'media.error.invalid' });
  }
  if (!Number.isInteger(maxChunkBytes) || maxChunkBytes < 1) {
    return Object.freeze({ ok: false, key: 'media.error.invalid' });
  }
  if (offset === total) return Object.freeze({ ok: false, key: 'media.error.invalid' });
  const bounded = Math.min(maxChunkBytes, IMAGE_TRANSFER_MAX_CHUNK_BYTES);
  const length = Math.min(bounded, total - offset);
  return Object.freeze({
    ok: true,
    start: offset,
    end: offset + length - 1,
    total,
    length,
  });
}

function parseTransferQuota(raw) {
  if (!raw || typeof raw !== 'object' || Array.isArray(raw)) return null;
  const integers = [
    'temporaryQuotaBytes', 'reservedFreeDiskBytes', 'maxChunkBytes',
    'maxConcurrentPerRoom', 'maxConcurrentPerHome',
  ];
  for (const key of integers) {
    if (!transferPositiveInt(raw[key])) return null;
  }
  if (raw.temporaryQuotaBytes < 1 || raw.maxChunkBytes < 1
    || raw.maxChunkBytes > IMAGE_TRANSFER_MAX_CHUNK_BYTES
    || raw.maxConcurrentPerRoom < 1 || raw.maxConcurrentPerHome < 1) return null;
  for (const key of ['absoluteExpirySeconds', 'abandonedDeleteSeconds', 'unusedTempDeleteSeconds']) {
    if (typeof raw[key] !== 'number' || !Number.isFinite(raw[key]) || raw[key] <= 0) return null;
  }
  return Object.freeze({
    temporaryQuotaBytes: raw.temporaryQuotaBytes,
    reservedFreeDiskBytes: raw.reservedFreeDiskBytes,
    maxChunkBytes: raw.maxChunkBytes,
    maxConcurrentPerRoom: raw.maxConcurrentPerRoom,
    maxConcurrentPerHome: raw.maxConcurrentPerHome,
    absoluteExpirySeconds: raw.absoluteExpirySeconds,
    abandonedDeleteSeconds: raw.abandonedDeleteSeconds,
    unusedTempDeleteSeconds: raw.unusedTempDeleteSeconds,
  });
}

function parseTransferReceipt(raw, expected = {}) {
  if (!raw || typeof raw !== 'object' || Array.isArray(raw)) return null;
  if (typeof raw.receiptId !== 'string' || !TRANSFER_ID_PATTERN.test(raw.receiptId)) return null;
  if (typeof raw.transferId !== 'string' || !TRANSFER_ID_PATTERN.test(raw.transferId)) return null;
  if (typeof raw.targetDeviceId !== 'string' || !TRANSFER_ID_PATTERN.test(raw.targetDeviceId)) return null;
  const mediaMaxBytes = transferMaxBytesForMediaType(raw.mediaType);
  if (mediaMaxBytes === null) return null;
  if (!Number.isInteger(raw.sizeBytes) || raw.sizeBytes < 1 || raw.sizeBytes > mediaMaxBytes) return null;
  if (typeof raw.sha256 !== 'string' || !TRANSFER_SHA_PATTERN.test(raw.sha256)) return null;
  if (!transferValidTimestamp(raw.readyAt) || !transferValidTimestamp(raw.expiresAt)) return null;
  if (Date.parse(raw.expiresAt) <= Date.parse(raw.readyAt)) return null;
  if (expected.transferId && raw.transferId !== expected.transferId) return null;
  if (expected.deviceId && raw.targetDeviceId !== expected.deviceId) return null;
  if (expected.mediaType && raw.mediaType !== expected.mediaType) return null;
  if (expected.sizeBytes != null && raw.sizeBytes !== expected.sizeBytes) return null;
  if (expected.sha256 && raw.sha256 !== expected.sha256) return null;
  return Object.freeze({
    receiptId: raw.receiptId,
    transferId: raw.transferId,
    targetDeviceId: raw.targetDeviceId,
    mediaType: raw.mediaType,
    sizeBytes: raw.sizeBytes,
    sha256: raw.sha256,
    readyAt: raw.readyAt,
    expiresAt: raw.expiresAt,
  });
}

export function deriveTransferCreateResponse(response, expected = {}) {
  const invalid = Object.freeze({ valid: false });
  if (!response || typeof response !== 'object' || Array.isArray(response)) return invalid;
  if (response.protocolVersion !== '1.0') return invalid;
  if (typeof response.transferId !== 'string' || !TRANSFER_ID_PATTERN.test(response.transferId)) return invalid;
  if (typeof response.deviceId !== 'string' || !TRANSFER_ID_PATTERN.test(response.deviceId)) return invalid;
  if (expected.deviceId && response.deviceId !== expected.deviceId) return invalid;
  const kind = transferKindForMediaType(response.mediaType);
  const mediaMaxBytes = transferMaxBytesForMediaType(response.mediaType);
  if (!kind || response.kind !== kind) return invalid;
  if (expected.kind && response.kind !== expected.kind) return invalid;
  if (expected.mediaType && response.mediaType !== expected.mediaType) return invalid;
  if (!Number.isInteger(response.sizeBytes) || response.sizeBytes < 1
    || response.sizeBytes > mediaMaxBytes) return invalid;
  if (expected.sizeBytes != null && response.sizeBytes !== expected.sizeBytes) return invalid;
  if (typeof response.sha256 !== 'string' || !TRANSFER_SHA_PATTERN.test(response.sha256)) return invalid;
  if (expected.sha256 && response.sha256 !== expected.sha256) return invalid;
  if (response.state !== 'created') return invalid;
  if (!transferValidTimestamp(response.createdAt) || !transferValidTimestamp(response.expiresAt)) return invalid;
  if (Date.parse(response.expiresAt) <= Date.parse(response.createdAt)) return invalid;
  const quota = parseTransferQuota(response.quota);
  if (!quota) return invalid;
  return Object.freeze({
    valid: true,
    transferId: response.transferId,
    deviceId: response.deviceId,
    kind,
    mediaType: response.mediaType,
    sizeBytes: response.sizeBytes,
    sha256: response.sha256,
    state: 'created',
    createdAt: response.createdAt,
    expiresAt: response.expiresAt,
    quota,
    maxChunkBytes: quota.maxChunkBytes,
  });
}

export function deriveTransferChunkResponse(response, expected = {}) {
  const invalid = Object.freeze({ valid: false });
  if (!response || typeof response !== 'object' || Array.isArray(response)) return invalid;
  if (response.protocolVersion !== '1.0') return invalid;
  if (typeof response.transferId !== 'string' || !TRANSFER_ID_PATTERN.test(response.transferId)) return invalid;
  if (!expected.transferId || response.transferId !== expected.transferId) return invalid;
  if (response.state !== 'uploading') return invalid;
  if (!Number.isInteger(expected.expectedOffset) || expected.expectedOffset < 0) return invalid;
  if (!Number.isInteger(expected.chunkLength) || expected.chunkLength < 1) return invalid;
  if (!Number.isInteger(expected.sizeBytes) || expected.sizeBytes < 1) return invalid;
  if (!Number.isInteger(response.receivedBytes) || !Number.isInteger(response.nextOffset)) return invalid;
  if (response.receivedBytes < 0 || response.receivedBytes > expected.sizeBytes) return invalid;
  if (response.nextOffset < 0 || response.nextOffset > expected.sizeBytes) return invalid;
  if (response.receivedBytes !== response.nextOffset) return invalid;
  if (response.nextOffset !== expected.expectedOffset + expected.chunkLength) return invalid;
  if (!Number.isInteger(response.maxChunkBytes) || response.maxChunkBytes < 1
    || response.maxChunkBytes > IMAGE_TRANSFER_MAX_CHUNK_BYTES) return invalid;
  if (!transferValidTimestamp(response.updatedAt) || !transferValidTimestamp(response.expiresAt)) return invalid;
  return Object.freeze({
    valid: true,
    transferId: response.transferId,
    state: 'uploading',
    receivedBytes: response.receivedBytes,
    nextOffset: response.nextOffset,
    maxChunkBytes: response.maxChunkBytes,
    updatedAt: response.updatedAt,
    expiresAt: response.expiresAt,
  });
}

export function deriveTransferStatusResponse(response, expected = {}) {
  const invalid = Object.freeze({ valid: false });
  if (!response || typeof response !== 'object' || Array.isArray(response)) return invalid;
  if (response.protocolVersion !== '1.0') return invalid;
  if (typeof response.transferId !== 'string' || !TRANSFER_ID_PATTERN.test(response.transferId)) return invalid;
  if (typeof response.deviceId !== 'string' || !TRANSFER_ID_PATTERN.test(response.deviceId)) return invalid;
  if (expected.transferId && response.transferId !== expected.transferId) return invalid;
  if (expected.deviceId && response.deviceId !== expected.deviceId) return invalid;
  const kind = transferKindForMediaType(response.mediaType);
  const mediaMaxBytes = transferMaxBytesForMediaType(response.mediaType);
  if (!kind || response.kind !== kind) return invalid;
  if (expected.kind && response.kind !== expected.kind) return invalid;
  if (expected.mediaType && response.mediaType !== expected.mediaType) return invalid;
  if (!Number.isInteger(response.sizeBytes) || response.sizeBytes < 1
    || response.sizeBytes > mediaMaxBytes) return invalid;
  if (expected.sizeBytes != null && response.sizeBytes !== expected.sizeBytes) return invalid;
  if (!TRANSFER_STATES.has(response.state)) return invalid;
  if (!Number.isInteger(response.receivedBytes) || !Number.isInteger(response.nextOffset)) return invalid;
  if (response.receivedBytes < 0 || response.receivedBytes > response.sizeBytes) return invalid;
  if (response.nextOffset < 0 || response.nextOffset > response.sizeBytes) return invalid;
  if (response.receivedBytes !== response.nextOffset) return invalid;
  if (!transferValidTimestamp(response.createdAt) || !transferValidTimestamp(response.expiresAt)) return invalid;
  if (!('receipt' in response)) return invalid;
  const receipt = response.receipt === null ? null : parseTransferReceipt(response.receipt, {
    transferId: response.transferId,
    deviceId: response.deviceId,
    mediaType: response.mediaType,
    sizeBytes: response.sizeBytes,
    sha256: expected.sha256 || null,
  });
  if (response.receipt !== null && !receipt) return invalid;
  if (response.state === 'ready_for_target' && !receipt) return invalid;
  if (response.state !== 'ready_for_target' && receipt !== null) return invalid;
  return Object.freeze({
    valid: true,
    transferId: response.transferId,
    deviceId: response.deviceId,
    kind,
    mediaType: response.mediaType,
    sizeBytes: response.sizeBytes,
    state: response.state,
    receivedBytes: response.receivedBytes,
    nextOffset: response.nextOffset,
    createdAt: response.createdAt,
    expiresAt: response.expiresAt,
    receipt,
  });
}

export function deriveTransferCompleteResponse(response, expected = {}) {
  const invalid = Object.freeze({ valid: false });
  if (!response || typeof response !== 'object' || Array.isArray(response)) return invalid;
  if (response.protocolVersion !== '1.0') return invalid;
  if (typeof response.transferId !== 'string' || !TRANSFER_ID_PATTERN.test(response.transferId)) return invalid;
  if (typeof response.deviceId !== 'string' || !TRANSFER_ID_PATTERN.test(response.deviceId)) return invalid;
  if (expected.transferId && response.transferId !== expected.transferId) return invalid;
  if (expected.deviceId && response.deviceId !== expected.deviceId) return invalid;
  if (!TRANSFER_COMPLETE_STATES.has(response.state)) return invalid;
  if (!('receipt' in response)) return invalid;
  const receipt = response.receipt === null ? null : parseTransferReceipt(response.receipt, {
    transferId: response.transferId,
    deviceId: response.deviceId,
    mediaType: expected.mediaType || null,
    sizeBytes: expected.sizeBytes ?? null,
    sha256: expected.sha256 || null,
  });
  if (response.receipt !== null && !receipt) return invalid;
  if (response.state === 'ready_for_target' && !receipt) return invalid;
  if (response.state !== 'ready_for_target' && receipt !== null) return invalid;
  let rejectionReason = null;
  if (response.state === 'rejected') {
    if (response.rejectionReason !== undefined && response.rejectionReason !== null) {
      if (typeof response.rejectionReason !== 'string'
        || !TRANSFER_REASON_PATTERN.test(response.rejectionReason)) return invalid;
      rejectionReason = response.rejectionReason;
    }
  }
  return Object.freeze({
    valid: true,
    transferId: response.transferId,
    deviceId: response.deviceId,
    state: response.state,
    receipt,
    rejectionReason,
  });
}

export function deriveTransferCancelResponse(response, expected = {}) {
  const invalid = Object.freeze({ valid: false });
  if (!response || typeof response !== 'object' || Array.isArray(response)) return invalid;
  if (response.protocolVersion !== '1.0') return invalid;
  if (typeof response.transferId !== 'string' || !TRANSFER_ID_PATTERN.test(response.transferId)) return invalid;
  if (expected.transferId && response.transferId !== expected.transferId) return invalid;
  if (response.state !== 'cancelled') return invalid;
  if (!transferValidTimestamp(response.cancelledAt)) return invalid;
  return Object.freeze({
    valid: true,
    transferId: response.transferId,
    state: 'cancelled',
    cancelledAt: response.cancelledAt,
  });
}

export function guestApprovalFromError(error) {
  if (!error || error.code !== 'forbidden' || !error.details) return null;
  if (error.details.reason !== 'guest_approval_required') return null;
  const approvalId = typeof error.details.approvalId === 'string'
    && TRANSFER_ID_PATTERN.test(error.details.approvalId)
    ? error.details.approvalId : null;
  const expiresAt = typeof error.details.expiresAt === 'string'
    && transferValidTimestamp(error.details.expiresAt) ? error.details.expiresAt : null;
  return Object.freeze({ approvalId, expiresAt });
}

export function isGuestApprovalRejected(error) {
  return Boolean(error && error.code === 'forbidden' && error.details
    && error.details.reason === 'guest_approval_rejected');
}

const TRANSFER_CONFLICT_KEYS = Object.freeze({
  room_concurrency_limit: 'media.error.roomBusy',
  home_concurrency_limit: 'media.error.homeBusy',
  temporary_quota_exceeded: 'media.error.quota',
  insufficient_disk_space: 'media.error.disk',
  storage_unavailable: 'media.error.storage',
  storage_corrupt: 'media.error.storage',
  offset_mismatch: 'media.error.resume',
  upload_incomplete: 'media.error.resume',
  size_mismatch: 'media.error.resume',
  invalid_transfer_state: 'media.error.invalidState',
  transfer_cancelled: 'media.status.cancelled',
  transfer_terminal: 'media.error.invalidState',
});

const TRANSFER_REJECTION_KEYS = Object.freeze({
  invalid_jpeg_signature: 'media.rejected.format',
  invalid_png_signature: 'media.rejected.format',
  malformed_header: 'media.rejected.format',
  truncated_header: 'media.rejected.format',
  missing_ihdr: 'media.rejected.format',
  invalid_png_header: 'media.rejected.format',
  invalid_png_crc: 'media.rejected.format',
  missing_dimensions: 'media.rejected.format',
  invalid_dimensions: 'media.rejected.format',
  unsupported_media_type: 'media.rejected.format',
  animated_png: 'media.rejected.format',
  trailing_data: 'media.rejected.format',
  source_truncated: 'media.rejected.format',
  image_pixels_exceeded: 'media.rejected.pixels',
  sha256_mismatch: 'media.rejected.hash',
  size_mismatch: 'media.rejected.hash',
  declared_metadata_mismatch: 'media.rejected.hash',
  invalid_signature: 'media.rejected.videoFormat',
  unsupported_container: 'media.rejected.videoFormat',
  playlist_not_allowed: 'media.rejected.videoFormat',
  malformed_mp4: 'media.rejected.videoFormat',
  truncated_mp4: 'media.rejected.videoFormat',
  missing_video_stream: 'media.rejected.videoFormat',
  fragmented_mp4_unsupported: 'media.rejected.videoFormat',
  drm_not_allowed: 'media.rejected.videoFormat',
  external_reference: 'media.rejected.videoFormat',
  unexpected_stream: 'media.rejected.videoFormat',
  missing_media_data: 'media.rejected.videoFormat',
  video_size_exceeded: 'media.rejected.videoLimits',
  video_dimensions_exceeded: 'media.rejected.videoLimits',
  frame_rate_exceeded: 'media.rejected.videoLimits',
  frame_rate_invalid: 'media.rejected.videoLimits',
  invalid_dimensions: 'media.rejected.videoLimits',
  invalid_frame_rate: 'media.rejected.videoLimits',
  unsupported_video_codec: 'media.rejected.videoLimits',
  unsupported_audio_codec: 'media.rejected.videoLimits',
  unsupported_video_profile: 'media.rejected.videoLimits',
  unsupported_pixel_format: 'media.rejected.videoLimits',
  unsupported_bit_depth: 'media.rejected.videoLimits',
  hdr_not_allowed: 'media.rejected.videoLimits',
  interlaced_not_allowed: 'media.rejected.videoLimits',
  audio_codec_mismatch: 'media.rejected.videoLimits',
  audio_format_invalid: 'media.rejected.videoLimits',
  decode_failed: 'media.rejected.videoLimits',
  decode_timeout: 'media.rejected.videoLimits',
  decoder_limited: 'media.rejected.videoLimits',
  worker_timeout: 'media.rejected.videoLimits',
  worker_exception: 'media.rejected.videoLimits',
  worker_nonzero_exit: 'media.rejected.videoLimits',
  worker_output_invalid: 'media.rejected.videoLimits',
  worker_output_too_large: 'media.rejected.videoLimits',
  sandbox_failed: 'media.rejected.videoLimits',
  sandbox_unavailable: 'media.rejected.videoLimits',
  dependency_missing: 'media.rejected.videoLimits',
  source_not_regular: 'media.rejected.videoLimits',
  source_read_only_required: 'media.rejected.videoLimits',
  source_unreadable: 'media.rejected.videoLimits',
  media_type_mismatch: 'media.rejected.videoFormat',
});

export function transferRejectionKey(reason, mediaType = null) {
  if (typeof reason === 'string') {
    if (mediaType === 'video/mp4' && reason === 'source_truncated') {
      return 'media.rejected.videoFormat';
    }
    if (Object.prototype.hasOwnProperty.call(TRANSFER_REJECTION_KEYS, reason)) {
      return TRANSFER_REJECTION_KEYS[reason];
    }
  }
  return 'media.rejected.generic';
}

export function transferErrorPresentation(error) {
  const code = error?.code || 'generic';
  const reason = error?.details?.reason || null;
  const base = errorPresentation(error);
  let key = base.key;
  if (code === 'not_supported') key = 'media.error.unsupported';
  else if (code === 'unsupported_media_type') key = 'media.error.mediaTypeRejected';
  else if (code === 'payload_too_large') key = 'media.error.too_large_server';
  else if (code === 'invalid_request') key = 'media.error.invalid';
  else if (code === 'conflict') key = TRANSFER_CONFLICT_KEYS[reason] || 'media.error.conflict';
  else if (code === 'forbidden') {
    if (reason === 'guest_item_consumed') key = 'media.error.guestConsumed';
    else if (reason === 'guest_approval_rejected') key = 'media.error.guestRejected';
    else key = 'media.error.forbidden';
  } else if (code === 'not_found') key = 'media.error.notFound';
  else if (code === 'network') key = 'media.error.network';
  return {
    tone: 'error',
    key,
    vars: base.vars,
    supportCode: base.supportCode,
  };
}
