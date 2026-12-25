import { checkNotNull } from "metabase/utils/types";
import * as Lib from "metabase-lib";

import {
  createQuery,
  createQueryWithBooleanFilter,
  findBooleanColumn,
} from "../FilterPicker/test-utils";

import { createQueryAdapter } from "./adapter";
import { toFilterColumn } from "./columns";

const readPill = (query: Lib.Query, filter: Lib.FilterClause) => {
  const adapter = createQueryAdapter(query, [0]).tree(0);
  return { adapter, pill: adapter.toPill(filter) };
};

describe("QueryFilterBar boolean operators", () => {
  it("lists is true and is false, styled as values, instead of a value operator", () => {
    const query = createQuery();
    const column = findBooleanColumn(query);
    const operators = createQueryAdapter(query, [0])
      .tree(0)
      .operators(toFilterColumn(query, 0, column, ""));

    expect(
      operators.map((group) =>
        group.map(({ operator, displayName, valueKind, displayAsValue }) => [
          operator,
          displayName,
          valueKind,
          displayAsValue ?? false,
        ]),
      ),
    ).toEqual([
      [
        ["true", "is true", "none", true],
        ["false", "is false", "none", true],
      ],
      [
        ["is-null", "empty", "none", false],
        ["not-null", "not empty", "none", false],
      ],
    ]);
  });

  it.each<[string, Lib.BooleanFilterParts["operator"], boolean[]]>([
    ["true", "=", [true]],
    ["false", "=", [false]],
    ["is-null", "is-null", []],
    ["not-null", "not-null", []],
  ])(
    "shows the %s operator for a %s %j filter and writes it back",
    (key, operator, values) => {
      const { query, filter } = createQueryWithBooleanFilter({
        operator,
        values,
      });
      const { adapter, pill } = readPill(query, filter);

      expect(pill).toMatchObject({
        type: "parts",
        parts: { operator: { operator: key }, values: [] },
      });

      const nextFilter = checkNotNull(
        pill.type === "parts" ? adapter.toFilter(pill.parts) : null,
      );
      expect(Lib.booleanFilterParts(query, 0, nextFilter)).toMatchObject({
        operator,
        values,
      });
    },
  );

  it("shows a boolean filter it has no operator for as opaque", () => {
    const query = createQuery();
    const column = findBooleanColumn(query);
    const filteredQuery = Lib.filter(
      query,
      0,
      Lib.expressionClause("!=", [column, true]),
    );
    const [filter] = Lib.filters(filteredQuery, 0);
    const { pill } = readPill(filteredQuery, filter);

    expect(pill).toMatchObject({ type: "opaque" });
  });
});
