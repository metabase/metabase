import * as Lib from "metabase-lib";
import { DEFAULT_TEST_QUERY, SAMPLE_PROVIDER } from "metabase-lib/test-helpers";

import { getFilterItems } from "./utils";

const STAGE_COUNT = 4;

function createFilteredQuery(query: Lib.Query) {
  return Lib.filter(query, -1, Lib.expressionClause("=", [1, 1]));
}

function createMultiStageFilteredQuery() {
  const stageIndexes = Array.from({ length: STAGE_COUNT }, (_, i) => i);
  return stageIndexes.reduce(
    (query) => Lib.appendStage(createFilteredQuery(query)),
    Lib.createTestQuery(SAMPLE_PROVIDER, DEFAULT_TEST_QUERY),
  );
}

describe("getFilterItems", () => {
  it("should get filters from all query stages", () => {
    const query = createMultiStageFilteredQuery();
    const items = getFilterItems(query);
    expect(items.length).toEqual(STAGE_COUNT);
  });

  it("should number filters within each stage", () => {
    const query = createMultiStageFilteredQuery();
    const items = getFilterItems(query);
    expect(
      items.map(({ stageIndex, filterIndex }) => ({ stageIndex, filterIndex })),
    ).toEqual([
      { stageIndex: 0, filterIndex: 0 },
      { stageIndex: 1, filterIndex: 0 },
      { stageIndex: 2, filterIndex: 0 },
      { stageIndex: 3, filterIndex: 0 },
    ]);
  });
});
