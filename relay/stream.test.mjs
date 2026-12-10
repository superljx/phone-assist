import assert from 'node:assert/strict';
import { once } from 'node:events';
import { createServer, request } from 'node:http';
import { setTimeout as delay } from 'node:timers/promises';
import test from 'node:test';
import { WebSocket } from 'ws';
import { makeRelay } from './server.mjs';

async function until(ready, message) {
  const deadline = performance.now() + 2_500;
  while (!ready()) {
    if (performance.now() >= deadline) assert.fail(message);
    await delay(5);
  }
}

async function fixture(t, { blocked = false, frameRtt = 0, now } = {}) {
  const relay = makeRelay({ now });
  const connections = [];
  relay.listen(0, '127.0.0.1');
  await once(relay, 'listening');
  const origin = relay.address().port;
  let proxy;
  if (blocked) {
    proxy = createServer(async (req, res) => {
      const latency = /\/(host|view)$/.test(req.url) ? frameRtt / 2 : 0;
      if (latency) await delay(latency);
      if (res.destroyed) return;
      const upstream = request(`http://127.0.0.1:${origin}${req.url}`,
        { method: req.method, headers: req.headers }, async (reply) => {
          if (latency) await delay(latency);
          if (res.destroyed) { reply.resume(); return; }
          res.writeHead(reply.statusCode, reply.headers);
          reply.pipe(res);
        });
      upstream.on('error', () => res.destroy());
      req.pipe(upstream);
    });
    proxy.on('upgrade', (req, socket) => {
      socket.end('HTTP/1.1 403 Forbidden\r\nConnection: close\r\nContent-Length: 0\r\n\r\n');
    });
    proxy.listen(0, '127.0.0.1');
    await once(proxy, 'listening');
  }
  t.after(() => {
    for (const socket of connections) socket.terminate();
    proxy?.closeAllConnections();
    relay.closeAllConnections();
    return Promise.all([relay, proxy].filter(Boolean).map((server) =>
      new Promise((resolve) => server.close(resolve))));
  });
  const port = proxy?.address().port ?? origin;
  const auth = (key) => key ? { Authorization: `Bearer ${key}` } : {};
  const post = (path, key, data, extra = {}) => fetch(`http://127.0.0.1:${port}${path}`, {
    method: 'POST',
    headers: { ...auth(key), ...extra,
      'Content-Type': Buffer.isBuffer(data) ? 'image/jpeg' : 'application/json' },
    body: data == null || Buffer.isBuffer(data) ? data : JSON.stringify(data),
  });
  const dial = (role, { id, token }, version = 2) => {
    const ws = new WebSocket(`ws://127.0.0.1:${port}/v${version}/${id}/${role}`, { headers: auth(token) });
    connections.push(ws);
    ws.on('error', () => {});
    return ws;
  };
  async function session({ control = true, ack = true, version = 4, recovery = false, viewRecovery = recovery } = {}) {
    const recover = { 'X-Stream-Recovery': '1' };
    const host = await (await post(`/v${version}/create`, null, null, recovery ? recover : {})).json();
    const h = dial('host', host, version);
    const messages = [];
    h.on('message', (buffer, binary) => { if (!binary) messages.push(JSON.parse(buffer)); });
    await once(h, 'open');
    assert.equal((await post('/v1/join', host.invite)).status, 404);
    const view = await (await post(`/v${version}/join`, host.invite, null, viewRecovery ? recover : {})).json();
    const v = dial('view', view, version);
    const frames = [], states = [];
    let firstReceived, lastReceived;
    const send = (ws, data) => ws.send(JSON.stringify(data));
    v.on('message', (buffer, binary) => {
      if (binary) {
        firstReceived ??= performance.now();
        lastReceived = performance.now();
        const seq = buffer.readUInt32BE(0);
        frames.push(seq);
        if (ack) send(v, { type: 'ack', seq });
      } else states.push(JSON.parse(buffer));
    });
    await once(v, 'open');
    await until(() => messages.some((m) => m.state === 'requested'), 'host did not see join');
    if (version >= 3) {
      send(h, { type: 'ready' });
      send(v, { type: 'ready' });
      await until(() => messages.some((m) => m.type === 'ready') && states.some((m) => m.type === 'ready'),
        'relay did not receive readiness from both sides');
      const approved = await (await post(`/v${version}/${host.id}/start`, host.token, { canControl: control })).json();
      assert.equal(approved.transport, 'ws');
    } else send(h, { type: 'start', canControl: control });
    await until(() => states.some((m) => m.state === 'sharing'), 'viewer did not see approval');
    const publish = (seq, size = 16) => {
      // A framed payload for the relay benchmark; decoding is tested separately on the handset.
      const data = Buffer.alloc(size);
      data.writeUInt32BE(seq);
      data.writeUInt16BE(0xffd8, 4);
      data.writeUInt16BE(0xffd9, data.length - 2);
      h.send(data);
    };
    return {
      h, v, host, view, frames, messages, publish, send,
      assertAck: (seq) => until(() => messages.some((m) => m.type === 'ack' && m.seq === seq), `missing host ack ${seq}`),
      fps: () => 1000 * (frames.length - 1) / (lastReceived - firstReceived),
    };
  }
  return { dial, session, post };
}

