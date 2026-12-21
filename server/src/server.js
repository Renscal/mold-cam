'use strict';
const http = require('http');
const fs = require('fs');
const path = require('path');
const crypto = require('crypto');
const { WebSocketServer } = require('ws');
const cfg = require('./config');
const { verifyPassword } = require('./password');

const PUBLIC = path.join(__dirname, '..', 'public');

// ---------- security helpers ----------

const SECURITY_HEADERS = {
  'X-Content-Type-Options': 'nosniff',
  'X-Frame-Options': 'DENY',
  'Referrer-Policy': 'no-referrer',
  'Content-Security-Policy':
    "default-src 'self'; script-src 'self' 'unsafe-inline'; style-src 'self' 'unsafe-inline'; img-src 'self' data:; media-src 'self'; connect-src 'self'",
  'Strict-Transport-Security': 'max-age=31536000',
};

const sessions = new Map(); // session id -> expiry (ms)
const failures = new Map(); // ip -> { count, until }

function newSession() {
  const id = crypto.randomBytes(32).toString('hex');
  sessions.set(id, Date.now() + cfg.sessionDays * 86400e3);
  return id;
}

function sessionOk(req) {
  const id = readCookie(req, 'mold_session');
  if (!id) return false;
  const exp = sessions.get(id);
  if (!exp || exp < Date.now()) {
    sessions.delete(id);
    return false;
  }
  return true;
}

function readCookie(req, name) {
  const header = req.headers.cookie || '';
  for (const part of header.split(';')) {
    const [k, ...v] = part.trim().split('=');
    if (k === name) return v.join('=');
  }
  return null;
}

function clientIp(req) {
  return (req.headers['x-forwarded-for'] || '').split(',')[0].trim() || req.socket.remoteAddress;
}

function tooManyFailures(ip) {
  const f = failures.get(ip);
  return f && f.until > Date.now() && f.count >= 8;
}

function recordFailure(ip) {
  const f = failures.get(ip) || { count: 0, until: 0 };
  if (f.until < Date.now()) f.count = 0;
  f.count++;
  f.until = Date.now() + 15 * 60e3;
  failures.set(ip, f);
}

function safeEqual(a, b) {
  const x = Buffer.from(a || '');
  const y = Buffer.from(b || '');
  return x.length === y.length && crypto.timingSafeEqual(x, y);
}

// ---------- plain HTTP helpers ----------

function send(res, code, type, body, extra = {}) {
  res.writeHead(code, { 'Content-Type': type, 'Content-Length': Buffer.byteLength(body), ...SECURITY_HEADERS, ...extra });
  res.end(body);
}

function sendFile(res, file, type, code = 200) {
  fs.readFile(path.join(PUBLIC, file), (err, data) => {
    if (err) return send(res, 404, 'text/plain; charset=utf-8', 'not found');
    send(res, code, type, data, { 'Cache-Control': 'no-store' });
  });
}

function readBody(req, limit = 4096) {
  return new Promise((resolve, reject) => {
    const chunks = [];
    let size = 0;
    req.on('data', (c) => {
      size += c.length;
      if (size > limit) {
        reject(new Error('body too large'));
        req.destroy();
        return;
      }
      chunks.push(c);
    });
    req.on('end', () => resolve(Buffer.concat(chunks)));
    req.on('error', reject);
  });
}

function loginPage(res, message) {
  fs.readFile(path.join(PUBLIC, 'login.html'), 'utf8', (err, html) => {
    if (err) return send(res, 500, 'text/plain; charset=utf-8', 'missing login page');
    const out = html.replace('{{message}}', message || '');
    send(res, message ? 401 : 200, 'text/html; charset=utf-8', out, { 'Cache-Control': 'no-store' });
  });
}

// ---------- phone tunnel ----------

let phone = null; // the connected phone's WebSocket
let nextId = 1;
const pending = new Map(); // request id -> { res, buf, headDone }

const phoneWss = new WebSocketServer({ noServer: true, maxPayload: 16 * 1024 * 1024 });

