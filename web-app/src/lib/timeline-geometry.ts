// Where every photo of the collection sits on the page, computed from the number of photos of each day alone : the
// scrollbar, the time scrubber and any jump are exact from the start, whatever the size of the collection, before any
// photo is read. Offsets count the photos newest first.
import type { MediaTimelineDay } from "./api-client";

export interface Density {
  columns: number;
  group: "day" | "month";
}

export interface Section {
  /** 2026-12-20, or 2026-12 when grouped by month */
  key: string;
  /** offset of its first (newest) photo */
  offset: number;
  count: number;
}

/** The arrays have one element per section. */
export interface TimelineLayout {
  sections: Section[];
  /** top of each section, header included, plus the total height as a last element */
  tops: Float64Array;
  /** where it starts from the left, and the width it has : small sections are side by side on wide screens */
  lefts: Float64Array;
  widths: Float64Array;
  /** its tiles : how many in a row, and their side */
  spans: Float64Array;
  sizes: Float64Array;
  /** the tiles in a row, more or less one or two on wide screens */
  columns: number;
  gap: number;
  header: number;
  total: number;
}

/** Between two sections side by side. */
const ASIDE = 28;
/** The narrowest a section gets, for its date to be read. */
const NARROWEST = 170;

// Beyond this height browsers stop positioning elements reliably (Firefox gives up around 17.8 million pixels).
export const MAX_HEIGHT = 15_000_000;

/** The tile size of someone who never chose one. */
export const USUAL_DENSITY = 1;

/** The choices of tile size, from the largest tiles to the smallest, for a page of that width ; `short` : a phone held sideways. */
export function densitiesFor(width: number, short = false): Density[] {
  if (width < 600)
    return [
      { columns: 2, group: "day" },
      { columns: 3, group: "day" },
      { columns: 4, group: "day" },
      { columns: 5, group: "month" },
      { columns: 7, group: "month" },
    ];
  const columns = (target: number) => Math.max(3, Math.round(width / target));
  const [largest, large, usual, small, smallest] = short ? [200, 140, 110, 84, 64] : [300, 190, 140, 100, 64];
  return [
    { columns: columns(largest), group: "day" },
    { columns: columns(large), group: "day" },
    { columns: columns(usual), group: "day" },
    { columns: columns(small), group: "month" },
    { columns: columns(smallest), group: "month" },
  ];
}

export function buildSections(days: MediaTimelineDay[], group: Density["group"]): Section[] {
  const sections: Section[] = [];
  let offset = 0;
  for (const day of days) {
    const key = group === "day" ? day.date : monthOf(day.date);
    const last = sections[sections.length - 1];
    if (last && last.key === key) last.count += day.count;
    else sections.push({ key, offset, count: day.count });
    offset += day.count;
  }
  return sections;
}

export function layoutTimeline(days: MediaTimelineDay[], width: number, density: Density, gap: number, header: number): TimelineLayout {
  const sections = buildSections(days, density.group);
  const total = days.reduce((sum, day) => sum + day.count, 0);
  let columns = density.columns;
  for (;;) {
    const placed = placeSections(sections, width, columns, gap, header);
    if (placed.tops[sections.length] <= MAX_HEIGHT || columns > 60) return { sections, ...placed, columns, gap, header, total };
    columns++;
  }
}

// On phones, and with very large tiles, a strict grid : one section below the other.
const sharing = (width: number, columns: number) => width >= 600 && columns >= 4;
const LARGER = 1.35;
const SMALLER = 0.8;
const MOST_ROWS = 4;

interface Band {
  sections: number;
  /** the tiles in a row of each of them */
  spans: number[];
  size: number;
  score: number;
}

/**
 * On wide screens the sections are gathered in bands, as wide as the page : the sizes of the tiles vary a little from a
 * band to the next, and small days share one, on a few rows, so that hardly any space is left empty.
 */
function placeSections(sections: Section[], width: number, columns: number, gap: number, header: number) {
  const tops = new Float64Array(sections.length + 1);
  const lefts = new Float64Array(sections.length);
  const widths = new Float64Array(sections.length);
  const spans = new Float64Array(sections.length);
  const sizes = new Float64Array(sections.length);
  const usual = Math.max(1, (width - gap * (columns - 1)) / columns);
  let y = 0;
  for (let i = 0; i < sections.length; ) {
    const band = !sharing(width, columns) ? { sections: 1, spans: [columns], size: usual } : bestBand(sections, i, width, columns, usual, gap);
    let x = 0;
    let rows = 1;
    band.spans.forEach((span, place) => {
      const index = i + place;
      const last = place === band.sections - 1;
      const wide = span * (band.size + gap) - gap;
      tops[index] = y;
      lefts[index] = x;
      widths[index] = last ? width - x : wide;
      spans[index] = span;
      sizes[index] = band.size;
      rows = Math.max(rows, Math.ceil(sections[index].count / span));
      x += wide + ASIDE;
    });
    y += header + rows * (band.size + gap);
    i += band.sections;
  }
  tops[sections.length] = y;
  return { tops, lefts, widths, spans, sizes };
}

