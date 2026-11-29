import { getHexColor, tryParseColor } from "./color";

describe("tryParseColor", () => {
  it.each(["", "invalid", "#not-a-color"])(
    "returns undefined for %s",
    (value) => {
      expect(tryParseColor(value)).toBeUndefined();
    },
  );

  it("returns a parsed color with its alpha", () => {
    const color = tryParseColor("rgba(10, 20, 30, 0.5)");

    expect(color?.hex()).toBe("#0A141E");
    expect(color?.alpha()).toBe(0.5);
  });
});

describe("getHexColor", () => {
  it("normalizes valid colors", () => {
    expect(getHexColor("rgba(10, 20, 30, 0.5)")).toBe("#0A141E");
  });

  it.each(["", "invalid", "#not-a-color"])(
    "ignores invalid color %s",
    (color) => {
      expect(getHexColor(color)).toBeUndefined();
    },
  );
});
