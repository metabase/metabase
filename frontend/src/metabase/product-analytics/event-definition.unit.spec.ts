import { checkNotNull } from "metabase/utils/types";
import * as Lib from "metabase-lib";
import type { AnalysisEvent } from "metabase-lib/analysis";
import { SAMPLE_PROVIDER } from "metabase-lib/test-helpers";
import type { TestFilterSpec } from "metabase-types/api";
import { ORDERS_ID, PRODUCTS_ID } from "metabase-types/api/mocks/presets";

import { findReturnedColumn } from "./columns";
import {
  addEventConditions,
  addSegmentItemToEvent,
  getConditionsName,
  getQueryEventDefinition,
} from "./event-definition";
import type { EventNames } from "./event-names";
import { type SegmentItem, addSegmentItemFilter } from "./segments";
import {
  DISCOUNTED_ORDERS_SEGMENT,
  EVENT_NAMES_PROVIDER,
  PRICE_ABOVE_10,
  SEGMENTS_PROVIDER,
  createEventNameFilter,
  createEventNames,
  getFilterNames,
  getTableQuery,
} from "./test-utils";

const DISCOUNTED_ITEM: SegmentItem = {
  type: "segment",
  segmentId: DISCOUNTED_ORDERS_SEGMENT.id,
};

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

describe("getConditionsName", () => {
  it("is empty without conditions", () => {
    expect(getConditionsName(TABLE_QUERY, null)).toBe("");
  });

  it("names one condition", () => {
    expect(getConditionsName(getFilteredQuery([TOTAL_ABOVE_100]), null)).toBe(
      "Total is greater than 100",
    );
  });

  it("joins several conditions with and", () => {
    expect(
      getConditionsName(
        getFilteredQuery([TOTAL_ABOVE_100, DISCOUNT_BELOW_5]),
        null,
      ),
    ).toBe("Total is greater than 100 and Discount is less than 5");
  });

  it("names a segment on a table with event names", () => {
    const eventQuery = getTableQuery(SEGMENTS_PROVIDER, ORDERS_ID);
    const eventNames: EventNames = {
      eventQuery,
      column: checkNotNull(findReturnedColumn(eventQuery, "TOTAL")),
      names: [],
      isLoading: false,
      shouldSearchOnServer: false,
    };
    const query = checkNotNull(
      addSegmentItemFilter(eventQuery, DISCOUNTED_ITEM),
    );

    expect(getConditionsName(query, eventNames)).toBe("Discounted");
  });
});

describe("addSegmentItemToEvent", () => {
  const eventQuery = getTableQuery(SEGMENTS_PROVIDER, ORDERS_ID);
  const getEventNames = (event: AnalysisEvent) =>
    getFilterNames(addEventConditions(eventQuery, event));

  it("makes an event of just the segment, named after it", () => {
    const event = checkNotNull(
      addSegmentItemToEvent(eventQuery, null, DISCOUNTED_ITEM),
    );

    expect(event.name).toBeNull();
    expect(getEventNames(event)).toEqual(["Discounted"]);
    expect(getConditionsName(addEventConditions(eventQuery, event), null)).toBe(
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
      addSegmentItemToEvent(eventQuery, event, DISCOUNTED_ITEM),
    );

    expect(newEvent.name).toBe("Big orders");
    expect(getEventNames(newEvent)).toEqual([
      "Total is greater than 100",
      "Discounted",
    ]);
  });

  it("is null for a segment the table's metadata doesn't have", () => {
    expect(
      addSegmentItemToEvent(eventQuery, null, {
        type: "segment",
        segmentId: 999,
      }),
    ).toBeNull();
  });

  it("adds an event name to the ones the event has, keeping its other conditions", () => {
    const productsQuery = getTableQuery(EVENT_NAMES_PROVIDER, PRODUCTS_ID);
    const { column } = createEventNames(productsQuery, []);
    const event = getQueryEventDefinition(
      Lib.createTestQuery(EVENT_NAMES_PROVIDER, {
        stages: [
          {
            source: { type: "table", id: PRODUCTS_ID },
            filters: [createEventNameFilter("Gadget"), PRICE_ABOVE_10],
          },
        ],
      }),
      null,
    );

    const newEvent = checkNotNull(
      addSegmentItemToEvent(productsQuery, event, {
        type: "event-name",
        column,
        value: "Widget",
      }),
    );

    expect(getFilterNames(addEventConditions(productsQuery, newEvent))).toEqual(
      ["Category is 2 selections", "Price is greater than 10"],
    );
  });
});
