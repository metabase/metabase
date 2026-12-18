import * as LibAnalysis from "metabase-lib/analysis";
import { createMockDatabase } from "metabase-types/api/mocks";

import {
  canDatabaseRunAnalysisKind,
  canDatabaseRunAnyAnalysisKind,
} from "./analysis-kinds";

const COHORTS_FEATURES = LibAnalysis.requiredFeatures("cohorts");
const HABIT_FEATURES = LibAnalysis.requiredFeatures("habit");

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

  it("is true for Habit on a database with the features Habit needs, which are fewer", () => {
    const database = createMockDatabase({ features: HABIT_FEATURES });

    expect(canDatabaseRunAnalysisKind(database, "habit")).toBe(true);
    expect(canDatabaseRunAnalysisKind(database, "cohorts")).toBe(false);
  });

  it("is false for Habit on a database without window functions", () => {
    const database = createMockDatabase({
      features: HABIT_FEATURES.filter(
        (feature) => feature !== "window-functions",
      ),
    });

    expect(canDatabaseRunAnalysisKind(database, "habit")).toBe(false);
  });
});

describe("canDatabaseRunAnyAnalysisKind", () => {
  it("is true when the database can run one kind", () => {
    const database = createMockDatabase({ features: HABIT_FEATURES });

    expect(canDatabaseRunAnyAnalysisKind(database)).toBe(true);
  });

  it("is false when the database can run none", () => {
    const database = createMockDatabase({ features: [] });

    expect(canDatabaseRunAnyAnalysisKind(database)).toBe(false);
  });
});
