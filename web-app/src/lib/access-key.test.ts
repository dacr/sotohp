import { describe, expect, it } from "vitest";
import { compareAccessKeys, comparePositions, decodeAccessKey } from "./access-key";

function encode(seconds: number, nanos: number, last: number): string {
  const bytes = new Uint8Array(28);
  const view = new DataView(bytes.buffer);
  view.setUint32(0, (Math.floor(seconds / 2 ** 32) ^ 0x80000000) >>> 0);
  view.setUint32(4, seconds >>> 0);
  view.setUint32(8, nanos);
  bytes[27] = last;
  return btoa(String.fromCharCode(...bytes))
    .replace(/\+/g, "-")
    .replace(/\//g, "_")
    .replace(/=+$/, "");
}

describe("access keys", () => {
  // photos from before 1970 included
  const seconds = [-2_000_000_000, -1, 0, 1, 1_000_000_000, 1_766_000_000, 1_766_000_001];

  it("tell their time", () => {
    for (const time of seconds) expect(decodeAccessKey(encode(time, 5, 1))).toMatchObject({ seconds: time, nanos: 5 });
    expect(decodeAccessKey("nonsense")).toBeNull();
  });

  it("sort newest first as their positions do", () => {
    const keys = seconds.flatMap((time) => [encode(time, 0, 1), encode(time, 0, 200), encode(time, 999, 1)]);
    const byKey = [...keys].sort(compareAccessKeys);
    const byPosition = [...keys].sort((a, b) => comparePositions(decodeAccessKey(b)!, decodeAccessKey(a)!));
    expect(byKey).toEqual(byPosition);
  });
});
