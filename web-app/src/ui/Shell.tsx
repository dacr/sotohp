// The frame around the screens : a bar at the bottom of a phone, a rail beside the content of a tablet, the same rail
// with every section spelled out on a desktop.
import { useEffect, useRef, type ReactNode } from "react";
import { analysisPercent, processingPercent, syncLabel, syncTone, syncTooltip } from "../lib/sync-status";
import { useSync } from "../lib/data";
import { href, isPlainClick, navigate, useLiveRoute } from "../lib/router";
import { useSession } from "../lib/session";
import { Icon, type IconName } from "./icons";
import { askPin, until, useLockAgain, useWriteLock } from "./Unlock";
import { useNow } from "./hooks";

interface Destination {
  to: string;
  label: string;
  icon: IconName;
  /** the paths of its screens */
  match: RegExp;
  /** shown inside Collections when there is no room for all of them */
  collection?: boolean;
}

export const destinations: Destination[] = [
  { to: "/", label: "Photos", icon: "photos", match: /^\/$/ },
  { to: "/search", label: "Search", icon: "search", match: /^\/search|^\/similar/ },
  { to: "/map", label: "Map", icon: "map", match: /^\/map/, collection: true },
  { to: "/persons", label: "Persons", icon: "persons", match: /^\/persons/, collection: true },
  { to: "/bags", label: "Bags", icon: "bags", match: /^\/bags/, collection: true },
  { to: "/portfolios", label: "Portfolios", icon: "portfolios", match: /^\/portfolios/, collection: true },
  { to: "/clusters", label: "Clusters", icon: "clusters", match: /^\/clusters/, collection: true },
  { to: "/settings", label: "Settings", icon: "settings", match: /^\/settings/ },
];
const collections: Destination = { to: "/collections", label: "Collections", icon: "collections", match: /^\/(collections|map|persons|bags|portfolios|clusters)/ };

// where each section was left : its button leads back there
const lastUrl = new Map<string, string>();

/** The path of the screen behind an open photo. */
export function Shell({ screenUrl, children }: { screenUrl: string; children: ReactNode }) {
  const screenPath = screenUrl.split("?")[0];
  const order = useRef(destinations);

  useEffect(() => {
    const section = destinations.find((destination) => destination.match.test(screenPath));
    if (section) lastUrl.set(section.to, screenUrl);
    if (collections.match.test(screenPath)) lastUrl.set(collections.to, screenUrl);
  }, [screenUrl, screenPath]);

  // Alt+PageUp and Alt+PageDown go through the sections
  useEffect(() => {
    const onKey = (event: KeyboardEvent) => {
      if (!event.altKey || (event.key !== "PageUp" && event.key !== "PageDown")) return;
      event.preventDefault();
      const list = order.current;
      const index = list.findIndex((destination) => destination.match.test(screenPath));
      const next = list[(Math.max(0, index) + (event.key === "PageDown" ? 1 : -1) + list.length) % list.length];
      navigate(lastUrl.get(next.to) ?? next.to);
    };
    window.addEventListener("keydown", onKey);
    return () => window.removeEventListener("keydown", onKey);
  }, [screenPath]);

  const button = (destination: Destination, className: string) => {
    const active = destination.match.test(screenPath);
    const goal = active ? destination.to : (lastUrl.get(destination.to) ?? destination.to);
    return (
      <a
        key={destination.to}
        className={className}
        href={href(goal)}
        aria-current={active ? "page" : undefined}
        onClick={(event) => {
          if (!isPlainClick(event)) return;
          event.preventDefault();
          // the button of the section already shown : back to its first screen, then to its top
          if (screenUrl === goal || (active && screenPath === destination.to)) window.scrollTo({ top: 0, behavior: "smooth" });
          else navigate(goal);
        }}
      >
        <span className="nav-icon">
          <Icon name={destination.icon} />
          {destination.to === "/settings" && <SyncDot />}
        </span>
        <span className="nav-label">{destination.label}</span>
      </a>
    );
  };

  return (
    <div className="shell">
      <nav className="nav" aria-label="Sections">
        <a className="brand" href={href("/")} onClick={(event) => isPlainClick(event) && (event.preventDefault(), navigate("/"))}>
          <img src={href("/favicon.svg")} alt="" width={36} height={36} />
          <span>sotohp</span>
        </a>
        <div className="nav-items">
          {destinations.map((destination) => button(destination, destination.collection ? "nav-item in-collections" : "nav-item"))}
          {button(collections, "nav-item only-narrow")}
        </div>
        <div className="nav-status">
          <SyncStatus />
          <LockStatus />
          <SignOut />
        </div>
      </nav>
      <div className="screen">{children}</div>
    </div>
  );
}

