import type { IconName } from "metabase-types/api";

import type { DraftPick } from "../../editor";
import type { ColumnGroup, ColumnItem } from "../../types";

import type { SuggestionGroup } from "./SuggestionList/utils";
import { getColumnSuggestions } from "./columns";

const ICON: IconName = "string";

const item = (label: string): ColumnItem<string> => ({
  type: "column",
  column: { key: label, value: label, label, icon: ICON },
});

const ORDERS: ColumnGroup<string> = {
  header: { label: "Orders", icon: "table" },
  sections: [
    { items: [item("ID"), item("Total")] },
    { label: "Dates", items: [item("Created At"), item("Created")] },
  ],
};

const PEOPLE: ColumnGroup<string> = {
  header: { label: "People", icon: "table" },
  sections: [{ items: [item("Name"), item("Email")] }],
};

const describeGroups = (groups: SuggestionGroup<DraftPick<string>>[]) =>
  groups.flatMap((group) => [
    ...(group.header ? [`group ${group.header.label}`] : []),
    ...group.rows.map((row) =>
      row.type === "label" ? `label ${row.label}` : row.label,
    ),
  ]);

describe("getColumnSuggestions", () => {
  it("lists groups, section labels and columns", () => {
    expect(
      describeGroups(getColumnSuggestions([ORDERS, PEOPLE], "").groups),
    ).toEqual([
      "group Orders",
      "ID",
      "Total",
      "label Dates",
      "Created At",
      "Created",
      "group People",
      "Name",
      "Email",
    ]);
  });

  it("keeps only the matches in their order", () => {
    expect(
      describeGroups(getColumnSuggestions([ORDERS, PEOPLE], "a").groups),
    ).toEqual([
      "group Orders",
      "Total",
      "label Dates",
      "Created At",
      "Created",
      "group People",
      "Name",
      "Email",
    ]);
  });

  it.each<[string, string[]]>([
    ["mail", ["group People", "Email"]],
    ["total", ["group Orders", "Total"]],
  ])(
    "drops groups and section labels without matches for %j",
    (query, rows) => {
      expect(
        describeGroups(getColumnSuggestions([ORDERS, PEOPLE], query).groups),
      ).toEqual(rows);
    },
  );

  it("puts the best match first inside each section and keeps the groups in place", () => {
    const people: ColumnGroup<string> = {
      header: { label: "People", icon: "table" },
      sections: [{ items: [item("Subtotal"), item("Total")] }],
    };
    expect(
      describeGroups(getColumnSuggestions([ORDERS, people], "total").groups),
    ).toEqual(["group Orders", "Total", "group People", "Total", "Subtotal"]);
  });

  it("keeps the keys of the rows when it reorders them", () => {
    const { groups } = getColumnSuggestions([ORDERS], "created");
    expect(groups[0].rows.map((row) => [row.key, row.label])).toEqual([
      ["group:0:1", "Dates"],
      ["group:0:1:1", "Created"],
      ["group:0:1:0", "Created At"],
    ]);
  });

  it.each<[string, string[]]>([
    ["emial", ["group People", "Email"]],
    ["ca", ["group Orders", "label Dates", "Created At"]],
  ])("finds columns by typos and abbreviations for %j", (query, rows) => {
    expect(
      describeGroups(getColumnSuggestions([ORDERS, PEOPLE], query).groups),
    ).toEqual(rows);
  });

  it("finds no typos and abbreviations when a column matches directly", () => {
    const products: ColumnGroup<string> = {
      header: { label: "Products", icon: "table" },
      sections: [{ items: [item("Category")] }],
    };
    expect(
      describeGroups(getColumnSuggestions([ORDERS, products], "cat").groups),
    ).toEqual(["group Products", "Category"]);
    expect(
      describeGroups(getColumnSuggestions([ORDERS], "cat").groups),
    ).toEqual(["group Orders", "label Dates", "Created At", "Created"]);
  });

  it("puts a typed bool op first, in a group without a header", () => {
    const { groups, exact } = getColumnSuggestions([ORDERS], "or");
    const [boolOp] = groups;
    expect(exact).toBeNull();
    expect(boolOp.header).toBeUndefined();
    expect(boolOp.rows).toEqual([
      expect.objectContaining({
        label: "OR",
        value: { type: "boolOp", boolOp: "or" },
      }),
    ]);
  });

  it("lists a group without a header", () => {
    const custom: ColumnGroup<string> = {
      sections: [
        {
          items: [
            {
              type: "externalEditor",
              editor: "custom-expression",
              label: "Custom expression",
              icon: "function",
            },
          ],
        },
      ],
    };

    const {
      groups: [, group],
    } = getColumnSuggestions([PEOPLE, custom], "");

    expect(group.header).toBeUndefined();
    expect(group.rows.map((row) => row.label)).toEqual(["Custom expression"]);
  });

  it("finds an exact column match in a later group", () => {
    const { exact: found } = getColumnSuggestions([ORDERS, PEOPLE], "email");
    expect(found).toEqual(item("Email"));
  });

  it("marks the column of the edited pill as active", () => {
    const { groups } = getColumnSuggestions([ORDERS, PEOPLE], "", {
      key: "Email",
      value: "Email",
      label: "Email",
      icon: ICON,
    });
    const active = groups
      .flatMap((group) => group.rows)
      .filter((row) => row.type === "item" && row.isActive)
      .map((row) => row.label);

    expect(active).toEqual(["Email"]);
  });

  it("gives groups with the same header different keys", () => {
    const { groups } = getColumnSuggestions([PEOPLE, PEOPLE], "");
    const keys = groups.flatMap((group) => [
      group.key,
      ...group.rows.map((row) => row.key),
    ]);

    expect(new Set(keys).size).toBe(keys.length);
  });
});
