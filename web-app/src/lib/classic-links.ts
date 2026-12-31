// The classic interface was at the root before this one : its links and bookmarks open the same thing here.

/** The address of this application for one of the classic interface's, null when it is not one of them. */
export function fromClassic(pathname: string, query: URLSearchParams): string | null {
  const path = pathname.replace(/\/+$/, "") || "/";
  const value = (name: string) => encodeURIComponent(query.get(name) ?? "");
  const media = value("media");
  switch (path) {
    case "/":
      return media ? `/photo/${media}` : null;
    case "/mosaic":
      return media ? `/?photo=${media}` : query.get("ts") ? `/?at=${value("ts")}` : "/";
    case "/similar":
      return media ? `/similar/${media}` : "/";
    case "/events":
      return "/bags";
    case "/owners":
    case "/stores":
      return "/settings";
    case "/persons":
      return query.get("person") ? `/persons/${value("person")}` : query.has("inferred") ? "/persons/to-confirm" : null;
    case "/portfolios":
      return query.get("id") ? `/portfolios/${value("id")}` : null;
    case "/clusters": {
      const faces = query.get("view") === "faces";
      if (query.get("cluster")) return `/clusters/${faces ? "faces" : "photos"}/${value("cluster")}`;
      return faces ? "/clusters?kind=faces" : null;
    }
    default:
      return null;
  }
}
