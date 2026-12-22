import * as Lib from "metabase-lib";
import type {
  FieldValue,
  OpaqueDatasetQuery,
  TestFilterSpec,
} from "metabase-types/api";
import { PRODUCTS_ID } from "metabase-types/api/mocks/presets";

import {
  addEventNameFilter,
  describeQueryEventNames,
  findEventNameColumn,
  formatEventName,
  getEventNames,
  getQueryEventNames,
} from "./event-names";
import {
  EVENT_NAMES_PROVIDER,
  PRICE_ABOVE_10,
  PRODUCTS_EVENT_TABLE,
  createEventNameFilter,
  createEventNames,
  getFilterNames,
  getTableQuery,
} from "./test-utils";

const EVENT_QUERY = getTableQuery(EVENT_NAMES_PROVIDER, PRODUCTS_ID);

const { column: CATEGORY } = createEventNames(EVENT_QUERY, []);

const NOT_GADGET: TestFilterSpec = {
  type: "operator",
  operator: "!=",
  args: [
    { type: "column", name: "CATEGORY" },
    { type: "literal", value: "Gadget" },
  ],
};

const createQuery = (...filters: TestFilterSpec[]) =>
  Lib.createTestQuery(EVENT_NAMES_PROVIDER, {
    stages: [{ source: { type: "table", id: PRODUCTS_ID }, filters }],
  });

/** The query as an API client may write it, whose column refs have no types. */
const withoutColumnTypes = (query: Lib.Query): Lib.Query => {
  const json = JSON.stringify(Lib.toJsQuery(query), (key, value: unknown) =>
    key === "base-type" || key === "effective-type" ? undefined : value,
  );
  expect(json).not.toEqual(JSON.stringify(Lib.toJsQuery(query)));
  // The JSON of a query, without some of its optional keys.
  const jsQuery = JSON.parse(json) as OpaqueDatasetQuery;
  return Lib.fromJsQuery(EVENT_NAMES_PROVIDER, jsQuery);
};

describe("findEventNameColumn", () => {
  const getColumnName = (columnName?: string) => {
    const column = findEventNameColumn(EVENT_QUERY, {
      ...PRODUCTS_EVENT_TABLE,
      event_settings: { "columns.event_name": columnName },
    });
    return column && Lib.displayInfo(EVENT_QUERY, -1, column).name;
  };

  it("is the table's column", () => {
    expect(getColumnName("VENDOR")).toBe("VENDOR");
  });

  it("is undefined without one", () => {
    expect(getColumnName()).toBeUndefined();
  });

  it("is undefined for a column that isn't text", () => {
    expect(getColumnName("PRICE")).toBeUndefined();
  });
});

describe("formatEventName", () => {
  it.each([
    ["signup", "Signup"],
    ["subscription_cancelled", "Subscription cancelled"],
    ["checkout-started", "Checkout started"],
    ["user.signed_up", "User signed up"],
    ["Order Completed", "Order Completed"],
    ["signUp", "signUp"],
    ["$pageview", "$pageview"],
    ["___", "___"],
  ])("shows %s as %s", (value, label) => {
    expect(formatEventName(value)).toBe(label);
  });
});

describe("getEventNames", () => {
  it("prefers the display value an admin gave a name", () => {
    expect(getEventNames([["su_v2", "Signed up"], ["log_in"]])).toEqual([
      { value: "su_v2", label: "Signed up" },
      { value: "log_in", label: "Log in" },
    ]);
  });

  it("labels names that would look the same with their values", () => {
    expect(getEventNames([["sign_up"], ["sign-up"], ["log_in"]])).toEqual([
      { value: "sign_up", label: "sign_up" },
      { value: "sign-up", label: "sign-up" },
      { value: "log_in", label: "Log in" },
    ]);
  });

  it("keeps display values that look the same as other names", () => {
    expect(
      getEventNames([
        ["su_v1", "Signed up"],
        ["su_v2", "Signed up"],
        ["signed_up"],
      ]),
    ).toEqual([
      { value: "su_v1", label: "Signed up" },
      { value: "su_v2", label: "Signed up" },
      { value: "signed_up", label: "signed_up" },
    ]);
  });

  it("labels a name with its value when one of the other names has its label", () => {
    expect(
      getEventNames(
        [["sign-up"], ["log_in"]],
        [{ value: "sign_up", label: "Sign up" }],
      ),
    ).toEqual([
      { value: "sign-up", label: "sign-up" },
      { value: "log_in", label: "Log in" },
    ]);
  });

  it("leaves out values that aren't names", () => {
    const values: FieldValue[] = [[null], [""], ["  "], [5], ["signup"]];

    expect(getEventNames(values)).toEqual([
      { value: "signup", label: "Signup" },
    ]);
  });
});

