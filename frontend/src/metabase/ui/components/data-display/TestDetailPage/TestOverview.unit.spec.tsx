import userEvent from "@testing-library/user-event";

import {
  mockGetBoundingClientRect,
  renderWithProviders,
  screen,
  within,
} from "__support__/ui";
import {
  TestDetailPage,
  TestOverview,
  type TestOverviewProps,
} from "metabase/ui";

const orders = {
  format: "rows",
  table: { schema: "public", name: "orders" },
  columns: [{ name: "id", cast_type: "integer" }],
  rows: [{ id: 1 }],
} as const;

function setup(
  props: Partial<TestOverviewProps> = {},
  density: "regular" | "compact" = "regular",
) {
  mockGetBoundingClientRect({ width: 1000, height: 600 });
  const onRun = jest.fn<void, []>();
  renderWithProviders(
    <TestDetailPage density={density}>
      <TestOverview
        test={{ inputs: [], expectations: [] }}
        runAction={{ onRun }}
        {...props}
      />
    </TestDetailPage>,
  );
  return { onRun };
}

describe("TestOverview", () => {
  it.each(["regular", "compact"] as const)(
    "shows the same sections, typed data, and run actions in %s density",
    async (density) => {
      const onNavigate = jest.fn<void, []>();
      const { onRun } = setup(
        {
          test: {
            description: "Checks the threshold.",
            inputs: [orders],
            expectations: [{ ...orders, type: "equals", name: "Order #1" }],
          },
          lastRun: {
            status: "passed",
            relativeTime: "a minute ago",
            runLink: { href: "/runs/7", onNavigate },
          },
        },
        density,
      );
      expect(
        screen
          .getAllByRole("heading", { level: 4 })
          .map((heading) => heading.textContent),
      ).toEqual(["Description", "Run this test", "Inputs", "Output"]);
      expect(screen.getByText("Checks the threshold.")).toBeVisible();
      expect(screen.getByRole("status")).toHaveTextContent(
        "Last run passed a minute ago.",
      );
      expect(screen.getByText("1 row")).toBeVisible();
      const input = within(
        screen.getByRole("treegrid", { name: "Rows of public.orders" }),
      );
      expect(input.getByText("integer")).toBeVisible();
      expect(screen.getByLabelText("Order #1")).toHaveAttribute(
        "id",
        "expectation-Order%20%231",
      );
      expect(screen.getByText("Must hold exactly these rows")).toBeVisible();
      expect(screen.getByRole("link", { name: "View run" })).toHaveAttribute(
        "href",
        "/runs/7",
      );
      expect(screen.getAllByRole("link")).toHaveLength(1);
      await userEvent.click(screen.getByRole("link", { name: "View run" }));
      expect(onNavigate).toHaveBeenCalledTimes(1);
      await userEvent.click(screen.getByRole("button", { name: "Run now" }));
      expect(onRun).toHaveBeenCalledTimes(1);
    },
  );

  it("links a historical failure to the selected run without calling it the latest", async () => {
    const onNavigate = jest.fn<void, []>();
    setup({
      lastRun: {
        scope: "selected",
        status: "failed",
        relativeTime: "3 hours ago",
        runLink: { href: "/runs/11", onNavigate },
        message: "Order missing",
      },
    });
    expect(screen.getByRole("status")).toHaveTextContent(
      /^Failed 3 hours ago\.$/,
    );
    expect(screen.getByText("Order missing")).toBeVisible();
    const link = screen.getByRole("link", { name: "View run" });
    expect(link).toHaveAttribute("href", "/runs/11");
    await userEvent.click(link);
    expect(onNavigate).toHaveBeenCalledTimes(1);
  });

  it.each([
    "unavailable",
    "missing",
    "refused",
    "forbidden",
    "timeout",
    "passed",
  ] as const)(
    "does not claim a selected %s result is the latest or link without a destination",
    (status) => {
      setup({ lastRun: { status, scope: "selected" } });
      expect(screen.getByRole("status")).not.toHaveTextContent(/last/i);
      expect(screen.queryByRole("link")).not.toBeInTheDocument();
    },
  );

  it("distinguishes unavailable entries, shared fixtures and SQL checks", () => {
    setup({
      test: {
        description: "  ",
        now: "2026-01-01",
        inputs: [
          undefined,
          {
            table: { name: "items" },
            format: "fixture",
            fixture_id: "opaque-id",
          },
        ],
        expectations: [
          undefined,
          { type: "empty", name: "No duplicates", sql: "select 1" },
          { type: "equals", name: "Totals", format: "sql", sql: "select 2" },
        ],
      },
      renderSql: (sql) => <code>{sql}</code>,
    });
    expect(screen.queryByText("Description")).not.toBeInTheDocument();
    expect(
      screen.getByRole("region", { name: "Current time" }),
    ).toHaveTextContent("2026-01-01");
    expect(screen.getByText("Input unavailable")).toBeVisible();
    expect(screen.getByText("Shared fixture")).toBeVisible();
    expect(screen.queryByText(/opaque-id/)).not.toBeInTheDocument();
    expect(screen.getByText("Expectation unavailable")).toBeVisible();
    expect(screen.getByText("This query must return no rows")).toBeVisible();
    expect(
      screen.getByText("Match the rows returned by this query"),
    ).toBeVisible();
    expect(screen.getByText("select 1")).toBeVisible();
    expect(screen.getByText("select 2")).toBeVisible();
  });

  it("does not show history for a test with no runs", () => {
    setup();
    expect(screen.getByText("No input tables")).toBeVisible();
    expect(screen.getByText("No expectations")).toBeVisible();
    expect(screen.getByRole("status")).toHaveTextContent(
      "This test hasn't been run before.",
    );
    expect(screen.queryByRole("link")).not.toBeInTheDocument();
  });

  it.each([
    ["loading", "Loading…"],
    ["unavailable", "No run results available."],
    ["started", "Run in progress…"],
  ] as const)(
    "hides stale results when the status is %s",
    (status, message) => {
      setup({
        test: {},
        lastRun: {
          status,
          message: "Stale result",
          runLink: { href: "/runs/7" },
        },
      });
      expect(screen.getByText("Inputs unavailable")).toBeVisible();
      expect(screen.getByText("Expectations unavailable")).toBeVisible();
      expect(screen.getByRole("status")).toHaveTextContent(message);
      expect(screen.queryByRole("link")).not.toBeInTheDocument();
      expect(screen.queryByText("Stale result")).not.toBeInTheDocument();
    },
  );

  it("expands a large preview in bounded steps", async () => {
    const rows = Array.from({ length: 101 }, (_, id) => ({ id }));
    setup({ test: { inputs: [{ ...orders, rows }] } });
    expect(screen.getByText("101 rows")).toBeVisible();
    await userEvent.click(screen.getByRole("button", { name: "Show more" }));
    expect(screen.getByRole("button", { name: "Show more" })).toBeVisible();
    await userEvent.click(screen.getByRole("button", { name: "Show more" }));
    expect(
      screen.queryByRole("button", { name: "Show more" }),
    ).not.toBeInTheDocument();
  });

  it("defers columns beyond the first twenty until requested", async () => {
    const columns = Array.from({ length: 21 }, (_, i) => ({
      name: `Field ${i + 1}`,
    }));
    setup({ test: { inputs: [{ ...orders, columns }] } });
    expect(screen.getByText("Field 20")).toBeVisible();
    expect(screen.queryByText("Field 21")).not.toBeInTheDocument();
    await userEvent.click(screen.getByRole("button", { name: "Show more" }));
    expect(screen.getByText("Field 21")).toBeVisible();
  });

  it("makes invisible whitespace and decomposed text readable", () => {
    const rows = ["a b", "a  b", "a\u00a0b", "caf\u0065\u0301", "x\u200by"].map(
      (id) => ({ id }),
    );
    setup({ test: { inputs: [{ ...orders, rows }] } });
    expect(
      screen.getAllByRole("gridcell").map((cell) => cell.textContent),
    ).toEqual(["a b", '"a  b"', '"a\\u00a0b"', '"cafe\\u0301"', '"x\\u200by"']);
  });
});
