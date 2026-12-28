// Leaflet weighs as much as the rest of the app : it is only read when a map shows.
import { lazy, Suspense, type ComponentProps } from "react";
import type { LocationField } from "./LocationField";

const Loaded = lazy(async () => {
  const [{ LocationField: Field }, { default: leaflet }] = await Promise.all([import("./LocationField"), import("leaflet")]);
  return { default: (props: Omit<ComponentProps<typeof LocationField>, "leaflet">) => <Field {...props} leaflet={leaflet} /> };
});

export function LazyLocationField(props: Omit<ComponentProps<typeof LocationField>, "leaflet">) {
  return (
    <Suspense fallback={<div className="field location-field"><span>Location</span><div className="location-map" /></div>}>
      <Loaded {...props} />
    </Suspense>
  );
}
