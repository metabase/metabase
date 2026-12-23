import type { FilterBarTreeAdapter, FilterParts } from "metabase/filter-bar";
import { checkNotNull } from "metabase/utils/types";
import * as Lib from "metabase-lib";
import type { DateFormattingSettings } from "metabase-types/api";

import {
  createQuery,
  createQueryWithExcludeDateFilter,
  createQueryWithRelativeDateFilter,
  createQueryWithSpecificDateFilter,
  findDateColumn,
  findDateTimeColumn,
  findTimeColumn,
} from "../FilterPicker/test-utils";

import { createQueryAdapter } from "./adapter";
import { toFilterColumn } from "./columns";
import { toFilterClause } from "./query-to-trees";

const getOperatorGroups = (column: Lib.ColumnMetadata) => {
  const query = createQuery();
  return createQueryAdapter(query, [0])
    .tree(0)
    .operators(toFilterColumn(query, 0, column, ""));
};

const getMenuLabels = (column: Lib.ColumnMetadata) =>
  getOperatorGroups(column).map((group) =>
    group.map(({ menuLabel, displayName }) => menuLabel ?? displayName),
  );

const DATE = new Date(2020, 1, 15);
const END_DATE = new Date(2020, 2, 1);

const readPill = (
  query: Lib.Query,
  filter: Lib.FilterClause,
  dateFormatting?: DateFormattingSettings,
) => {
  const adapter = createQueryAdapter(query, [0], dateFormatting).tree(0);
  const pill = adapter.toPill(filter);
  return {
    adapter,
    parts: checkNotNull(pill.type === "parts" ? pill.parts : null),
  };
};

const rebuild = (
  adapter: FilterBarTreeAdapter<Lib.FilterClause>,
  parts: FilterParts,
) => checkNotNull(adapter.toFilter(parts));

