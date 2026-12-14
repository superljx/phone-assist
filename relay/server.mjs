import { voiceSignaling } from './voice/signaling.mjs';
import { createServer } from 'node:http';
import { randomBytes, timingSafeEqual } from 'node:crypto';
import { pathToFileURL } from 'node:url';
import { WebSocket, WebSocketServer } from 'ws';

const ID = /^[A-Za-z0-9_-]{22}$/;
const KEY = /^[A-Za-z0-9_-]{32}$/;
const MAX_FRAME = 768 * 1024;
const STREAM_WINDOW = 10;
const V4_STREAM_WINDOW = 16;
const FRAME_PIPELINE = 6;
const LEGACY_JPEG_EDGE = 720;
const HIGH_JPEG_EDGE = 1280;
const RECOVERY_WINDOW = 6;
const RECOVERY_BUFFER_BYTES = 96 * 1024;
const RECOVERY_LEASE_MS = 16_000;
const STREAM_WAIT = 2_000;
const POLL_WAIT = 850;
const auth = (req) => (req.headers.authorization ?? '').match(/^Bearer ([A-Za-z0-9_-]{32})$/)?.[1] ?? '';
const token = (bytes) => randomBytes(bytes).toString('base64url');
const equal = (actual, expected) =>
  typeof expected === 'string' && KEY.test(actual) &&
  timingSafeEqual(Buffer.from(actual), Buffer.from(expected));

class Reject extends Error {
  constructor(status) { super(); this.status = status; }
}

function reply(res, status, data, headers = {}) {
  const options = { 'Cache-Control': 'no-store', 'X-Content-Type-Options': 'nosniff', ...headers };
  if (Buffer.isBuffer(data)) {
    res.writeHead(status, { ...options, 'Content-Length': data.length });
    res.end(data);
  } else if (data !== undefined) {
    res.writeHead(status, { ...options, 'Content-Type': 'application/json; charset=utf-8' });
    res.end(JSON.stringify(data));
  } else {
    res.writeHead(status, options);
    res.end();
  }
}

async function body(req, limit) {
  const length = req.headers['content-length'];
  if (length === undefined && req.headers['transfer-encoding'] === undefined) return Buffer.alloc(0);
  if (length !== undefined && (!/^\d+$/.test(length) || Number(length) > limit)) throw new Reject(413);
  const chunks = [];
  let size = 0;
  for await (const chunk of req) {
    size += chunk.length;
    if (size > limit) throw new Reject(413);
    chunks.push(chunk);
  }
  return Buffer.concat(chunks, size);
}

function parse(data) {
  try {
    const value = JSON.parse(data.toString('utf8'));
    if (value && typeof value === 'object' && !Array.isArray(value)) return value;
  } catch { /* invalid JSON */ }
  throw new Reject(400);
}

const isJpeg = (data, offset = 0) =>
  data.length >= offset + 4 && data[offset] === 0xff && data[offset + 1] === 0xd8 &&
  data.at(-2) === 0xff && data.at(-1) === 0xd9;
const coordinate = (x) => Number.isFinite(x) && x >= 0 && x < 1;
function gesture(m) {
  if (!coordinate(m.x) || !coordinate(m.y)) return null;
  if (m.type === 'tap') return { type: 'tap', x: m.x, y: m.y };
  if (m.type !== 'swipe' || !coordinate(m.endX) || !coordinate(m.endY) ||
      !Number.isInteger(m.durationMs) || m.durationMs < 100 || m.durationMs > 650) return null;
  return { type: 'swipe', x: m.x, y: m.y, endX: m.endX, endY: m.endY, durationMs: m.durationMs };
}

function send(ws, object) {
  if (ws?.readyState === WebSocket.OPEN) ws.send(JSON.stringify(object));
}

