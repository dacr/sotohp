import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import { lazy, Suspense, useEffect, useRef } from "react";
import { HttpError } from "./lib/api-client";
import { useNewMediasWatch } from "./lib/data";
import { LiveUpdates } from "./lib/live";
import { Link, ScreenRoute, useLiveRoute, type Route } from "./lib/router";
import { SessionProvider } from "./lib/session";
import { Bags } from "./screens/Bags";
import { Clusters, FaceClusterFaces, PhotoCluster } from "./screens/Clusters";
import { Collections } from "./screens/Collections";
import { FacesToConfirm, Person, Persons } from "./screens/Persons";
import { Photos } from "./screens/Photos";
import { Portfolio, Portfolios } from "./screens/Portfolios";
import { Search, Similar } from "./screens/Search";
import { Settings } from "./screens/Settings";
import { Boundary } from "./ui/Boundary";
import { useScrollMemory } from "./ui/hooks";
import { ConfirmHost, Empty, Spinner, ToastHost } from "./ui/kit";
import { Shell } from "./ui/Shell";
import { UnlockDialog } from "./ui/Unlock";
import { Viewer } from "./viewer/Viewer";

// Leaflet comes with it
const MapScreen = lazy(() => import("./screens/Map").then((module) => ({ default: module.MapScreen })));

const queryClient = new QueryClient({
  defaultOptions: {
    queries: {
      // the live updates tell when something changed
      refetchOnWindowFocus: false,
      retry: (count, error) => count < 2 && !(error instanceof HttpError && error.status < 500),
    },
  },
});

function screenOf(path: string) {
  const [, section, first, second] = path.split("/").map((part) => {
    try {
      return decodeURIComponent(part);
    } catch {
      return part;
    }
  });
  switch (section) {
    case "":
      return <Photos />;
    case "search":
      return <Search />;
    case "similar":
      return first ? <Similar key={first} accessKey={first} /> : null;
    case "collections":
      return <Collections />;
    case "map":
      return (
        <Suspense fallback={<Spinner label="Opening the map" />}>
          <MapScreen />
        </Suspense>
      );
    case "persons":
      return !first ? <Persons /> : first === "to-confirm" ? <FacesToConfirm /> : <Person key={first} personId={first} />;
    case "bags":
      return <Bags />;
    case "portfolios":
      return first ? <Portfolio key={first} portfolioId={first} /> : <Portfolios />;
    case "clusters":
      if (!first) return <Clusters />;
      return first === "faces" ? <FaceClusterFaces key={second} clusterId={Number(second)} /> : <PhotoCluster key={second} clusterId={Number(second)} />;
    case "settings":
      return <Settings />;
    default:
      return null;
  }
}

function Screen({ route }: { route: Route }) {
  // Photos changes its own address when asked to go somewhere
  useScrollMemory(route.path === "/" ? "/" : route.url);
  return (
    screenOf(route.path) ?? (
      <Empty icon="search" title="Nothing at this address">
        <Link to="/" className="button primary">
          Open your photos
        </Link>
      </Empty>
    )
  );
}

const HOME: Route = { path: "/", query: new URLSearchParams(), url: "/" };

function Main() {
  const live = useLiveRoute();
  const photo = /^\/photo\/([^/]+)$/.exec(live.path)?.[1];
  // the screen a photo was opened from stays behind it, as it was
  const behind = useRef<Route>(HOME);
  if (!photo) behind.current = live;
  const route = behind.current;
  useNewMediasWatch();

  useEffect(() => {
    document.documentElement.classList.toggle("viewer-open", !!photo);
    return () => document.documentElement.classList.remove("viewer-open");
  }, [photo]);

  return (
    <>
      <ScreenRoute.Provider value={route}>
        <Shell screenUrl={route.url}>
          <Boundary at={route.url}>
            <Screen route={route} />
          </Boundary>
        </Shell>
      </ScreenRoute.Provider>
      {photo && (
        <Boundary at={photo} className="viewer failed">
          <Viewer accessKey={decodeURIComponent(photo)} />
        </Boundary>
      )}
      <LiveUpdates />
      <UnlockDialog />
      <ConfirmHost />
      <ToastHost />
    </>
  );
}

export function App() {
  return (
    <QueryClientProvider client={queryClient}>
      <SessionProvider>
        <Main />
      </SessionProvider>
    </QueryClientProvider>
  );
}