describe("getQueryEventNames", () => {
  it("gives the names of an is filter on the event name", () => {
    expect(
      getQueryEventNames(
        createQuery(createEventNameFilter("Gadget", "Widget")),
        CATEGORY,
      ),
    ).toEqual(["Gadget", "Widget"]);
  });

  it("reads a filter whose column ref has no types", () => {
    expect(
      getQueryEventNames(
        withoutColumnTypes(createQuery(createEventNameFilter("Gadget"))),
        CATEGORY,
      ),
    ).toEqual(["Gadget"]);
  });

  it.each([
    ["no filters", []],
    ["another filter too", [createEventNameFilter("Gadget"), PRICE_ABOVE_10]],
    ["a filter on another column", [PRICE_ABOVE_10]],
    ["a filter that leaves a name out", [NOT_GADGET]],
  ])("is null with %s", (_name, filters) => {
    expect(getQueryEventNames(createQuery(...filters), CATEGORY)).toBeNull();
  });
});

describe("describeQueryEventNames", () => {
  const eventNames = createEventNames(EVENT_QUERY, [
    ["log_in"],
    ["su_v2", "Signed up"],
  ]);

  it.each([
    [["log_in"], "Log in"],
    [["log_in", "su_v2"], "Log in or Signed up"],
    // One that isn't in the list, like a name added since the last scan.
    [["check_out"], "Check out"],
    [["log_in", "su_v2", "check_out"], null],
  ])("names a query for %j as %s", (values, expected) => {
    expect(
      describeQueryEventNames(
        createQuery(createEventNameFilter(...values)),
        eventNames,
      ),
    ).toBe(expected);
  });
});

describe("addEventNameFilter", () => {
  it("adds a filter after the query's others", () => {
    expect(
      getFilterNames(
        addEventNameFilter(createQuery(PRICE_ABOVE_10), CATEGORY, "Gadget"),
      ),
    ).toEqual(["Price is greater than 10", "Category is Gadget"]);
  });

  it("adds each name to the ones the query keeps, in place", () => {
    const query = createQuery(createEventNameFilter("Gadget"), PRICE_ABOVE_10);

    const newQuery = ["Widget", "Gizmo"].reduce(
      (query, value) => addEventNameFilter(query, CATEGORY, value),
      query,
    );

    expect(getFilterNames(newQuery)).toEqual([
      "Category is 3 selections",
      "Price is greater than 10",
    ]);
    expect(
      getQueryEventNames(
        Lib.removeClause(newQuery, -1, Lib.filters(newQuery, -1)[1]),
        CATEGORY,
      ),
    ).toEqual(["Gadget", "Widget", "Gizmo"]);
  });

  it("changes nothing when the query already keeps the name", () => {
    const query = addEventNameFilter(
      createQuery(createEventNameFilter("Gadget")),
      CATEGORY,
      "Widget",
    );

    expect(addEventNameFilter(query, CATEGORY, "Widget")).toBe(query);
  });

  it("leaves a filter that excludes names as it is", () => {
    expect(
      getFilterNames(
        addEventNameFilter(createQuery(NOT_GADGET), CATEGORY, "Widget"),
      ),
    ).toEqual(["Category is not Gadget", "Category is Widget"]);
  });
});
