// A media access key is the base64url form of its position in the timeline index : the timestamp (seconds then
// nanoseconds, big endian, sign bit flipped so that the bytes sort as the dates do) then the id of the original. The
// position of any photo in the timeline is then found without asking the server to walk to it.
export interface TimelinePosition {
  /** seconds since 1970 */
  seconds: number;
  nanos: number;
  id: string;
}

export function decodeAccessKey(accessKey: string): TimelinePosition | null {
  try {
    const bytes = Uint8Array.from(atob(accessKey.replace(/-/g, "+").replace(/_/g, "/")), (c) => c.charCodeAt(0));
    if (bytes.length !== 28) return null;
    const view = new DataView(bytes.buffer);
    const high = (view.getUint32(0) ^ 0x80000000) | 0;
    return {
      seconds: high * 2 ** 32 + view.getUint32(4),
      nanos: view.getUint32(8),
      id: Array.from(bytes.slice(12), (b) => b.toString(16).padStart(2, "0")).join(""),
    };
  } catch {
    return null;
  }
}

/** Negative when `a` comes before `b` in time. */
export function comparePositions(a: TimelinePosition, b: TimelinePosition): number {
  return a.seconds - b.seconds || a.nanos - b.nanos || (a.id < b.id ? -1 : a.id > b.id ? 1 : 0);
}

// the characters of base64url in the order of the bits they stand for
const RANK = new Uint8Array(128);
"ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_".split("").forEach((char, rank) => (RANK[char.charCodeAt(0)] = rank));

/** To sort access keys newest first, without decoding them : there may be a hundred thousand. */
export function compareAccessKeys(a: string, b: string): number {
  const length = Math.min(a.length, b.length);
  for (let i = 0; i < length; i++) {
    const difference = RANK[b.charCodeAt(i)] - RANK[a.charCodeAt(i)];
    if (difference !== 0) return difference;
  }
  return b.length - a.length;
}
