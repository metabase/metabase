import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";

import { setupEnterpriseOnlyPlugin } from "__support__/enterprise";
import {
  setupDeleteTestFixtureEndpoint,
  setupDeleteTestFixtureEndpointError,
  setupGetTestFixtureEndpoint,
  setupGetTestFixtureEndpointError,
  setupUpdateTestFixtureEndpoint,
  setupUpdateTestFixtureEndpointError,
} from "__support__/server-mocks";
import { mockSettings } from "__support__/settings";
import { createMockState } from "__support__/state";
import {
  mockGetBoundingClientRect,
  renderWithProviders,
  screen,
  waitFor,
  within,
} from "__support__/ui";
import { reinitialize } from "metabase/plugins";
import { Route } from "metabase/router";
import * as Urls from "metabase/urls";
import type { TestFixture } from "metabase-types/api";
import { createMockTestFixture } from "metabase-types/api/mocks";

import { TestFixturePage } from "./TestFixturePage";

const { trackSimpleEvent } = jest.requireMock<{
  trackSimpleEvent: jest.Mock;
}>("metabase/analytics");

const FIXTURE = createMockTestFixture({
  id: 7,
  name: "Two orders",
  columns: [
    { name: "id", cast_type: "int" },
    { name: "total", cast_type: "decimal(10,2)" },
  ],
  rows: [
    { id: 1, total: 10.5 },
    { id: 2, total: 25 },
  ],
});

const FIXTURE_WITH_BLANKS = createMockTestFixture({
  ...FIXTURE,
  rows: [{ id: 1, total: null, note: "" }],
  columns: [...FIXTURE.columns, { name: "note", cast_type: "text" }],
});

type SetupOpts = {
  fixture?: TestFixture;
  initialRoute?: string;
  isRemoteSyncReadOnly?: boolean;
};

function setup({
  fixture = FIXTURE,
  initialRoute = Urls.dataStudioTestFixture(FIXTURE.id),
  isRemoteSyncReadOnly = false,
}: SetupOpts = {}) {
  mockGetBoundingClientRect({ width: 1000, height: 600 });
  setupGetTestFixtureEndpoint(fixture);
  setupGetTestFixtureEndpointError(99, 404, "Not found.");
  renderWithProviders(
    <>
      <Route
        path="/data-studio/test-fixtures/:fixtureId"
        element={<TestFixturePage />}
      />
      <Route
        path="/data-studio/test-fixtures"
        element={<div>Fixture list</div>}
      />
    </>,
    {
      withRouter: true,
      withUndos: true,
      initialRoute,
      storeInitialState: createMockState({
        settings: mockSettings({
          "remote-sync-enabled": isRemoteSyncReadOnly,
          "remote-sync-type": isRemoteSyncReadOnly ? "read-only" : null,
        }),
      }),
    },
  );
}

async function startEditingTotal() {
  await userEvent.click(await screen.findByRole("button", { name: /Edit/ }));
  await userEvent.click(within(screen.getByRole("grid")).getByText("10.5"));
  return screen.getByRole("textbox", { name: "Row 1, total" });
}

async function openDeleteModal() {
  await userEvent.click(
    await screen.findByRole("button", { name: "Test fixture options" }),
  );
  await userEvent.click(
    await screen.findByRole("menuitem", { name: /Delete/ }),
  );
  return screen.findByRole("dialog");
}

