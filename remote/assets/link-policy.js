// Client-side preflight for direct links (SPEC M4/M6).
// The hub and the TV remain the security boundary; this mirrors the public
// HTTPS policy so obvious mistakes are caught before a command is submitted.
// Failure results never contain the submitted URL.

export const LINK_MAX_LENGTH = 4096;
export const LINK_OPEN_MODES = Object.freeze(['auto', 'player', 'browser']);

function fail(reason) {
  return { ok: false, reason };
}

function isValidDottedIpv4(value) {
  if (!/^\d{1,3}(?:\.\d{1,3}){3}$/.test(value)) return false;
  const parts = value.split('.');
  for (const part of parts) {
    if (part.length > 1 && part.startsWith('0')) return false;
    const n = Number(part);
    if (!Number.isInteger(n) || n < 0 || n > 255) return false;
  }
  return true;
}

function isPublicIpv4(value) {
  const [a, b, c] = value.split('.').map(Number);
  if (a === 0 || a === 10 || a === 127 || a >= 224) return false;
  if (a === 100 && b >= 64 && b <= 127) return false; // CGNAT
  if (a === 169 && b === 254) return false; // link-local
  if (a === 172 && b >= 16 && b <= 31) return false;
  if (a === 192 && b === 168) return false;
  if (a === 192 && b === 0 && c === 0) return false; // IETF protocol assignments
  if (a === 192 && b === 0 && c === 2) return false; // TEST-NET-1
  if (a === 192 && b === 88 && c === 99) return false;
  if (a === 198 && (b === 18 || b === 19)) return false;
  if (a === 198 && b === 51 && c === 100) return false; // TEST-NET-2
  if (a === 203 && b === 0 && c === 113) return false; // TEST-NET-3
  if (a === 255 && b === 255 && c === 255) return false;
  return true;
}

function isNumericHostShape(host) {
  if (!host) return false;
  const labels = host.split('.');
  return labels.every((label) => /^(?:0x[0-9a-f]+|[0-9]+)$/.test(label));
}

function parseIpv6(input) {
  if (!input || input.includes('%') || input.includes('[') || input.includes(']')) return null;
  let ip = input.toLowerCase();

  if (ip.includes('.')) {
    const idx = ip.lastIndexOf(':');
    if (idx === -1) return null;
    const tail = ip.slice(idx + 1);
    if (!isValidDottedIpv4(tail)) return null;
    const [a, b, c, d] = tail.split('.').map(Number);
    ip = `${ip.slice(0, idx)}:${((a << 8) | b).toString(16)}:${((c << 8) | d).toString(16)}`;
  }

  if (!/^[0-9a-f:]+$/.test(ip)) return null;
  const halves = ip.split('::');
  if (halves.length > 2) return null;

  const tokenize = (part) => (part === '' ? [] : part.split(':'));
  const left = tokenize(halves[0]);
  const right = halves.length === 2 ? tokenize(halves[1]) : [];
  for (const group of [...left, ...right]) {
    if (!/^[0-9a-f]{1,4}$/.test(group)) return null;
  }

  let groups;
  if (halves.length === 2) {
    const missing = 8 - left.length - right.length;
    if (missing < 1) return null;
    groups = [...left, ...Array(missing).fill('0'), ...right];
  } else {
    if (left.length !== 8) return null;
    groups = left;
  }
  return groups.map((group) => parseInt(group, 16));
}

function isPublicIpv6(input) {
  const g = parseIpv6(input);
  if (!g) return false;

  const allZeroPrefix = (count) => g.slice(0, count).every((x) => x === 0);

  if (allZeroPrefix(8)) return false; // ::
  if (allZeroPrefix(7) && g[7] === 1) return false; // ::1
  if (allZeroPrefix(5) && (g[5] === 0xffff || g[5] === 0)) return false; // mapped/compatible
  if ((g[0] & 0xff00) === 0xff00) return false; // multicast
  if ((g[0] & 0xffc0) === 0xfe80) return false; // link-local
  if ((g[0] & 0xffc0) === 0xfec0) return false; // site-local
  if ((g[0] & 0xfe00) === 0xfc00) return false; // unique-local
  if (g[0] === 0x2002 || (g[0] === 0x0064 && g[1] === 0xff9b)) return false; // 6to4/NAT64 embedded IPv4
  if (g[0] === 0x2001 && g[1] === 0x0db8) return false; // documentation
  if (g[0] === 0x0100 && g[1] === 0 && g[2] === 0 && g[3] === 0) return false; // discard
  return true;
}

