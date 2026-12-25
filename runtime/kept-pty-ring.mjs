/**
 * Pi `keptPty` 启发式持久 PTY 字节偏移精确续传环形缓冲（已加固）：
 * - 单调递增长度 `totalWritten`（安全 53-bit 整数校验），断线重连后客户端携带 `fromOffset` 精确补发未读字节；
 * - 严格钳制超前/非有限偏移（绝不返回 `fromOffset > nextOffset`）并支持 `maxBytes === 0`；
 * - 客户端落后超过环形容量时显式返回 `gap: true, gapBytes`。
 */
export class KeptPtyRingBuffer {
  constructor({capacityBytes = 512 * 1024} = {}) {
    this.capacityBytes = Math.max(4096, Math.min(8 * 1024 * 1024, Math.floor(Number(capacityBytes) || 512 * 1024)));
    this._buf = Buffer.allocUnsafe(this.capacityBytes);
    this._start = 0;
    this._len = 0;
    this._baseOffset = 0;
    this._totalWritten = 0;
  }

  get baseOffset() { return this._baseOffset; }
  get nextOffset() { return this._totalWritten; }
  get bufferedBytes() { return this._len; }

  append(chunk) {
    const data = Buffer.isBuffer(chunk) ? chunk : Buffer.from(String(chunk ?? ""), "utf8");
    if (data.length === 0) return this._totalWritten;
    this._totalWritten += data.length;

    if (data.length >= this.capacityBytes) {
      const tail = data.subarray(data.length - this.capacityBytes);
      tail.copy(this._buf, 0);
      this._start = 0;
      this._len = this.capacityBytes;
      this._baseOffset = this._totalWritten - this.capacityBytes;
      return this._totalWritten;
    }

    const overflow = (this._len + data.length) - this.capacityBytes;
    if (overflow > 0) {
      this._start = (this._start + overflow) % this.capacityBytes;
      this._len -= overflow;
      this._baseOffset += overflow;
    }

    const writePos = (this._start + this._len) % this.capacityBytes;
    const firstPart = Math.min(data.length, this.capacityBytes - writePos);
    data.copy(this._buf, writePos, 0, firstPart);
    if (firstPart < data.length) {
      data.copy(this._buf, 0, firstPart);
    }
    this._len += data.length;
    return this._totalWritten;
  }

  readFrom(fromOffset = 0, {maxBytes = 256 * 1024} = {}) {
    const rawNum = Number(fromOffset);
    if (!Number.isFinite(rawNum) || rawNum < 0) {
      throw new RangeError(`无效字节偏移 fromOffset: ${String(fromOffset)}`);
    }
    const req = Math.min(Number.MAX_SAFE_INTEGER, Math.floor(rawNum));
    const cap = maxBytes === 0 ? 0 : Math.max(0, Math.floor(Number(maxBytes) || 256 * 1024));
    let gap = false;
    let gapBytes = 0;
    let effectiveFrom = req;
    if (effectiveFrom < this._baseOffset) {
      gap = true;
      gapBytes = this._baseOffset - effectiveFrom;
      effectiveFrom = this._baseOffset;
    }
    if (effectiveFrom >= this._totalWritten) {
      return {
        data: Buffer.alloc(0),
        fromOffset: this._totalWritten,
        nextOffset: this._totalWritten,
        baseOffset: this._baseOffset,
        gap,
        gapBytes,
        hasMore: false,
      };
    }
    const available = this._totalWritten - effectiveFrom;
    const count = Math.min(available, cap);
    if (count === 0) {
      return {
        data: Buffer.alloc(0),
        fromOffset: effectiveFrom,
        nextOffset: effectiveFrom,
        baseOffset: this._baseOffset,
        gap,
        gapBytes,
        hasMore: available > 0,
      };
    }
    const relStart = effectiveFrom - this._baseOffset;
    const ringPos = (this._start + relStart) % this.capacityBytes;
    const out = Buffer.allocUnsafe(count);
    const firstPart = Math.min(count, this.capacityBytes - ringPos);
    this._buf.copy(out, 0, ringPos, ringPos + firstPart);
    if (firstPart < count) {
      this._buf.copy(out, firstPart, 0, count - firstPart);
    }
    const nextOffset = effectiveFrom + count;
    return {
      data: out,
      fromOffset: effectiveFrom,
      nextOffset,
      baseOffset: this._baseOffset,
      gap,
      gapBytes,
      hasMore: nextOffset < this._totalWritten,
    };
  }
}
