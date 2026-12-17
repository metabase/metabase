import userEvent from "@testing-library/user-event";

import {
  mockGetBoundingClientRect,
  renderWithProviders,
  screen,
  within,
} from "__support__/ui";
import {
  Button,
  TestDetailHeader,
  TestDetailPage,
  TestOverviewRun,
  TestRunDetail,
  TestRuns,
  type TestRunsProps,
} from "metabase/ui";

describe("TestDetailPage", () => {
  it("keeps the title action separate from the heading without a toolbar", async () => {
    const onOpen = jest.fn<void, []>();
    renderWithProviders(
      <TestDetailPage density="compact">
        <TestDetailHeader
          title="Orders"
          titleAction={<Button onClick={onOpen}>Open test file</Button>}
        />
      </TestDetailPage>,
    );

    expect(screen.getByRole("heading", { name: "Orders" })).toBeVisible();
    await userEvent.tab();
    expect(
      screen.getByRole("button", { name: "Open test file" }),
    ).toHaveFocus();
    await userEvent.keyboard("{Enter}");
    expect(onOpen).toHaveBeenCalledTimes(1);
  });

  it("moves focus without changing routes until the tab is activated", async () => {
    const navigate = jest.fn<void, []>();
    renderWithProviders(
      <TestDetailPage>
        <TestDetailHeader
          title="Orders"
          navigation={{
            active: "overview",
            overview: { label: "Overview", href: "/test" },
            runs: { label: "Runs", href: "/test/runs", onNavigate: navigate },
          }}
        />
      </TestDetailPage>,
    );
    await userEvent.tab();
    expect(screen.getByRole("tab", { selected: true })).toHaveFocus();
    await userEvent.keyboard("{ArrowRight}");
    const runs = screen.getByRole("tab", { name: "Runs" });
    expect(runs).toHaveFocus();
    expect(runs).toHaveAttribute("href", "/test/runs");
    expect(navigate).not.toHaveBeenCalled();
    await userEvent.keyboard(" ");
    expect(navigate).toHaveBeenCalledTimes(1);
  });

  it("explains why a test cannot run and prevents execution", async () => {
    const onRun = jest.fn<void, []>();
    renderWithProviders(
      <TestOverviewRun
        title="Run this test"
        description="Check orders"
        warning="No write access"
        runAction={{ label: "Run now", onRun, disabled: true }}
      />,
    );
    expect(screen.getByRole("alert")).toHaveTextContent("No write access");
    const button = screen.getByRole("button", { name: "Run now" });
    expect(button).toBeDisabled();
    await userEvent.click(button);
    expect(onRun).not.toHaveBeenCalled();
  });

  it("links a finding to its definition and labels the run metadata", async () => {
    const onNavigate = jest.fn<void, []>();
    renderWithProviders(
      <TestRunDetail
        title="Result"
        infoTitle="Info"
        info={[{ label: "Run by", value: "Ada" }]}
        findings={[
          {
            name: "Orders match",
            status: "Failed",
            failed: true,
            href: "/test#orders",
            onNavigate,
            description: "Extra rows",
          },
        ]}
      />,
    );
    expect(screen.getByRole("region", { name: "Info" })).toHaveTextContent(
      "Ada",
    );
    const finding = within(
      screen.getByRole("region", { name: "Result" }),
    ).getByRole("group", { name: "Orders match" });
    expect(finding).toHaveTextContent("Extra rows");
    await userEvent.click(within(finding).getByRole("link"));
    expect(onNavigate).toHaveBeenCalledTimes(1);
  });
});

