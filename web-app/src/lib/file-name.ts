import type { Media } from "./api-client";
import { mediaTimestamp } from "./media-timestamp";

const EXTENSIONS: Record<string, string> = { "image/jpeg": "jpg", "image/png": "png", "image/heic": "heic", "image/heif": "heif", "image/webp": "webp", "image/gif": "gif", "image/tiff": "tif", "video/mp4": "mp4" };

/** 2024-05-04_10-00-00.jpg, in the time zone of the device as everywhere else in the app. */
export function fileName(media: Media, contentType: string): string {
  const extension = EXTENSIONS[contentType.split(";")[0].trim()] ?? (media.original.kind === 1 ? "mp4" : "jpg");
  const timestamp = mediaTimestamp(media);
  if (!timestamp) return `photo_${media.original.id}.${extension}`;
  const date = new Date(timestamp);
  const two = (n: number) => String(n).padStart(2, "0");
  return `${date.getFullYear()}-${two(date.getMonth() + 1)}-${two(date.getDate())}_${two(date.getHours())}-${two(date.getMinutes())}-${two(date.getSeconds())}.${extension}`;
}
