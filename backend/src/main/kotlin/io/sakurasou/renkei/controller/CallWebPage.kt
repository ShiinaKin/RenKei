package io.sakurasou.renkei.controller

internal const val CALL_WEB_PAGE = """<!doctype html>
<html lang="zh-CN">
<head>
  <meta charset="utf-8">
  <meta name="viewport" content="width=device-width, initial-scale=1, viewport-fit=cover">
  <meta name="robots" content="noindex,nofollow">
  <link rel="icon" type="image/png" href="/assets/icon-call.png">
  <link rel="apple-touch-icon" href="/assets/icon-call.png">
  <title>RenKei 语音通话</title>
  <style>
    :root {
      color-scheme: dark;
      --bg: #0b1020;
      --card: #151c31;
      --surface: #1f2942;
      --text: #f8fafc;
      --muted: #94a3b8;
      --green: #22c55e;
      --red: #ef4444;
      --blue: #3b82f6;
      --amber: #f59e0b;
    }
    * { box-sizing: border-box; -webkit-tap-highlight-color: transparent; }
    body {
      margin: 0;
      min-height: 100dvh;
      font-family: -apple-system, BlinkMacSystemFont, "SF Pro Display", sans-serif;
      background: radial-gradient(circle at top, #172554 0%, var(--bg) 60%);
      color: var(--text);
      display: flex;
      justify-content: center;
      padding: max(24px, env(safe-area-inset-top)) 16px max(24px, env(safe-area-inset-bottom));
    }
    main {
      width: 100%;
      max-width: 420px;
      display: flex;
      flex-direction: column;
      justify-content: space-between;
      gap: 20px;
    }
    .panel {
      background: rgba(21, 28, 49, 0.88);
      border: 1px solid rgba(148, 163, 184, 0.16);
      border-radius: 24px;
      padding: 24px 20px;
      text-align: center;
      backdrop-filter: blur(12px);
    }
    .badge {
      display: inline-block;
      padding: 5px 12px;
      border-radius: 999px;
      font-size: 12px;
      font-weight: 600;
      background: rgba(59, 130, 246, 0.18);
      color: #93c5fd;
      margin-bottom: 14px;
    }
    .badge.active { background: rgba(34, 197, 94, 0.2); color: #86efac; }
    .badge.ended { background: rgba(239, 68, 68, 0.2); color: #fca5a5; }
    .caller {
      font-size: 28px;
      font-weight: 700;
      letter-spacing: 0.4px;
      margin: 0 0 8px;
      word-break: break-all;
    }
    .timer {
      font-size: 18px;
      font-variant-numeric: tabular-nums;
      color: var(--muted);
      margin: 0 0 12px;
    }
    .meta {
      font-size: 13px;
      color: var(--muted);
      line-height: 1.5;
      margin: 0;
    }
    .metrics {
      margin-top: 12px;
      font-size: 12px;
      color: #94a3b8;
      font-family: ui-monospace, SFMono-Regular, Menlo, monospace;
    }
    .controls {
      display: grid;
      grid-template-columns: repeat(2, 1fr);
      gap: 12px;
    }
    .btn {
      border: 0;
      border-radius: 18px;
      padding: 16px 14px;
      font-size: 16px;
      font-weight: 600;
      color: var(--text);
      background: var(--surface);
      cursor: pointer;
      transition: transform 0.08s ease, opacity 0.15s ease;
    }
    .btn:active { transform: scale(0.97); }
    .btn:disabled { opacity: 0.42; cursor: not-allowed; }
    .btn.accept { background: var(--green); color: #052e16; }
    .btn.danger { background: var(--red); color: #fff; }
    .btn.toggled { background: var(--blue); color: #fff; }
    .btn.full { grid-column: span 2; }
    .keypad {
      display: none;
      grid-template-columns: repeat(3, 1fr);
      gap: 10px;
      margin-top: 12px;
    }
    .keypad.open { display: grid; }
    .key {
      border: 0;
      border-radius: 14px;
      padding: 14px 0;
      font-size: 20px;
      font-weight: 600;
      background: var(--surface);
      color: var(--text);
      cursor: pointer;
    }
    .key:active { background: var(--blue); }
    .error {
      color: #fca5a5;
      font-size: 13px;
      margin-top: 10px;
      min-height: 18px;
    }
  </style>
</head>
<body>
  <main>
    <section class="panel">
      <div id="statusBadge" class="badge">正在连接会话…</div>
      <h1 id="callerNumber" class="caller">RenKei 来电</h1>
      <p id="timer" class="timer">00:00</p>
      <p id="statusDetail" class="meta">正在从服务器获取通话信息…</p>
      <div id="metrics" class="metrics"></div>
      <div id="errorText" class="error"></div>
    </section>

    <section class="panel">
      <div class="controls">
        <button id="acceptBtn" class="btn accept" disabled>接听</button>
        <button id="endBtn" class="btn danger" disabled>拒接</button>
        <button id="muteBtn" class="btn" disabled>静音</button>
        <button id="keypadBtn" class="btn" disabled>拨号盘</button>
      </div>
      <div id="keypad" class="keypad"></div>
    </section>
  </main>

  <script data-cfasync="false">
    const statusBadge = document.getElementById('statusBadge');
    const callerNumberEl = document.getElementById('callerNumber');
    const timerEl = document.getElementById('timer');
    const statusDetail = document.getElementById('statusDetail');
    const metricsEl = document.getElementById('metrics');
    const errorText = document.getElementById('errorText');
    const acceptBtn = document.getElementById('acceptBtn');
    const endBtn = document.getElementById('endBtn');
    const muteBtn = document.getElementById('muteBtn');
    const keypadBtn = document.getElementById('keypadBtn');
    const keypadEl = document.getElementById('keypad');

    const TOKEN_CACHE_KEY = 'renkei-call-token';
    function readCachedToken() {
      try { return sessionStorage.getItem(TOKEN_CACHE_KEY) || ''; } catch (_) { return ''; }
    }
    function writeCachedToken(value) {
      try { sessionStorage.setItem(TOKEN_CACHE_KEY, value); } catch (_) {}
    }
    function clearCachedToken() {
      try { sessionStorage.removeItem(TOKEN_CACHE_KEY); } catch (_) {}
    }
    const rawHash = location.hash ? location.hash.slice(1) : '';
    const token = rawHash || readCachedToken();
    if (rawHash) {
      writeCachedToken(rawHash);
      try { history.replaceState(null, '', location.pathname); } catch (_) {}
    }

    let session = null;
    let ws = null;
    let audioCtx = null;
    let mediaStream = null;
    let processorNode = null;
    let targetSampleRate = 16000;
    let isAccepted = false;
    let isMuted = false;
    let isEnded = false;
    let nextPlayTime = 0;
    let rxFrames = 0;
    let txFrames = 0;
    let timerHandle = null;
    let callStartedAt = 0;
    let resamplePos = 0;
    let pendingTx = [];

    const DIGITS = ['1', '2', '3', '4', '5', '6', '7', '8', '9', '*', '0', '#'];
    DIGITS.forEach(digit => {
      const btn = document.createElement('button');
      btn.className = 'key';
      btn.textContent = digit;
      btn.onclick = () => sendDtmf(digit);
      keypadEl.appendChild(btn);
    });

    function modeLabel(mode) {
      if (mode === 'TELEPHONY_DIRECT') return '纯软件直注 (Telephony Tx)';
      if (mode === 'SPEAKERPHONE') return '免提声学回环';
      return '自动模式';
    }

    function setBadge(text, cls) {
      statusBadge.textContent = text;
      statusBadge.className = 'badge' + (cls ? ' ' + cls : '');
    }

    function showError(msg) {
      errorText.textContent = msg || '';
    }

    function updateMetrics() {
      if (!isAccepted && rxFrames === 0 && txFrames === 0) return;
      metricsEl.textContent = '音频帧 RX:' + rxFrames + ' · TX:' + txFrames + ' · ' + targetSampleRate + 'Hz PCM';
    }

    function startTimer() {
      if (timerHandle) return;
      callStartedAt = Date.now();
      timerHandle = setInterval(() => {
        const sec = Math.floor((Date.now() - callStartedAt) / 1000);
        const mm = String(Math.floor(sec / 60)).padStart(2, '0');
        const ss = String(sec % 60).padStart(2, '0');
        timerEl.textContent = mm + ':' + ss;
      }, 500);
    }

    function stopAudio() {
      if (processorNode) {
        try { processorNode.disconnect(); } catch (_) {}
        processorNode.onaudioprocess = null;
        processorNode = null;
      }
      if (mediaStream) {
        mediaStream.getTracks().forEach(track => track.stop());
        mediaStream = null;
      }
      if (audioCtx) {
        audioCtx.close().catch(() => {});
        audioCtx = null;
      }
      if (timerHandle) {
        clearInterval(timerHandle);
        timerHandle = null;
      }
    }

    function markEnded(reason) {
      if (isEnded) return;
      isEnded = true;
      stopAudio();
      clearCachedToken();
      setBadge('通话已结束', 'ended');
      statusDetail.textContent = reason || '通话会话已关闭';
      acceptBtn.disabled = true;
      endBtn.disabled = true;
      muteBtn.disabled = true;
      keypadBtn.disabled = true;
      keypadEl.classList.remove('open');
      if (ws && ws.readyState === WebSocket.OPEN) {
        try { ws.close(); } catch (_) {}
      }
    }

    function playIncomingPcm(arrayBuffer) {
      if (!audioCtx || isEnded) return;
      const int16 = new Int16Array(arrayBuffer);
      if (int16.length === 0) return;
      rxFrames++;
      updateMetrics();

      const now = audioCtx.currentTime;
      if (nextPlayTime < now) {
        nextPlayTime = now + 0.05;
      } else if (nextPlayTime > now + 0.32) {
        return;
      }

      const buffer = audioCtx.createBuffer(1, int16.length, targetSampleRate);
      const channel = buffer.getChannelData(0);
      for (let i = 0; i < int16.length; i++) {
        channel[i] = int16[i] / 32768;
      }
      const source = audioCtx.createBufferSource();
      source.buffer = buffer;
      source.connect(audioCtx.destination);
      source.start(nextPlayTime);
      nextPlayTime += buffer.duration;
    }

    function pushCapturedAudio(float32Input, inputSampleRate) {
      if (isMuted || isEnded || !ws || ws.readyState !== WebSocket.OPEN) return;
      const ratio = inputSampleRate / targetSampleRate;
      while (resamplePos < float32Input.length) {
        const idx = Math.floor(resamplePos);
        const frac = resamplePos - idx;
        const s0 = float32Input[idx];
        const s1 = idx + 1 < float32Input.length ? float32Input[idx + 1] : s0;
        const sample = Math.max(-1, Math.min(1, s0 + (s1 - s0) * frac));
        pendingTx.push(sample < 0 ? Math.round(sample * 32768) : Math.round(sample * 32767));
        resamplePos += ratio;
      }
      resamplePos -= float32Input.length;

      const frameSize = 320;
      while (pendingTx.length >= frameSize) {
        const chunk = pendingTx.splice(0, frameSize);
        if (ws.bufferedAmount < 16384) {
          const int16 = new Int16Array(chunk);
          ws.send(int16.buffer);
          txFrames++;
        }
      }
      updateMetrics();
    }

    async function startWebAudio() {
      const AudioContextCtor = window.AudioContext || window.webkitAudioContext;
      audioCtx = new AudioContextCtor();
      await audioCtx.resume();
      nextPlayTime = audioCtx.currentTime + 0.06;

      mediaStream = await navigator.mediaDevices.getUserMedia({
        audio: {
          echoCancellation: true,
          noiseSuppression: true,
          autoGainControl: true,
          channelCount: 1,
        },
        video: false,
      });

      const source = audioCtx.createMediaStreamSource(mediaStream);
      processorNode = audioCtx.createScriptProcessor(1024, 1, 1);
      const silentGain = audioCtx.createGain();
      silentGain.gain.value = 0;

      processorNode.onaudioprocess = event => {
        const input = event.inputBuffer.getChannelData(0);
        pushCapturedAudio(input, audioCtx.sampleRate);
      };

      source.connect(processorNode);
      processorNode.connect(silentGain);
      silentGain.connect(audioCtx.destination);
    }

    function sendControl(payload) {
      if (ws && ws.readyState === WebSocket.OPEN) {
        ws.send(JSON.stringify(payload));
      }
    }

    function sendDtmf(digit) {
      sendControl({ type: 'dtmf', digit });
      statusDetail.textContent = '已发送按键音：' + digit;
    }

    function connectWebSocket() {
      const proto = location.protocol === 'https:' ? 'wss:' : 'ws:';
      const url = proto + '//' + location.host + '/call/ws/web/' + encodeURIComponent(session.sessionId);
      ws = new WebSocket(url);
      ws.binaryType = 'arraybuffer';

      ws.onopen = () => {
        sendControl({ type: 'auth', token: session.wsToken });
      };

      ws.onmessage = event => {
        if (event.data instanceof ArrayBuffer) {
          playIncomingPcm(event.data);
          return;
        }
        let msg;
        try { msg = JSON.parse(event.data); } catch (_) { return; }
        switch (msg.type) {
          case 'ready':
            targetSampleRate = msg.sampleRate || targetSampleRate;
            setBadge(msg.state === 'ACTIVE' ? '通话中' : '来电响铃中', msg.state === 'ACTIVE' ? 'active' : '');
            statusDetail.textContent = '音频模式：' + modeLabel(msg.audioMode || session.audioMode);
            acceptBtn.disabled = false;
            endBtn.disabled = false;
            break;
          case 'peer':
            if (!msg.connected && !isEnded) {
              statusDetail.textContent = '手机端暂未在线，等待连接…';
            }
            break;
          case 'state':
            if (msg.audioMode) {
              statusDetail.textContent = '音频模式：' + modeLabel(msg.audioMode) + (msg.detail ? ' · ' + msg.detail : '');
            } else if (msg.detail) {
              statusDetail.textContent = msg.detail;
            }
            if (msg.state === 'OFFHOOK') {
              setBadge('通话中', 'active');
              endBtn.textContent = '挂断';
              startTimer();
            } else if (msg.state === 'IDLE') {
              markEnded(msg.detail || '对方已挂断');
            }
            break;
          case 'error':
            showError(msg.message || '手机端音频通道异常');
            break;
          case 'ended':
            markEnded(msg.reason || '通话已结束');
            break;
        }
      };

      ws.onclose = () => {
        if (!isEnded) {
          markEnded('与服务器的语音连接已断开');
        }
      };

      ws.onerror = () => {
        showError('WebSocket 连接失败，请检查网络或 HTTPS 证书');
      };
    }

    acceptBtn.onclick = async () => {
      if (isAccepted || isEnded) return;
      showError('');
      acceptBtn.disabled = true;
      setBadge('正在接通…', '');
      try {
        await startWebAudio();
        isAccepted = true;
        endBtn.textContent = '挂断';
        muteBtn.disabled = false;
        keypadBtn.disabled = false;
        sendControl({ type: 'accept' });
        startTimer();
      } catch (err) {
        acceptBtn.disabled = false;
        setBadge('麦克风授权失败', 'ended');
        showError('无法打开麦克风，请在 Safari 浏览器允许麦克风权限后重试：' + (err && err.message ? err.message : err));
      }
    };

    endBtn.onclick = () => {
      if (isEnded) return;
      sendControl({ type: isAccepted ? 'hangup' : 'reject' });
      markEnded(isAccepted ? '你已挂断通话' : '你已拒接来电');
    };

    muteBtn.onclick = () => {
      isMuted = !isMuted;
      muteBtn.classList.toggle('toggled', isMuted);
      muteBtn.textContent = isMuted ? '取消静音' : '静音';
    };

    keypadBtn.onclick = () => {
      keypadEl.classList.toggle('open');
      keypadBtn.classList.toggle('toggled', keypadEl.classList.contains('open'));
    };

    window.addEventListener('pagehide', () => {
      if (!isEnded) {
        sendControl({ type: isAccepted ? 'hangup' : 'reject' });
        stopAudio();
      }
    });

    async function bootstrap() {
      if (!token) {
        setBadge('链接无效', 'ended');
        statusDetail.textContent = '未检测到通话令牌，请从 Bark 来电通知重新打开。';
        return;
      }
      try {
        const res = await fetch('/call/redeem', {
          method: 'POST',
          headers: { 'Content-Type': 'application/json' },
          body: JSON.stringify({ token }),
        });
        if (!res.ok) {
          throw new Error(await res.text() || ('HTTP ' + res.status));
        }
        session = await res.json();
        targetSampleRate = session.sampleRate || 16000;
        callerNumberEl.textContent = session.callerNumber || '未知号码';
        statusDetail.textContent = '音频模式：' + modeLabel(session.audioMode);
        connectWebSocket();
      } catch (err) {
        setBadge('会话已失效', 'ended');
        statusDetail.textContent = '来电已结束或链接已过期。';
        showError(err && err.message ? err.message : String(err));
      }
    }

    bootstrap();
  </script>
</body>
</html>"""