describe("TestFixturePage", () => {
  beforeEach(() => {
    trackSimpleEvent.mockClear();
  });

  it("shows the fixture's columns with their types", async () => {
    setup();

    const grid = await screen.findByRole("grid");
    expect(within(grid).getByText("total")).toBeInTheDocument();
    expect(within(grid).getByText("decimal(10,2)")).toBeInTheDocument();
    expect(screen.getAllByText("Two orders")).toHaveLength(2);
  });

  it("shows the fixture's rows", async () => {
    setup();

    const grid = await screen.findByRole("grid");
    expect(within(grid).getByText("10.5")).toBeInTheDocument();
    expect(within(grid).getByText("25")).toBeInTheDocument();
  });

  it("tells a null apart from empty text", async () => {
    setup({ fixture: FIXTURE_WITH_BLANKS });

    const grid = await screen.findByRole("grid");
    expect(within(grid).getByText("null")).toBeInTheDocument();
    expect(within(grid).getByText('""')).toBeInTheDocument();
  });

  it("says when the fixture has no rows", async () => {
    setup({ fixture: { ...FIXTURE, rows: [] } });

    expect(
      await screen.findByText("This fixture has no rows."),
    ).toBeInTheDocument();
  });

  it("offers the fixture as a CSV or JSON file", async () => {
    setup();

    await userEvent.click(
      await screen.findByRole("button", { name: /Export/ }),
    );
    expect(
      await screen.findByRole("menuitem", { name: "CSV file" }),
    ).toBeInTheDocument();
    expect(
      screen.getByRole("menuitem", { name: "JSON file" }),
    ).toBeInTheDocument();
  });

  it("links back to the fixture list", async () => {
    setup();

    expect(
      await screen.findByRole("link", { name: "Test fixtures" }),
    ).toHaveAttribute("href", "/data-studio/test-fixtures");
  });

  it("shows the error when the fixture cannot be loaded", async () => {
    setup({ initialRoute: Urls.dataStudioTestFixture(99) });

    expect(await screen.findByText("Not found.")).toBeInTheDocument();
  });

  it("says a fixture URL without a numeric id is not found", async () => {
    setup({ initialRoute: "/data-studio/test-fixtures/not-a-number" });

    expect(await screen.findByText("Not found.")).toBeInTheDocument();
    expect(
      fetchMock.callHistory.called("path:/api/ee/test-fixture/not-a-number"),
    ).toBe(false);
  });

  it("saves an edited cell", async () => {
    setupUpdateTestFixtureEndpoint(
      {
        id: FIXTURE.id,
        name: "Two orders",
        columns: FIXTURE.columns,
        rows: [
          { id: 1, total: 12.5 },
          { id: 2, total: 25 },
        ],
      },
      FIXTURE,
    );
    setup();

    const input = await startEditingTotal();
    await userEvent.clear(input);
    await userEvent.type(input, "12.5{enter}");
    await userEvent.click(screen.getByRole("button", { name: "Save" }));

    expect(await screen.findByText("Test fixture updated")).toBeInTheDocument();
    expect(fetchMock.callHistory.called("update-test-fixture")).toBe(true);
    expect(trackSimpleEvent).toHaveBeenCalledTimes(1);
    expect(trackSimpleEvent).toHaveBeenCalledWith({
      event: "data_test_fixture_updated",
      target_id: FIXTURE.id,
      result: "success",
    });
    expect(screen.getByRole("button", { name: /Edit/ })).toBeInTheDocument();
    await waitFor(() =>
      expect(
        fetchMock.callHistory.calls(`path:/api/ee/test-fixture/${FIXTURE.id}`, {
          method: "GET",
        }),
      ).toHaveLength(2),
    );
  });

  it("saves a renamed fixture with its name trimmed", async () => {
    setupUpdateTestFixtureEndpoint(
      {
        id: FIXTURE.id,
        name: "Paid orders",
        columns: FIXTURE.columns,
        rows: FIXTURE.rows,
      },
      FIXTURE,
    );
    setup();

    await userEvent.click(await screen.findByRole("button", { name: /Edit/ }));
    const nameInput = screen.getByDisplayValue("Two orders");
    await userEvent.clear(nameInput);
    await userEvent.type(nameInput, "  Paid orders  ");
    await userEvent.tab();
    await userEvent.click(screen.getByRole("button", { name: "Save" }));

    expect(await screen.findByText("Test fixture updated")).toBeInTheDocument();
    expect(fetchMock.callHistory.called("update-test-fixture")).toBe(true);
  });

  it("keeps the edits and shows why a save failed", async () => {
    setupUpdateTestFixtureEndpointError(FIXTURE.id, "Column types are wrong.");
    setup();

    const input = await startEditingTotal();
    await userEvent.clear(input);
    await userEvent.type(input, "12.5{enter}");
    await userEvent.click(screen.getByRole("button", { name: "Save" }));

    expect(
      await screen.findByText("Column types are wrong."),
    ).toBeInTheDocument();
    expect(
      within(screen.getByRole("grid")).getByText("12.5"),
    ).toBeInTheDocument();
    expect(trackSimpleEvent).toHaveBeenCalledTimes(1);
    expect(trackSimpleEvent).toHaveBeenCalledWith({
      event: "data_test_fixture_updated",
      target_id: FIXTURE.id,
      result: "failure",
    });
  });

  it("asks before leaving with unsaved edits", async () => {
    setup();

    await userEvent.clear(await startEditingTotal());
    await userEvent.tab();
    await userEvent.click(screen.getByRole("link", { name: "Test fixtures" }));

    expect(
      await screen.findByText("Discard your changes?"),
    ).toBeInTheDocument();
    expect(screen.queryByText("Fixture list")).not.toBeInTheDocument();
  });

  it("leaves without asking when nothing was edited", async () => {
    setup();

    await userEvent.click(await screen.findByRole("button", { name: /Edit/ }));
    await userEvent.click(screen.getByRole("link", { name: "Test fixtures" }));

    expect(await screen.findByText("Fixture list")).toBeInTheDocument();
  });

  it("drops the edits on cancel", async () => {
    setupUpdateTestFixtureEndpoint(
      {
        id: FIXTURE.id,
        name: FIXTURE.name,
        columns: FIXTURE.columns,
        rows: FIXTURE.rows,
      },
      FIXTURE,
    );
    setup();

    await userEvent.clear(await startEditingTotal());
    await userEvent.tab();
    await userEvent.click(screen.getByRole("button", { name: "Cancel" }));

    const grid = screen.getByRole("grid");
    expect(within(grid).getByText("10.5")).toBeInTheDocument();
    expect(screen.getByRole("button", { name: /Edit/ })).toBeInTheDocument();
    expect(fetchMock.callHistory.called("update-test-fixture")).toBe(false);
    expect(trackSimpleEvent).not.toHaveBeenCalled();
  });

  it("deletes the selected rows", async () => {
    setupUpdateTestFixtureEndpoint(
      {
        id: FIXTURE.id,
        name: FIXTURE.name,
        columns: FIXTURE.columns,
        rows: [{ id: 2, total: 25 }],
      },
      FIXTURE,
    );
    setup();

    await userEvent.click(await screen.findByRole("button", { name: /Edit/ }));
    await userEvent.click(screen.getByLabelText("Select row 1"));
    await userEvent.click(screen.getByRole("button", { name: "Delete" }));
    expect(
      within(screen.getByRole("grid")).queryByText("10.5"),
    ).not.toBeInTheDocument();
    await userEvent.click(screen.getByRole("button", { name: "Save" }));

    expect(await screen.findByText("Test fixture updated")).toBeInTheDocument();
  });

  it("renames a column, changes its type and removes another", async () => {
    setupUpdateTestFixtureEndpoint(
      {
        id: FIXTURE.id,
        name: FIXTURE.name,
        columns: [{ name: "amount", cast_type: "numeric" }],
        rows: [{ amount: 10.5 }, { amount: 25 }],
      },
      FIXTURE,
    );
    setup();

    await userEvent.click(await screen.findByRole("button", { name: /Edit/ }));
    await userEvent.click(
      screen.getByRole("button", { name: "Edit column id" }),
    );
    await userEvent.click(screen.getByRole("button", { name: /Remove/ }));
    await userEvent.click(
      screen.getByRole("button", { name: "Edit column total" }),
    );
    await userEvent.clear(screen.getByLabelText("Name"));
    await userEvent.type(screen.getByLabelText("Name"), "amount");
    await userEvent.clear(screen.getByLabelText("Type"));
    await userEvent.type(screen.getByLabelText("Type"), "numeric");
    await userEvent.click(screen.getByRole("button", { name: "Done" }));
    await userEvent.click(screen.getByRole("button", { name: "Save" }));

    expect(await screen.findByText("Test fixture updated")).toBeInTheDocument();
  });

  it("shows Delete in red in the fixture menu", async () => {
    setup();

    await userEvent.click(
      await screen.findByRole("button", { name: "Test fixture options" }),
    );

    expect(await screen.findByRole("menuitem", { name: /Delete/ })).toHaveStyle(
      { color: "var(--mantine-color-feedback-negative-text)" },
    );
  });

  it("deletes the fixture and goes back to the list", async () => {
    setupDeleteTestFixtureEndpoint(FIXTURE.id);
    setup();

    const dialog = await openDeleteModal();
    await userEvent.click(
      within(dialog).getByRole("button", { name: "Delete" }),
    );

    expect(await screen.findByText("Fixture list")).toBeInTheDocument();
    expect(fetchMock.callHistory.called("delete-test-fixture")).toBe(true);
    expect(trackSimpleEvent).toHaveBeenCalledTimes(1);
    expect(trackSimpleEvent).toHaveBeenCalledWith({
      event: "data_test_fixture_deleted",
      target_id: FIXTURE.id,
      result: "success",
    });
  });

  it("shows why a fixture that tests use cannot be deleted", async () => {
    setupDeleteTestFixtureEndpointError(
      FIXTURE.id,
      'Test fixture "Two orders" is used by these tests: "Keeps paid orders".',
    );
    setup();

    const dialog = await openDeleteModal();
    await userEvent.click(
      within(dialog).getByRole("button", { name: "Delete" }),
    );

    expect(
      await within(dialog).findByText(
        'Test fixture "Two orders" is used by these tests: "Keeps paid orders".',
      ),
    ).toBeInTheDocument();
    expect(screen.queryByText("Fixture list")).not.toBeInTheDocument();
    expect(trackSimpleEvent).toHaveBeenCalledTimes(1);
    expect(trackSimpleEvent).toHaveBeenCalledWith({
      event: "data_test_fixture_deleted",
      target_id: FIXTURE.id,
      result: "failure",
    });
  });

  it("cannot be edited or deleted when synced content is read-only", async () => {
    setup({ isRemoteSyncReadOnly: true });

    expect(await screen.findByRole("grid")).toBeInTheDocument();
    expect(screen.getByRole("button", { name: /Export/ })).toBeInTheDocument();
    expect(
      screen.queryByRole("button", { name: /Edit/ }),
    ).not.toBeInTheDocument();
    expect(
      screen.queryByRole("button", { name: "Test fixture options" }),
    ).not.toBeInTheDocument();
  });
});
