import { COMMON_DATABASE_FEATURES } from "metabase-types/api/mocks";
import { createSampleDatabase } from "metabase-types/api/mocks/presets";

import { hasReference } from "./utils";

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

  it("should not show a reference before the database loads", () => {
    expect(hasReference("lower", undefined, "expression")).toBe(false);
  });
});