const swipe = { type: 'swipe', x: 0.2, y: 0.8, endX: 0.25, endY: 0.2, durationMs: 350, frame: 1 };
const tap = { type: 'tap', x: 0.4, y: 0.1, frame: 1 };

test('WebSocket 中继持续转发 60 fps 量级的画面', { timeout: 10_000 }, async (t) => {
  const { session } = await fixture(t);
  const s = await session();
  const origin = performance.now();
  for (let seq = 1; seq <= 181; seq++) {
    s.publish(seq, 50 * 1024);
    if (seq < 181) await delay(Math.max(0, origin + seq * 1000 / 60 - performance.now()));
  }
  await until(() => s.frames.length === 181, 'relay dropped frames without congestion');
  assert.ok(s.fps() >= 55, `received ${s.fps()} fps`);
  t.diagnostic(`received ${s.fps().toFixed(2)} fps with 50 KiB packets`);
});

test('慢观看端只占用有界窗口，恢复后跳到最新画面', async (t) => {
  const { session } = await fixture(t);
  const s = await session({ ack: false });
  for (let seq = 1; seq <= 20; seq++) s.publish(seq);
  await s.assertAck(20);
  await until(() => s.frames.length >= 16, 'receiver did not fill its window');
  assert.deepEqual(s.frames, Array.from({ length: 16 }, (_, index) => index + 1));
  assert.ok(s.messages.some((m) => m.type === 'ack' && m.seq === 20 && m.congested));
  s.send(s.v, { type: 'ack', seq: 16 });
  await until(() => s.frames.includes(20), 'the last frame should arrive even if the host goes idle');
  assert.deepEqual(s.frames.slice(16), [20]);
});

test('观看模式拒绝两种手势；授权后只转发合法单击和滑动；停止后旧票据不可重连', async (t) => {
  const { session, dial, post } = await fixture(t);
  const readOnly = await session({ control: false });
  readOnly.publish(1);
  await until(() => readOnly.frames.includes(1), 'missing preview frame');
  readOnly.send(readOnly.v, tap);
  readOnly.send(readOnly.v, swipe);
  const delivered = (s) => s.messages.filter((m) => ['tap', 'swipe'].includes(m.type));
  const remote = await session();
  remote.publish(1);
  await until(() => remote.frames.includes(1), 'missing preview frame');
  remote.send(remote.v, { ...swipe, durationMs: 900 });
  remote.send(remote.v, { ...swipe, endY: 1 });
  remote.send(remote.v, swipe);
  await until(() => delivered(remote).length === 1, 'valid swipe was not forwarded');
  const { frame, ...expected } = swipe;
  assert.deepEqual(delivered(remote), [expected]);
  await delay(110);
  remote.send(remote.v, tap);
  await until(() => delivered(remote).length === 2, 'valid tap was not forwarded');
  assert.deepEqual(delivered(readOnly), []);

  const viewerClosed = once(remote.v, 'close');
  const hostClosed = once(remote.h, 'close');
  assert.equal((await post(`/v4/${remote.host.id}/close`, remote.host.token)).status, 204);
  await Promise.all([viewerClosed, hostClosed]);
  const old = dial('view', remote.view, 4);
  const [, refused] = await once(old, 'unexpected-response');
  refused.resume();
  assert.equal(refused.statusCode, 404);
  assert.equal((await post('/v4/join', remote.host.invite)).status, 404);
  assert.deepEqual(delivered(remote).map((m) => m.type), ['swipe', 'tap']);
});

