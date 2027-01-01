class RenKeiCaptureProcessor extends AudioWorkletProcessor {
  constructor() {
    super();
    this._frameSamples = 960;
    this._buffer = new Float32Array(this._frameSamples);
    this._offset = 0;
  }

  process(inputs) {
    const channel = inputs[0] && inputs[0][0];
    if (!channel || channel.length === 0) return true;

    let srcPos = 0;
    while (srcPos < channel.length) {
      const remaining = this._frameSamples - this._offset;
      const count = Math.min(remaining, channel.length - srcPos);
      this._buffer.set(channel.subarray(srcPos, srcPos + count), this._offset);
      this._offset += count;
      srcPos += count;
      if (this._offset >= this._frameSamples) {
        const chunk = this._buffer;
        this.port.postMessage(chunk, [chunk.buffer]);
        this._buffer = new Float32Array(this._frameSamples);
        this._offset = 0;
      }
    }
    return true;
  }
}

registerProcessor('renkei-capture-processor', RenKeiCaptureProcessor);