phoneWss.on('connection', (ws) => {
  if (phone) phone.close(4000, 'replaced');
  phone = ws;
  ws.on('message', (data, isBinary) => {
    if (!isBinary) return;
    onPhoneFrame(Buffer.from(data));
  });
  ws.on('close', () => {
    if (phone === ws) phone = null;
    for (const [id, p] of pending) {
      if (!p.res.headersSent) send(p.res, 503, 'text/plain; charset=utf-8', 'phone disconnected');
      else p.res.destroy();
      pending.delete(id);
    }
  });
});

// Frame from phone: [type u8][id u32 BE][payload]. type 2 = data, 3 = end of response.
function onPhoneFrame(frame) {
  if (frame.length < 5) return;
  const type = frame[0];
  const id = frame.readUInt32BE(1);
  const p = pending.get(id);
  if (!p) return;
  const payload = frame.subarray(5);
  if (type === 3) {
    if (!p.headDone) send(p.res, 502, 'text/plain; charset=utf-8', 'bad response from phone');
    else p.res.end();
    pending.delete(id);
    return;
  }
  if (type !== 2) return;
  if (p.headDone) {
    writeBody(id, p, payload);
    return;
  }
  p.buf = p.buf ? Buffer.concat([p.buf, payload]) : payload;
  const end = p.buf.indexOf('\r\n\r\n');
  if (end < 0) {
    if (p.buf.length > 65536) {
      send(p.res, 502, 'text/plain; charset=utf-8', 'response head too large');
      pending.delete(id);
    }
    return;
  }
  const head = p.buf.subarray(0, end).toString('latin1').split('\r\n');
  const status = parseInt(head[0].split(' ')[1], 10) || 502;
  const headers = { ...SECURITY_HEADERS };
  for (const line of head.slice(1)) {
    const c = line.indexOf(':');
    if (c < 1) continue;
    const name = line.slice(0, c).trim();
    const lower = name.toLowerCase();
    if (lower === 'connection' || lower === 'transfer-encoding') continue;
    headers[name] = line.slice(c + 1).trim();
  }
  p.res.writeHead(status, headers);
  p.headDone = true;
  const rest = p.buf.subarray(end + 4);
  p.buf = null;
  if (rest.length) writeBody(id, p, rest);
}

function writeBody(id, p, chunk) {
  const ok = p.res.write(chunk);
  if (!ok && phone) {
    // Tell the phone to slow down until this browser catches up.
    phone.send(JSON.stringify({ type: 'pause', id }));
    p.res.once('drain', () => phone && phone.send(JSON.stringify({ type: 'resume', id })));
  }
}

function proxyToPhone(req, res, url) {
  if (!phone || phone.readyState !== 1) {
    if (PHONE_PAGES.includes(url.pathname)) {
      return sendFile(res, 'offline.html', 'text/html; charset=utf-8', 503);
    }
    return send(res, 503, 'application/json; charset=utf-8', JSON.stringify({ error: 'phone offline' }));
  }
  readBody(req, 65536)
    .then((body) => {
      const id = nextId;
      nextId = nextId >= 0xfffffff0 ? 1 : nextId + 1;
      const query = new URLSearchParams(url.search);
      query.delete('token');
      pending.set(id, { res, buf: null, headDone: false });
      const headers = {};
      if (req.headers.range) headers.range = req.headers.range;
      phone.send(
        JSON.stringify({
          type: 'req',
          id,
          method: req.method,
          path: url.pathname,
          query: query.toString(),
          headers,
          body: body.toString('base64'),
        })
      );
      res.on('close', () => {
        if (pending.has(id)) {
          pending.delete(id);
          if (phone && phone.readyState === 1) phone.send(JSON.stringify({ type: 'cancel', id }));
        }
      });
    })
    .catch(() => send(res, 400, 'text/plain; charset=utf-8', 'bad request'));
}

// ---------- routes ----------

// Everything the site needs comes from the phone, including the page itself.
const PROXY_PREFIXES = ['/api/', '/files/', '/frames/', '/stream.mjpeg', '/snapshot.jpg'];
const PHONE_PAGES = ['/', '/index.html'];

