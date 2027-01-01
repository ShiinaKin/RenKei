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
  return { run, frames, control, sockets, browser, stops: () => stops };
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
    run('Date.now = () => 10000');
    control({ type: 'state', state: 'OFFHOOK' });
    sockets[0].onclose();
    run('Date.now = () => 18000');
    assert.equal(stops(), 1);
    assert.equal(run('acceptBtn.textContent'), '重新连接');
    assert.equal(run('audioConfirmed'), false);
    await run('acceptBtn.onclick()');
    sockets[1].onopen();
    control({ type: 'ready', state: 'ACTIVE', codec: 'pcm', audioMode: 'SPEAKERPHONE' });
    assert.match(run('statusDetail.textContent'), /免提声学回环.*通话已恢复/);
    assert.equal(run('timerEl.textContent'), '00:08');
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

test('codec mismatch reports the server reason and releases the microphone', async () => {
  const { run, control, stops } = openPage();
  control({ type: 'ready', state: 'TRANSFER', codec: 'pcm' });
  await run('acceptBtn.onclick()');
  control({ type: 'error', message: '设备不支持当前通话编码' });
  assert.equal(run('statusDetail.textContent'), '设备不支持当前通话编码');
  assert.equal(run('errorText.textContent'), '');
  assert.equal(stops(), 1);
});

async function openTransport() {
  const page = openPage();
  const { browser, run } = page;
  let closed, deliver, fallbacks = 0;
  const control = { read: () => new Promise(resolve => { deliver = resolve; }) };
  const writer = { async write() {}, async close() {}, releaseLock() {} };
  browser.WebTransport = class {
    ready = Promise.resolve();
    closed = new Promise(resolve => { closed = resolve; });
    datagrams = {
      readable: { getReader: () => ({ read: () => new Promise(() => {}) }) },
      writable: { getWriter: () => writer },
    };
    async createBidirectionalStream() {
      return { readable: { getReader: () => control }, writable: { getWriter: () => writer } };
    }
    close() { closed(); }
  };
  browser.fallback = () => { fallbacks++; };
  run("closeTransport(); session.wtUrl = 'https://example.test/wt'; bootstrap = fallback");
  assert.equal(await run('connectWebTransport()'), true);
  return {
    ...page,
    closed,
    fallbacks: () => fallbacks,
    deliver: msg => deliver({ value: new TextEncoder().encode(JSON.stringify(msg) + '\n'), done: false }),
  };
}

for (const reason of ['transferred', 'answered_elsewhere']) {
  test('WebTransport closure before final control bytes preserves ' + reason, async () => {
    const { run, deliver, closed, fallbacks, stops } = await openTransport();
    const active = reason === 'transferred';
    try {
      if (active) {
        run("handleControlMessage({type:'ready',state:'RINGING',codec:'pcm'})");
        await run('acceptBtn.onclick()');
        run("handleControlMessage({type:'state',state:'OFFHOOK'})");
      }
      closed();
      await new Promise(resolve => setImmediate(resolve));
      assert.equal(stops(), active ? 1 : 0);
      deliver({ type: 'ended', reason });
      await new Promise(resolve => setImmediate(resolve));
      assert.equal(run('isEnded'), true);
      assert.equal(run('resumeTimer'), null);
      assert.equal(fallbacks(), 0);
      assert.equal(run('statusDetail.textContent'), active ? '通话已转接至其他设备' : '已在其他设备接听');
    } finally {
      run("markEnded('test')");
    }
  });
}

test('closed WebTransport with a stalled reader still falls back once', async () => {
  const { run, closed, fallbacks } = await openTransport();
  closed();
  await new Promise(resolve => setImmediate(resolve));
  await new Promise(resolve => setTimeout(resolve, run('WT_CONTROL_DRAIN_MS') + 50));
  assert.equal(fallbacks(), 1);
});

test('WebTransport supports Safari/WebKit datagrams.createWritable() without datagrams.writable', async () => {
  const page = openPage();
  const { browser, run } = page;
  let closed;
  const sentDatagrams = [];
  const control = { read: () => new Promise(() => {}) };
  const controlWriter = { async write() {}, async close() {}, releaseLock() {} };
  const datagramWriter = {
    async write(pkt) { sentDatagrams.push(pkt); },
    releaseLock() {},
  };
  let createWritableCalls = 0;
  browser.WebTransport = class {
    ready = Promise.resolve();
    closed = new Promise(resolve => { closed = resolve; });
    datagrams = {
      readable: { getReader: () => ({ read: () => new Promise(() => {}) }) },
      createWritable: () => {
        createWritableCalls++;
        return { getWriter: () => datagramWriter };
      },
    };
    async createBidirectionalStream() {
      return { readable: { getReader: () => control }, writable: { getWriter: () => controlWriter } };
    }
    close() { if (closed) closed(); }
  };
  try {
    run("closeTransport(); session.wtUrl = 'https://example.test/wt'");
    assert.equal(await run('connectWebTransport()'), true);
    assert.equal(createWritableCalls, 1);
    assert.equal(run('transportKind'), 'wt');
    assert.match(run('metricsEl.textContent'), /^QUIC/);
    run("handleControlMessage({type:'ready',state:'RINGING',codec:'pcm'})");
    await run('acceptBtn.onclick()');
    run("handleControlMessage({type:'state',state:'OFFHOOK'})");
    run('sendAudioPacket(new Uint8Array([1, 0, 0, 0, 0, 1, 42]))');
    assert.equal(sentDatagrams.length, 1);
  } finally {
    run("markEnded('test')");
  }
});

test('WebTransport reconnect falls back to WSS without re-redeeming when WT fails', async () => {
  const { run, control, sockets, browser } = openPage();
  let fallbacks = 0;
  browser.fallback = () => { fallbacks++; };
  browser.WebTransport = class {
    ready = Promise.reject(new Error('WT unavailable'));
    closed = new Promise(() => {});
    close() {}
  };
  try {
    run("session.wtUrl = 'https://example.test/wt'; bootstrap = fallback");
    await run('acceptBtn.onclick()');
    control({ type: 'state', state: 'OFFHOOK' });
    sockets[0].onclose();
    assert.equal(run('acceptBtn.textContent'), '重新连接');
    await run('acceptBtn.onclick()');
    assert.equal(fallbacks, 0);
    assert.equal(sockets.length, 2);
    assert.equal(run('transportKind'), 'ws');
  } finally {
    run("markEnded('test')");
  }
});
