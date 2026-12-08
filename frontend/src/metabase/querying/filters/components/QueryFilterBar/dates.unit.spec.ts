import { checkNotNull } from "metabase/utils/types";
import * as Lib from "metabase-lib";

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

const getOperatorGroups = (column: Lib.ColumnMetadata) =>
  createQueryAdapter(createQuery())
    .tree(0)
    .operators(toFilterColumn(column, ""));

const getMenuLabels = (column: Lib.ColumnMetadata) =>
  getOperatorGroups(column).map((group) =>
    group.map(({ menuLabel, displayName }) => menuLabel ?? displayName),
  );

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
      const adapter = createQueryAdapter(query).tree(0);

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
  ])("shows a relative filter that %s as opaque", (_case, opts) => {
    const { query, filter } = createQueryWithRelativeDateFilter({
      unit: "day",
      ...opts,
    });

    expect(createQueryAdapter(query).tree(0).toPill(filter).type).toBe(
      "opaque",
    );
  });

  it.each([
    ["is-null", "is empty"],
    ["not-null", "not empty"],
  ] as const)(
    "shows an %s date filter with the unlisted %j operator and writes it back",
    (operator, displayName) => {
      const { query, filter } = createQueryWithExcludeDateFilter({
        operator,
        values: [],
        unit: undefined,
      });
      const adapter = createQueryAdapter(query).tree(0);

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

  it("keeps specific and exclude date filters opaque until they have value pickers", () => {
    const specific = createQueryWithSpecificDateFilter({ operator: "<" });
    const exclude = createQueryWithExcludeDateFilter();

    expect(
      createQueryAdapter(specific.query).tree(0).toPill(specific.filter).type,
    ).toBe("opaque");
    expect(
      createQueryAdapter(exclude.query).tree(0).toPill(exclude.filter).type,
    ).toBe("opaque");
  });

  it("can't build a filter from an operator that needs a picker value yet", () => {
    const query = createQuery();
    const column = findDateTimeColumn(query);
    const [, , [specific]] = getOperatorGroups(column);

    expect(
      createQueryAdapter(query)
        .tree(0)
        .toFilter({
          column: toFilterColumn(column, ""),
          operator: specific,
          values: ["2026-01-05"],
        }),
    ).toBeNull();
  });
});