export function makeRelay({
  now = () => performance.now(), leaseMs = 8_000, inviteMs = 120_000, maxSessions = 16, log = () => {},
} = {}) {
  const voice = voiceSignaling();
  const sessions = new Map();
  const invites = new Map();
  const sockets = new WebSocketServer({ noServer: true, clientTracking: false,
    maxPayload: MAX_FRAME + 4, perMessageDeflate: false });
  let createTimes = [];

  function close(s, reason) {
    if (!sessions.delete(s.id)) return;
    if (reason) log(`end transport=${s.transport ?? 'pending'} reason=${reason}`);
    voice.close(s);
    invites.delete(s.invite);
    s.frame = s.tap = null;
    clearTimeout(s.streamTimer);
    s.frameWait?.(404);
    for (const finish of s.frameWaiters) finish(404);
    s.wsPending = null;
    s.inputWait?.(404);
    for (const ws of [s.hostSocket, s.viewSocket]) ws?.terminate();
  }

  const canRecover = (s) => s.hostRecovery && s.viewRecovery;
  const streamWindow = (s) => s.version === '4'
    ? canRecover(s) ? RECOVERY_WINDOW : V4_STREAM_WINDOW
    : STREAM_WINDOW;

  const snapshot = (s) => ({ type: 'state', state: s.state, canControl: s.canTap, transport: s.transport,
    ...(s.version === '4' ? { framePipeline: FRAME_PIPELINE, streamWindow: streamWindow(s),
      voice: !!s.voiceReady, viewerJpegEdge: s.viewerJpegEdge } : {}) });
  function state(s) {
    const update = snapshot(s);
    send(s.hostSocket, update);
    send(s.viewSocket, update);
  }

  function beginSharing(s, canControl, transport) {
    s.state = 'sharing';
    s.canTap = canControl;
    s.transport = transport;
    state(s);
  }

  const socketsReady = (s) => s.hostReady && s.viewReady &&
    s.hostSocket?.readyState === WebSocket.OPEN && s.viewSocket?.readyState === WebSocket.OPEN;

  function decideTransport(s, t) {
    if (s.state !== 'negotiating' || sessions.get(s.id) !== s) return;
    const expired = t >= s.streamDeadline;
    if (!expired && !socketsReady(s)) return;
    clearTimeout(s.streamTimer);
    const transport = expired ? 'http' : 'ws';
    log(`transport=${transport} host_ready=${s.hostReady} view_ready=${s.viewReady} wait_ms=${Math.round(t - s.streamDeadline + STREAM_WAIT)}`);
    beginSharing(s, s.approvedControl, transport);
  }

  function recordFrame(s, seq) {
    if (s.sent.at(-1) === seq) return;
    s.sent.push(seq);
    if (s.sent.length > 32) s.sent.shift();
  }

  function forward(s, packet) {
    const viewer = s.viewSocket;
    const bufferLimit = canRecover(s) ? RECOVERY_BUFFER_BYTES : MAX_FRAME;
    if (viewer?.readyState !== WebSocket.OPEN || s.outstanding.length >= streamWindow(s) ||
        viewer.bufferedAmount > bufferLimit) return false;
    const seq = packet.readUInt32BE(0);
    recordFrame(s, seq);
    s.outstanding.push(seq);
    viewer.send(packet, { binary: true });
    return true;
  }

  function deliverFrame(s, res) {
    recordFrame(s, s.seq);
    reply(res, 200, s.frame, { 'Content-Type': 'application/octet-stream' });
  }

  function waitForFrame(s, res, previous) {
    if (s.frame && s.seq > previous && s.seq > s.pipelineSent) {
      s.pipelineSent = s.seq;
      return deliverFrame(s, res);
    }
    if (s.frameWaiters.size >= FRAME_PIPELINE) throw new Reject(429);
    const clean = () => {
      clearTimeout(timeout);
      return s.frameWaiters.delete(finish);
    };
    const finish = (status) => {
      if (res.destroyed) { clean(); return false; }
      if (!status && (s.seq <= previous || s.seq <= s.pipelineSent)) return false;
      if (!clean()) return false;
      if (status) reply(res, status);
      else {
        s.pipelineSent = s.seq;
        deliverFrame(s, res);
      }
      return true;
    };
    const timeout = setTimeout(() => finish(204), POLL_WAIT).unref();
    s.frameWaiters.add(finish);
    res.once('close', clean);
  }

  function sweep(t) {
    for (const s of sessions.values()) {
      const lease = s.state === 'sharing' && canRecover(s) ? Math.max(leaseMs, RECOVERY_LEASE_MS) : leaseMs;
      if (t - s.hostSeen >= lease) close(s, 'host_lease');
      else if (s.viewer && t - s.viewSeen >= lease) close(s, 'view_lease');
      else if ((s.state !== 'sharing' && t - s.created >= inviteMs) ||
               t - s.created >= 30 * 60_000) close(s, 'expired');
      else decideTransport(s, t);
    }
  }

  function hold(s, slot, res, deliver) {
    if (s[slot]) throw new Reject(429);
    const clean = () => {
      clearTimeout(timeout);
      if (s[slot] === finish) s[slot] = null;
    };
    const finish = (status) => {
      if (s[slot] !== finish) return;
      clean();
      if (!res.destroyed) {
        if (status) reply(res, status);
        else deliver();
      }
    };
    const timeout = setTimeout(() => finish(204), POLL_WAIT).unref();
    s[slot] = finish;
    res.once('close', clean);
  }

  const server = createServer({ requestTimeout: 5_000, headersTimeout: 5_000,
    connectionsCheckingInterval: 1_000, maxHeaderSize: 8_192 }, async (req, res) => {
    let reading = false;
    try {
      const path = req.url;
      if (req.method === 'GET' && path === '/health') return reply(res, 200, { ok: true });
      if (req.method !== 'POST') throw new Reject(404);
      const match = /^\/v([134])\/([A-Za-z0-9_-]{22})\/(host|view|start|tap|close|status|gesture|input)$/.exec(path);
      const pairing = /^\/v([1234])\/(create|join)$/.exec(path);
      const creating = pairing?.[2] === 'create';
      if (!match && !pairing) throw new Reject(404);
      const action = match?.[3];
      const key = auth(req);
      if (!creating && !key) throw new Reject(404);
      // Read the body before the transaction. A concurrent close may have deleted the session.
      reading = true;
      const data = await body(req, action === 'host' ? MAX_FRAME : 512);
      reading = false;
      const t = now();
      sweep(t);

      if (creating) {
        createTimes = createTimes.filter((value) => t - value < 30_000);
        if (sessions.size >= maxSessions || createTimes.length >= maxSessions * 2) throw new Reject(429);
        createTimes.push(t);
        const s = { id: token(16), host: token(24), invite: token(24), state: 'waiting',
          created: t, hostSeen: t, viewSeen: 0, viewer: null, canTap: false, seq: 0,
          frame: null, tap: null, lastTapAt: -Infinity, version: pairing[1],
          transport: null, hostSocket: null, viewSocket: null, hostReady: false, viewReady: false,
          sent: [], outstanding: [], viewAck: 0, wsPending: null,
          frameWaiters: new Set(), pipelineSent: 0, captureSeq: 0, viewerJpegEdge: LEGACY_JPEG_EDGE,
          hostVoice: pairing[1] === '4' && req.headers['x-voice'] === '1',
          hostRecovery: pairing[1] === '4' && req.headers['x-stream-recovery'] === '1', viewRecovery: false };
        sessions.set(s.id, s);
        invites.set(s.invite, s);
        return reply(res, 201, { id: s.id, token: s.host, invite: s.invite });
      }
      if (pairing) {
        const s = invites.get(key);
        if (!s || s.version !== pairing[1]) throw new Reject(404);
        invites.delete(key);
        s.viewer = token(24);
        if (s.version === '4' && req.headers['x-view-jpeg-edge'] === String(HIGH_JPEG_EDGE)) {
          s.viewerJpegEdge = HIGH_JPEG_EDGE;
        }
        s.voiceReady = s.hostVoice && req.headers['x-voice'] === '1';
        s.viewRecovery = s.version === '4' && req.headers['x-stream-recovery'] === '1';
        s.viewSeen = t;
        s.state = 'requested';
        state(s);
        return reply(res, 200, { id: s.id, token: s.viewer });
      }

      const s = ID.test(match[2]) && sessions.get(match[2]);
      const isHost = s && equal(key, s.host);
      const isViewer = s && equal(key, s.viewer);
      if (!isHost && !isViewer) throw new Reject(404);
      if (action === 'close') {
        close(s, isHost ? 'host_stop' : 'view_stop');
        return reply(res, 204);
      }
      if (match[1] === s.version && (s.version === '3' || s.version === '4')) {
        const seen = isHost ? 'hostSeen' : 'viewSeen';
        if (action === 'status') {
          s[seen] = t;
          return reply(res, 200, snapshot(s));
        }
        if (action === 'start' && isHost) {
          const { canControl } = parse(data);
          if (typeof canControl !== 'boolean' || s.state === 'waiting') throw new Reject(409);
          // A response can be lost through the tunnel. A retry keeps the original approval and mode.
          if (s.state === 'requested') {
            if (s.version === '4') {
              s.state = 'negotiating';
              s.approvedControl = canControl;
              s.streamDeadline = t + STREAM_WAIT;
              s.streamTimer = setTimeout(() => sweep(now()), STREAM_WAIT).unref();
              decideTransport(s, t);
              if (s.state === 'negotiating') state(s);
            } else beginSharing(s, canControl, socketsReady(s) ? 'ws' : 'http');
          }
          s.hostSeen = t;
          return reply(res, 200, snapshot(s));
        }
        if (s.transport !== 'http') throw new Reject(409);
        if (s.version === '4') {
          if (action === 'host' && isHost) {
            if (!isJpeg(data) || req.headers['content-type'] !== 'image/jpeg') throw new Reject(400);
            const capture = req.headers['x-capture-seq'];
            if (capture !== undefined && !/^[1-9]\d{0,8}$/.test(capture)) throw new Reject(400);
            s.hostSeen = t;
            if (capture !== undefined) {
              if (Number(capture) <= s.captureSeq) return reply(res, 204);
              s.captureSeq = Number(capture);
            }
            const number = Buffer.alloc(4);
            number.writeUInt32BE(++s.seq);
            s.frame = Buffer.concat([number, data]);
            s.frameWait?.();
            // One new frame satisfies one parallel pull; the other pulls wait for later frames.
            for (const finish of s.frameWaiters) if (finish()) break;
            return reply(res, 204);
          }
          if (action === 'view' && isViewer) {
            s.viewSeen = t;
            const previous = req.headers['x-last-frame'];
            if (req.headers['x-frame-pipeline'] === '1') {
              if (previous !== undefined && !/^\d{1,10}$/.test(previous)) throw new Reject(400);
              return waitForFrame(s, res, Number(previous ?? 0));
            }
            if (!s.frame || previous === String(s.seq)) return hold(s, 'frameWait', res, () => deliverFrame(s, res));
            return deliverFrame(s, res);
          }
          if (action === 'input' && isHost) {
            if (!s.canTap) throw new Reject(409);
            s.hostSeen = t;
            const deliver = () => {
              const pending = s.tap;
              s.tap = null;
              if (pending && now() - pending.at < 350) return reply(res, 200, pending.command);
              reply(res, 204);
            };
            if (!s.tap) return hold(s, 'inputWait', res, deliver);
            return deliver();
          }
          if (action === 'gesture' && isViewer) {
            if (!s.canTap) throw new Reject(409);
            const m = parse(data);
            const command = gesture(m);
            if (!command || !s.sent.includes(m.frame) || s.seq - m.frame > 24) throw new Reject(400);
            if (s.tap && t - s.tap.at >= 350) s.tap = null;
            if (s.tap || t - s.lastTapAt < 100) throw new Reject(429);
            s.lastTapAt = t;
            s.viewSeen = t;
            s.tap = { command, at: t };
            s.inputWait?.();
            return reply(res, 204);
          }
          throw new Reject(404);
        }
        if (action === 'host' && isHost) {
          if (data.length) {
            if (!isJpeg(data) || req.headers['content-type'] !== 'image/jpeg') throw new Reject(400);
            const number = Buffer.alloc(4);
            number.writeUInt32BE(++s.seq);
            s.frame = Buffer.concat([number, data]);
          }
          s.hostSeen = t;
          const pending = s.tap;
          s.tap = null;
          return reply(res, 200, { gesture: pending && t - pending.at < 350 ? pending.command : null });
        }
        if (action === 'view' && isViewer) {
          s.viewSeen = t;
          if (data.length && s.canTap && !s.tap && t - s.lastTapAt >= 100) {
            const m = parse(data);
            const command = gesture(m);
            if (command && s.sent.includes(m.frame) && s.seq - m.frame <= 24) {
              s.lastTapAt = t;
              s.tap = { command, at: t };
            }
          }
          if (!s.frame || req.headers['x-last-frame'] === String(s.seq)) return reply(res, 204);
          recordFrame(s, s.seq);
          return reply(res, 200, s.frame, { 'Content-Type': 'application/octet-stream' });
        }
        throw new Reject(404);
      }
      if (match[1] !== '1') throw new Reject(404);
      if (s.version !== '1') throw new Reject(404);
      if (action === 'host' && isHost) {
        if (data.length) {
          if (s.state !== 'sharing') throw new Reject(409);
          if (!isJpeg(data) || req.headers['content-type'] !== 'image/jpeg') throw new Reject(400);
          s.frame = data;
          s.seq++;
        }
        s.hostSeen = t;
        const tap = s.tap;
        s.tap = null;
        return reply(res, 200, { state: s.state, tap: tap && t - tap.at < 1_500
          ? { x: tap.x, y: tap.y } : null });
      }
      if (action === 'start' && isHost) {
        const { canTap } = parse(data);
        if (s.state !== 'requested' || typeof canTap !== 'boolean') throw new Reject(409);
        s.state = 'sharing';
        s.hostSeen = t;
        s.canTap = canTap;
        return reply(res, 204);
      }
      if (action === 'view' && isViewer) {
        s.viewSeen = t;
        const headers = { 'X-Share-State': s.state, 'X-Can-Tap': s.canTap ? '1' : '0' };
        if (!s.frame || req.headers['x-last-frame'] === String(s.seq)) return reply(res, 204, undefined, headers);
        return reply(res, 200, s.frame, { ...headers, 'Content-Type': 'image/jpeg', 'X-Frame': String(s.seq) });
      }
      if (action === 'tap' && isViewer) {
        if (s.state !== 'sharing' || !s.canTap || !s.frame) throw new Reject(409);
        const { x, y, frame } = parse(data);
        if (!Number.isFinite(x) || !Number.isFinite(y) || x < 0 || x >= 1 || y < 0 || y >= 1 ||
            !Number.isSafeInteger(frame) || frame < 1 || frame > s.seq || s.seq - frame > 5) throw new Reject(400);
        if (s.tap || t - s.lastTapAt < 300) throw new Reject(429);
        s.lastTapAt = t;
        s.viewSeen = t;
        s.tap = { x, y, at: t };
        return reply(res, 204);
      }
      throw new Reject(404);
    } catch (error) {
      if (res.destroyed || res.headersSent) return;
      reply(res, error instanceof Reject ? error.status : 500, undefined,
        reading ? { Connection: 'close' } : {});
    }
  });
  server.on('upgrade', (req, socket, head) => {
    if (req.url === '/voice/v1/signal') {
      sweep(now());
      const session = sessions.get(req.headers['x-session']);
      const key = auth(req);
      const role = session && (equal(key, session.host) ? 'host' : equal(key, session.viewer) ? 'view' : null);
      return voice.upgrade(req, socket, head, session, role);
    }
    const match = /^\/v([234])\/([A-Za-z0-9_-]{22})\/(host|view)$/.exec(req.url);
    sweep(now());
    const s = match && sessions.get(match[2]);
    const host = match?.[3] === 'host';
    const slot = host ? 'hostSocket' : 'viewSocket';
    const seen = host ? 'hostSeen' : 'viewSeen';
    const ready = host ? 'hostReady' : 'viewReady';
    if (!s || s.version !== match[1] || s.transport === 'http' ||
        !equal(auth(req), host ? s.host : s.viewer)) {
      socket.end('HTTP/1.1 404 Not Found\r\nConnection: close\r\nContent-Length: 0\r\n\r\n');
      return;
    }
    if (s[slot]) {
      const status = s.version === '4' ? '409 Conflict' : '404 Not Found';
      socket.end(`HTTP/1.1 ${status}\r\nConnection: close\r\nContent-Length: 0\r\n\r\n`);
      return;
    }
    sockets.handleUpgrade(req, socket, head, (ws) => {
      s[slot] = ws;
      s[seen] = now();
      ws.on('pong', () => { s[seen] = now(); });
      const disconnected = (transient) => {
        if (sessions.get(s.id) !== s || s[slot] !== ws) return;
        s[slot] = null;
        s[ready] = false;
        ws.terminate();
        const role = host ? 'host' : 'view';
        if (s.transport === 'ws' && transient && canRecover(s)) {
          // Keep the approval and monotonic frame numbers. Drop all work from the old connection.
          s.transport = 'http';
          s.sent = [];
          s.outstanding = [];
          s.wsPending = s.frame = s.tap = null;
          s.viewAck = 0;
          log(`transport=http fallback=${role}_ws_lost`);
          state(s);
          // Detaching both sockets first ensures their close events cannot end the HTTPS session.
          const other = host ? s.viewSocket : s.hostSocket;
          s.hostSocket = s.viewSocket = null;
          other?.terminate();
        } else if (s.version === '2' || s.transport === 'ws') close(s, `${role}_ws_lost`);
      };
      ws.on('error', (error) => disconnected(!String(error.code).startsWith('WS_ERR_')));
      ws.on('close', (code) => disconnected([1001, 1006, 1011, 1012, 1013].includes(code)));
      const invalid = () => {
        if (s.version === '2' || s.transport === 'ws') close(s, host ? 'invalid_host_ws' : 'invalid_view_ws');
        else ws.terminate();
      };
      ws.on('message', (data, binary) => {
        const t = now();
        sweep(t);
        if (sessions.get(s.id) !== s || s[slot] !== ws) return;
        if (binary) {
          if (!host || s.transport !== 'ws' || !isJpeg(data, 4)) return invalid();
          const seq = data.readUInt32BE(0);
          if (seq !== s.seq + 1) return invalid();
          s.seq = seq;
          s.hostSeen = t;
          const forwarded = forward(s, data);
          if (s.version === '4') s.wsPending = forwarded ? null : data;
          send(ws, { type: 'ack', seq, ...(!forwarded && s.version === '4' ? { congested: true } : {}) });
          return;
        }

        if (data.length > 512) return invalid();
        let m;
        try { m = parse(data); } catch { return invalid(); }
        if ((s.version === '3' || s.version === '4') && m.type === 'ready' && s.transport !== 'http') {
          s[ready] = true;
          s[seen] = t;
          send(ws, { type: 'ready' });
          decideTransport(s, t);
        } else if (s.version === '2' && host && m.type === 'start' && s.state === 'requested' &&
                   typeof m.canControl === 'boolean') {
          s.hostSeen = t;
          beginSharing(s, m.canControl, 'ws');
        } else if (s.transport === 'ws' && !host && m.type === 'ack' && s.outstanding.includes(m.seq)) {
          s.viewSeen = t;
          s.viewAck = m.seq;
          s.outstanding = s.outstanding.filter((seq) => seq > m.seq);
          if (s.wsPending && forward(s, s.wsPending)) s.wsPending = null;
        } else if (!host && (m.type === 'tap' || m.type === 'swipe')) {
          const command = gesture(m);
          if (s.transport !== 'ws' || !s.canTap || !command || !s.sent.includes(m.frame) || m.frame > s.viewAck ||
              s.seq - m.frame > 24 ||
              t - s.lastTapAt < 100 || s.hostSocket?.bufferedAmount > 4096) return;
          s.lastTapAt = t;
          s.viewSeen = t;
          send(s.hostSocket, command);
        } else {
          invalid();
        }
      });
      state(s);
    });
  });
  server.maxConnections = 80;
  const timer = setInterval(() => sweep(now()), 500).unref();
  const keepAlive = setInterval(() => {
    for (const s of sessions.values()) {
      for (const ws of [s.hostSocket, s.viewSocket]) if (ws?.readyState === WebSocket.OPEN) ws.ping();
    }
  }, 2_000).unref();
  server.on('close', () => {
    clearInterval(timer);
    clearInterval(keepAlive);
    voice.shutdown();
    sockets.close();
  });
  return server;
}

if (process.argv[1] && import.meta.url === pathToFileURL(process.argv[1]).href) {
  const port = Number(process.env.PORT ?? 8787);
  if (!Number.isInteger(port) || port < 1 || port > 65535) throw new Error('无效 PORT');
  makeRelay({ log: console.log }).listen(port, '127.0.0.1', () => console.log(`Relay: http://127.0.0.1:${port}/health`));
}
