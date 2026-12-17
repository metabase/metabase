import userEvent from "@testing-library/user-event";

import {
  mockGetBoundingClientRect,
  renderWithProviders,
  screen,
  within,
} from "__support__/ui";

import { TestDataCard, type TestDataCardProps, TestDataRows } from "./index";

const DATA = {
  format: "rows",
  columns: [
    { name: "lead", cast_type: "text" },
    { name: "paid", cast_type: "boolean" },
    { name: "total", database_type: "int" },
    { name: "note" },
    { name: "constructor" },
  ],
  rows: [{ total: 0, paid: false, lead: null, note: "" }],
} as const;

type SetupOpts = Partial<TestDataCardProps>;

function setup(props: SetupOpts = {}) {
  mockGetBoundingClientRect({ width: 1000, height: 600 });
  renderWithProviders(
    <TestDataCard
      name="Orders"
      icon="table2"
      description="One row"
      data={DATA}
      rowsLabel="Rows of Orders"
      {...props}
    />,
  );
}

describe("TestDataCard", () => {
  it("shows columns in declared order and distinguishes falsy and absent values", () => {
    setup({ showColumnTypes: true, missingLabel: "Absent" });
    const grid = within(
      screen.getByRole("treegrid", { name: "Rows of Orders" }),
    );
    expect(grid.getByText("boolean")).toBeVisible();
    expect(grid.getByText("int")).toBeVisible();
    expect(
      grid.getAllByRole("gridcell").map((cell) => cell.textContent),
    ).toEqual(["null", "false", "0", '""', "Absent"]);
  });

  it("limits rows and columns before applying host formatting and row labels", () => {
    setup({
      data: { ...DATA, rows: [...DATA.rows, { lead: "hidden" }] },
      preview: { maxRows: 1, maxColumns: 1, truncatedLabel: "See full file" },
      formatValue: (value) => (value === null ? "NULL" : String(value)),
      renderRowLabel: (index) => <span>Finding {index + 1}</span>,
    });
    expect(screen.getByText("See full file")).toBeVisible();
    expect(screen.queryByText("paid")).not.toBeInTheDocument();
    expect(
      screen.getAllByRole("gridcell").map((cell) => cell.textContent),
    ).toEqual(["Finding 1", "NULL"]);
  });

  it("keeps result labels attached to their original rows after sorting", async () => {
    setup({
      data: {
        format: "rows",
        columns: [{ name: "lead" }],
        rows: [{ lead: "Zoe" }, { lead: "Amy" }],
      },
      renderRowLabel: (index) => (index === 0 ? "Unexpected" : "Missing"),
    });
    const header = screen.getByRole("columnheader", { name: "lead" });
    await userEvent.click(header);
    expect(header).toHaveAttribute("aria-sort", "ascending");
    expect(
      screen.getAllByRole("gridcell").map((cell) => cell.textContent),
    ).toEqual(["Missing", "Amy", "Unexpected", "Zoe"]);
  });

  it("keeps the schema visible for an empty result", () => {
    setup({ data: { ...DATA, rows: [] }, emptyLabel: "No orders" });
    expect(screen.getByText("No orders")).toBeVisible();
    expect(screen.getByText("lead")).toBeVisible();
  });

  it("collapses a single card by keyboard without hiding another grid", async () => {
    mockGetBoundingClientRect({ width: 1000, height: 600 });
    renderWithProviders(
      <>
        <TestDataCard
          name="Inputs"
          icon="table2"
          data={DATA}
          description="One row"
          collapsible
          rowsLabel="Input rows"
        />
        <TestDataRows data={DATA} rowsLabel="Expected rows" />
      </>,
    );
    const toggle = screen.getByRole("button", {
      name: /Inputs/,
      expanded: true,
    });
    await userEvent.tab();
    expect(toggle).toHaveFocus();
    await userEvent.keyboard("{Enter}");
    expect(toggle).toHaveAttribute("aria-expanded", "false");
    expect(
      screen.queryByRole("treegrid", { name: "Input rows" }),
    ).not.toBeInTheDocument();
    expect(
      screen.getByRole("treegrid", { name: "Expected rows" }),
    ).toBeVisible();
    await userEvent.keyboard(" ");
    expect(screen.getByRole("treegrid", { name: "Input rows" })).toBeVisible();
  });

  it("keeps a fixture reference in the caption without an empty disclosure", () => {
    setup({
      data: { format: "fixture", fixture_id: "private-id" },
      description: "Shared fixture",
      collapsible: true,
    });
    expect(screen.getByText("Shared fixture")).toBeVisible();
    expect(screen.queryByText("private-id")).not.toBeInTheDocument();
    expect(screen.queryByRole("button")).not.toBeInTheDocument();
  });

  it("preserves raw SQL and the deep-link id when using the host editor", () => {
    setup({
      id: "expectation-orders",
      data: { format: "sql", sql: "select 1" },
      renderSql: (sql) => <code>Editor: {sql}</code>,
    });
    expect(screen.getByLabelText("Orders")).toHaveAttribute(
      "id",
      "expectation-orders",
    );
    expect(screen.getByText("Editor: select 1")).toBeVisible();
  });

  it("displays SQL verbatim and never interprets it as markup", () => {
    const sql = "select '<img src=x>'\n  from orders -- notes";
    setup({ data: { format: "sql", sql } });
    expect(screen.getByRole("code")).toHaveTextContent(sql, {
      normalizeWhitespace: false,
    });
    expect(screen.queryByRole("img")).not.toBeInTheDocument();
  });
});
