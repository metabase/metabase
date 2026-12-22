import { BADGE_CATEGORY_COLORS } from "./constants";
import { getBadgeCategoryColors } from "./utils";

describe("getBadgeCategoryColors", () => {
  it("gives each distinct value a different color", () => {
    const colors = getBadgeCategoryColors(["sql", "nlq", "internal", "nlq"]);

    expect([...colors.keys()]).toEqual(["internal", "nlq", "sql"]);
    expect(new Set(colors.values()).size).toBe(3);
  });

  it("assigns the same colors regardless of the order of the values", () => {
    const colors = getBadgeCategoryColors(["sql", "nlq", "internal"]);
    const reorderedColors = getBadgeCategoryColors(["internal", "sql", "nlq"]);

    expect(reorderedColors).toEqual(colors);
  });

  it("never uses the success or failure colors", () => {
    const colors = getBadgeCategoryColors(
      Array.from({ length: 12 }, (_, index) => `value-${index}`),
    );

    expect([...colors.values()]).not.toContain("accent1");
    expect([...colors.values()]).not.toContain("accent3");
  });

  it("repeats colors only after every color has been used", () => {
    const values = Array.from(
      { length: BADGE_CATEGORY_COLORS.length + 1 },
      (_, index) => `value-${index}`,
    );
    const colors = [...getBadgeCategoryColors(values).values()];

    expect(new Set(colors.slice(0, -1)).size).toBe(
      BADGE_CATEGORY_COLORS.length,
    );
    expect(colors.at(-1)).toBe(colors[0]);
  });

  it("returns an empty map for no values", () => {
    expect(getBadgeCategoryColors([]).size).toBe(0);
  });
});
