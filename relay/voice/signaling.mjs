import { createHmac, randomBytes } from 'node:crypto';
import { WebSocket, WebSocketServer } from 'ws';

// Credentials are derived only after mutual acceptance, never stored in the APK.
function iceConfig() {
  const { VOICE_STUN, VOICE_TURN, VOICE_TURN_SECRET, VOICE_RELAY_ONLY } = process.env;
  const ice = [];
  if (VOICE_STUN) ice.push({ url: VOICE_STUN });
  if (VOICE_TURN && VOICE_TURN_SECRET) {
    const username = `${Math.floor(Date.now() / 1000) + 1860}:${randomBytes(12).toString('hex')}`;
    const password = createHmac('sha1', VOICE_TURN_SECRET).update(username).digest('base64');
    ice.push({ url: VOICE_TURN, username, password });
  }
  return { ice, relayOnly: VOICE_RELAY_ONLY === '1' };
}

const other = role => role === 'host' ? 'view' : 'host';
function send(ws, message) {
  if (ws?.readyState !== WebSocket.OPEN) return;
  if (ws.bufferedAmount > 64 * 1024) return ws.terminate();
  ws.send(JSON.stringify(message));
}

export function voiceSignaling() {
  const sockets = new WebSocketServer({ noServer: true, maxPayload: 32768, perMessageDeflate: false });
  function finish(v, reason) {
    if (!v.call) return;
    const { callId, timer } = v.call;
    clearTimeout(timer);
    v.call = null;
    for (const ws of [v.host, v.view]) send(ws, { type: 'ended', callId, reason });
  }
  function update(v) {
    for (const ws of [v.host, v.view]) send(ws, { type: 'available', ready: !!(v.host && v.view) });
  }
  function message(v, role, m) {
    const peer = v[other(role)], self = v[role], call = v.call;
    if (m.type === 'invite') {
      if (call || !peer) return send(self, { type: 'busy' });
      const callId = randomBytes(16).toString('base64url');
      v.call = { callId, from: role, phase: 'ringing', candidates: 0,
        timer: setTimeout(() => finish(v, 'timeout'), 30000).unref() };
      send(self, { type: 'ringing', callId });
      return send(peer, { type: 'incoming', callId });
    }
    if (!call || call.callId !== m.callId) return;
    const caller = role === call.from;
    const { callId } = call;
    if (m.type === 'hangup') return finish(v, 'hangup');
    if (call.phase === 'ringing') {
      if (caller) return;
      if (m.type === 'reject') return finish(v, 'rejected');
      if (m.type !== 'accept') return;
      clearTimeout(call.timer);
      call.phase = 'accepted';
      const info = { type: 'accepted', callId, ...iceConfig() };
      send(self, info);
      return send(peer, info);
    }
    if (m.type === 'ice') {
      if (++call.candidates > 160 || typeof m.candidate !== 'string' || m.candidate.length > 2048 ||
          !m.candidate.startsWith('candidate:') || typeof m.mid !== 'string' || m.mid.length > 32 || m.index !== 0) return;
      return send(peer, { type: 'ice', callId, candidate: m.candidate, mid: m.mid, index: 0 });
    }
    if ((m.type === 'offer' && caller && call.phase === 'accepted') ||
        (m.type === 'answer' && !caller && call.phase === 'offer')) {
      if (typeof m.sdp !== 'string' || !m.sdp.startsWith('v=0') || !/^m=audio /m.test(m.sdp) ||
          (m.sdp.match(/^m=/gm) || []).length !== 1) return finish(v, 'invalid');
      call.phase = m.type;
      send(peer, { type: m.type, callId, sdp: m.sdp });
    }
  }
  return {
    upgrade(req, socket, head, session, role) {
      if (!session || session.state !== 'sharing' || !session.voiceReady || !role)
        return socket.end('HTTP/1.1 404 Not Found\r\nConnection: close\r\n\r\n');
      const v = session.voice ??= {};
      if (v[role]) return socket.end('HTTP/1.1 409 Conflict\r\nConnection: close\r\n\r\n');
      sockets.handleUpgrade(req, socket, head, ws => {
        v[role] = ws;
        let count = 0, start = Date.now();
        ws.on('error', () => ws.terminate());
        ws.on('close', () => {
          if (v[role] !== ws) return;
          v[role] = null;
          finish(v, 'lost');
          update(v);
        });
        ws.on('message', (data, binary) => {
          if (v[role] !== ws) return;
          if (Date.now() - start >= 10000) { start = Date.now(); count = 0; }
          if (binary || ++count > 200) return ws.terminate();
          try { message(v, role, JSON.parse(data.toString())); } catch { ws.terminate(); }
        });
        update(v);
      });
    },
    close(session) {
      const v = session.voice;
      if (!v) return;
      finish(v, 'closed');
      for (const role of ['host', 'view']) {
        const ws = v[role];
        v[role] = null;
        ws?.terminate();
      }
    },
    shutdown() {
      for (const ws of sockets.clients) ws.terminate();
      sockets.close();
    },
  };
}