test('隧道拒绝 WebSocket 时邀请码仍可用，且同意后可经 HTTPS 观看和滑动', async (t) => {
  let time = 0;
  const { dial, post } = await fixture(t, { blocked: true, now: () => time });
  const host = await (await post('/v3/create')).json();
  const call = (grant, action, data, headers) => post(`/v3/${grant.id}/${action}`, grant.token, data, headers);
  const refuse = async (role, grant) => {
    const s = dial(role, grant, 3);
    const [, reply] = await once(s, 'unexpected-response');
    reply.resume();
    assert.equal(reply.statusCode, 403);
  };
  const jpeg = Buffer.from([0xff, 0xd8, 0xff, 0xd9]);
  await refuse('host', host);
  for (let i = 0; i < 4; i++) {
    time += 3_000;
    assert.equal((await (await call(host, 'status')).json()).state, 'waiting');
  }
  const view = await (await post('/v3/join', host.invite)).json();
  await refuse('view', view);
  assert.equal((await (await call(host, 'status')).json()).state, 'requested');
  assert.equal((await call(host, 'host', jpeg)).status, 409);
  assert.equal((await call(view, 'start', { canControl: true })).status, 409);
  const approved = await (await call(host, 'start', { canControl: true })).json();
  assert.equal(approved.transport, 'http');
  assert.equal((await (await call(view, 'status')).json()).canControl, true);
  assert.equal((await (await call(host, 'start', { canControl: false })).json()).canControl, true);
  await call(host, 'host', jpeg);
  const frame = Buffer.from(await (await call(view, 'view')).arrayBuffer());
  assert.equal(frame.readUInt32BE(0), 1);
  assert.deepEqual(frame.subarray(4), jpeg);
  const { frame: _, ...expected } = swipe;
  const sendGesture = (command) => call(view, 'view', command, { 'X-Last-Frame': '1' });
  assert.equal((await sendGesture({ ...swipe, endY: 1 })).status, 204);
  assert.equal((await (await call(host, 'host')).json()).gesture, null);
  assert.equal((await sendGesture(swipe)).status, 204);
  assert.deepEqual((await (await call(host, 'host')).json()).gesture, expected);
  assert.equal((await (await call(host, 'host')).json()).gesture, null);
  time += 110;
  await sendGesture(tap);
  time += 351;
  assert.equal((await (await call(host, 'host')).json()).gesture, null);
  await sendGesture(tap);
  assert.equal((await call(host, 'close')).status, 204);
  assert.equal((await sendGesture(tap)).status, 404);
  assert.equal((await call(host, 'host', jpeg)).status, 404);
  assert.equal((await post('/v3/join', host.invite)).status, 404);
});

test('共享前视频连接中断不撤销配对，也不会造成只看模式获得手势权限', async (t) => {
  const { dial, post } = await fixture(t);
  const host = await (await post('/v3/create')).json();
  const view = await (await post('/v3/join', host.invite)).json();
  const probe = dial('host', host, 3);
  await once(probe, 'open');
  const closed = once(probe, 'close');
  probe.close(1000);
  await closed;
  const base = `/v3/${host.id}/`;
  const h = (action, data) => post(base + action, host.token, data);
  assert.equal((await (await h('status')).json()).state, 'requested');
  assert.equal((await (await h('start', { canControl: false })).json()).transport, 'http');
  const jpeg = Buffer.from([0xff, 0xd8, 0xff, 0xd9]);
  await h('host', jpeg);
  assert.equal((await post(base + 'view', view.token)).status, 200);
  await post(base + 'view', view.token, swipe, { 'X-Last-Frame': '1' });
  assert.equal((await (await h('host')).json()).gesture, null);
});

test('更新中继后仍兼容两台用 0.2.0 的手机', async (t) => {
  const { session, post } = await fixture(t);
  const s = await session({ version: 2 });
  s.publish(1);
  await until(() => s.frames.includes(1), 'old viewer did not receive frame');
  const closed = once(s.v, 'close');
  assert.equal((await post(`/v1/${s.host.id}/close`, s.host.token)).status, 204);
  await closed;
});

async function v4Pair(post) {
  const host = await (await post('/v4/create')).json();
  const view = await (await post('/v4/join', host.invite)).json();
  const withGrant = (grant) => (action, data, headers) =>
    post(`/v4/${grant.id}/${action}`, grant.token, data, headers);
  return { host, view, h: withGrant(host), v: withGrant(view) };
}

