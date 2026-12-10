import * as Lib from "metabase-lib";
import { SAMPLE_PROVIDER } from "metabase-lib/test-helpers";
import { ORDERS_ID } from "metabase-types/api/mocks/presets";

import { getColumnParts } from "./utils";

const CUSTOM_COLUMN_NAME = "upper(Product → Title)";

function setup(label: string, matches?: [number, number][]) {
  const query = Lib.createTestQuery(SAMPLE_PROVIDER, {
    stages: [
      {
        source: { type: "table", id: ORDERS_ID },
        expressions: [
          {
            name: CUSTOM_COLUMN_NAME,
            value: { type: "literal", value: "text" },
          },
        ],
      },
    ],
  });
  const column = Lib.expressionableColumns(query, 0).find(
    (column) => Lib.displayInfo(query, 0, column).longDisplayName === label,
  );
  expect(column).toBeDefined();
  if (column == null) {
    return null;
  }
  return getColumnParts(
    query,
    0,
    { label, displayLabel: label, icon: "string", column, matches },
    column,
  );
}

describe("getColumnParts", () => {
  it("should show the table of a column of the source table", () => {
    expect(setup("Created At")).toEqual({
      name: "Created At",
      source: "Orders",
      matches: undefined,
    });
  });

  it("should show the join of a joined column apart from its name, with the matches in the name", () => {
    expect(setup("User → Created At", [[7, 9]])).toEqual({
      name: "Created At",
      source: "User",
      matches: [[0, 2]],
    });
  });

  it("should keep the whole name of a custom column with an arrow in it", () => {
    expect(setup(CUSTOM_COLUMN_NAME)).toMatchObject({
      name: CUSTOM_COLUMN_NAME,
    });
  });
});
