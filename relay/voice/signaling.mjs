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
    for (const url of VOICE_TURN.split(',').map(s => s.trim()).filter(Boolean)) {
      ice.push({ url, username, password });
    }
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
    clearTimeout(v.call.grace);
    v.call = null;
    for (const ws of [v.host, v.view]) send(ws, { type: 'ended', callId, reason });
  }
  function update(v) {
    for (const ws of [v.host, v.view]) send(ws, { type: 'available', ready: !!(v.host && v.view) });
  }
  function restart(v) {
    const c = v.call;
    if (!c?.recover || !v.host || !v.view) return;
    if (c.round >= 2) return finish(v, 'lost');
    clearTimeout(c.grace);
    c.grace = null;
    c.phase = 'accepted';
    c.candidates = 0;
    c.round++;
    for (const ws of [v.host, v.view]) send(ws, { type: 'restart', callId: c.callId, round: c.round, ...iceConfig() });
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
      call.recover = !!(self.recovery && peer.recovery);
      call.round = 0;
      const info = { type: 'accepted', callId, recover: call.recover, ...iceConfig() };
      send(self, info);
      return send(peer, info);
    }
    if (call.recover && (m.round ?? 0) !== call.round) return;
    if (m.type === 'restart' && call.recover && !call.grace) return restart(v);
    if (m.type === 'ice') {
      if (++call.candidates > 160 || typeof m.candidate !== 'string' || m.candidate.length > 2048 ||
          !m.candidate.startsWith('candidate:') || typeof m.mid !== 'string' || m.mid.length > 32 || m.index !== 0) return;
      return send(peer, { type: 'ice', callId, round: call.round, candidate: m.candidate, mid: m.mid, index: 0 });
    }
    if ((m.type === 'offer' && caller && call.phase === 'accepted') ||
        (m.type === 'answer' && !caller && call.phase === 'offer')) {
      if (typeof m.sdp !== 'string' || !m.sdp.startsWith('v=0') || !/^m=audio /m.test(m.sdp) ||
          (m.sdp.match(/^m=/gm) || []).length !== 1) return finish(v, 'invalid');
      call.phase = m.type;
      send(peer, { type: m.type, callId, round: call.round, sdp: m.sdp });
    }
  }
  return {
    upgrade(req, socket, head, session, role) {
      if (!session || session.state !== 'sharing' || !session.voiceReady || !role)
        return socket.end('HTTP/1.1 404 Not Found\r\nConnection: close\r\n\r\n');
      const v = session.voice ??= {};
      const resume = req.headers['x-resume-call'];
      const validResume = resume && v.call?.recover && resume === v.call.callId && req.headers['x-voice-recovery'] === '1';
      if ((resume && !validResume) || (!validResume && (v[role] || v.call?.grace))) return socket.end('HTTP/1.1 409 Conflict\r\nConnection: close\r\n\r\n');
      sockets.handleUpgrade(req, socket, head, ws => {
        const previous = v[role];
        v[role] = ws;
        previous?.terminate();
        ws.recovery = req.headers['x-voice-recovery'] === '1';
        let count = 0, start = Date.now();
        ws.on('error', () => ws.terminate());
        ws.on('close', code => {
          if (v[role] !== ws) return;
          v[role] = null;
          if (code === 1006 && v.call?.recover) {
            // Voice traffic never refreshes the screen session lease.
            v.call.grace ??= setTimeout(() => { finish(v, 'lost'); update(v); }, 10000).unref();
            send(v[other(role)], { type: 'interrupted', callId: v.call.callId });
          } else {
            finish(v, 'lost');
            update(v);
          }
        });
        ws.on('message', (data, binary) => {
          if (v[role] !== ws) return;
          if (Date.now() - start >= 10000) { start = Date.now(); count = 0; }
          if (binary || ++count > 200) return ws.terminate();
          try { message(v, role, JSON.parse(data.toString())); } catch { ws.terminate(); }
        });
        update(v);
        if (validResume) restart(v);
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
