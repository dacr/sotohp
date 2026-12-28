import { describe, expect, it } from "vitest";
import { dragBox, turnBox } from "./box";

const box = { x: 0.1, y: 0.2, width: 0.3, height: 0.4 };
const near = (actual: typeof box, expected: typeof box) => {
  for (const name of ["x", "y", "width", "height"] as const) expect(actual[name]).toBeCloseTo(expected[name]);
};

describe("boxes", () => {
  it("follow a turned photo, and come back", () => {
    near(turnBox(box, 90), { x: 0.4, y: 0.1, width: 0.4, height: 0.3 });
    near(turnBox(box, 180), { x: 0.6, y: 0.4, width: 0.3, height: 0.4 });
    for (const degrees of [0, 90, 180, 270]) near(turnBox(turnBox(box, degrees), 360 - degrees), box);
    near(turnBox(turnBox(box, 90), 90), turnBox(box, 180));
  });

  it("stay in the photo when dragged", () => {
    near(dragBox(box, "move", 5, -5), { x: 0.7, y: 0, width: 0.3, height: 0.4 });
    near(dragBox(box, "se", 9, 9), { x: 0.1, y: 0.2, width: 0.9, height: 0.8 });
    near(dragBox(box, "w", 9, 0), { x: 0.37, y: 0.2, width: 0.03, height: 0.4 });
  });
});
