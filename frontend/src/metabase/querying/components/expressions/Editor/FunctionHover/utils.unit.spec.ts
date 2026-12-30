import { COMMON_DATABASE_FEATURES } from "metabase-types/api/mocks";
import { createSampleDatabase } from "metabase-types/api/mocks/presets";

import { getFunctionAtPos, hasReference } from "./utils";

describe("hasReference", () => {
  const database = createSampleDatabase({ features: COMMON_DATABASE_FEATURES });

  it("should show the reference of a function that the database runs in the mode", () => {
    expect(hasReference("lower", database, "expression")).toBe(true);
  });

  it("should not show the reference of a function that the database can't run", () => {
    expect(hasReference("regex-match-first", database, "expression")).toBe(
      false,
    );
  });

  it("should not show the reference of a function of another mode", () => {
    expect(hasReference("sum", database, "expression")).toBe(false);
  });

  it("should show the reference of Offset only in a summary", () => {
    const offsetDatabase = createSampleDatabase({
      features: [...COMMON_DATABASE_FEATURES, "window-functions/offset"],
    });

    expect(hasReference("offset", offsetDatabase, "aggregation")).toBe(true);
    expect(hasReference("offset", offsetDatabase, "filter")).toBe(false);
    expect(hasReference("offset", offsetDatabase, "expression")).toBe(false);
  });

  it("should not show a reference before the database loads", () => {
    expect(hasReference("lower", undefined, "expression")).toBe(false);
  });
});

describe("getFunctionAtPos", () => {
  const SOURCE = 'lower([Title]) + unknown("x")';

  it("should give the function whose name is at the position, with its range", () => {
    expect(getFunctionAtPos(SOURCE, 2)).toEqual({
      name: "lower",
      from: 0,
      to: 5,
    });
  });

  it.each([
    ["a column", SOURCE.indexOf("Title")],
    ["an unknown function", SOURCE.indexOf("unknown") + 2],
    ["a value inside the arguments", SOURCE.indexOf('"x"') + 1],
  ])("should give no function on %s", (_description, pos) => {
    expect(getFunctionAtPos(SOURCE, pos)).toBeNull();
  });
});
