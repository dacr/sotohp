import { describe, expect, it } from "vitest";
import type { Media } from "./api-client";
import { fileName } from "./file-name";

const media = (more: object, kind = 0) => ({ accessKey: "k", original: { id: "42", storeId: "s", kind }, ...more }) as unknown as Media;

describe("the name of a downloaded file", () => {
  it("is the moment the photo was taken", () => {
    const local = new Date(2024, 4, 4, 10, 0, 7).toISOString();
    expect(fileName(media({ shootDateTime: local }), "image/jpeg")).toBe("2024-05-04_10-00-07.jpg");
    expect(fileName(media({ shootDateTime: local }), "image/heic; charset=binary")).toBe("2024-05-04_10-00-07.heic");
  });
  it("falls back on the photo's id, and on what is known of the file", () => {
    expect(fileName(media({}), "image/png")).toBe("photo_42.png");
    expect(fileName(media({}, 1), "application/octet-stream")).toBe("photo_42.mp4");
    expect(fileName(media({}), "")).toBe("photo_42.jpg");
  });
});
