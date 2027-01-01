// Run with node --test src/test/js/call-web-page.test.cjs from backend/.
const assert = require('node:assert/strict');
const { readFileSync } = require('node:fs');
const { resolve } = require('node:path');
const { test } = require('node:test');
const vm = require('node:vm');

const callJsFile = resolve(__dirname, '../../main/resources/static/call/call.js');
const workletJsFile = resolve(__dirname, '../../main/resources/static/call/audio-worklet.js');
const script = readFileSync(callJsFile, 'utf8');
const workletScript = readFileSync(workletJsFile, 'utf8');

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
    assert.equal(run('metricsEl.textContent'), 'QUIC · PCM 16k');
    run('droppedRxFrames = 2; updateMetrics()');
    assert.equal(run('metricsEl.textContent'), 'QUIC · PCM 16k · 丢弃:2');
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

test('startWebAudio prefers AudioWorkletNode and cleans up port handler on stop', async () => {
  const sentBinary = [];
  const loadedModules = [];
  let createdWorklet = null;
  let scriptProcessorUsed = false;
  let disconnected = 0;

  class WebSocket {
    static OPEN = 1;
    readyState = 1;
    bufferedAmount = 0;
    send(payload) {
      if (typeof payload !== 'string') sentBinary.push(new Uint8Array(payload));
    }
    close() { this.readyState = 3; }
  }
  class AudioContext {
    sampleRate = 48000;
    currentTime = 0;
    audioWorklet = {
      async addModule(url) { loadedModules.push(url); },
    };
    resume() {}
    async close() {}
    createMediaStreamSource() { return fakeNode(); }
    createScriptProcessor() { scriptProcessorUsed = true; return fakeNode(); }
    createGain() { return fakeNode(); }
  }
  class AudioWorkletNode {
    constructor(ctx, name, opts) {
      this.ctx = ctx;
      this.name = name;
      this.opts = opts;
      this.port = { onmessage: null };
      createdWorklet = this;
    }
    connect() {}
    disconnect() { disconnected++; }
  }

  const browser = vm.createContext({
    location: { hash: '', protocol: 'https:', host: 'example.test' },
    WebSocket, AudioWorkletNode, TextEncoder, TextDecoder,
    clearInterval, setInterval, clearTimeout, setTimeout,
    document: {
      getElementById: id => id === 'callScript'
        ? { dataset: { workletUrl: '/call/audio-worklet.js?v=abc123' } }
        : fakeNode(),
      createElement: fakeNode,
    },
    navigator: { mediaDevices: {
      async getUserMedia() { return { getTracks: () => [{ stop() {} }] }; },
    } },
    window: { addEventListener() {}, AudioContext, AudioWorkletNode },
  });
  const run = code => vm.runInContext(code, browser);
  run(script);
  run('keypadBtn.disabled = true');
  try {
    run("session = {sessionId: 's', wsToken: 't'}; connectWebSocket(); ws.onopen()");
    run("handleControlMessage({type:'ready',state:'RINGING',codec:'pcm'})");
    await run('acceptBtn.onclick()');
    run("handleControlMessage({type:'state',state:'OFFHOOK'})");
    assert.deepEqual(loadedModules, ['/call/audio-worklet.js?v=abc123']);
    assert.equal(scriptProcessorUsed, false);
    assert.equal(createdWorklet.name, 'renkei-capture-processor');

    // 960 samples at 48kHz resamples to 320 samples at 16kHz -> 1 PCM16 frame (6 + 640 bytes).
    createdWorklet.port.onmessage({ data: new Float32Array(960).fill(0.25) });
    assert.equal(sentBinary.length, 1);
    assert.equal(sentBinary[0].byteLength, 646);
    assert.equal(sentBinary[0][0], 0x02);

    run("markEnded('test')");
    assert.equal(disconnected, 1);
    assert.equal(createdWorklet.port.onmessage, null);
  } finally {
    run("markEnded('test')");
  }
});