describe("TestRuns", () => {
  type SetupOpts = Pick<TestRunsProps, "rows"> & { single?: boolean };
  function setup({ rows, single }: SetupOpts) {
    mockGetBoundingClientRect({ width: 1000, height: 600 });
    const onRun = jest.fn<void, []>();
    const onStatus = jest.fn<void, [string[]]>();
    const onTime = jest.fn<void, [string | undefined]>();
    const time = {
      options: [{ value: "past7days", label: "Past 7 days" }],
      onChange: onTime,
    };
    renderWithProviders(
      <TestRuns
        rows={rows}
        labels={{
          startedAt: "Started at",
          endedAt: "Ended at",
          duration: "Duration",
          status: "Status",
          runBy: "Run by",
          table: "Test runs",
          empty: "No runs yet",
          addFilter: "Add filter",
          updateFilter: "Update filter",
          clearFilter: "Clear filter",
        }}
        filters={{
          startedAt: time,
          endedAt: time,
          status: {
            values: [],
            single,
            options: [
              { value: "failed", label: "Failed" },
              { value: "passed", label: "Passed" },
            ],
            onChange: onStatus,
          },
        }}
        runAction={{ label: "Run now", onRun }}
      />,
    );
    return { onRun, onStatus, onTime };
  }

  it("keeps filters and run controls available when history is empty", async () => {
    const { onRun, onStatus, onTime } = setup({ rows: [] });
    expect(screen.getByText("No runs yet")).toBeVisible();
    await userEvent.click(screen.getByLabelText("Started at"));
    await userEvent.click(await screen.findByText("Past 7 days"));
    expect(onTime).toHaveBeenCalledWith("past7days");
    await userEvent.click(screen.getByLabelText("Status"));
    await userEvent.click(await screen.findByLabelText("Failed"));
    expect(onStatus).not.toHaveBeenCalled();
    await userEvent.click(screen.getByRole("button", { name: "Add filter" }));
    expect(onStatus).toHaveBeenCalledWith(["failed"]);
    await userEvent.click(screen.getByRole("button", { name: "Run now" }));
    expect(onRun).toHaveBeenCalledTimes(1);
  });

  it("sorts runs by time and duration and keeps an unfinished run last", async () => {
    const run = (id: string, startedAtMs: number, durationMs?: number) => ({
      id,
      href: `/runs/${id}`,
      startedAt: id,
      startedAtMs,
      endedAt: durationMs === undefined ? "—" : `${id} end`,
      endedAtMs: durationMs === undefined ? null : startedAtMs + durationMs,
      duration: durationMs === undefined ? "—" : `${durationMs}ms`,
      durationMs,
      status: "Passed",
    });
    setup({
      rows: [run("Dec 9", 900, 5), run("Dec 10", 1000), run("Jan 2", 200, 50)],
    });
    const order = () =>
      screen
        .getAllByRole("row")
        .map((row) => within(row).getAllByRole("gridcell")[0].textContent);
    const sortBy = (name: string) =>
      userEvent.click(
        within(screen.getByRole("treegrid")).getAllByText(name)[0],
      );
    await sortBy("Started at");
    expect(order()).toEqual(["Dec 10", "Dec 9", "Jan 2"]);
    await sortBy("Ended at");
    expect(order()).toEqual(["Dec 9", "Jan 2", "Dec 10"]);
    await sortBy("Ended at");
    expect(order()).toEqual(["Jan 2", "Dec 9", "Dec 10"]);
    await sortBy("Duration");
    expect(order()).toEqual(["Jan 2", "Dec 9", "Dec 10"]);
  });

  it("replaces the selected status for hosts that accept one value", async () => {
    const { onStatus } = setup({ rows: [], single: true });
    await userEvent.click(screen.getByLabelText("Status"));
    await userEvent.click(await screen.findByRole("radio", { name: "Passed" }));
    await userEvent.click(screen.getByRole("radio", { name: "Failed" }));
    await userEvent.click(screen.getByRole("button", { name: "Add filter" }));
    expect(onStatus).toHaveBeenCalledTimes(1);
    expect(onStatus).toHaveBeenCalledWith(["failed"]);
  });

  it("opens the focused run exactly once", async () => {
    const onNavigate = jest.fn<void, []>();
    setup({
      rows: [
        {
          id: 7,
          startedAt: "10:00",
          endedAt: "10:01",
          duration: "1 min",
          status: "Passed",
          runBy: "Ada",
          href: "/runs/7",
          onNavigate,
        },
      ],
    });
    expect(await screen.findByRole("link", { name: /Ada/ })).toHaveAttribute(
      "href",
      "/runs/7",
    );
    screen.getByRole("treegrid", { name: "Test runs" }).focus();
    await userEvent.keyboard("{ArrowDown}{Enter}");
    expect(onNavigate).toHaveBeenCalledTimes(1);
  });
});
