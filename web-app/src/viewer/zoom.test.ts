import { describe, expect, it } from "vitest";
import { bounded, fit, lacksDetail, MAX_SCALE, NO_ZOOM, zoomAt } from "./zoom";

const view = { width: 390, height: 800 };
const photo = fit({ width: 1920, height: 1280 }, view);

describe("zoom", () => {
  it("fits the photo in the window", () => {
    expect(photo).toEqual({ width: 390, height: 260 });
    expect(fit({ width: 100, height: 50 }, view, 1)).toEqual({ width: 100, height: 50 });
    expect(fit({ width: 0, height: 0 }, view)).toEqual({ width: 0, height: 0 });
  });

  it("keeps the point under the fingers in place", () => {
    const point = { x: 100, y: -40 };
    const zoomed = zoomAt(zoomAt(NO_ZOOM, 2, point), 1.5, point);
    // the place of the photo under the point, before and after
    expect((point.x - zoomed.x) / zoomed.scale).toBeCloseTo(point.x);
    expect((point.y - zoomed.y) / zoomed.scale).toBeCloseTo(point.y);
  });

  it("never lets the photo leave the window", () => {
    expect(bounded({ scale: 2, x: 9999, y: 9999 }, photo, view)).toEqual({ scale: 2, x: 195, y: 0 });
    expect(bounded({ scale: 0.7, x: 30, y: 30 }, photo, view)).toEqual(NO_ZOOM);
    expect(bounded({ scale: 99, x: 0, y: 0 }, photo, view).scale).toBe(MAX_SCALE);
  });

  it("asks for the original only when the screen shows more pixels than the reduced image has", () => {
    expect(lacksDetail(390 * 3, 1920, 8192)).toBe(false); // a phone
    expect(lacksDetail(1440, 1920, 8192)).toBe(false); // a laptop
    expect(lacksDetail(3240, 1920, 8192)).toBe(true); // a 4K screen
    expect(lacksDetail(3240, 1920, 1920)).toBe(false); // nothing more in the original
    expect(lacksDetail(3240, 0, 8192)).toBe(false); // the reduced image is not there yet
  });
});
