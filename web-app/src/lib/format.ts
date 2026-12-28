// Dates in the language of the browser, sizes of things in few words.
import type { Media, Place } from "./api-client";
import { mediaTimestamp } from "./media-timestamp";

const cache = new Map<string, Intl.DateTimeFormat>();
function formatter(options: Intl.DateTimeFormatOptions): Intl.DateTimeFormat {
  const key = JSON.stringify(options);
  let found = cache.get(key);
  if (!found) cache.set(key, (found = new Intl.DateTimeFormat(undefined, options)));
  return found;
}

const capitalized = (text: string) => text.charAt(0).toLocaleUpperCase() + text.slice(1);
const thisYear = new Date().getFullYear();

/** A date of the timeline (2026-12-20, or 2026-12 for a whole month), as a local date. */
function sectionDate(key: string): Date {
  const [, year, month, day] = /^([+-]?\d+)-(\d\d)(?:-(\d\d))?$/.exec(key) ?? [];
  const date = new Date(2000, Number(month) - 1, Number(day ?? 1));
  date.setFullYear(Number(year)); // the years below 100 are taken for 19xx by the constructor
  return date;
}

/** "Sunday 20 December", with the year for the past ones ; "December 2026" for a month. */
export function sectionTitle(key: string, short = false): string {
  const date = sectionDate(key);
  if (Number.isNaN(date.getTime())) return key;
  if (/^[+-]?\d+-\d\d$/.test(key)) return short ? shortMonth(key) : monthTitle(key);
  const length = short ? "short" : "long";
  return capitalized(formatter({ weekday: length, day: "numeric", month: length, ...(date.getFullYear() === thisYear ? {} : { year: "numeric" }) }).format(date));
}

export function monthTitle(key: string): string {
  const date = sectionDate(key);
  return Number.isNaN(date.getTime()) ? key : capitalized(formatter({ month: "long", year: "numeric" }).format(date));
}

export function shortMonth(key: string): string {
  const date = sectionDate(key);
  return Number.isNaN(date.getTime()) ? key : capitalized(formatter({ month: "short", year: "numeric" }).format(date));
}

export function dateTime(iso: string | null | undefined, seconds = false): string {
  if (!iso) return "No date";
  const date = new Date(iso);
  if (Number.isNaN(date.getTime())) return "No date";
  return capitalized(formatter({ weekday: "short", day: "numeric", month: "long", year: "numeric", hour: "2-digit", minute: "2-digit", ...(seconds ? { second: "2-digit" } : {}) }).format(date));
}

export function day(iso: string | null | undefined): string {
  if (!iso) return "No date";
  const date = new Date(iso);
  return Number.isNaN(date.getTime()) ? "No date" : formatter({ day: "numeric", month: "long", year: "numeric" }).format(date);
}

/** A birth date : a day, whatever the time zone it is looked at from. */
export function calendarDay(iso: string | null | undefined): string {
  if (!iso) return "";
  const date = new Date(iso);
  return Number.isNaN(date.getTime()) ? "" : formatter({ day: "numeric", month: "long", year: "numeric", timeZone: "UTC" }).format(date);
}

export const count = (n: number) => n.toLocaleString();
export const plural = (n: number, one: string, many = `${one}s`) => `${count(n)} ${n === 1 ? one : many}`;

export function placeName(place: Place | undefined, parts: "short" | "full" = "short"): string {
  if (!place) return "";
  const all = parts === "short" ? [place.town ?? place.subRegion ?? place.region, place.country] : [place.town, place.subRegion, place.region, place.country];
  return [...new Set(all.filter(Boolean))].join(", ");
}

/** The name of a bag is the path of its folder at first : its last part tells the most, without the date shown beside it. */
export function bagTitle(name: string | undefined): string {
  const last = (name ?? "").split("/").filter(Boolean).pop() ?? "";
  return last.replace(/^\d{4}(-\d\d){1,2}[\s_-]+(?=\S)/, "") || last || (name ?? "");
}

export function mediaDate(media: Media | undefined): string {
  return dateTime(mediaTimestamp(media));
}

export interface CameraFacts {
  name?: string;
  facts: string[];
}

export function cameraFacts(media: Media): CameraFacts {
  const { aperture, exposureTime, iso, focalLength, dimension, cameraName } = media.original;
  const facts: string[] = [];
  if (aperture) facts.push(`f/${Number(aperture.toFixed(1))}`);
  if (exposureTime?.numerator) {
    const { numerator, denominator } = exposureTime;
    facts.push(numerator >= denominator ? `${Number((numerator / denominator).toFixed(1))} s` : `1/${Math.round(denominator / numerator)} s`);
  }
  if (iso) facts.push(`ISO ${Math.round(iso)}`);
  if (focalLength) facts.push(`${Number(focalLength.toFixed(1))} mm`);
  if (dimension) facts.push(`${Number(((dimension.width * dimension.height) / 1_000_000).toFixed(1))} MP`, `${dimension.width} × ${dimension.height}`);
  return { name: cameraName, facts };
}
