import * as Lib from "metabase-lib";
import { createMockDatabase } from "metabase-types/api/mocks";

import { canDatabaseRunAnalysisKind } from "./analysis-kinds";

const COHORTS_FEATURES = Lib.productAnalyticsRequiredFeatures("cohorts");

describe("canDatabaseRunAnalysisKind", () => {
  it("is true for Cohorts on a database with every feature Cohorts needs", () => {
    const database = createMockDatabase({ features: COHORTS_FEATURES });

    expect(canDatabaseRunAnalysisKind(database, "cohorts")).toBe(true);
  });

  it.each(COHORTS_FEATURES)(
    "is false for Cohorts on a database without %s",
    (missingFeature) => {
      const database = createMockDatabase({
        features: COHORTS_FEATURES.filter(
          (feature) => feature !== missingFeature,
        ),
      });

      expect(canDatabaseRunAnalysisKind(database, "cohorts")).toBe(false);
    },
  );

  it("is false for Cohorts on a database whose features aren't known", () => {
    const database = createMockDatabase({ features: undefined });

    expect(canDatabaseRunAnalysisKind(database, "cohorts")).toBe(false);
  });

  it("is true for Habit on a database with no features", () => {
    const database = createMockDatabase({ features: [] });

    expect(canDatabaseRunAnalysisKind(database, "habit")).toBe(true);
  });
});
