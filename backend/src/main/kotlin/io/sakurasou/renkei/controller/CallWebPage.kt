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
        <button id="endBtn" class="btn danger" disabled>忽略</button>
        <button id="muteBtn" class="btn" disabled>静音</button>
        <button id="keypadBtn" class="btn" disabled>拨号盘</button>
      </div>
      <button id="rejectBtn" class="btn danger" style="width:100%; margin-top:12px" hidden>拒接来电（所有设备）</button>
      <button id="transferBtn" class="btn" style="width:100%; margin-top:12px" hidden>转接到其他设备</button>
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
    const rejectBtn = document.getElementById('rejectBtn');
    const transferBtn = document.getElementById('transferBtn');
    const endBtn = document.getElementById('endBtn');
    const muteBtn = document.getElementById('muteBtn');
    const keypadBtn = document.getElementById('keypadBtn');
    const keypadEl = document.getElementById('keypad');

    const PACKET_HEADER_BYTES = 6;
    const CODEC_TAG_OPUS = 0x01;
    const CODEC_TAG_PCM16 = 0x02;
    const OPUS_SAMPLE_RATE = 48000;
    const OPUS_FRAME_SAMPLES = 960;
    const PCM_SAMPLE_RATE = 16000;
    const PCM_FRAME_SAMPLES = 320;
    const WT_CONNECT_TIMEOUT_MS = 3500;
    const WT_CONTROL_DRAIN_MS = 250;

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

    const textEncoder = new TextEncoder();
    const textDecoder = new TextDecoder();

    let session = null;
    let transportKind = 'ws';
    let ws = null;
    let wt = null;
    let wtControlWriter = null;
    let wtDatagramWriter = null;
    let transportReady = false;

    let audioCtx = null;
    let mediaStream = null;
    let processorNode = null;
    let opusEncoder = null;
    let opusDecoder = null;
    let opusSupported = false;
    let activeCodec = 'pcm';

    let isAccepted = false;
    let accepting = false;
    let hangingUp = false;
    let resumeTimer = null;
    let transferring = false;
    let takingOver = false;
    let isMuted = false;
    let audioConfirmed = false;
    let isEnded = false;
    let nextPlayTime = 0;
    let rxFrames = 0;
    let txFrames = 0;
    let droppedRxFrames = 0;
    let txSeq = 0;
    let lastRxSeq = -1;
    let txTimestampUs = 0;
    let rxTimestampUs = 0;
    let timerHandle = null;
    let callStartedAt = 0;
    let resamplePos = 0;
    let pendingOpusFloat = [];
    let pendingPcmInt16 = [];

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
      const tLabel = transportKind === 'wt' ? 'QUIC' : 'WSS';
      const cLabel = activeCodec === 'opus' ? 'Opus 48k' : 'PCM 16k';
      if (!isAccepted && rxFrames === 0 && txFrames === 0) {
        metricsEl.textContent = tLabel + ' · ' + cLabel;
        return;
      }
      const dropSuffix = droppedRxFrames > 0 ? ' · 丢弃:' + droppedRxFrames : '';
      metricsEl.textContent = tLabel + ' · ' + cLabel + ' · RX:' + rxFrames + ' TX:' + txFrames + dropSuffix;
    }

    function startTimer() {
      if (timerHandle) return;
      if (!callStartedAt) callStartedAt = Date.now();
      function updateTimer() {
        const sec = Math.floor((Date.now() - callStartedAt) / 1000);
        const mm = String(Math.floor(sec / 60)).padStart(2, '0');
        const ss = String(sec % 60).padStart(2, '0');
        timerEl.textContent = mm + ':' + ss;
      }
      updateTimer();
      timerHandle = setInterval(updateTimer, 500);
    }

    function packAudioPacket(codecTag, seq, payloadBytes) {
      const out = new Uint8Array(PACKET_HEADER_BYTES + payloadBytes.length);
      out[0] = codecTag;
      out[1] = 0;
      const view = new DataView(out.buffer);
      view.setUint32(2, seq >>> 0, false);
      out.set(payloadBytes, PACKET_HEADER_BYTES);
      return out;
    }

    function sendControl(payload) {
      const raw = JSON.stringify(payload);
      if (transportKind === 'wt' && wtControlWriter) {
        wtControlWriter.write(textEncoder.encode(raw + '\n')).catch(() => {});
        return;
      }
      if (ws && ws.readyState === WebSocket.OPEN) {
        ws.send(raw);
      }
    }

    function sendAudioPacket(packetUint8) {
      if (!audioConfirmed || isMuted || isEnded) return;
      if (transportKind === 'wt' && wtDatagramWriter) {
        wtDatagramWriter.write(packetUint8).catch(() => {});
        txFrames++;
        updateMetrics();
        return;
      }
      if (ws && ws.readyState === WebSocket.OPEN && ws.bufferedAmount < 16384) {
        ws.send(packetUint8.buffer);
        txFrames++;
        updateMetrics();
      }
    }

    function stopAudio() {
      audioConfirmed = false;
      if (opusEncoder) {
        try { opusEncoder.close(); } catch (_) {}
        opusEncoder = null;
      }
      if (opusDecoder) {
        try { opusDecoder.close(); } catch (_) {}
        opusDecoder = null;
      }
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

    function closeTransport() {
      if (wtControlWriter) {
        try { wtControlWriter.close().catch(() => {}); } catch (_) {}
        wtControlWriter = null;
      }
      if (wtDatagramWriter) {
        try { wtDatagramWriter.releaseLock(); } catch (_) {}
        wtDatagramWriter = null;
      }
      if (wt) {
        try { wt.close(); } catch (_) {}
        wt = null;
      }
      if (ws) {
        const previous = ws;
        ws = null;
        try { previous.close(); } catch (_) {}
      }
      transportReady = false;
    }

    function clearResumeTimer() {
      if (resumeTimer !== null) clearTimeout(resumeTimer);
      resumeTimer = null;
    }

    function transportLost() {
      if (isEnded) return;
      if (!isAccepted || accepting || hangingUp) {
        markEnded('与服务器的语音连接已断开');
        return;
      }
      stopAudio();
      closeTransport();
      isAccepted = false;
      transferring = false;
      transferBtn.hidden = true;
      transferBtn.textContent = '转接到其他设备';
      muteBtn.disabled = true;
      keypadBtn.disabled = true;
      keypadEl.classList.remove('open');
      acceptBtn.disabled = false;
      acceptBtn.textContent = '重新连接';
      endBtn.disabled = true;
      setBadge('连接中断', '');
      statusDetail.textContent = '麦克风已关闭，请在 15 秒内点击重新连接。';
      if (resumeTimer === null) {
        resumeTimer = setTimeout(() => markEnded('重连超时，语音桥接已结束'), 15000);
      }
    }

    function markEnded(reason) {
      if (isEnded) return;
      isEnded = true;
      stopAudio();
      clearResumeTimer();
      transferBtn.hidden = true;
      rejectBtn.hidden = true;
      clearCachedToken();
      setBadge('通话已结束', 'ended');
      statusDetail.textContent = reason || '通话会话已关闭';
      acceptBtn.disabled = true;
      endBtn.disabled = true;
      muteBtn.disabled = true;
      keypadBtn.disabled = true;
      keypadEl.classList.remove('open');
      closeTransport();
    }

    function playFloat32Pcm(samples, sampleRate) {
      if (!audioCtx || isEnded || samples.length === 0) return;
      const now = audioCtx.currentTime;
      if (nextPlayTime < now) {
        nextPlayTime = now + 0.04;
      } else if (nextPlayTime > now + 0.28) {
        droppedRxFrames++;
        return;
      }
      const buffer = audioCtx.createBuffer(1, samples.length, sampleRate);
      buffer.getChannelData(0).set(samples);
      const source = audioCtx.createBufferSource();
      source.buffer = buffer;
      source.connect(audioCtx.destination);
      source.start(nextPlayTime);
      nextPlayTime += buffer.duration;
    }

    function ensureOpusDecoder() {
      if (opusDecoder && opusDecoder.state === 'configured') return opusDecoder;
      if (typeof AudioDecoder === 'undefined' || typeof EncodedAudioChunk === 'undefined') return null;
      opusDecoder = new AudioDecoder({
        output: audioData => {
          try {
            const count = audioData.numberOfFrames;
            const fmt = audioData.format || 'f32-planar';
            let samples;
            if (fmt === 'f32' || fmt === 'f32-planar') {
              samples = new Float32Array(count);
              audioData.copyTo(samples, { planeIndex: 0 });
            } else if (fmt === 's16' || fmt === 's16-planar') {
              const i16 = new Int16Array(count);
              audioData.copyTo(i16, { planeIndex: 0 });
              samples = new Float32Array(count);
              for (let i = 0; i < count; i++) samples[i] = i16[i] / 32768;
            } else {
              samples = new Float32Array(count);
              audioData.copyTo(samples, { planeIndex: 0, format: 'f32-planar' });
            }
            playFloat32Pcm(samples, audioData.sampleRate || OPUS_SAMPLE_RATE);
          } finally {
            audioData.close();
          }
        },
        error: err => {
          showError('Opus 解码异常：' + (err && err.message ? err.message : err));
        },
      });
      opusDecoder.configure({
        codec: 'opus',
        sampleRate: OPUS_SAMPLE_RATE,
        numberOfChannels: 1,
      });
      return opusDecoder;
    }

    function handleIncomingAudioPacket(rawBytes) {
      if (!audioCtx || isEnded || rawBytes.length <= PACKET_HEADER_BYTES) return;
      const codecTag = rawBytes[0];
      const view = new DataView(rawBytes.buffer, rawBytes.byteOffset, rawBytes.byteLength);
      const seq = view.getUint32(2, false);
      const payload = rawBytes.subarray(PACKET_HEADER_BYTES);

      if (lastRxSeq >= 0) {
        const delta = (seq - lastRxSeq) | 0;
        if (delta <= 0 && delta > -1000) {
          droppedRxFrames++;
          updateMetrics();
          return;
        }
      }
      lastRxSeq = seq;
      rxFrames++;
      updateMetrics();

      if (codecTag === CODEC_TAG_OPUS) {
        const decoder = ensureOpusDecoder();
        if (!decoder) return;
        try {
          decoder.decode(new EncodedAudioChunk({
            type: 'key',
            timestamp: rxTimestampUs,
            duration: 20000,
            data: payload,
          }));
          rxTimestampUs += 20000;
        } catch (_) {
          droppedRxFrames++;
        }
        return;
      }

      if (codecTag === CODEC_TAG_PCM16) {
        const sampleCount = payload.byteLength >> 1;
        if (sampleCount <= 0) return;
        const pView = new DataView(payload.buffer, payload.byteOffset, payload.byteLength);
        const samples = new Float32Array(sampleCount);
        for (let i = 0; i < sampleCount; i++) {
          samples[i] = pView.getInt16(i * 2, true) / 32768;
        }
        playFloat32Pcm(samples, PCM_SAMPLE_RATE);
      }
    }

    function pushCapturedAudio(float32Input, inputSampleRate) {
      if (!audioConfirmed || isMuted || isEnded) return;
      if (activeCodec === 'opus' && opusEncoder && opusEncoder.state === 'configured') {
        const ratio = inputSampleRate / OPUS_SAMPLE_RATE;
        while (resamplePos < float32Input.length) {
          const idx = Math.floor(resamplePos);
          const frac = resamplePos - idx;
          const s0 = float32Input[idx];
          const s1 = idx + 1 < float32Input.length ? float32Input[idx + 1] : s0;
          pendingOpusFloat.push(Math.max(-1, Math.min(1, s0 + (s1 - s0) * frac)));
          resamplePos += ratio;
        }
        resamplePos -= float32Input.length;

        while (pendingOpusFloat.length >= OPUS_FRAME_SAMPLES) {
          const frame = new Float32Array(pendingOpusFloat.splice(0, OPUS_FRAME_SAMPLES));
          if (opusEncoder.encodeQueueSize > 4) continue;
          const audioData = new AudioData({
            format: 'f32-planar',
            sampleRate: OPUS_SAMPLE_RATE,
            numberOfFrames: OPUS_FRAME_SAMPLES,
            numberOfChannels: 1,
            timestamp: txTimestampUs,
            data: frame,
          });
          txTimestampUs += 20000;
          try {
            opusEncoder.encode(audioData);
          } finally {
            audioData.close();
          }
        }
        return;
      }

      const ratio = inputSampleRate / PCM_SAMPLE_RATE;
      while (resamplePos < float32Input.length) {
        const idx = Math.floor(resamplePos);
        const frac = resamplePos - idx;
        const s0 = float32Input[idx];
        const s1 = idx + 1 < float32Input.length ? float32Input[idx + 1] : s0;
        const sample = Math.max(-1, Math.min(1, s0 + (s1 - s0) * frac));
        pendingPcmInt16.push(sample < 0 ? Math.round(sample * 32768) : Math.round(sample * 32767));
        resamplePos += ratio;
      }
      resamplePos -= float32Input.length;

      while (pendingPcmInt16.length >= PCM_FRAME_SAMPLES) {
        const chunk = pendingPcmInt16.splice(0, PCM_FRAME_SAMPLES);
        const pcmBytes = new Uint8Array(PCM_FRAME_SAMPLES * 2);
        const pView = new DataView(pcmBytes.buffer);
        for (let i = 0; i < PCM_FRAME_SAMPLES; i++) {
          pView.setInt16(i * 2, chunk[i], true);
        }
        sendAudioPacket(packAudioPacket(CODEC_TAG_PCM16, txSeq++, pcmBytes));
      }
    }

    async function probeOpusSupport() {
      if (
        typeof AudioEncoder === 'undefined' ||
        typeof AudioDecoder === 'undefined' ||
        typeof AudioData === 'undefined' ||
        typeof EncodedAudioChunk === 'undefined'
      ) {
        return false;
      }
      try {
        const enc = await AudioEncoder.isConfigSupported({
          codec: 'opus',
          sampleRate: OPUS_SAMPLE_RATE,
          numberOfChannels: 1,
          bitrate: 24000,
        });
        const dec = await AudioDecoder.isConfigSupported({
          codec: 'opus',
          sampleRate: OPUS_SAMPLE_RATE,
          numberOfChannels: 1,
        });
        return Boolean(enc && enc.supported && dec && dec.supported);
      } catch (_) {
        return false;
      }
    }

    function initOpusEncoder() {
      opusEncoder = new AudioEncoder({
        output: chunk => {
          const payload = new Uint8Array(chunk.byteLength);
          chunk.copyTo(payload);
          sendAudioPacket(packAudioPacket(CODEC_TAG_OPUS, txSeq++, payload));
        },
        error: err => {
          showError('Opus 编码异常，回退 PCM：' + (err && err.message ? err.message : err));
          activeCodec = 'pcm';
          updateMetrics();
        },
      });
      const baseConfig = {
        codec: 'opus',
        sampleRate: OPUS_SAMPLE_RATE,
        numberOfChannels: 1,
        bitrate: 24000,
      };
      try {
        opusEncoder.configure({
          ...baseConfig,
          opus: { frameDuration: 20000, application: 'voip' },
        });
      } catch (_) {
        opusEncoder.configure(baseConfig);
      }
    }

    async function startWebAudio() {
      const AudioContextCtor = window.AudioContext || window.webkitAudioContext;
      audioCtx = new AudioContextCtor({ sampleRate: OPUS_SAMPLE_RATE });
      await audioCtx.resume();
      if (isEnded) return;
      nextPlayTime = audioCtx.currentTime + 0.05;
      resamplePos = 0;
      pendingOpusFloat = [];
      pendingPcmInt16 = [];

      if (activeCodec === 'opus') {
        try {
          initOpusEncoder();
          ensureOpusDecoder();
        } catch (_) {
          activeCodec = 'pcm';
        }
      }

      mediaStream = await navigator.mediaDevices.getUserMedia({
        audio: {
          echoCancellation: true,
          noiseSuppression: true,
          autoGainControl: true,
          channelCount: 1,
        },
        video: false,
      });

      if (isEnded) { stopAudio(); return; }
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
      updateMetrics();
    }

    function sendDtmf(digit) {
      sendControl({ type: 'dtmf', digit });
      statusDetail.textContent = '已发送按键音：' + digit;
    }

    function handleControlMessage(msg) {
      if (isEnded || (hangingUp && msg.type !== 'ended')) return;
      switch (msg.type) {
        case 'ready':
          transportReady = true;
          if (msg.codec === 'pcm') activeCodec = 'pcm';
          if (resumeTimer !== null) {
            clearResumeTimer();
            if (!isAccepted || (msg.state !== 'ACTIVE' && msg.state !== 'CONNECTING')) {
              markEnded('无法恢复原通话');
              return;
            }
            endBtn.disabled = false;
            if (msg.state === 'ACTIVE') {
              handleControlMessage({
                type: 'state', state: 'OFFHOOK', codec: msg.codec,
                audioMode: msg.audioMode || session.audioMode, detail: '通话已恢复',
              });
            } else {
              statusDetail.textContent = '连接已恢复，等待手机接通…';
            }
            return;
          }
          takingOver = msg.state === 'TRANSFER';
          if (takingOver) {
            if (msg.codec === 'opus' && !opusSupported) {
              markEnded('此浏览器不支持当前通话的 Opus 编码，原设备仍在通话');
              return;
            }
            activeCodec = msg.codec;
            acceptBtn.textContent = '接手通话';
          }
          setBadge(takingOver ? '另一台设备正在转接' : '来电响铃中', '');
          statusDetail.textContent = '音频模式：' + modeLabel(msg.audioMode || session.audioMode);
          acceptBtn.disabled = false;
          endBtn.disabled = false;
          updateMetrics();
          break;
        case 'transfer':
          transferring = msg.connected === true;
          transferBtn.textContent = transferring ? '取消转接' : '转接到其他设备';
          statusDetail.textContent = transferring
            ? '请在 30 秒内用另一台订阅设备打开原来电通知并点击「接手通话」。接手前本机保持通话。'
            : '转接已取消或超时，本机继续通话。';
          break;
        case 'peer':
          rejectBtn.hidden = !msg.connected || takingOver || isAccepted || accepting;
          if (!msg.connected && (accepting || isAccepted || audioConfirmed)) {
            markEnded('手机端连接已断开，麦克风已关闭');
            return;
          }
          if (!msg.connected) {
            statusDetail.textContent = '手机端暂未在线，等待连接…';
          }
          break;
        case 'state':
          if (msg.codec === 'pcm' || msg.codec === 'opus') {
            activeCodec = msg.codec;
            updateMetrics();
          }
          if (msg.audioMode) {
            statusDetail.textContent = '音频模式：' + modeLabel(msg.audioMode) + (msg.detail ? ' · ' + msg.detail : '');
          } else if (msg.detail) {
            statusDetail.textContent = msg.detail;
          }
          if (msg.state === 'OFFHOOK' && isAccepted && !isEnded) {
            takingOver = false;
            transferBtn.hidden = false;
            transferBtn.textContent = '转接到其他设备';
            audioConfirmed = true;
            setBadge('通话中', 'active');
            endBtn.textContent = '挂断';
            startTimer();
          } else if (msg.state === 'IDLE') {
            markEnded(msg.detail || '对方已挂断');
          }
          break;
        case 'error':
          if (accepting || isAccepted) {
            markEnded(msg.message || '手机端音频异常，麦克风已关闭');
          } else {
            showError(msg.message || '手机端音频通道异常');
          }
          break;
        case 'ended': {
          const reasons = {
            answered_elsewhere: '已在其他设备接听',
            transferred: '通话已转接至其他设备',
            transfer_cancelled: '转接已取消或超时，原设备仍在通话',
            reconnected: '通话已重新连接',
            ignored: '已在本机忽略来电',
            rejected: '来电已被拒接',
            remote_hangup: '你已挂断通话',
            expired: '通话会话已过期',
            answered_locally: '已在手机上接听',
            too_many_pages: '此设备打开的页面过多，请先关闭其他页面',
            invalid_token: '连接凭据已失效，请重新打开通知',
          };
          markEnded(reasons[msg.reason] || msg.reason || '通话已结束');
          break;
        }
      }
    }

    async function connectWebTransport() {
      if (typeof WebTransport === 'undefined' || !session.wtUrl) {
        return false;
      }
      let candidate = null;
      try {
        candidate = new WebTransport(session.wtUrl);
        await Promise.race([
          candidate.ready,
          new Promise((_, reject) => setTimeout(() => reject(new Error('WebTransport timeout')), WT_CONNECT_TIMEOUT_MS)),
        ]);

        const bidi = await candidate.createBidirectionalStream();
        if (isEnded) { candidate.close(); return true; }
        const datagramWritable =
          candidate.datagrams && typeof candidate.datagrams.createWritable === 'function'
            ? candidate.datagrams.createWritable()
            : candidate.datagrams && candidate.datagrams.writable;
        if (!datagramWritable) {
          throw new Error('WebTransport datagrams writable unavailable');
        }
        const controlWriter = bidi.writable.getWriter();
        const datagramWriter = datagramWritable.getWriter();
        wt = candidate;
        transportKind = 'wt';
        wtControlWriter = controlWriter;
        wtDatagramWriter = datagramWriter;

        sendControl({ type: 'auth', token: session.wsToken });

        let drainTimer = null;
        function disconnected() {
          if (drainTimer !== null) clearTimeout(drainTimer);
          if (candidate !== wt || isEnded) return;
          if (transportReady) {
            transportLost();
          } else if (resumeTimer !== null) {
            closeTransport();
            connectWebSocket();
          } else {
            closeTransport();
            // Auth may already have consumed this page's first connection ticket.
            bootstrap(true);
          }
        }

        (async () => {
          const reader = bidi.readable.getReader();
          let buf = '';
          try {
            while (!isEnded) {
              const { value, done } = await reader.read();
              if (done || candidate !== wt || isEnded) break;
              buf += textDecoder.decode(value, { stream: true });
              let nl;
              while ((nl = buf.indexOf('\n')) >= 0) {
                const line = buf.slice(0, nl).trim();
                buf = buf.slice(nl + 1);
                if (!line) continue;
                try { handleControlMessage(JSON.parse(line)); } catch (_) {}
              }
            }
          } catch (_) {}
          disconnected();
        })();

        (async () => {
          const reader = candidate.datagrams.readable.getReader();
          try {
            while (!isEnded) {
              const { value, done } = await reader.read();
              if (done || candidate !== wt || isEnded) break;
              if (value) {
                handleIncomingAudioPacket(value instanceof Uint8Array ? value : new Uint8Array(value));
              }
            }
          } catch (_) {}
        })();

        // The session can report closure before queued control bytes reach the
        // reader. Let it handle "ended" first, with a bound for stalled reads.
        function sessionClosed() {
          if (candidate !== wt || isEnded) return;
          if (isAccepted) stopAudio();
          drainTimer = setTimeout(disconnected, WT_CONTROL_DRAIN_MS);
        }
        candidate.closed.then(sessionClosed, sessionClosed);

        updateMetrics();
        return true;
      } catch (err) {
        if (typeof console !== 'undefined' && console.warn) {
          console.warn('WebTransport failed, falling back to WSS:', err);
        }
        if (wt === candidate && wt !== null) {
          closeTransport();
          if (resumeTimer !== null) {
            connectWebSocket();
          } else {
            bootstrap(true);
          }
          return true;
        }
        if (candidate && candidate !== wt) {
          try { candidate.close(); } catch (_) {}
        }
        closeTransport();
        return false;
      }
    }

    function connectWebSocket() {
      transportKind = 'ws';
      const proto = location.protocol === 'https:' ? 'wss:' : 'ws:';
      const url = proto + '//' + location.host + '/call/ws/web/' + encodeURIComponent(session.sessionId);
      if (isEnded) return;
      const socket = new WebSocket(url);
      ws = socket;
      ws.binaryType = 'arraybuffer';

      ws.onopen = () => {
        if (ws !== socket || isEnded) return;
        sendControl({ type: 'auth', token: session.wsToken });
      };

      ws.onmessage = event => {
        if (ws !== socket || isEnded) return;
        if (event.data instanceof ArrayBuffer) {
          handleIncomingAudioPacket(new Uint8Array(event.data));
          return;
        }
        let msg;
        try { msg = JSON.parse(event.data); } catch (_) { return; }
        handleControlMessage(msg);
      };

      ws.onclose = () => {
        if (ws === socket) transportLost();
      };
      ws.onerror = () => {
        if (ws === socket) showError('WebSocket 连接失败，请检查网络或 HTTPS 证书');
      };
      updateMetrics();
    }

    acceptBtn.onclick = async () => {
      if (isAccepted || isEnded || accepting) return;
      accepting = true;
      rejectBtn.disabled = true;
      showError('');
      acceptBtn.disabled = true;
      setBadge('正在接通…', '');
      try {
        await startWebAudio();
        if (isEnded) { stopAudio(); return; }
        isAccepted = true;
        rejectBtn.hidden = true;
        endBtn.textContent = '挂断';
        muteBtn.disabled = false;
        keypadBtn.disabled = false;
        if (resumeTimer !== null) {
          const connectedWt = await connectWebTransport();
          if (!connectedWt) {
            connectWebSocket();
          }
        } else {
          sendControl({ type: 'accept', codec: activeCodec });
        }
      } catch (err) {
        if (isEnded) { stopAudio(); return; }
        stopAudio();
        isAccepted = false;
        acceptBtn.disabled = false;
        rejectBtn.disabled = false;
        setBadge('麦克风授权失败', 'ended');
        showError('无法打开麦克风，请在 Safari 浏览器允许麦克风权限后重试：' + (err && err.message ? err.message : err));
      } finally {
        accepting = false;
      }
    };

    endBtn.onclick = () => {
      if (isEnded) return;
      if (!isAccepted) {
        sendControl({ type: 'ignore' });
        markEnded('已在本机忽略，其他设备仍可接听');
        return;
      }
      hangingUp = true;
      stopAudio();
      endBtn.disabled = true;
      transferBtn.hidden = true;
      setBadge('正在挂断…', '');
      sendControl({ type: 'hangup' });
      // Let the phone acknowledge the command before closing the control stream.
      setTimeout(() => markEnded('未收到挂断确认，请检查手机通话状态'), 3000);
    };

    rejectBtn.onclick = () => {
      if (rejectBtn.hidden || isAccepted || accepting || isEnded || takingOver) return;
      if (!window.confirm('拒接会挂断手机上的这通来电，所有设备都将无法接听。确定拒接？')) return;
      sendControl({ type: 'reject' });
    };

    transferBtn.onclick = () => {
      if (!audioConfirmed || isEnded) return;
      sendControl({ type: transferring ? 'cancel_transfer' : 'offer_transfer' });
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

    // Navigation is not consent to reject or hang up a cellular call.
    window.addEventListener('pagehide', () => {
      isEnded = true;
      clearResumeTimer();
      stopAudio();
      closeTransport();
    });
    window.addEventListener('pageshow', event => {
      if (event.persisted && isEnded) window.location.reload();
    });

    async function bootstrap(forceSocket = false) {
      if (!token) {
        setBadge('链接无效', 'ended');
        statusDetail.textContent = '未检测到通话令牌，请从 Bark 来电通知重新打开。';
        return;
      }
      opusSupported = await probeOpusSupport();
      activeCodec = opusSupported ? 'opus' : 'pcm';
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
        if (session.state === 'ANSWERED_ELSEWHERE') {
          markEnded('已在其他设备接听');
          return;
        }
        if (session.codec === 'pcm') activeCodec = 'pcm';
        callerNumberEl.textContent = session.callerNumber || '未知号码';
        statusDetail.textContent = '音频模式：' + modeLabel(session.audioMode);
        const connectedWt = !forceSocket && await connectWebTransport();
        if (!connectedWt) {
          connectWebSocket();
        }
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
