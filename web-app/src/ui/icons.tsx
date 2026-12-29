// One stroke weight, one grid of 24. A filled shape means "on" (starred, faces shown).
import type { ReactNode, SVGProps } from "react";

const paths = {
  photos: <><rect x="3" y="7" width="14" height="12" rx="2" /><path d="M7 4h11a3 3 0 0 1 3 3v8" /><path d="m3.5 17 4-4 3 3 2-2 4 4" /></>,
  search: <><circle cx="10.5" cy="10.5" r="6.5" /><path d="m15.5 15.5 5 5" /></>,
  collections: <><rect x="3" y="3" width="8" height="8" rx="1.5" /><rect x="13" y="3" width="8" height="8" rx="4" /><rect x="3" y="13" width="8" height="8" rx="1.5" /><rect x="13" y="13" width="8" height="8" rx="1.5" /></>,
  map: <><path d="M12 21s-6.5-6-6.5-11a6.5 6.5 0 0 1 13 0c0 5-6.5 11-6.5 11Z" /><circle cx="12" cy="10" r="2.3" /></>,
  persons: <><circle cx="9" cy="8" r="3.5" /><path d="M2.5 19.5c.6-3.6 3.2-5.5 6.5-5.5s5.9 1.9 6.5 5.5" /><path d="M15.5 4.9a3.3 3.3 0 0 1 0 6.2M18 14.5c1.9.8 3.1 2.5 3.5 5" /></>,
  bags: <><path d="M4 8h16l-1 11.5a1.5 1.5 0 0 1-1.5 1.5h-11A1.5 1.5 0 0 1 5 19.5L4 8Z" /><path d="M8.5 10.5V7a3.5 3.5 0 0 1 7 0v3.5" /></>,
  portfolios: <><path d="M5 4.5A1.5 1.5 0 0 1 6.5 3H19v18H6.5A1.5 1.5 0 0 1 5 19.5v-15Z" /><path d="M9 3v18M12.5 8H16" /></>,
  clusters: <><circle cx="8" cy="8" r="4.5" /><circle cx="16.5" cy="13" r="4" /><circle cx="8.5" cy="17.5" r="3" /></>,
  settings: <><path d="M4 7h9M17 7h3M4 17h3M11 17h9" /><circle cx="15" cy="7" r="2" /><circle cx="9" cy="17" r="2" /></>,
  star: <path d="m12 3.5 2.6 5.4 5.9.8-4.3 4.1 1 5.9L12 16.9l-5.2 2.8 1-5.9L3.5 9.7l5.9-.8L12 3.5Z" />,
  close: <path d="m5.5 5.5 13 13M18.5 5.5l-13 13" />,
  back: <path d="M20 12H4.5M11 5l-7 7 7 7" />,
  left: <path d="m14.5 5-7 7 7 7" />,
  right: <path d="m9.5 5 7 7-7 7" />,
  down: <path d="m5 9.5 7 7 7-7" />,
  more: <><circle cx="12" cy="5" r="1.3" /><circle cx="12" cy="12" r="1.3" /><circle cx="12" cy="19" r="1.3" /></>,
  info: <><circle cx="12" cy="12" r="8.5" /><path d="M12 11v5.5M12 7.7v.1" /></>,
  edit: <path d="M4 20l1-4.5L16 4.5a1.8 1.8 0 0 1 2.6 0l.9.9a1.8 1.8 0 0 1 0 2.6L8.5 19 4 20ZM14 6.5 17.5 10" />,
  add: <path d="M12 4.5v15M4.5 12h15" />,
  // solid, as the star of a starred photo : read at 12 pixels over any photo
  inPortfolio: <path fill="currentColor" stroke="none" fillRule="evenodd" d="M6.5 2.5h1.7v19H6.5a2 2 0 0 1-2-2v-15a2 2 0 0 1 2-2ZM10 2.5h8.5a1 1 0 0 1 1 1v17a1 1 0 0 1-1 1H10v-19Zm2.4 4.4v2.2h4.3V6.9h-4.3Z" />,
  addTo: <><path d="M4 7v11.5A1.5 1.5 0 0 0 5.5 20H17" /><rect x="7.5" y="4" width="13" height="13" rx="1.5" /><path d="M14 7.5v6M11 10.5h6" /></>,
  check: <path d="m4.5 12.5 5 5 10-11" />,
  trash: <path d="M4.5 7h15M9.5 7V4.5h5V7M6.5 7l.8 13h9.4l.8-13M10 11v5.5M14 11v5.5" />,
  download: <path d="M12 4v11M7 10.5l5 5 5-5M4.5 20h15" />,
  rotateLeft: <><path d="M5 5v5h5" /><path d="M5.5 10a7.5 7.5 0 1 1-1 4" /></>,
  rotateRight: <><path d="M19 5v5h-5" /><path d="M18.5 10a7.5 7.5 0 1 0 1 4" /></>,
  play: <path d="M7 4.5v15l12-7.5-12-7.5Z" />,
  pause: <path d="M8 5v14M16 5v14" />,
  face: <><path d="M4 8V5.5A1.5 1.5 0 0 1 5.5 4H8M16 4h2.5A1.5 1.5 0 0 1 20 5.5V8M20 16v2.5a1.5 1.5 0 0 1-1.5 1.5H16M8 20H5.5A1.5 1.5 0 0 1 4 18.5V16" /><path d="M9 9.5v.6M15 9.5v.6M8.8 14.3c1.8 1.8 4.6 1.8 6.4 0" /></>,
  similar: <><rect x="3.5" y="3.5" width="11" height="11" rx="2" /><path d="M9.5 20.5h9a2 2 0 0 0 2-2v-9" /></>,
  lock: <><rect x="5" y="10.5" width="14" height="10" rx="2" /><path d="M8 10.5V7.5a4 4 0 0 1 8 0v3" /></>,
  unlock: <><rect x="5" y="10.5" width="14" height="10" rx="2" /><path d="M8 10.5V7.5a4 4 0 0 1 7.7-1.5" /></>,
  grid: <><rect x="4" y="4" width="7" height="7" rx="1" /><rect x="13" y="4" width="7" height="7" rx="1" /><rect x="4" y="13" width="7" height="7" rx="1" /><rect x="13" y="13" width="7" height="7" rx="1" /></>,
  sort: <path d="M7 5v14M3.5 15.5 7 19l3.5-3.5M13 7h7.5M13 12h5.5M13 17h3.5" />,
  refresh: <><path d="M19.5 5v5h-5" /><path d="M19 10a7.5 7.5 0 1 0 .3 4.5" /></>,
  link: <path d="M10 14a4 4 0 0 0 5.7 0l3-3A4 4 0 0 0 13 5.3l-1 1M14 10a4 4 0 0 0-5.7 0l-3 3a4 4 0 0 0 5.7 5.7l1-1" />,
  copy: <><rect x="8.5" y="8.5" width="12" height="12" rx="2" /><path d="M15.5 5.5a2 2 0 0 0-2-2h-8a2 2 0 0 0-2 2v8a2 2 0 0 0 2 2" /></>,
  calendar: <><rect x="4" y="5.5" width="16" height="15" rx="2" /><path d="M4 10.5h16M8.5 3v4M15.5 3v4" /></>,
  camera: <><path d="M4 8h3.5L9 5.5h6L16.5 8H20a1 1 0 0 1 1 1v9.5a1 1 0 0 1-1 1H4a1 1 0 0 1-1-1V9a1 1 0 0 1 1-1Z" /><circle cx="12" cy="13.5" r="3.5" /></>,
  tag: <><path d="M4 4.5h7.5l8.5 8.5-7 7-9-9V4.5Z" /><circle cx="8.5" cy="8.5" r="1.2" /></>,
  sparkle: <path d="M12 4c.8 4.5 3 6.7 7.5 7.5-4.5.8-6.7 3-7.5 7.5-.8-4.5-3-6.7-7.5-7.5C9 10.7 11.2 8.5 12 4Z" />,
  hide: <><path d="M4 4.5 20 20M9.8 5.7A9.3 9.3 0 0 1 12 5.5c5.5 0 9 6.5 9 6.5a16 16 0 0 1-3 3.7M6.3 7.5A16.5 16.5 0 0 0 3 12s3.5 6.5 9 6.5a9 9 0 0 0 4.3-1.1" /></>,
  show: <><path d="M3 12s3.5-6.5 9-6.5 9 6.5 9 6.5-3.5 6.5-9 6.5S3 12 3 12Z" /><circle cx="12" cy="12" r="2.8" /></>,
  crop: <path d="M7 3v12.5A1.5 1.5 0 0 0 8.5 17H21M3 7h12.5A1.5 1.5 0 0 1 17 8.5V21" />,
  shuffle: <path d="M3.5 7H7c5 0 5 10 10 10h3.5M3.5 17H7c1.5 0 2.6-.9 3.5-2.2M20.5 7H17c-1.5 0-2.6.9-3.5 2.2M18 4.5 20.5 7 18 9.5M18 14.5l2.5 2.5-2.5 2.5" />,
  first: <path d="M5.5 5v14M18.5 5l-8 7 8 7" />,
  last: <path d="M18.5 5v14M5.5 5l8 7-8 7" />,
  fullscreen: <path d="M4 9V4h5M15 4h5v5M20 15v5h-5M9 20H4v-5" />,
  exitFullscreen: <path d="M9 4v5H4M20 9h-5V4M15 20v-5h5M4 15h5v5" />,
  zoomIn: <><circle cx="10.5" cy="10.5" r="6.5" /><path d="m15.5 15.5 5 5M10.5 7.5v6M7.5 10.5h6" /></>,
  zoomOut: <><circle cx="10.5" cy="10.5" r="6.5" /><path d="m15.5 15.5 5 5M7.5 10.5h6" /></>,
  bug: <><path d="M12 3.5 21.5 20h-19L12 3.5Z" /><path d="M12 10v4.5M12 17v.1" /></>,
  id: <path d="M9 4 7 20M17 4l-2 16M4.5 9h16M3.5 15h16" />,
  goto: <path d="M4 12h13M12 6.5l5.5 5.5L12 17.5M20.5 5v14" />,
  user: <><circle cx="12" cy="8" r="4" /><path d="M4.5 20.5c.8-4 3.7-6 7.5-6s6.7 2 7.5 6" /></>,
  drive: <><path d="M4 15 6.5 5h11L20 15" /><rect x="4" y="15" width="16" height="5" rx="1.5" /><path d="M16.5 17.5h.1" /></>,
  stop: <rect x="6" y="6" width="12" height="12" rx="1.5" />,
  computer: <><rect x="3" y="4.5" width="18" height="12" rx="1.5" /><path d="M8.5 20.5h7M12 16.5v4" /></>,
} satisfies Record<string, ReactNode>;

export type IconName = keyof typeof paths;

export function Icon({ name, size = 24, filled, ...rest }: { name: IconName; size?: number; filled?: boolean } & SVGProps<SVGSVGElement>) {
  return (
    <svg viewBox="0 0 24 24" width={size} height={size} fill={filled ? "currentColor" : "none"} stroke="currentColor" strokeWidth={1.7} strokeLinecap="round" strokeLinejoin="round" aria-hidden {...rest}>
      {paths[name]}
    </svg>
  );
}