function SyncDot() {
  const { status, unreachable } = useSync();
  const lock = useWriteLock();
  if (unreachable) return <span className="dot bad" />;
  if (status?.running) return <span className="dot busy" />;
  if (status && syncTone(status) === "bad") return <span className="dot bad" />;
  if (lock?.defaultPin) return <span className="dot warn" />;
  return null;
}

/** What the synchronization is doing, or how the last one went ; nothing for the users not allowed to see it. */
export function SyncStatus() {
  const { status, refused, unreachable } = useSync();
  const now = useNow(status?.running ? 1000 : 60_000);
  if (refused || (!status && !unreachable)) return null;
  const percent = status ? (processingPercent(status) ?? analysisPercent(status)) : null;
  const label = unreachable ? "Server unreachable" : syncLabel(status!, now);
  return (
    <a
      className="status-pill"
      href={href("/settings")}
      title={unreachable ? "The server does not answer, asked again every 15 seconds" : syncTooltip(status!, now)}
      onClick={(event) => isPlainClick(event) && (event.preventDefault(), navigate("/settings"))}
    >
      <span className={`dot ${unreachable ? "bad" : syncTone(status!)}`} />
      <span className="status-text">{label}</span>
      {percent !== null && <progress max={100} value={percent} aria-label="Progress" />}
    </a>
  );
}

export function LockStatus() {
  const status = useWriteLock();
  const lockAgain = useLockAgain();
  if (!status?.enabled) return null;
  const title = status.unlocked ? `Modifications allowed until ${until(status.expiresAt)}. Click to lock them.` : "Modifications are locked. Click to enter the PIN code.";
  return (
    <button type="button" className="status-pill" title={title} onClick={status.unlocked ? lockAgain : askPin}>
      <Icon name={status.unlocked ? "unlock" : "lock"} size={18} />
      <span className="status-text">{status.unlocked ? "Modifications allowed" : "Modifications locked"}</span>
      {status.defaultPin && <span className="dot warn" title="The PIN code is still 0000, change it in Settings" />}
    </button>
  );
}

function SignOut() {
  const { authEnabled, username, logout } = useSession();
  if (!authEnabled) return null;
  return (
    <button type="button" className="status-pill" onClick={logout} title={username ? `Signed in as ${username}` : undefined}>
      <Icon name="user" size={18} />
      <span className="status-text">Sign out</span>
    </button>
  );
}

/** The bar at the top of a screen : its title, a way back when it is inside another one, its actions. */
export function TopBar({ title, documentTitle, subtitle, back, actions, children, className }: { title: ReactNode; documentTitle?: string; subtitle?: ReactNode; back?: string; actions?: ReactNode; children?: ReactNode; className?: string }) {
  const { path } = useLiveRoute();
  const name = documentTitle ?? (typeof title === "string" ? title : "");
  useEffect(() => {
    if (name && !path.startsWith("/photo/")) document.title = `${name} - sotohp`;
  }, [name, path]);
  return (
    <header className={`top-bar ${className ?? ""}`}>
      <div className="top-bar-line">
        {back && (
          <a className="icon-button" aria-label="Back" title="Back" href={href(back)} onClick={(event) => isPlainClick(event) && (event.preventDefault(), navigate(back))}>
            <Icon name="back" />
          </a>
        )}
        <h1>
          {title}
          {subtitle && <small>{subtitle}</small>}
        </h1>
        <div className="top-bar-actions">{actions}</div>
      </div>
      {children}
    </header>
  );
}
