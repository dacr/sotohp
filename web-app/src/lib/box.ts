import type { BoundingBox } from "./api-client";

/** The same part of a photo once the photo is turned clockwise, everything in fractions of its sides. */
export function turnBox(box: BoundingBox, degrees: number): BoundingBox {
  const { x, y, width, height } = box;
  switch (((degrees % 360) + 360) % 360) {
    case 90:
      return { x: 1 - y - height, y: x, width: height, height: width };
    case 180:
      return { x: 1 - x - width, y: 1 - y - height, width, height };
    case 270:
      return { x: y, y: 1 - x - width, width: height, height: width };
    default:
      return box;
  }
}

const clamp = (value: number, low: number, high: number) => Math.min(high, Math.max(low, value));
const SMALLEST = 0.03;

/** Moves a box, or the sides named (n, s, e, w) by its handle, never out of the photo. */
export function dragBox(box: BoundingBox, handle: string, dx: number, dy: number): BoundingBox {
  if (handle === "move") return { ...box, x: clamp(box.x + dx, 0, 1 - box.width), y: clamp(box.y + dy, 0, 1 - box.height) };
  let left = box.x;
  let top = box.y;
  let right = box.x + box.width;
  let bottom = box.y + box.height;
  if (handle.includes("w")) left = clamp(left + dx, 0, right - SMALLEST);
  if (handle.includes("e")) right = clamp(right + dx, left + SMALLEST, 1);
  if (handle.includes("n")) top = clamp(top + dy, 0, bottom - SMALLEST);
  if (handle.includes("s")) bottom = clamp(bottom + dy, top + SMALLEST, 1);
  return { x: left, y: top, width: right - left, height: bottom - top };
}