test('startWebAudio falls back to ScriptProcessorNode when AudioWorklet addModule fails', async () => {
  let scriptProcessorUsed = false;
  class WebSocket {
    static OPEN = 1;
    readyState = 1;
    send() {}
    close() { this.readyState = 3; }
  }
  class AudioContext {
    sampleRate = 48000;
    currentTime = 0;
    audioWorklet = {
      async addModule() { throw new Error('blocked'); },
    };
    resume() {}
    async close() {}
    createMediaStreamSource() { return fakeNode(); }
    createScriptProcessor() { scriptProcessorUsed = true; return fakeNode(); }
    createGain() { return fakeNode(); }
  }
  class AudioWorkletNode {}

  const browser = vm.createContext({
    location: { hash: '', protocol: 'https:', host: 'example.test' },
    WebSocket, AudioWorkletNode, TextEncoder, TextDecoder,
    clearInterval, setInterval, clearTimeout, setTimeout,
    document: { getElementById: fakeNode, createElement: fakeNode },
    navigator: { mediaDevices: {
      async getUserMedia() { return { getTracks: () => [{ stop() {} }] }; },
    } },
    window: { addEventListener() {}, AudioContext, AudioWorkletNode },
  });
  const run = code => vm.runInContext(code, browser);
  run(script);
  run('keypadBtn.disabled = true');
  try {
    run("session = {sessionId: 's', wsToken: 't'}; connectWebSocket(); ws.onopen()");
    run("handleControlMessage({type:'ready',state:'RINGING',codec:'pcm'})");
    await run('acceptBtn.onclick()');
    assert.equal(scriptProcessorUsed, true);
  } finally {
    run("markEnded('test')");
  }
});

test('audio-worklet processor batches 128-sample render quanta into 960-sample frames', () => {
  const registered = {};
  const posted = [];
  class AudioWorkletProcessor {
    constructor() {
      this.port = {
        postMessage(data, transfer) { posted.push({ data, transfer }); },
      };
    }
  }
  const ctx = vm.createContext({
    AudioWorkletProcessor,
    registerProcessor(name, ctor) { registered[name] = ctor; },
  });
  vm.runInContext(workletScript, ctx);
  const Processor = registered['renkei-capture-processor'];
  assert.equal(typeof Processor, 'function');
  const proc = new Processor();

  // 15 quanta * 128 samples = 1920 samples -> exactly 2 frames of 960 samples.
  for (let i = 0; i < 15; i++) {
    const quantum = new Float32Array(128).fill(i / 15);
    assert.equal(proc.process([[quantum]]), true);
  }
  assert.equal(posted.length, 2);
  assert.equal(posted[0].data.length, 960);
  assert.equal(posted[1].data.length, 960);
  assert.equal(posted[0].transfer[0], posted[0].data.buffer);
});

test('renderCaller shows contact name as headline with number subtitle, or number alone when absent', () => {
  const { run } = openPage();
  run("renderCaller('+86 13800138000', '张三')");
  assert.equal(run('callerNumberEl.textContent'), '张三');
  assert.equal(run('callerSubEl.textContent'), '+86 13800138000');
  assert.equal(run('callerSubEl.hidden'), false);

  run("renderCaller('+86 13800138000', '')");
  assert.equal(run('callerNumberEl.textContent'), '+86 13800138000');
  assert.equal(run('callerSubEl.textContent'), '');
  assert.equal(run('callerSubEl.hidden'), true);

  run("renderCaller('+86 13800138000', '+86 13800138000')");
  assert.equal(run('callerNumberEl.textContent'), '+86 13800138000');
  assert.equal(run('callerSubEl.hidden'), true);
});

