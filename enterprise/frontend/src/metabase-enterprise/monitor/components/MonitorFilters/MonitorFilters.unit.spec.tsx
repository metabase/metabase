import userEvent from "@testing-library/user-event";
import type { ComponentProps } from "react";

import { setupEnterprisePlugins } from "__support__/enterprise";
import { mockSettings } from "__support__/settings";
import { createMockState } from "__support__/state";
import { renderWithProviders, screen, within } from "__support__/ui";
import { rem } from "metabase/ui";

import { MonitorFilters } from "./MonitorFilters";

type SetupOpts = {
  retentionDays: number | null;
  date?: string | null;
  filters?: Omit<
    ComponentProps<typeof MonitorFilters>,
    "date" | "onDateChange"
  >;
};

function setup({ retentionDays, date = null, filters }: SetupOpts) {
  setupEnterprisePlugins();
  renderWithProviders(
    <MonitorFilters date={date} onDateChange={() => undefined} {...filters} />,
    {
      storeInitialState: createMockState({
        settings: mockSettings({
          "ai-usage-max-retention-days": retentionDays,
        }),
      }),
    },
  );
}

/** The width a select's input renders at: the nearest ancestor that sets one. */
function getRenderedWidth(input: HTMLElement): string | undefined {
  let element: HTMLElement | null = input;
  while (element !== null && element.style.width === "") {
    // eslint-disable-next-line testing-library/no-node-access -- Mantine sets the width on the select's root, which no Testing Library query reaches
    element = element.parentElement;
  }
  return element?.style.width;
}

async function getDropdownLabels() {
  await userEvent.click(screen.getByTestId("monitor-filters-date-select"));
  const dropdown = await screen.findByRole("listbox");
  return within(dropdown)
    .getAllByRole("option")
    .map((el) => el.textContent ?? "");
}

describe("MonitorFilters date dropdown", () => {
  // Retention shortcuts are computed relative to the current date, so freeze the
  // clock to a fixed mid-month date to keep the assertions deterministic. (Without
  // this, e.g. on the 1st of a month following a 30-day month, the "Previous month"
  // shortcut's start lands exactly on the retention cutoff and stays visible.)
  beforeEach(() => {
    jest.useFakeTimers({
      advanceTimers: true,
      now: new Date(2026, 5, 15),
      doNotFake: ["setTimeout"],
    });
  });

  afterEach(() => {
    jest.useRealTimers();
  });

  it("hides shortcuts that go past the configured retention window", async () => {
    setup({ retentionDays: 180 });
    const labels = await getDropdownLabels();
    expect(labels).toEqual(
      expect.arrayContaining([
        "Today",
        "Yesterday",
        "Last 7 days",
        "Last 30 days",
        "Previous month",
        "Previous 3 months",
        "Fixed date range…",
        "Relative date range…",
      ]),
    );
    expect(labels).not.toContain("Previous 12 months");
  });

  it("hides every multi-month shortcut when retention is at the 30-day minimum", async () => {
    setup({ retentionDays: 30 });
    const labels = await getDropdownLabels();
    expect(labels).toEqual(
      expect.arrayContaining([
        "Today",
        "Yesterday",
        "Last 7 days",
        "Last 30 days",
        "Fixed date range…",
        "Relative date range…",
      ]),
    );
    expect(labels).not.toContain("Previous month");
    expect(labels).not.toContain("Previous 3 months");
    expect(labels).not.toContain("Previous 12 months");
  });

  it("shows every shortcut when retention is infinite", async () => {
    setup({ retentionDays: null });
    const labels = await getDropdownLabels();
    expect(labels).toEqual(
      expect.arrayContaining([
        "Today",
        "Yesterday",
        "Last 7 days",
        "Last 30 days",
        "Previous month",
        "Previous 3 months",
        "Previous 12 months",
        "Fixed date range…",
        "Relative date range…",
      ]),
    );
  });

  it("renders the human-readable label for a custom date range value", () => {
    setup({
      retentionDays: 180,
      date: "2026-01-02~2026-03-15",
    });
    const input = screen.getByTestId<HTMLInputElement>(
      "monitor-filters-date-select",
    );
    expect(input.value).toMatch(/January 2, 2026.*March 15, 2026/);
    expect(input.title).toMatch(/January 2, 2026.*March 15, 2026/);
  });

  it("highlights the Fixed date range option when a custom range is active", async () => {
    setup({
      retentionDays: 180,
      date: "2026-01-02~2026-03-15",
    });
    await userEvent.click(screen.getByTestId("monitor-filters-date-select"));
    const dropdown = await screen.findByRole("listbox");
    const fixedOption = within(dropdown).getByRole("option", {
      name: /Fixed date range/,
    });
    expect(fixedOption).toHaveAttribute("aria-selected", "true");
  });

  it("highlights the relative date range option with a custom relative range value", async () => {
    setup({ retentionDays: 180, date: "past5days~" });
    await userEvent.click(screen.getByTestId("monitor-filters-date-select"));
    const dropdown = await screen.findByRole("listbox");
    const relativeOption = within(dropdown).getByRole("option", {
      name: /Relative date range/,
    });
    expect(relativeOption).toHaveAttribute("aria-selected", "true");
  });

  it("reuses the current specific range when reopening the fixed picker", async () => {
    setup({ retentionDays: 180, date: "2026-01-02~2026-03-15" });
    await userEvent.click(screen.getByTestId("monitor-filters-date-select"));
    await userEvent.click(
      await screen.findByRole("option", { name: /Fixed date range/ }),
    );
    expect(await screen.findByLabelText("Start date")).toHaveValue(
      "January 2, 2026",
    );
    expect(screen.getByLabelText("End date")).toHaveValue("March 15, 2026");
  });
});