test('JPEG 尺寸只在观看端配对声明支持时提高，被控端可经 WS 或 HTTPS 获知', async (t) => {
  const { post, dial } = await fixture(t);
  for (const [headers, edge] of [[{}, 720], [{ 'X-View-Jpeg-Edge': '2048' }, 720],
    [{ 'X-View-Jpeg-Edge': '1280' }, 1280]]) {
    const host = await (await post('/v4/create')).json();
    const h = dial('host', host, 4);
    const messages = [];
    h.on('message', (data, binary) => { if (!binary) messages.push(JSON.parse(data)); });
    await once(h, 'open');
    assert.equal((await post('/v4/join', host.invite, null, headers)).status, 200);
    await until(() => messages.some((m) => m.state === 'requested'), 'host did not see pairing');
    assert.equal(messages.find((m) => m.state === 'requested').viewerJpegEdge, edge);
    const status = await post(`/v4/${host.id}/status`, host.token, null, { 'X-View-Jpeg-Edge': '1280' });
    assert.equal((await status.json()).viewerJpegEdge, edge);
    assert.equal((await post(`/v4/${host.id}/close`, host.token)).status, 204);
  }
});

test('批准后后到的 ready 仍可选中 WebSocket；等待期间不能发画面或手势', async (t) => {
  let time = 0;
  const { dial, post } = await fixture(t, { now: () => time });
  const { host, view, h, v } = await v4Pair(post);
  const open = async (role, grant) => {
    const socket = dial(role, grant, 4);
    const messages = [];
    socket.on('message', (data, binary) => { if (!binary) messages.push(JSON.parse(data)); });
    await once(socket, 'open');
    return { socket, messages };
  };
  const hostLink = await open('host', host);
  hostLink.socket.send('{"type":"ready"}');
  await until(() => hostLink.messages.some((m) => m.type === 'ready'), 'host ready not received');

  assert.equal((await (await h('start', { canControl: true })).json()).state, 'negotiating');
  assert.equal((await h('host', Buffer.from([0xff, 0xd8, 0xff, 0xd9]))).status, 409);
  assert.equal((await v('gesture', swipe)).status, 409);
  assert.equal((await v('view')).status, 409);
  time += 1_500;
  assert.equal((await (await h('start', { canControl: false })).json()).state, 'negotiating');
  const viewerLink = await open('view', view);
  viewerLink.socket.send('{"type":"ready"}');
  await until(() => viewerLink.messages.some((m) => m.transport === 'ws'), 'late ready did not select WebSocket');
  assert.equal((await (await h('status')).json()).canControl, true);
  assert.equal((await (await v('status')).json()).transport, 'ws');
});

test('隧道拒绝升级时等足 2 秒才进入兼容模式；画面与手势的长轮询各自唤醒', async (t) => {
  let time = 0;
  const { dial, post } = await fixture(t, { blocked: true, now: () => time });
  const { host, h, v } = await v4Pair(post);
  const [, refused] = await once(dial('host', host, 4), 'unexpected-response');
  refused.resume();
  assert.equal(refused.statusCode, 403);
  assert.equal((await (await h('start', { canControl: true })).json()).state, 'negotiating');
  time = 1_999;
  assert.equal((await (await h('start', { canControl: false })).json()).state, 'negotiating');
  time = 2_000;
  assert.equal((await (await v('status')).json()).transport, 'http');
  assert.equal((await (await h('status')).json()).canControl, true);

  const jpeg = Buffer.from([0xff, 0xd8, 0xff, 0xd9]);
  let gotFrame = false;
  const first = v('view').then((response) => { gotFrame = true; return response; });
  await delay(30);
  assert.equal(gotFrame, false);
  assert.equal((await h('host', jpeg)).status, 204);
  const frame = Buffer.from(await (await first).arrayBuffer());
  assert.equal(frame.readUInt32BE(0), 1);
  assert.deepEqual(frame.subarray(4), jpeg);

  let gotNext = false;
  const nextFrame = v('view', null, { 'X-Last-Frame': '1' })
    .then((response) => { gotNext = true; return response; });
  const input = h('input');
  await delay(20);
  assert.equal((await v('gesture', swipe)).status, 204);
  const { frame: _, ...expected } = swipe;
  assert.deepEqual(await (await input).json(), expected);
  assert.equal(gotNext, false);
  const pendingInput = h('input');
  await delay(20);
  assert.equal((await h('close')).status, 204);
  assert.equal((await nextFrame).status, 404);
  assert.equal((await pendingInput).status, 404);
  assert.equal((await v('gesture', swipe)).status, 404);
});