const LOCAL_SUFFIXES = [
  '.localhost',
  '.local',
  '.internal',
  '.lan',
  '.localdomain',
  '.home.arpa',
  '.home',
  '.corp',
  '.intranet',
  '.private',
  '.arpa',
  '.test',
  '.invalid',
  '.example',
];

function isValidPublicHostname(host) {
  if (!host || host.length > 253) return false;
  if (host === 'localhost') return false;
  if (host.startsWith('.') || host.endsWith('.') || host.includes('..')) return false;
  if (LOCAL_SUFFIXES.some((suffix) => host.endsWith(suffix))) return false;

  const labels = host.split('.');
  if (labels.length < 2) return false;
  for (const label of labels) {
    if (label.length < 1 || label.length > 63) return false;
    if (!/^[a-z0-9](?:[a-z0-9-]*[a-z0-9])?$/i.test(label)) return false;
  }
  const tld = labels[labels.length - 1].toLowerCase();
  if (!/^(?:[a-z]{2,63}|xn--[a-z0-9-]{2,59})$/.test(tld)) return false;
  return true;
}

export function validateLinkUrl(raw) {
  if (typeof raw !== 'string') return fail('type');
  if (raw.length < 9 || raw.length > LINK_MAX_LENGTH) return fail('length');
  if (!raw.startsWith('https://')) return fail('scheme');
  if (/[\u0000-\u001f\u007f]/.test(raw)) return fail('control');
  if (/\s/.test(raw)) return fail('whitespace');
  if (raw.includes('\\')) return fail('backslash');
  if (/%[0-1][0-9a-f]|%7f|%5c/i.test(raw)) return fail('encoded_control');
  if (/%(?![0-9a-f]{2})/i.test(raw)) return fail('encoding');

  const rest = raw.slice('https://'.length);
  const authorityEnd = rest.search(/[/?#]/);
  const authority = authorityEnd === -1 ? rest : rest.slice(0, authorityEnd);
  if (!authority) return fail('host');
  if (authority.includes('@')) return fail('userinfo');

  let hostRaw;
  let portRaw = null;
  if (authority.startsWith('[')) {
    const close = authority.indexOf(']');
    if (close === -1) return fail('host');
    hostRaw = authority.slice(0, close + 1);
    const after = authority.slice(close + 1);
    if (after) {
      if (!after.startsWith(':')) return fail('host');
      portRaw = after.slice(1);
    }
  } else {
    const firstColon = authority.indexOf(':');
    const lastColon = authority.lastIndexOf(':');
    if (firstColon !== -1) {
      if (firstColon !== lastColon) return fail('port');
      hostRaw = authority.slice(0, firstColon);
      portRaw = authority.slice(firstColon + 1);
    } else {
      hostRaw = authority;
    }
  }

  if (!hostRaw) return fail('host');
  if (portRaw !== null && portRaw !== '443') return fail('port');

  if (hostRaw.startsWith('[')) {
    if (!hostRaw.endsWith(']')) return fail('host');
    if (!isPublicIpv6(hostRaw.slice(1, -1))) return fail('private_host');
  } else {
    if (hostRaw.includes('[') || hostRaw.includes(']') || hostRaw.includes('%')) {
      return fail('host');
    }
    const host = hostRaw.toLowerCase();
    if (isNumericHostShape(host)) {
      if (!isValidDottedIpv4(hostRaw)) return fail('host');
      if (!isPublicIpv4(host)) return fail('private_host');
    } else if (!isValidPublicHostname(host)) {
      return fail('host');
    }
  }

  let parsed;
  try {
    parsed = new URL(raw);
  } catch {
    return fail('url');
  }
  if (parsed.protocol !== 'https:') return fail('scheme');
  if (!parsed.hostname) return fail('host');
  if (parsed.username || parsed.password) return fail('userinfo');
  if (parsed.port && parsed.port !== '443') return fail('port');

  return { ok: true };
}

export function normalizeOpenMode(value) {
  return LINK_OPEN_MODES.includes(value) ? value : 'auto';
}

export function linkRejectionReasonPolicy(raw) {
  const result = validateLinkUrl(raw);
  if (result.ok) return 'ok';
  if (result.reason === 'private_host' || result.reason === 'userinfo') return 'forbidden';
  if (result.reason === 'length' || result.reason === 'whitespace' || result.reason === 'control'
    || result.reason === 'encoded_control' || result.reason === 'backslash' || result.reason === 'encoding'
    || result.reason === 'port' || result.reason === 'host' || result.reason === 'scheme' || result.reason === 'url'
    || result.reason === 'type') {
    return 'invalid';
  }
  return 'invalid';
}
