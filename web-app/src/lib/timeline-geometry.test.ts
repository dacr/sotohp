import { describe, expect, it } from "vitest";
import { comparePositions, decodeAccessKey } from "./access-key";
import { buildSections, densitiesFor, layoutHeight, layoutTimeline, MAX_HEIGHT, offsetAtY, positionOf, visibleRange, yearMarks } from "./timeline-geometry";

const days = [
  { date: "2026-12-20", count: 7 },
  { date: "2026-12-12", count: 1 },
  { date: "2026-11-29", count: 3 },
  { date: "2025-01-02", count: 10 },
];

// about what the real collection holds : 159076 photos over some 5000 days
const large = Array.from({ length: 5000 }, (_, i) => ({ date: new Date(Date.UTC(2026, 11, 20) - i * 86_400_000).toISOString().slice(0, 10), count: 1 + ((i * 7919) % 63) }));

describe("timeline geometry", () => {
  it("groups the days by month", () => {
    expect(buildSections(days, "month")).toEqual([
      { key: "2026-12", offset: 0, count: 8 },
      { key: "2026-11", offset: 8, count: 3 },
      { key: "2025-01", offset: 11, count: 10 },
    ]);
  });

  it("stacks the sections, each on whole rows", () => {
    const layout = layoutTimeline(days, 302, { columns: 3, group: "day" }, 1, 40);
    expect(layout.sizes[0]).toBe(100);
    expect(Array.from(layout.tops)).toEqual([0, 40 + 3 * 101, 2 * 40 + 4 * 101, 3 * 40 + 5 * 101, 4 * 40 + 9 * 101]);
    expect(layout.total).toBe(21);
  });

  it("puts the small days side by side where there is room", () => {
    // 10 columns of 200, 2 pixels apart
    const layout = layoutTimeline(days, 2018, { columns: 10, group: "day" }, 2, 40);
    // 7, 1 and 3 photos in a row, larger or smaller tiles making them as wide as the page
    expect([layout.tops[0], layout.tops[1], layout.tops[2]]).toEqual([0, 0, 0]);
    expect(Array.from(layout.spans)).toEqual([7, 1, 3, 10]);
    expect(layout.lefts[2] + 3 * layout.sizes[2] + 2 * 2).toBeCloseTo(2018);
    expect(layout.sizes[3]).toBe(200);
    expect(positionOf(layout, 7)).toEqual({ offset: 7, x: layout.lefts[1], y: 40, size: layout.sizes[1] });
    expect(offsetAtY(layout, 100)).toBe(0);
    expect(visibleRange(layout, 0, 100)).toEqual({ sections: [0, 1, 2], first: 0, last: 10 });
    expect(visibleRange(layout, 100, 300)).toEqual({ sections: [0, 1, 2, 3], first: 0, last: 20 });
  });

  it("fills wide screens, no photo out of the page nor over another", () => {
    for (const width of [820, 1140, 1440, 2560, 3840])
      for (const density of densitiesFor(width)) {
        const layout = layoutTimeline(large, width, density, 4, 56);
        let photos = 0;
        let next = 0;
        layout.sections.forEach((section, i) => {
          expect(layout.lefts[i] + layout.spans[i] * (layout.sizes[i] + 4) - 4).toBeLessThanOrEqual(width + 0.01);
          const rows = Math.ceil(section.count / layout.spans[i]);
          while (layout.tops[next] <= layout.tops[i]) next++;
          const below = layout.tops[next];
          expect(layout.tops[i] + 56 + rows * (layout.sizes[i] + 4)).toBeLessThanOrEqual(below + 0.01);
          if (i > 0 && layout.tops[i] === layout.tops[i - 1]) expect(layout.lefts[i]).toBeGreaterThanOrEqual(layout.lefts[i - 1] + layout.widths[i - 1]);
          photos += section.count * layout.sizes[i] ** 2;
        });
        const bands = new Set(layout.tops).size - 1;
        const filled = photos / (width * (layoutHeight(layout) - bands * 56));
        if (layout.columns >= 4) expect(filled).toBeGreaterThan(layout.columns >= 6 ? 0.84 : 0.78);
      }
  });

  it("finds back every photo from its position", () => {
    for (const width of [390, 1440])
      for (const density of densitiesFor(width)) {
        const layout = layoutTimeline(large, width, density, 2, 48);
        for (let offset = 0; offset < layout.total; offset += 997) {
          const position = positionOf(layout, offset);
          const range = visibleRange(layout, position.y + 1, position.y + 2);
          expect(offset).toBeGreaterThanOrEqual(range.first);
          expect(offset).toBeLessThanOrEqual(range.last);
          expect(positionOf(layout, offsetAtY(layout, position.y + 1)).y).toBeLessThanOrEqual(position.y);
        }
      }
  });

  it("covers what is visible, and never past the end", () => {
    const layout = layoutTimeline(days, 302, { columns: 3, group: "day" }, 1, 40);
    expect(visibleRange(layout, 0, 60)).toEqual({ sections: [0], first: 0, last: 2 });
    expect(visibleRange(layout, 0, layout.tops[1] + 45)).toEqual({ sections: [0, 1], first: 0, last: 7 });
    expect(visibleRange(layout, layoutHeight(layout) - 10, layoutHeight(layout) + 500).last).toBe(20);
    expect(visibleRange(layoutTimeline([], 302, { columns: 3, group: "day" }, 1, 40), 0, 500)).toEqual({ sections: [], first: 0, last: -1 });
  });

  it("stays under the height the browsers can position", () => {
    const huge = Array.from({ length: 400 }, (_, i) => ({ date: `${2026 - Math.floor(i / 12)}-${String(12 - (i % 12)).padStart(2, "0")}-01`, count: 2000 }));
    const layout = layoutTimeline(huge, 390, { columns: 2, group: "day" }, 2, 48);
    expect(layoutHeight(layout)).toBeLessThanOrEqual(MAX_HEIGHT);
    expect(layout.columns).toBeGreaterThan(2);
  });

  it("marks each year once", () => {
    const layout = layoutTimeline(days, 302, { columns: 3, group: "day" }, 1, 40);
    expect(yearMarks(layout)).toEqual([
      { year: "2026", y: 0 },
      { year: "2025", y: layout.tops[3] },
    ]);
  });
});

describe("media access keys", () => {
  it("hold the exact timestamp of the index", () => {
    // as answered by /api/medias/timeline : 2025-08-21T11:25:00.000000715Z
    const position = decodeAccessKey("gAAAAGinAgwAAALLBBg9BQS0XQep_-YnS-VTIQ")!;
    expect(new Date(position.seconds * 1000).toISOString()).toBe("2025-08-21T11:25:00.000Z");
    expect(position.nanos).toBe(715);
    expect(position.id).toBe("04183d0504b45d07a9ffe6274be55321");
  });

  it("sort as the photos do, the ones before 1970 included", () => {
    const newer = decodeAccessKey("gAAAAGsyljMNeHyA4pU90RxUVrWblkr8b6xsDg")!;
    const older = decodeAccessKey("gAAAAGinAgwAAALLBBg9BQS0XQep_-YnS-VTIQ")!;
    expect(comparePositions(newer, older)).toBeGreaterThan(0);
    const bytes = new Uint8Array(28);
    new DataView(bytes.buffer).setUint32(0, 0x7fffffff);
    new DataView(bytes.buffer).setUint32(4, 0xffffffff);
    expect(decodeAccessKey(btoa(String.fromCharCode(...bytes)))!.seconds).toBe(-1);
    expect(decodeAccessKey("nonsense")).toBeNull();
  });
});