test('等待握手时点停止，迟到的视频连接和操控都不能恢复旧会话', async (t) => {
  const { dial, post } = await fixture(t);
  const { view, h, v } = await v4Pair(post);
  assert.equal((await (await h('start', { canControl: true })).json()).state, 'negotiating');
  assert.equal((await h('close')).status, 204);
  const [, refused] = await once(dial('view', view, 4), 'unexpected-response');
  refused.resume();
  assert.equal(refused.statusCode, 404);
  assert.equal((await v('gesture', swipe)).status, 404);
});


test('HTTPS 并行拉帧不重复发送同一帧，晚到上传不会回退，关闭时结束所有等待', async (t) => {
  let time = 0;
  const { post } = await fixture(t, { now: () => time });
  const { h, v } = await v4Pair(post);
  const start = await (await h('start', { canControl: false })).json();
  assert.equal(start.framePipeline, 6);
  time = 2_000;
  assert.equal((await (await v('status')).json()).transport, 'http');
  const packet = (value) => Buffer.from([0xff, 0xd8, value, 0xff, 0xd9]);
  const upload = (seq) => h('host', packet(seq), { 'X-Capture-Seq': String(seq) });
  const views = [];
  const pending = Array.from({ length: start.framePipeline }, () => v('view', null, { 'X-Frame-Pipeline': '1' })
    .then(async (res) => {
      if (res.ok && res.status === 200) views.push(Buffer.from(await res.arrayBuffer()));
      return res.status;
    }));
  await delay(40);
  assert.equal((await upload(2)).status, 204);
  await until(() => views.length === 1, 'first parallel pull did not receive a frame');
  assert.equal((await upload(1)).status, 204);
  assert.equal((await upload(3)).status, 204);
  await until(() => views.length === 2, 'second parallel pull did not receive a frame');
  assert.deepEqual(views.map((frame) => frame.readUInt32BE(0)), [1, 2]);
  assert.deepEqual(views.map((frame) => frame[6]), [2, 3]);
  assert.equal((await h('close')).status, 204);
  assert.deepEqual((await Promise.all(pending)).sort(), [200, 200, 404, 404, 404, 404]);
  assert.equal((await upload(4)).status, 404);
  assert.equal((await v('view', null, { 'X-Frame-Pipeline': '1' })).status, 404);
});

test('模拟 HTTPS 画面请求有 80 ms 往返延迟时，并行流水线实际收到更多新帧', { timeout: 18_000 }, async (t) => {
  let time = 0;
  const { post } = await fixture(t, { blocked: true, frameRtt: 80, now: () => time });
  async function measure(lanes) {
    const { h, v } = await v4Pair(post);
    await h('start', { canControl: false });
    time += 2_000;
    const mode = await (await v('status')).json();
    assert.equal(mode.transport, 'http');
    const bytes = Buffer.alloc(24 * 1024);
    bytes.writeUInt16BE(0xffd8, 0);
    bytes.writeUInt16BE(0xffd9, bytes.length - 2);
    let last = 0, delivered = 0, active = 0, pending = 0, stopped = false;
    const errors = [];
    const origin = performance.now();
    const warmup = 250, measured = 2_000;
    const pulls = Array.from({ length: lanes }, async () => {
      while (!stopped) {
        const res = await v('view', null, { 'X-Last-Frame': String(last),
          ...(lanes > 1 ? { 'X-Frame-Pipeline': '1' } : {}) });
        if (stopped) { await res.arrayBuffer(); break; }
        assert.ok(res.status === 200 || res.status === 204, `view returned ${res.status}`);
        if (res.status !== 200) continue;
        const seq = Buffer.from(await res.arrayBuffer()).readUInt32BE(0);
        const elapsed = performance.now() - origin;
        if (seq > last && elapsed >= warmup && elapsed < warmup + measured) delivered++;
        last = Math.max(last, seq);
      }
    });
    const pullsDone = Promise.all(pulls).catch((err) => errors.push(err));
    function send(seq) {
      active++;
      h('host', bytes, lanes > 1 ? { 'X-Capture-Seq': String(seq) } : {})
        .then((res) => assert.ok(res.status === 204 || (stopped && res.status === 404), `upload returned ${res.status}`))
        .catch((err) => errors.push(err))
        .finally(() => {
          active--;
          if (!stopped && pending) {
            const next = pending;
            pending = 0;
            send(next);
          }
        });
    }
    for (let seq = 1; performance.now() - origin < warmup + measured; seq++) {
      if (active < lanes) send(seq);
      else pending = seq;
      await delay(Math.max(0, origin + seq * 1000 / 60 - performance.now()));
    }
    stopped = true;
    await h('close');
    await pullsDone;
    await until(() => active === 0, 'finished uploads did not drain');
    assert.deepEqual(errors, []);
    return delivered * 1000 / measured;
  }
  const serial = await measure(1);
  const four = await measure(4);
  const parallel = await measure(6);
  t.diagnostic(`80 ms extra RTT, 24 KiB/frame: serial ${serial.toFixed(1)} fps, 4 lanes ${four.toFixed(1)} fps, 6 lanes ${parallel.toFixed(1)} fps`);
  assert.ok(parallel >= 25 && parallel >= serial * 1.75, `serial ${serial}, pipelined ${parallel} fps`);
});


