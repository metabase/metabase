import type { ImageSize } from "metabase-types/api";

import { getImageHeightPx, hasImageUrlProtocol } from "./image";

describe("getImageHeightPx", () => {
  it.each<[ImageSize | undefined, number]>([
    [undefined, 30],
    ["small", 30],
    ["medium", 75],
    ["large", 150],
  ])("should return the height of the %s image size", (imageSize, heightPx) => {
    expect(getImageHeightPx(imageSize)).toBe(heightPx);
  });

  it.each(["huge", "constructor", "toString"])(
    "should return the small height for the unknown image size %s",
    (imageSize) => {
      // Saved settings can hold any string, which the ImageSize type does not model
      expect(getImageHeightPx(imageSize as ImageSize)).toBe(30);
    },
  );
});

describe("hasImageUrlProtocol", () => {
  it.each([
    ["https://example.com/a.png", true],
    ["http://example.com/a.png", true],
    ["ftp://example.com/a.png", false],
    ["javascript:alert(1)", false],
    ["not a url", false],
  ])("should return %s for %s", (url, expected) => {
    expect(hasImageUrlProtocol(url)).toBe(expected);
  });
});
