import test from 'node:test';
import assert from 'node:assert/strict';
import { once } from 'node:events';
import { setTimeout as wait } from 'node:timers/promises';
import { WebSocket } from 'ws';
import { makeRelay } from './server.mjs';

async function pair(t, modern = true, recovery = false) {
  let now = 0;
  const relay = makeRelay({ now: () => now });
  relay.listen(0, '127.0.0.1');
  await once(relay, 'listening');
  const url = `http://127.0.0.1:${relay.address().port}`;
  const post = (path, key, body, voice = true) => fetch(`${url}/v4/${path}`, {
    method: 'POST', headers: { Authorization: `Bearer ${key}`, ...(voice ? { 'X-Voice': '1' } : {}) },
    body: body && JSON.stringify(body),
  });
  const host = await (await post('create')).json();
  const view = await (await post('join', host.invite, null, modern)).json();
  const status = async () => (await post(host.id + '/status', host.token)).json();
  const stop = () => post(host.id + '/close', host.token);
  t.after(async () => { await stop(); relay.closeAllConnections(); relay.close(); });
  const dial = (key, resume) => {
    const ws = new WebSocket(url.replace('http', 'ws') + '/voice/v1/signal', {
      headers: { 'X-Session': host.id, ...(recovery ? { 'X-Voice-Recovery': '1' } : {}),
        ...(resume ? { 'X-Resume-Call': resume } : {}), Authorization: `Bearer ${key}` },
    });
    ws.on('error', () => {});
    const messages = [];
    ws.on('message', data => messages.push(JSON.parse(data)));
    const take = async (type) => {
      for (let i = 0; i < 200; i++) {
        const index = messages.findIndex(m => m.type === type && (type !== 'available' || m.ready));
        if (index >= 0) return messages.splice(index, 1)[0];
        await wait(5);
      }
      assert.fail(`missing ${type}`);
    };
    return { ws, take, messages, send: (type, callId, extra) => ws.send(JSON.stringify({ type, callId, ...extra })) };
  };
  const deny = async (key) => {
    const { ws } = dial(key);
    const [, response] = await once(ws, 'unexpected-response');
    response.resume(); ws.terminate();
    assert.equal(response.statusCode, 404);
  };
  await deny(host.token);
  await post(host.id + '/start', host.token, { canControl: true });
  now += 2100;
  assert.equal((await status()).voice, modern);
  await deny(host.invite);
  if (!modern) { await deny(view.token); return; }
  const h = dial(host.token), v = dial(view.token);
  await Promise.all([h.take('available'), v.take('available')]);
  return { h, v, status, stop, resume: id => dial(view.token, id), expire: () => { now += 9000; return post(host.id + '/status', host.token); } };
}

const audio = { sdp: 'v=0\r\nm=audio 9 UDP/TLS/RTP/SAVPF 111\r\n' };
test('旧版搭配或共享未批准时无语音入口', async t => { await pair(t, false); });
test('双方可发起；拒绝、旧通话、单方接受和过早信令均不授权', async t => {
  const { h, v, status, stop } = await pair(t);
  h.send('invite');
  const first = (await v.take('incoming')).callId;
  h.send('accept', first);
  h.send('offer', first, audio);
  v.send('reject', first);
  assert.equal((await h.take('ended')).reason, 'rejected');
  v.send('invite');
  const id = (await h.take('incoming')).callId;
  assert.notEqual(first, id);
  h.send('accept', id);
  await v.take('accepted');
  assert.ok(!v.messages.some(m => m.type === 'offer'));
  v.send('hangup', first);
  v.send('offer', id, audio);
  assert.equal((await h.take('offer')).sdp, audio.sdp);
  h.send('answer', id, audio);
  await v.take('answer');
  v.send('ice', id, { candidate: 'candidate:0', mid: '0', index: 0 });
  await h.take('ice');
  h.send('hangup', id);
  await v.take('ended');
  assert.equal((await status()).state, 'sharing');
  const closed = once(v.ws, 'close');
  await stop(); await closed;
});
test('语音链路意外断开不结束画面或操控，过期会关闭语音', async t => {
  const { h, v, status, expire } = await pair(t);
  h.send('invite');
  v.send('accept', (await v.take('incoming')).callId);
  await h.take('accepted');
  v.ws.terminate();
  assert.equal((await h.take('ended')).reason, 'lost');
  const state = await status();
  assert.equal(state.canControl, true);
  assert.equal(state.transport, 'http');
  const closed = once(h.ws, 'close');
  assert.equal((await expire()).status, 404);
  await closed;
});

test('语音信令恢复限定当前通话，忽略旧轮次，最多重建两次且挂断不可恢复', async t => {
  const { h, v, resume, status } = await pair(t, true, true);
  h.send('invite');
  const { callId } = await v.take('incoming');
  v.send('accept', callId);
  assert.equal((await h.take('accepted')).recover, true);
  v.ws.terminate();
  await h.take('interrupted');
  const deny = async id => {
    const { ws } = resume(id);
    const [, res] = await once(ws, 'unexpected-response');
    res.resume(); ws.terminate();
    assert.equal(res.statusCode, 409);
  };
  await deny('wrong-id');
  const next = resume(callId);
  assert.equal((await next.take('restart')).round, 1);
  assert.equal((await h.take('restart')).round, 1);
  h.send('offer', callId, audio);
  h.send('offer', callId, { ...audio, round: 1 });
  assert.equal((await next.take('offer')).round, 1);
  next.send('answer', callId, { ...audio, round: 1 });
  await h.take('answer');
  h.send('restart', callId, { round: 1 });
  next.send('restart', callId, { round: 1 });
  assert.equal((await h.take('restart')).round, 2);
  assert.equal((await next.take('restart')).round, 2);
  next.send('restart', callId, { round: 2 });
  await h.take('ended');
  await deny(callId);
  assert.equal((await status()).state, 'sharing');
  h.send('invite');
  const second = (await next.take('incoming')).callId;
  next.send('accept', second);
  await h.take('accepted');
  h.send('hangup', second);
  await h.take('ended');
  await deny(second);
});