test('新版共享限制慢端积压，WebSocket 意外丢失后经 HTTPS 恢复且保留原授权', async (t) => {
  const { dial, post, session } = await fixture(t);
  for (const [side, allowed] of [['h', false], ['v', true]]) {
    const s = await session({ recovery: true, ack: false, control: allowed });
    const withGrant = (g, action, data) => post(`/v4/${g.id}/${action}`, g.token, data);
    assert.equal((await (await withGrant(s.host, 'status')).json()).streamWindow, 6);
    for (let seq = 1; seq <= 10; seq++) s.publish(seq, 96 * 1024);
    await s.assertAck(10);
    assert.ok(s.messages.some((m) => m.seq === 10 && m.congested));
    const lost = once(s[side === 'h' ? 'v' : 'h'], 'close');
    s[side].terminate();
    await lost;
    const resumed = await (await withGrant(s.host, 'status')).json();
    assert.equal(resumed.transport, 'http');
    assert.equal(resumed.canControl, allowed);
    assert.notEqual((await withGrant(s.view, 'gesture', tap)).status, 204, 'prior WS frame cannot authorize a gesture');
    const reconnect = dial('host', s.host, 4);
    const [, denial] = await once(reconnect, 'unexpected-response');
    denial.resume(); reconnect.terminate();
    assert.equal(denial.statusCode, 404);
    const payload = Buffer.alloc(40 * 1024);
    payload.writeUInt16BE(0xffd8);
    payload.writeUInt16BE(0xffd9, payload.length - 2);
    assert.equal((await withGrant(s.host, 'host', payload)).status, 204);
    const frame = Buffer.from(await (await withGrant(s.view, 'view')).arrayBuffer());
    assert.equal(frame.readUInt32BE(0), 11);
    assert.deepEqual(frame.subarray(4), payload);
    assert.equal((await withGrant(s.view, 'gesture', { ...tap, frame: 11 })).status, allowed ? 204 : 409);
    assert.equal((await withGrant(s.host, 'close')).status, 204);
    assert.equal((await withGrant(s.view, 'status')).status, 404);
    assert.equal((await withGrant(s.view, 'gesture', { ...tap, frame: 11 })).status, 404);
  }
});

test('主动关闭仍结束会话；混用旧客户端也不会自动切换', async (t) => {
  const { post, session } = await fixture(t);
  for (const clean of [true, false]) {
    const s = await session({ recovery: true, viewRecovery: clean });
    const closed = once(s.h, 'close');
    if (clean) s.v.close(1000);
    else s.v.terminate();
    await closed;
    assert.equal((await post(`/v4/${s.host.id}/status`, s.host.token)).status, 404);
  }
});

test('新版共享允许短时心跳间隔，但不恢复已过期的授权', async (t) => {
  let time = 0;
  const { post, session } = await fixture(t, { now: () => time });
  const s = await session({ recovery: true });
  const status = (g) => post(`/v4/${g.id}/status`, g.token);
  time = 8_900;
  assert.equal((await status(s.host)).status, 200);
  assert.equal((await status(s.view)).status, 200);
  time += 16_001;
  assert.equal((await status(s.host)).status, 404);
  assert.equal((await status(s.view)).status, 404);
});
