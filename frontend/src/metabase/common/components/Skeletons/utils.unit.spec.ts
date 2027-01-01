import { getSkeletonLineWidth, toSkeletonFiller } from "./utils";

describe("getSkeletonLineWidth", () => {
  const LINE_COUNT = 50;
  const lineIndexes = Array.from({ length: LINE_COUNT }, (_, index) => index);

  it("gives every line a width in percent, however many there are", () => {
    lineIndexes.forEach((index) => {
      expect(getSkeletonLineWidth(index)).toMatch(/^\d+%$/);
    });
  });

  it("gives a line the same width every time", () => {
    lineIndexes.forEach((index) => {
      expect(getSkeletonLineWidth(index)).toBe(getSkeletonLineWidth(index));
    });
  });

  it("gives neighboring lines different widths", () => {
    lineIndexes.slice(1).forEach((index) => {
      expect(getSkeletonLineWidth(index)).not.toBe(
        getSkeletonLineWidth(index - 1),
      );
    });
  });
});

describe("toSkeletonFiller", () => {
  it("keeps the length, the case and everything that isn't a letter or digit", () => {
    expect(toSkeletonFiller("Q3 Revenue, by region (2024)!")).toBe(
      "X0 Xxxxxxx, xx xxxxxx (0000)!",
    );
  });

  it("returns an empty string for an empty string", () => {
    expect(toSkeletonFiller("")).toBe("");
  });

  it.each([
    "Orders by Month 2024",
    "Élodie's café №5",
    "Продажи за 2024 год",
    "売上 ２０２４",
    "مبيعات ٢٠٢٤",
    "ΑΒΓ αβγ ½ Ⅷ",
    "user@example.com",
  ])("leaks no letters or digits of %p", (text) => {
    const filler = toSkeletonFiller(text);

    expect(filler).toHaveLength(text.length);
    expect(filler.replace(/[Xx0]/g, "")).not.toMatch(/[\p{L}\p{N}]/u);
  });
});
