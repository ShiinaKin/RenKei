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
