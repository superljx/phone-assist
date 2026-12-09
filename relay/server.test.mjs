import { once } from 'node:events';
import { request } from 'node:http';
import assert from 'node:assert/strict';
import test from 'node:test';
import { makeRelay } from './server.mjs';

const jpeg = Buffer.from([0xff, 0xd8, 0xff, 0xd9]);
const gesture = { x: 0.25, y: 0.65, frame: 1 };

async function fixture(t) {
  let time = 0;
  const relay = makeRelay({ now: () => time });
  relay.listen(0, '127.0.0.1');
  await once(relay, 'listening');
  t.after(() => { relay.closeAllConnections(); return new Promise((resolve) => relay.close(resolve)); });
  const base = `http://127.0.0.1:${relay.address().port}/v1`;
  const post = (path, key, data) => {
    const headers = key ? { Authorization: `Bearer ${key}` } : {};
    return fetch(base + path, {
      method: 'POST', headers: { ...headers, 'Content-Type': Buffer.isBuffer(data) ? 'image/jpeg' : 'application/json' },
      body: data === undefined || Buffer.isBuffer(data) ? data : JSON.stringify(data),
    });
  };
  const create = async () => {
    const host = await (await post('/create')).json();
    const join = () => post('/join', host.invite);
    const viewer = await (await join()).json();
    return {
      join, host, viewer,
      h: (action, data) => post(`/${host.id}/${action}`, host.token, data),
      v: (action, data) => post(`/${host.id}/${action}`, viewer.token, data),
    };
  };
  return { create, base, advance: (ms) => { time += ms; } };
}

test('只有被控端可批准；批准前不接收画面；只看模式拒绝点击', async (t) => {
  const { create } = await fixture(t);
  const s = await create();
  assert.equal((await s.join()).status, 404);
  assert.equal((await s.v('start', { canTap: true })).status, 404);
  assert.equal((await s.h('host', jpeg)).status, 409);
  assert.equal((await s.v('view')).headers.get('x-share-state'), 'requested');
  assert.equal((await s.h('start', { canTap: false })).status, 204);
  assert.equal((await s.h('host', jpeg)).status, 200);
  const image = await s.v('view');
  assert.equal(image.headers.get('x-can-tap'), '0');
  assert.deepEqual(Buffer.from(await image.arrayBuffer()), jpeg);
  assert.equal((await s.v('tap', gesture)).status, 409);
});

test('允许点击后只投递一次；停止丢弃待执行点击，旧令牌不能读帧或写入', async (t) => {
  const { create, advance } = await fixture(t);
  const s = await create();
  await s.h('start', { canTap: true });
  await s.h('host', jpeg);
  assert.equal((await s.v('tap', { ...gesture, x: 1 })).status, 400);
  assert.equal((await s.v('tap', gesture)).status, 204);
  assert.deepEqual((await (await s.h('host')).json()).tap, { x: 0.25, y: 0.65 });
  assert.equal((await (await s.h('host')).json()).tap, null);
  advance(350);
  assert.equal((await s.v('tap', gesture)).status, 204);
  assert.equal((await s.h('close')).status, 204);
  for (const response of await Promise.all([s.v('tap', gesture), s.v('view'), s.h('host', jpeg), s.join()])) {
    assert.equal(response.status, 404);
  }
  const next = await create();
  assert.notEqual(next.host.id, s.host.id);
  assert.equal((await next.h('host')).status, 200);
});

test('观看端掉线时销毁会话；过期点击不下发', async (t) => {
  const { create, advance } = await fixture(t);
  const s = await create();
  await s.h('start', { canTap: true });
  await s.h('host', jpeg);
  await s.v('tap', gesture);
  advance(1_600);
  assert.equal((await (await s.h('host')).json()).tap, null);
  advance(6_400);
  assert.equal((await s.h('host')).status, 404);
  assert.equal((await s.v('view')).status, 404);
});

test('停止前开始、停止后才传完的点击请求也被拒绝', async (t) => {
  const { create, base } = await fixture(t);
  const s = await create();
  await s.h('start', { canTap: true });
  await s.h('host', jpeg);
  const payload = JSON.stringify(gesture);
  const tap = request(`${base}/${s.host.id}/tap`, {
    method: 'POST', headers: {
      Authorization: `Bearer ${s.viewer.token}`, 'Content-Length': Buffer.byteLength(payload),
    },
  });
  const result = once(tap, 'response');
  await new Promise((resolve, reject) => tap.write(payload.slice(0, -1), (err) => err ? reject(err) : resolve()));
  assert.equal((await s.h('close')).status, 204);
  tap.end(payload.slice(-1));
  const [response] = await result;
  response.resume();
  assert.equal(response.statusCode, 404);
});