async function handle(req, res) {
  const url = new URL(req.url, 'http://local');
  const ip = clientIp(req);

  if (url.pathname === '/healthz') return send(res, 200, 'text/plain; charset=utf-8', 'ok');

  if (url.pathname === '/login' && req.method === 'GET') return loginPage(res);

  if (url.pathname === '/login' && req.method === 'POST') {
    if (tooManyFailures(ip)) return send(res, 429, 'text/plain; charset=utf-8', 'too many attempts, try later');
    const body = (await readBody(req).catch(() => Buffer.alloc(0))).toString('utf8');
    const pw = new URLSearchParams(body).get('password') || '';
    if (!cfg.passwordHash || !verifyPassword(pw, cfg.passwordHash)) {
      recordFailure(ip);
      return loginPage(res, 'Wrong password.');
    }
    failures.delete(ip);
    const sid = newSession();
    const maxAge = cfg.sessionDays * 86400;
    res.writeHead(303, {
      Location: '/',
      'Set-Cookie': `mold_session=${sid}; Path=/; HttpOnly; Secure; SameSite=Strict; Max-Age=${maxAge}`,
      ...SECURITY_HEADERS,
    });
    return res.end();
  }

  if (url.pathname === '/logout') {
    const sid = readCookie(req, 'mold_session');
    if (sid) sessions.delete(sid);
    res.writeHead(303, {
      Location: '/login',
      'Set-Cookie': 'mold_session=; Path=/; HttpOnly; Secure; SameSite=Strict; Max-Age=0',
      ...SECURITY_HEADERS,
    });
    return res.end();
  }

  if (!sessionOk(req)) {
    if (PHONE_PAGES.includes(url.pathname) || url.pathname === '/latest') {
      res.writeHead(302, { Location: '/login', ...SECURITY_HEADERS });
      return res.end();
    }
    return send(res, 401, 'application/json; charset=utf-8', JSON.stringify({ error: 'login required' }));
  }

  if (url.pathname === '/latest' && req.method === 'GET') return sendFile(res, 'latest.html', 'text/html; charset=utf-8');

  if (PHONE_PAGES.includes(url.pathname) || PROXY_PREFIXES.some((p) => url.pathname.startsWith(p))) {
    return proxyToPhone(req, res, url);
  }

  return send(res, 404, 'text/plain; charset=utf-8', 'not found');
}

// ---------- server ----------

const server = http.createServer((req, res) => {
  handle(req, res).catch(() => {
    if (!res.headersSent) send(res, 500, 'text/plain; charset=utf-8', 'server error');
  });
});

// Phone connects to /ws/phone with "Authorization: Bearer <DEVICE_TOKEN>".
server.on('upgrade', (req, socket, head) => {
  const url = new URL(req.url, 'http://local');
  if (url.pathname !== '/ws/phone') return socket.destroy();
  const auth = req.headers.authorization || '';
  const token = auth.startsWith('Bearer ') ? auth.slice(7) : '';
  if (!cfg.deviceToken || !safeEqual(token, cfg.deviceToken)) {
    socket.write('HTTP/1.1 401 Unauthorized\r\nConnection: close\r\n\r\n');
    return socket.destroy();
  }
  phoneWss.handleUpgrade(req, socket, head, (ws) => phoneWss.emit('connection', ws, req));
});

// Keep the phone link alive through proxies.
setInterval(() => {
  if (phone && phone.readyState === 1) phone.ping();
}, 25_000).unref();

// Drop expired sessions now and then.
setInterval(() => {
  const now = Date.now();
  for (const [id, exp] of sessions) if (exp < now) sessions.delete(id);
}, 3600_000).unref();

server.listen(cfg.port, cfg.host, () => {
  console.log(`mold-server listening on ${cfg.host}:${cfg.port}`);
  if (!cfg.passwordHash) console.warn('WARNING: SITE_PASSWORD_HASH is not set; nobody can log in.');
  if (!cfg.deviceToken) console.warn('WARNING: DEVICE_TOKEN is not set; the phone cannot connect.');
});

module.exports = { server, PUBLIC };