describe("MonitorFilters selects", () => {
  it("shows only the filters a page passes", () => {
    setup({
      retentionDays: null,
      filters: {
        groupFilter: {
          value: null,
          options: [{ value: "1", label: "All groups" }],
          noFilterValue: "1",
          onChange: () => undefined,
        },
      },
    });

    expect(screen.getByTestId("monitor-filters-group-select")).toHaveValue(
      "All groups",
    );
    expect(
      screen.queryByTestId("monitor-filters-user-select"),
    ).not.toBeInTheDocument();
    expect(
      screen.queryByTestId("monitor-filters-tenant-select"),
    ).not.toBeInTheDocument();
  });

  it("names the tenant, group and user selects for assistive technology", () => {
    const filter = {
      value: null,
      options: [{ value: "1", label: "Option" }],
      onChange: () => undefined,
    };
    setup({
      retentionDays: null,
      filters: {
        tenantFilter: filter,
        groupFilter: {
          ...filter,
          options: [{ value: "1", label: "All groups" }],
          noFilterValue: "1",
        },
        userFilter: filter,
      },
    });

    expect(screen.getByRole("combobox", { name: "Tenant" })).toHaveValue(
      "All tenants",
    );
    expect(screen.getByRole("combobox", { name: "Group" })).toHaveValue(
      "All groups",
    );
    expect(screen.getByRole("combobox", { name: "User" })).toHaveValue(
      "All users",
    );
  });

  it("sizes every select to the width a page passes", () => {
    const filter = {
      value: null,
      options: [{ value: "1", label: "Option" }],
      onChange: () => undefined,
    };
    setup({
      retentionDays: null,
      filters: {
        filterWidth: 160,
        tenantFilter: filter,
        groupFilter: { ...filter, noFilterValue: "1" },
        userFilter: filter,
      },
    });

    ["tenant", "group", "user", "date"].forEach((name) => {
      expect(
        getRenderedWidth(screen.getByTestId(`monitor-filters-${name}-select`)),
      ).toBe(rem(160));
    });
  });
});
