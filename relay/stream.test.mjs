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

async function fixture(t, { blocked = false, now } = {}) {
  const relay = makeRelay({ now });
  const connections = [];
  relay.listen(0, '127.0.0.1');
  await once(relay, 'listening');
  const origin = relay.address().port;
  let proxy;
  if (blocked) {
    proxy = createServer((req, res) => {
      const upstream = request(`http://127.0.0.1:${origin}${req.url}`,
        { method: req.method, headers: req.headers }, (reply) => {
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
  async function session({ control = true, ack = true, version = 4 } = {}) {
    const host = await (await post(`/v${version}/create`)).json();
    const h = dial('host', host, version);
    const messages = [];
    h.on('message', (buffer, binary) => { if (!binary) messages.push(JSON.parse(buffer)); });
    await once(h, 'open');
    assert.equal((await post('/v1/join', host.invite)).status, 404);
    const view = await (await post(`/v${version}/join`, host.invite)).json();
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

test('WebSocket 中继连续转发 25 fps 量级的画面', { timeout: 10_000 }, async (t) => {
  const { session } = await fixture(t);
  const s = await session();
  const origin = performance.now();
  for (let seq = 1; seq <= 76; seq++) {
    s.publish(seq, 50 * 1024);
    if (seq < 76) await delay(Math.max(0, origin + seq * 40 - performance.now()));
  }
  await until(() => s.frames.length === 76, 'relay dropped frames without congestion');
  assert.ok(s.fps() >= 20, `received ${s.fps()} fps`);
  t.diagnostic(`received ${s.fps().toFixed(2)} fps with 50 KiB packets`);
});

test('慢观看端只占用有界窗口，恢复后跳到最新画面', async (t) => {
  const { session } = await fixture(t);
  const s = await session({ ack: false });
  for (let seq = 1; seq <= 20; seq++) s.publish(seq);
  await s.assertAck(20);
  await until(() => s.frames.length >= 10, 'receiver did not fill its window');
  assert.deepEqual(s.frames, Array.from({ length: 10 }, (_, index) => index + 1));
  s.send(s.v, { type: 'ack', seq: 10 });
  // A subsequent viewer message on the same socket proves the relay processed the ack.
  s.send(s.v, { ...tap, frame: 10 });
  await until(() => s.messages.some((m) => m.type === 'tap'), 'viewer ack was not processed');
  s.publish(21);
  await until(() => s.frames.includes(21), 'the newest frame did not arrive');
  assert.deepEqual(s.frames.slice(10), [21]);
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