test('accept disables ignore while requesting mic, enables hangup before OFFHOOK, and unlocks keypad on OFFHOOK', async () => {
  let resolveMedia;
  let rejectMedia;
  const frames = [];
  class WebSocket {
    static OPEN = 1;
    readyState = 1;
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
  const makePermission = () => new Promise((res, rej) => { resolveMedia = res; rejectMedia = rej; });
  let nextPerm = makePermission();
  const browser = vm.createContext({
    location: { hash: '', protocol: 'https:', host: 'example.test' },
    WebSocket, TextEncoder, TextDecoder, clearInterval, setInterval, clearTimeout, setTimeout,
    document: { getElementById: fakeNode, createElement: fakeNode },
    navigator: { mediaDevices: { getUserMedia: () => nextPerm } },
    window: { addEventListener() {}, AudioContext },
  });
  const run = code => vm.runInContext(code, browser);
  run(script);
  run('keypadBtn.disabled = true');
  try {
    run("session = {sessionId: 's', wsToken: 't'}; connectWebSocket(); ws.onopen()");
    run("handleControlMessage({type:'ready',state:'RINGING',codec:'pcm'})");
    assert.equal(run('endBtn.disabled'), false);

    // Clicking accept immediately disables ignore while awaiting mic permission.
    const firstAttempt = run('acceptBtn.onclick()');
    await new Promise(resolve => setImmediate(resolve));
    assert.equal(run('endBtn.disabled'), true);
    run('endBtn.onclick()');
    assert.equal(run('isEnded'), false);

    // Mic denial restores ignore button.
    rejectMedia(new Error('denied'));
    await firstAttempt;
    assert.equal(run('endBtn.disabled'), false);
    assert.equal(run('acceptBtn.disabled'), false);

    // Second attempt succeeds: endBtn becomes enabled hangup; keypad stays locked until OFFHOOK.
    nextPerm = makePermission();
    const secondAttempt = run('acceptBtn.onclick()');
    await new Promise(resolve => setImmediate(resolve));
    assert.equal(run('endBtn.disabled'), true);
    resolveMedia({ getTracks: () => [{ stop() {} }] });
    await secondAttempt;
    assert.equal(run('endBtn.textContent'), '挂断');
    assert.equal(run('endBtn.disabled'), false);
    assert.equal(run('keypadBtn.disabled'), true);
    assert.equal(frames.at(-1).type, 'accept');

    run("handleControlMessage({type:'state',state:'OFFHOOK'})");
    assert.equal(run('keypadBtn.disabled'), false);
  } finally {
    run("markEnded('test')");
  }
});

test('DTMF keypad displays entered digits independently without overwriting statusDetail', async () => {
  const { run, control, frames } = openPage();
  try {
    run('dtmfDisplayEl.hidden = true');
    await run('acceptBtn.onclick()');
    // Ignored before OFFHOOK.
    run("sendDtmf('1')");
    assert.equal(run('dtmfInput'), '');
    assert.equal(frames.filter(f => f.type === 'dtmf').length, 0);

    control({ type: 'state', state: 'OFFHOOK', audioMode: 'TELEPHONY_DIRECT', detail: 'RX: VOICE_DOWNLINK' });
    const statusBefore = run('statusDetail.textContent');

    // Opening keypad reveals independent DTMF display bar.
    run('keypadBtn.onclick()');
    assert.equal(run('keypadOpen'), true);
    assert.equal(run('dtmfDisplayEl.hidden'), false);
    assert.equal(run('dtmfDigitsEl.textContent'), '');

    run("sendDtmf('1'); sendDtmf('0'); sendDtmf('*'); sendDtmf('#')");
    assert.equal(frames.filter(f => f.type === 'dtmf').length, 1);
    assert.equal(run('dtmfDigitsEl.textContent'), '…');
    for (const digit of '10*#') {
      const key = frames.at(-1);
      assert.equal(key.digit, digit);
      control({ type: 'dtmf_result', dtmfId: key.dtmfId, reason: 'sent' });
    }
    assert.deepEqual(
      frames.filter(f => f.type === 'dtmf').map(f => f.digit),
      ['1', '0', '*', '#'],
    );
    assert.equal(run('dtmfDigitsEl.textContent'), '10*#');
    assert.equal(run('statusDetail.textContent'), statusBefore);

    // Collapsing keypad retains non-empty readout bar until call ends.
    run('keypadBtn.onclick()');
    assert.equal(run('keypadOpen'), false);
    assert.equal(run('dtmfDisplayEl.hidden'), false);
    assert.equal(run('dtmfDigitsEl.textContent'), '10*#');

    run("markEnded('remote_hangup')");
    assert.equal(run('dtmfDisplayEl.hidden'), true);
  } finally {
    run("markEnded('test')");
  }
});

test('WT closes after resuming the microphone but before ready, WSS retains audio', async () => {
  const { run, control, sockets, browser, stops } = openPage();
  let closeSession;
  const writer = { async write() {}, async close() {}, releaseLock() {} };
  const readable = { getReader: () => ({ read: () => new Promise(() => {}) }) };
  browser.WebTransport = class {
    ready = Promise.resolve();
    closed = new Promise(resolve => { closeSession = resolve; });
    datagrams = { readable, writable: { getWriter: () => writer } };
    async createBidirectionalStream() {
      return { readable, writable: { getWriter: () => writer } };
    }
    close() { closeSession(); }
  };
  try {
    run("session.wtUrl = 'https://example.test/wt'");
    await run('acceptBtn.onclick()');
    control({ type: 'state', state: 'OFFHOOK' });
    sockets[0].onclose();
    await run('acceptBtn.onclick()');
    const mic = run('mediaStream');
    const ctx = run('audioCtx');
    assert.ok(mic && ctx);
    closeSession();
    await new Promise(resolve => setImmediate(resolve));
    await new Promise(resolve => setTimeout(resolve, run('WT_CONTROL_DRAIN_MS') + 50));
    sockets[1].onopen();
    control({ type: 'ready', state: 'ACTIVE', codec: 'pcm' });
    assert.equal(run('audioConfirmed'), true);
    assert.equal(run('transportKind'), 'ws');
    assert.equal(run('mediaStream'), mic);
    assert.equal(run('audioCtx'), ctx);
    assert.equal(stops(), 1);
  } finally {
    run("markEnded('test')");
  }
});

test('DTMF rejects overflow, ignores stale replies and drops the backlog on failure', async () => {
  const { run, control, frames } = openPage();
  try {
    await run('acceptBtn.onclick()');
    control({ type: 'state', state: 'OFFHOOK' });
    run("for (let i = 0; i <= DTMF_QUEUE_LIMIT; i++) sendDtmf('3')");
    assert.match(run('errorText.textContent'), /过快/);
    assert.equal(run('pendingDigits.length === DTMF_QUEUE_LIMIT'), true);
    const id = frames.at(-1).dtmfId;
    control({ type: 'dtmf_result', dtmfId: id + 1, reason: 'sent' });
    assert.equal(run('dtmfInput'), '');
    control({ type: 'dtmf_result', dtmfId: id, reason: 'busy' });
    assert.match(run('errorText.textContent'), /队列已满/);
    assert.equal(run('pendingDigits.length'), 0);
    assert.equal(frames.filter(f => f.type === 'dtmf').length, 1);
    run("sendDtmf('#')");
    control({ type: 'dtmf_result', dtmfId: id, reason: 'sent' });
    assert.equal(run('dtmfInput'), '');
    control({ type: 'dtmf_result', dtmfId: frames.at(-1).dtmfId, reason: 'sent' });
    assert.equal(run('dtmfInput'), '#');
  } finally {
    run("markEnded('test')");
  }
});

test('DTMF timeout and closed socket never report a digit as sent or replay it', async () => {
  const { run, browser, control, sockets, frames } = openPage();
  try {
    await run('acceptBtn.onclick()');
    control({ type: 'state', state: 'OFFHOOK' });
    let timeout;
    browser.setTimeout = fn => { timeout = fn; return 1; };
    run("sendDtmf('8'); sendDtmf('9')");
    timeout();
    assert.equal(run('pendingDigits.length'), 0);
    assert.match(run('errorText.textContent'), /未收到/);
    sockets[0].close();
    run("sendDtmf('0')");
    assert.match(run('errorText.textContent'), /发送失败/);
    assert.equal(run('dtmfInput'), '');
    assert.equal(frames.filter(f => f.type === 'dtmf').length, 1);
  } finally {
    run("markEnded('test')");
  }
});
