// The arithmetic of the zoom : a photo of a given size, centered in a window, scaled then moved.
export interface Zoom {
  scale: number;
  x: number;
  y: number;
}
export interface Size {
  width: number;
  height: number;
}

export const NO_ZOOM: Zoom = { scale: 1, x: 0, y: 0 };
export const MAX_SCALE = 8;

/** The largest size keeping the proportions within the bounds ; small images are not enlarged past `upscale` times. */
export function fit(image: Size, bounds: Size, upscale = Infinity): Size {
  if (!(image.width > 0) || !(image.height > 0)) return { width: 0, height: 0 };
  const scale = Math.min(bounds.width / image.width, bounds.height / image.height, upscale);
  return { width: image.width * scale, height: image.height * scale };
}

const clamp = (value: number, limit: number) => Math.min(limit, Math.max(-limit, value)) || 0; // never -0

/** Keeps the photo over the window : no more empty space on a side than centered. */
export function bounded(zoom: Zoom, photo: Size, view: Size): Zoom {
  const scale = Math.min(MAX_SCALE, Math.max(1, zoom.scale));
  return {
    scale,
    x: clamp(zoom.x, Math.max(0, (photo.width * scale - view.width) / 2)),
    y: clamp(zoom.y, Math.max(0, (photo.height * scale - view.height) / 2)),
  };
}

/** Scales by a factor, the point given (from the center of the window) staying where it is. */
export function zoomAt(zoom: Zoom, factor: number, point: { x: number; y: number }): Zoom {
  const scale = Math.min(MAX_SCALE * 1.2, Math.max(0.6, zoom.scale * factor));
  const ratio = scale / zoom.scale;
  return { scale, x: point.x - (point.x - zoom.x) * ratio, y: point.y - (point.y - zoom.y) * ratio };
}

/**
 * Whether a reduced image looks soft on `shown` device pixels while the original has more to show, all of them longest
 * sides. A small stretch is not seen, and does not deserve a file of ten megabytes.
 */
export function lacksDetail(shown: number, reduced: number, original: number): boolean {
  return reduced > 0 && shown > reduced * 1.15 && original > reduced * 1.15;
}