describe("QueryFilterBar date operators", () => {
  it.each([
    ["date", findDateColumn],
    ["datetime", findDateTimeColumn],
  ])(
    "lists the options of the standard date picker for a %s column",
    (_type, findColumn) => {
      expect(getMenuLabels(findColumn(createQuery()))).toEqual([
        [
          "Today",
          "Yesterday",
          "Previous week",
          "Previous 7 days",
          "Previous 30 days",
        ],
        ["Previous month", "Previous 3 months", "Previous 12 months"],
        ["Fixed date range…", "Relative date range…", "Exclude…"],
      ]);
    },
  );

  it("has no operators for a time column", () => {
    expect(getOperatorGroups(findTimeColumn(createQuery()))).toEqual([]);
  });

  it.each([
    [-30, "previous-30-days", "in previous 30 days"],
    [0, "today", "is today"],
    [-1, "yesterday", "is yesterday"],
  ])(
    "reads a relative filter of %s days as the %s shortcut and writes it back",
    (value, operator, displayName) => {
      const { query, filter } = createQueryWithRelativeDateFilter({
        value,
        unit: "day",
      });
      const adapter = createQueryAdapter(query, [0]).tree(0);

      const pill = adapter.toPill(filter);
      expect(pill).toMatchObject({
        type: "parts",
        parts: { operator: { operator, displayName }, values: [] },
      });

      const nextFilter = checkNotNull(
        pill.type === "parts" ? adapter.toFilter(pill.parts) : null,
      );
      expect(Lib.relativeDateFilterParts(query, 0, nextFilter)).toMatchObject({
        value,
        unit: "day",
        offsetValue: null,
        offsetUnit: null,
      });
    },
  );

  it.each([
    ["isn't a shortcut", { value: -45 }],
    [
      "includes the current day",
      { value: -30, options: { includeCurrent: true } },
    ],
    [
      "has an offset",
      { value: -30, offsetValue: -1, offsetUnit: "month" as const },
    ],
  ])(
    "shows a relative filter that %s with the relative operator and writes it back",
    (_case, opts) => {
      const { query, filter } = createQueryWithRelativeDateFilter({
        unit: "day",
        ...opts,
      });
      const { adapter, parts } = readPill(query, filter);

      expect(parts.operator).toMatchObject({ operator: "relative" });
      expect(parts.values).toEqual([
        expect.objectContaining({ type: "relative", unit: "day", ...opts }),
      ]);
      expect(
        Lib.relativeDateFilterParts(query, 0, rebuild(adapter, parts)),
      ).toMatchObject({ unit: "day", ...opts });
    },
  );

  it.each([
    ["is-null", "empty"],
    ["not-null", "not empty"],
  ] as const)(
    "shows an %s date filter with the unlisted %j operator and writes it back",
    (operator, displayName) => {
      const { query, filter } = createQueryWithExcludeDateFilter({
        operator,
        values: [],
        unit: undefined,
      });
      const adapter = createQueryAdapter(query, [0]).tree(0);

      const pill = adapter.toPill(filter);
      expect(pill).toMatchObject({
        type: "parts",
        parts: { operator: { operator, displayName }, values: [] },
      });

      const nextFilter = checkNotNull(
        pill.type === "parts" ? adapter.toFilter(pill.parts) : null,
      );
      expect(Lib.excludeDateFilterParts(query, 0, nextFilter)).toMatchObject({
        operator,
      });
    },
  );

  it.each([
    ["<", "before", [DATE]],
    [">", "after", [DATE]],
    ["=", "on", [DATE]],
    ["between", "between", [DATE, END_DATE]],
  ] as const)(
    "shows a specific %s filter with the specific operator as %j and writes it back",
    (operator, displayName, dates) => {
      const { query, filter } = createQueryWithSpecificDateFilter({
        operator,
        values: [...dates],
      });
      const { adapter, parts } = readPill(query, filter);

      expect(parts.operator).toMatchObject({
        operator: "specific",
        displayName,
        valueKind: "picker",
      });
      expect(parts.values).toEqual([
        { type: "specific", operator, values: dates, hasTime: false },
      ]);
      expect(
        Lib.specificDateFilterParts(query, 0, rebuild(adapter, parts)),
      ).toMatchObject({ operator, values: dates, hasTime: false });
    },
  );

  const createBucketedFilter = (
    operator: "=" | ">" | "between",
    unit: string,
    dates: string[],
  ) => {
    const query = createQuery();
    const column = findDateTimeColumn(query);
    const bucket = checkNotNull(
      Lib.availableTemporalBuckets(query, 0, column).find(
        (bucket) => Lib.displayInfo(query, 0, bucket).shortName === unit,
      ),
    );
    const filter = toFilterClause(
      query,
      0,
      Lib.expressionClause(operator, [
        Lib.withTemporalBucket(column, bucket),
        ...dates,
      ]),
    );
    return { query, filter };
  };

  it.each([
    ["month", "April 1, 2020 - April 30, 2020"],
    ["quarter", "April 1, 2020 - June 30, 2020"],
    ["year", "January 1, 2020 - December 31, 2020"],
  ])("shows the whole %s of a date in it", (unit, label) => {
    const { query, filter } = createBucketedFilter("=", unit, ["2020-04-01"]);
    const { adapter, parts } = readPill(query, filter);

    expect(parts.operator).toMatchObject({ displayName: "between" });
    expect(adapter.formatValues(parts)).toBe(label);
  });

  it.each([
    ["month", ["2020-04-01", "2020-06-01"], "April 1, 2020 - June 30, 2020"],
    [
      "year",
      ["2020-01-01", "2020-12-31"],
      "January 1, 2020 - December 31, 2020",
    ],
  ])("shows whole periods of a between filter by %s", (unit, dates, label) => {
    const { query, filter } = createBucketedFilter("between", unit, dates);
    const { adapter, parts } = readPill(query, filter);

    expect(parts.operator).toMatchObject({ displayName: "between" });
    expect(adapter.formatValues(parts)).toBe(label);
  });

  it("shows the date of a filter by day", () => {
    const { query, filter } = createBucketedFilter("=", "day", ["2020-04-01"]);
    const { adapter, parts } = readPill(query, filter);

    expect(adapter.formatValues(parts)).toBe("April 1, 2020");
  });

  it("shows a > filter by month as opaque", () => {
    const { query, filter } = createBucketedFilter(">", "month", [
      "2020-04-01",
    ]);

    expect(createQueryAdapter(query, [0]).tree(0).toPill(filter)).toMatchObject(
      { type: "opaque", editor: "filter-picker" },
    );
  });

  it("shows an exclude filter with the exclude operator and writes it back", () => {
    const { query, filter } = createQueryWithExcludeDateFilter({
      values: [1, 2],
      unit: "day-of-week",
    });
    const { adapter, parts } = readPill(query, filter);

    expect(parts.operator).toMatchObject({ operator: "exclude" });
    expect(
      Lib.excludeDateFilterParts(query, 0, rebuild(adapter, parts)),
    ).toMatchObject({ operator: "!=", values: [1, 2], unit: "day-of-week" });
  });

  it("writes the filter of a value the picker switched to another operator", () => {
    const { query, filter } = createQueryWithSpecificDateFilter({
      operator: "<",
      values: [DATE],
    });
    const { adapter, parts } = readPill(query, filter);
    const after = {
      type: "specific",
      operator: ">",
      values: [DATE],
      hasTime: false,
    };

    const nextFilter = rebuild(adapter, { ...parts, values: [after] });

    expect(Lib.specificDateFilterParts(query, 0, nextFilter)).toMatchObject({
      operator: ">",
    });
    expect(adapter.toPill(nextFilter)).toMatchObject({
      parts: { operator: { operator: "specific", displayName: "after" } },
    });
  });

  it.each([
    [
      "a value of another picker",
      [{ type: "relative", value: -45, unit: "day" }],
    ],
    ["no value", []],
    ["a value that isn't a date picker value", ["2026-01-05"]],
  ])("can't build a filter of a picker operator with %s", (_case, values) => {
    const { query, filter } = createQueryWithSpecificDateFilter({
      operator: "<",
      values: [DATE],
    });
    const { adapter, parts } = readPill(query, filter);

    expect(adapter.toFilter({ ...parts, values })).toBeNull();
  });

  it.each([
    [
      "a specific date",
      () =>
        createQueryWithSpecificDateFilter({ operator: "<", values: [DATE] }),
      "February 15, 2020",
    ],
    [
      "a date range",
      () =>
        createQueryWithSpecificDateFilter({
          operator: "between",
          values: [DATE, END_DATE],
        }),
      "February 15, 2020 - March 1, 2020",
    ],
    [
      "a relative range",
      () => createQueryWithRelativeDateFilter({ value: -45, unit: "day" }),
      "Previous 45 days",
    ],
    [
      "a few excluded days",
      () =>
        createQueryWithExcludeDateFilter({
          values: [1, 2],
          unit: "day-of-week",
        }),
      "Monday, Tuesday",
    ],
    [
      "many excluded days",
      () =>
        createQueryWithExcludeDateFilter({
          values: [1, 2, 3],
          unit: "day-of-week",
        }),
      "3 selections",
    ],
  ])("labels the value of %s without its operator", (_case, create, label) => {
    const { query, filter } = create();
    const { adapter, parts } = readPill(query, filter);

    expect(adapter.formatValues(parts)).toBe(label);
  });

  it("labels a date in the instance's date style", () => {
    const { query, filter } = createQueryWithSpecificDateFilter({
      operator: "<",
      values: [DATE],
    });
    const { adapter, parts } = readPill(query, filter, {
      date_style: "M/D/YYYY",
    });

    expect(adapter.formatValues(parts)).toBe("2/15/2020");
  });
});
