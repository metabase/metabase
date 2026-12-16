import { checkNotNull } from "metabase/utils/types";
import * as Lib from "metabase-lib";
import type { AnalysisEvent } from "metabase-lib/analysis";
import { SAMPLE_PROVIDER } from "metabase-lib/test-helpers";
import type { TestFilterSpec } from "metabase-types/api";
import { ORDERS_ID } from "metabase-types/api/mocks/presets";

import {
  addEventConditions,
  addSegmentToEvent,
  getConditionsName,
  getQueryEventDefinition,
} from "./event-definition";
import {
  DISCOUNTED_ORDERS_SEGMENT,
  SEGMENTS_PROVIDER,
  getTableQuery,
} from "./test-utils";

const TABLE_QUERY = getTableQuery(SAMPLE_PROVIDER, ORDERS_ID);

const TOTAL_ABOVE_100: TestFilterSpec = {
  type: "operator",
  operator: ">",
  args: [
    { type: "column", name: "TOTAL" },
    { type: "literal", value: 100 },
  ],
};

const DISCOUNT_BELOW_5: TestFilterSpec = {
  type: "operator",
  operator: "<",
  args: [
    { type: "column", name: "DISCOUNT" },
    { type: "literal", value: 5 },
  ],
};

const getFilteredQuery = (filters: TestFilterSpec[]) =>
  Lib.createTestQuery(SAMPLE_PROVIDER, {
    stages: [{ source: { type: "table", id: ORDERS_ID }, filters }],
  });

const getFilterNames = (query: Lib.Query) =>
  Lib.filters(query, -1).map(
    (filter) => Lib.displayInfo(query, -1, filter).displayName,
  );

describe("getConditionsName", () => {
  it("is empty without conditions", () => {
    expect(getConditionsName(TABLE_QUERY)).toBe("");
  });

  it("names one condition", () => {
    expect(getConditionsName(getFilteredQuery([TOTAL_ABOVE_100]))).toBe(
      "Total is greater than 100",
    );
  });

  it("joins several conditions with and", () => {
    expect(
      getConditionsName(getFilteredQuery([TOTAL_ABOVE_100, DISCOUNT_BELOW_5])),
    ).toBe("Total is greater than 100 and Discount is less than 5");
  });
});

describe("addSegmentToEvent", () => {
  const eventQuery = getTableQuery(SEGMENTS_PROVIDER, ORDERS_ID);
  const getEventNames = (event: AnalysisEvent) =>
    getFilterNames(addEventConditions(eventQuery, event));

  it("makes an event of just the segment, named after it", () => {
    const event = checkNotNull(
      addSegmentToEvent(eventQuery, null, DISCOUNTED_ORDERS_SEGMENT.id),
    );

    expect(event.name).toBeNull();
    expect(getEventNames(event)).toEqual(["Discounted"]);
    expect(getConditionsName(addEventConditions(eventQuery, event))).toBe(
      "Discounted",
    );
  });

  it("adds the segment to an event's conditions, keeping its name", () => {
    const event = getQueryEventDefinition(
      Lib.createTestQuery(SEGMENTS_PROVIDER, {
        stages: [
          {
            source: { type: "table", id: ORDERS_ID },
            filters: [TOTAL_ABOVE_100],
          },
        ],
      }),
      "Big orders",
    );

    const newEvent = checkNotNull(
      addSegmentToEvent(eventQuery, event, DISCOUNTED_ORDERS_SEGMENT.id),
    );

    expect(newEvent.name).toBe("Big orders");
    expect(getEventNames(newEvent)).toEqual([
      "Total is greater than 100",
      "Discounted",
    ]);
  });

  it("is null for a segment the table's metadata doesn't have", () => {
    expect(addSegmentToEvent(eventQuery, null, 999)).toBeNull();
  });
});