/** What fills the page best from a section on : alone, or with the next ones beside it. */
function bestBand(sections: Section[], start: number, width: number, columns: number, usual: number, gap: number): Band {
  const count = sections[start].count;
  const least = Math.ceil((NARROWEST + gap) / (usual + gap));
  const fewest = Math.ceil(columns / LARGER);
  const most = Math.floor(columns / SMALLER);
  // the side of the tiles once so many of them, in so many sections, take the whole width
  const sizeOf = (tiles: number, among: number) => (width - (among - 1) * ASIDE - (tiles - among) * gap) / tiles;
  const change = (size: number) => 0.2 * Math.abs(size / usual - 1);

  let best: Band;
  if (count < fewest) best = { sections: 1, spans: [Math.max(least, count)], size: usual * 1.15, score: count / columns };
  else {
    best = { sections: 1, spans: [columns], size: usual, score: 0 };
    for (let tiles = fewest; tiles <= most; tiles++) {
      const size = sizeOf(tiles, 1);
      const score = count / (Math.ceil(count / tiles) * tiles) - change(size);
      if (score > best.score) best = { sections: 1, spans: [tiles], size, score };
    }
  }

  for (let rows = 1; rows <= MOST_ROWS; rows++) {
    const spans: number[] = [];
    let tiles = 0;
    let photos = 0;
    for (let i = start; i < sections.length; i++) {
      const span = Math.max(least, Math.ceil(sections[i].count / rows));
      if (tiles + span > most) break;
      spans.push(span);
      tiles += span;
      photos += sections[i].count;
      if (spans.length === 1) continue;
      const exact = sizeOf(tiles, spans.length);
      if (exact < usual * SMALLER) break;
      const size = Math.min(exact, usual * LARGER);
      const score = (photos / (rows * tiles)) * (size / exact) - change(size) - 0.03 * (rows - 1);
      if (score > best.score) best = { sections: spans.length, spans: [...spans], size, score };
    }
  }
  return best;
}

export const layoutHeight = (layout: TimelineLayout): number => layout.tops[layout.sections.length];

/** The last index whose value is lower than or equal to `value` (`at` ascending), 0 at least. */
function lastAtMost(length: number, value: number, at: (index: number) => number): number {
  let low = 0;
  let high = length - 1;
  while (low < high) {
    const middle = (low + high + 1) >> 1;
    if (at(middle) <= value) low = middle;
    else high = middle - 1;
  }
  return low;
}

/** The section at a height of the page, the first one when several are side by side. */
export function sectionAtY(layout: TimelineLayout, y: number): number {
  let index = lastAtMost(layout.sections.length, y, (i) => layout.tops[i]);
  while (index > 0 && layout.tops[index - 1] === layout.tops[index]) index--;
  return index;
}

/** The last of the sections side by side with this one. */
function lastBeside(layout: TimelineLayout, index: number): number {
  let last = index;
  while (last + 1 < layout.sections.length && layout.tops[last + 1] === layout.tops[index]) last++;
  return last;
}

export function sectionOfOffset(layout: TimelineLayout, offset: number): number {
  return lastAtMost(layout.sections.length, offset, (i) => layout.sections[i].offset);
}

export interface TilePosition {
  offset: number;
  x: number;
  y: number;
  size: number;
}

export function positionOf(layout: TimelineLayout, offset: number): TilePosition {
  const index = sectionOfOffset(layout, offset);
  const place = offset - layout.sections[index].offset;
  const size = layout.sizes[index];
  const span = layout.spans[index];
  return {
    offset,
    x: layout.lefts[index] + (place % span) * (size + layout.gap),
    y: layout.tops[index] + layout.header + Math.floor(place / span) * (size + layout.gap),
    size,
  };
}

/** The photo at a height of the page : the first one of the row there. */
export function offsetAtY(layout: TimelineLayout, y: number): number {
  if (layout.sections.length === 0) return 0;
  const index = sectionAtY(layout, Math.max(0, y));
  const section = layout.sections[index];
  const row = Math.max(0, Math.floor((y - layout.tops[index] - layout.header) / (layout.sizes[index] + layout.gap)));
  return section.offset + Math.min(section.count - 1, row * layout.spans[index]);
}

export interface VisibleRange {
  sections: number[];
  /** the rows of tiles, whole ones, [first, last] offsets, both included, empty when last < first */
  first: number;
  last: number;
}

export function visibleRange(layout: TimelineLayout, top: number, bottom: number): VisibleRange {
  if (layout.sections.length === 0) return { sections: [], first: 0, last: -1 };
  const from = sectionAtY(layout, Math.max(0, top));
  const below = sectionAtY(layout, Math.max(0, bottom));
  const to = lastBeside(layout, below);
  const sections: number[] = [];
  for (let i = from; i <= to; i++) sections.push(i);
  const end = layout.sections[to];
  const endOffset = end.offset + end.count - 1;
  // the sections side by side come whole, they only have a few rows
  const shared = lastBeside(layout, from) > from;
  return {
    sections,
    first: shared ? layout.sections[from].offset : offsetAtY(layout, Math.max(0, top)),
    last: to > below ? endOffset : Math.min(endOffset, offsetAtY(layout, Math.max(0, bottom)) + layout.spans[to] - 1),
  };
}

export interface YearMark {
  year: string;
  /** top of the first section of that year */
  y: number;
}

/** The years, each at the height of its newest photo. */
export function yearMarks(layout: TimelineLayout): YearMark[] {
  const marks: YearMark[] = [];
  layout.sections.forEach((section, i) => {
    const year = yearOf(section.key);
    if (marks.length === 0 || marks[marks.length - 1].year !== year) marks.push({ year, y: layout.tops[i] });
  });
  return marks;
}

/** The month of a section key, whether it is a day or a month already. */
export function monthOf(key: string): string {
  return key.replace(/^([+-]?\d+-\d\d)-\d\d$/, "$1");
}

/** The year of a section key, the sign of the years before our era kept. */
export function yearOf(key: string): string {
  return /^([+-]?\d+)/.exec(key)?.[1] ?? key;
}
