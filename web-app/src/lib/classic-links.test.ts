import { describe, expect, it } from "vitest";
import { fromClassic } from "./classic-links";

const moved = (address: string) => {
  const url = new URL(address, "http://sotohp");
  return fromClassic(url.pathname, url.searchParams);
};

describe("the links of the classic interface", () => {
  it("open the same thing", () => {
    expect(moved("/?media=gAAA_b-c")).toBe("/photo/gAAA_b-c");
    expect(moved("/mosaic/")).toBe("/");
    expect(moved("/mosaic/?ts=2026-12-29T19%3A18%3A55Z")).toBe("/?at=2026-12-29T19%3A18%3A55Z");
    expect(moved("/mosaic/?ts=2026-12-29T19%3A18%3A55Z&media=k")).toBe("/?photo=k");
    expect(moved("/similar/?media=k")).toBe("/similar/k");
    expect(moved("/events/")).toBe("/bags");
    expect(moved("/stores/")).toBe("/settings");
    expect(moved("/persons/?person=p1")).toBe("/persons/p1");
    expect(moved("/persons/?inferred=1")).toBe("/persons/to-confirm");
    expect(moved("/portfolios/?id=a/b")).toBe("/portfolios/a%2Fb");
    expect(moved("/clusters/?cluster=0")).toBe("/clusters/photos/0");
    expect(moved("/clusters/?view=faces&cluster=7")).toBe("/clusters/faces/7");
    expect(moved("/clusters/?view=faces")).toBe("/clusters?kind=faces");
  });

  it("leave the addresses of this application alone", () => {
    for (const address of ["/", "/?photo=k", "/?at=2026", "/photo/k", "/search?q=cat", "/map?media=k&lat=1&lon=2", "/persons", "/persons/p1?view=ignored", "/clusters?kind=faces", "/clusters/faces/7", "/bags?q=x"]) expect(moved(address)).toBeNull();
  });
});
