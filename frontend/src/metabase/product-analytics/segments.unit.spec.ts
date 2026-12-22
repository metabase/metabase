import { checkNotNull } from "metabase/utils/types";
import * as Lib from "metabase-lib";
import { ORDERS_ID } from "metabase-types/api/mocks/presets";

import { addSegmentItemFilter } from "./segments";
import {
  DISCOUNTED_ORDERS_SEGMENT,
  SEGMENTS_PROVIDER,
  getFilterNames,
  getTableQuery,
} from "./test-utils";

describe("addSegmentItemFilter", () => {
  it("filters the query by the segment, after its other filters", () => {
    const query = Lib.createTestQuery(SEGMENTS_PROVIDER, {
      stages: [
        {
          source: { type: "table", id: ORDERS_ID },
          filters: [
            {
              type: "operator",
              operator: ">",
              args: [
                { type: "column", name: "TOTAL" },
                { type: "literal", value: 100 },
              ],
            },
          ],
        },
      ],
    });

    const newQuery = checkNotNull(
      addSegmentItemFilter(query, {
        type: "segment",
        segmentId: DISCOUNTED_ORDERS_SEGMENT.id,
      }),
    );

    expect(getFilterNames(newQuery)).toEqual([
      "Total is greater than 100",
      "Discounted",
    ]);
  });

  it("is null for a segment the table's metadata doesn't have", () => {
    expect(
      addSegmentItemFilter(getTableQuery(SEGMENTS_PROVIDER, ORDERS_ID), {
        type: "segment",
        segmentId: 999,
      }),
    ).toBeNull();
  });
});
