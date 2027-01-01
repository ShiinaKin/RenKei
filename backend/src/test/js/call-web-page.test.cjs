// Run with node --test src/test/js/call-web-page.test.cjs from backend/.
const assert = require('node:assert/strict');
const { readFileSync } = require('node:fs');
const { resolve } = require('node:path');
const { test } = require('node:test');
const vm = require('node:vm');

const file = resolve(__dirname, '../../main/kotlin/io/sakurasou/renkei/controller/CallWebPage.kt');
const page = readFileSync(file, 'utf8');
const script = page.split('<script data-cfasync="false">')[1].split('</script>')[0];

function fakeNode() {
  return { classList: { remove() {} }, appendChild() {}, connect() {}, disconnect() {}, gain: {} };
}

for (const stage of ['requesting permission', 'in a call']) {
  test('phone disconnect stops microphone while ' + stage, async () => {
    let resolveMedia;
    let stopped = 0;
    let closed = 0;
    const track = { stop() { stopped++; } };
    const stream = { getTracks: () => [track] };
    const permission = new Promise(resolve => { resolveMedia = resolve; });

    class AudioContext {
      resume() {}
      async close() { closed++; }
      createMediaStreamSource() { return fakeNode(); }
      createScriptProcessor() { return fakeNode(); }
      createGain() { return fakeNode(); }
    }

    const browser = vm.createContext({
      location: { hash: '' }, TextEncoder, TextDecoder, clearInterval, setInterval,
      document: { getElementById: fakeNode, createElement: fakeNode },
      navigator: { mediaDevices: { getUserMedia: () => permission } },
      window: { addEventListener() {}, AudioContext },
    });
    const run = code => vm.runInContext(code, browser);
    run(script);
    const accepting = run('acceptBtn.onclick()');
    await new Promise(resolve => setImmediate(resolve));
    if (stage === 'in a call') {
      resolveMedia(stream);
      await accepting;
      run("handleControlMessage({type:'state',state:'OFFHOOK'})");
      assert.equal(run('audioConfirmed'), true);
    }
    run("handleControlMessage({type:'peer',connected:false})");
    if (stage === 'requesting permission') resolveMedia(stream);
    await accepting;

    // A delayed state update must not re-enable audio.
    run("handleControlMessage({type:'state',state:'OFFHOOK'})");
    assert.equal(stopped, 1);
    assert.equal(closed, 1);
    assert.equal(run('audioConfirmed'), false);
    assert.equal(run('mediaStream'), null);
  });
}

function openPage() {
  const frames = [];
  let stops = 0;
  const sockets = [];
  class WebSocket {
    static OPEN = 1;
    readyState = 1;
    constructor() { sockets.push(this); }
    send(text) { frames.push(JSON.parse(text)); }
    close() { this.readyState = 3; }
  }
  class AudioContext {
    resume() {}
    async close() {}
    createMediaStreamSource() { return fakeNode(); }
    createScriptProcessor() { return fakeNode(); }
    createGain() { return fakeNode(); }
  }
  const browser = vm.createContext({
    location: { hash: '', protocol: 'https:', host: 'example.test' },
    WebSocket, TextEncoder, TextDecoder, clearInterval, setInterval, clearTimeout, setTimeout,
    document: { getElementById: fakeNode, createElement: fakeNode },
    navigator: { mediaDevices: {
      async getUserMedia() { return { getTracks: () => [{ stop() { stops++; } }] }; },
    } },
    window: { addEventListener() {}, AudioContext },
  });
  const run = code => vm.runInContext(code, browser);
  run(script);
  run("session = {sessionId: 's', wsToken: 'page-secret'}; connectWebSocket(); ws.onopen()");
  const control = data => sockets.at(-1).onmessage({ data: JSON.stringify(data) });
  control({ type: 'ready', state: 'RINGING', codec: 'pcm' });
  return { run, frames, control, sockets, stops: () => stops };
}

test('ignore only dismisses this browser', () => {
  const { run, frames } = openPage();
  run('endBtn.onclick()');
  assert.deepEqual(frames.map(f => f.type), ['auth', 'ignore']);
  assert.equal(run('isEnded'), true);
});

test('global rejection requires confirmation while ringing', () => {
  const { run, frames, control } = openPage();
  control({ type: 'peer', connected: true });
  run('window.confirm = () => false; rejectBtn.onclick()');
  assert.deepEqual(frames.map(f => f.type), ['auth']);
  run('window.confirm = () => true; rejectBtn.onclick()');
  assert.deepEqual(frames.map(f => f.type), ['auth', 'reject']);
  control({ type: 'ended', reason: 'rejected' });
  assert.equal(run('isEnded'), true);
});

test('losing the answer race stops recording and explains who answered', async () => {
  const { run, control, stops } = openPage();
  await run('acceptBtn.onclick()');
  control({ type: 'ended', reason: 'answered_elsewhere' });
  assert.equal(stops(), 1);
  assert.equal(run('statusDetail.textContent'), '已在其他设备接听');
  assert.equal(run('isEnded'), true);
});

test('owner reconnects with original ticket, never repeats accept, then hands off', async () => {
  const { run, control, frames, sockets, stops } = openPage();
  try {
    await run('acceptBtn.onclick()');
    control({ type: 'state', state: 'OFFHOOK' });
    sockets[0].onclose();
    assert.equal(stops(), 1);
    assert.equal(run('acceptBtn.textContent'), '重新连接');
    assert.equal(run('audioConfirmed'), false);
    await run('acceptBtn.onclick()');
    sockets[1].onopen();
    control({ type: 'ready', state: 'ACTIVE', codec: 'pcm' });
    sockets[0].onclose();
    assert.equal(run('audioConfirmed'), true);
    assert.deepEqual(frames.map(f => f.type), ['auth', 'accept', 'auth']);
    assert.equal(frames[2].token, frames[0].token);
    run('transferBtn.onclick()');
    assert.equal(frames.at(-1).type, 'offer_transfer');
    control({ type: 'transfer', connected: true });
    run('transferBtn.onclick()');
    assert.equal(frames.at(-1).type, 'cancel_transfer');
    control({ type: 'ended', reason: 'transferred' });
    assert.equal(stops(), 2);
    assert.equal(run('statusDetail.textContent'), '通话已转接至其他设备');
  } finally {
    run("markEnded('test')");
  }
});
