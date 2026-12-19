import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";

import { readBlobText, setupDownloadCapture } from "__support__/downloads";
import { setupEnterpriseOnlyPlugin } from "__support__/enterprise";
import {
  setupDeleteTestFixtureEndpoint,
  setupDeleteTestFixtureEndpointError,
  setupGetTestFixtureEndpoint,
  setupGetTestFixtureEndpointError,
  setupListTestFixtureTestsEndpoint,
  setupListTestFixtureTestsEndpointError,
  setupListTestFixturesEndpoint,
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
import type * as Analytics from "metabase/analytics";
import { reinitialize } from "metabase/plugins";
import { Route } from "metabase/router";
import * as Urls from "metabase/urls";
import { defer } from "metabase/utils/promise";
import type { TestFixture, TestFixtureTests } from "metabase-types/api";
import {
  createMockTestFixture,
  createMockTestFixtureActionTest,
  createMockTestFixtureCardTest,
  createMockTestFixtureMeasureTest,
  createMockTestFixtureSegmentTest,
  createMockTestFixtureTests,
  createMockTestFixtureTransformTest,
  createMockTokenFeatures,
} from "metabase-types/api/mocks";

import { TestFixtureListPage } from "../TestFixtureListPage";

import { TestFixturePage, TestFixtureTestsPage } from "./TestFixturePage";

const { trackSimpleEvent } =
  jest.requireMock<typeof Analytics>("metabase/analytics");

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

const FIXTURE_WITH_FORMULA = createMockTestFixture({
  id: 7,
  name: "Formula cells",
  columns: [
    { name: "id", cast_type: "int" },
    { name: "note", cast_type: "text" },
  ],
  rows: [
    { id: 1, note: "=1+1" },
    { id: 2, note: "plain" },
  ],
});

const PUBLIC_TABLE = { db_id: 1, schema: "PUBLIC" };

const FIXTURE_TESTS = createMockTestFixtureTests({
  tests: [
    createMockTestFixtureCardTest({
      id: 3,
      name: "Counts only paid orders",
      subject_id: 30,
      card_type: "metric",
    }),
    createMockTestFixtureMeasureTest({
      id: 4,
      name: "Sums the totals",
      subject_id: 40,
      table: { ...PUBLIC_TABLE, id: 400 },
    }),
    createMockTestFixtureSegmentTest({
      id: 5,
      name: "Keeps refunded orders",
      subject_id: 50,
      table: { ...PUBLIC_TABLE, id: 500 },
    }),
    createMockTestFixtureActionTest({
      id: 7,
      name: "Inserts an order",
      subject_id: 70,
    }),
    createMockTestFixtureTransformTest({
      id: 6,
      name: "Keeps only paid orders",
      subject_id: 60,
    }),
  ],
});

const UNLINKED_FIXTURE_TESTS = createMockTestFixtureTests({
  tests: [
    createMockTestFixtureCardTest({
      id: 8,
      name: "Lists paid orders",
      subject_id: 80,
      card_type: "question",
    }),
    createMockTestFixtureSegmentTest({
      id: 9,
      name: "Keeps orders of a deleted table",
      subject_id: 90,
      table: null,
    }),
    createMockTestFixtureCardTest({
      id: 10,
      name: "Groups orders by customer",
      subject_id: 100,
      card_type: "model",
    }),
    createMockTestFixtureCardTest({
      id: 11,
      name: "Lists refunds",
      subject_id: 110,
      card_type: null,
    }),
  ],
});

type SetupOpts = {
  fixture?: TestFixture;
  fixtureTests?: TestFixtureTests;
  fixtureTestsStatus?: number;
  initialRoute?: string;
  isRemoteSyncReadOnly?: boolean;
  hasLibrary?: boolean;
  withListPage?: boolean;
};

function setup({
  fixture = FIXTURE,
  fixtureTests = createMockTestFixtureTests(),
  fixtureTestsStatus,
  initialRoute = Urls.dataStudioTestFixture(FIXTURE.id),
  isRemoteSyncReadOnly = false,
  hasLibrary = false,
  withListPage = false,
}: SetupOpts = {}) {
  mockGetBoundingClientRect({ width: 1000, height: 600 });
  setupListTestFixturesEndpoint([fixture]);
  const settings = mockSettings({
    "git-sync-enabled": isRemoteSyncReadOnly,
    "git-sync-type": isRemoteSyncReadOnly ? "read-only" : null,
    "token-features": createMockTokenFeatures({ library: hasLibrary }),
  });
  if (hasLibrary) {
    setupEnterpriseOnlyPlugin("library");
  }
  setupGetTestFixtureEndpoint(fixture);
  setupGetTestFixtureEndpointError(99, 404, "Not found.");
  if (fixtureTestsStatus === undefined) {
    setupListTestFixtureTestsEndpoint(fixture.id, fixtureTests);
  } else {
    setupListTestFixtureTestsEndpointError(fixture.id, fixtureTestsStatus);
  }
  return renderWithProviders(
    <>
      <Route
        path="/data-studio/test-fixtures/:fixtureId"
        element={<TestFixturePage />}
      />
      <Route
        path="/data-studio/test-fixtures/:fixtureId/tests"
        element={<TestFixtureTestsPage />}
      />
      <Route
        path="/data-studio/test-fixtures"
        element={
          withListPage ? <TestFixtureListPage /> : <div>Fixture list</div>
        }
      />
    </>,
    {
      withRouter: true,
      withUndos: true,
      initialRoute,
      storeInitialState: createMockState({ settings }),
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
    jest.mocked(trackSimpleEvent).mockClear();
  });

  it("shows the fixture's columns with their types", async () => {
    setup();

    const grid = await screen.findByRole("grid");
    expect(
      within(grid)
        .getAllByRole("columnheader")
        .map((header) => header.textContent),
    ).toEqual(["idint", "totaldecimal(10,2)"]);
    expect(screen.getAllByText("Two orders")).toHaveLength(2);
  });

  it("shows the fixture's rows", async () => {
    setup();

    const grid = await screen.findByRole("grid");
    const rows = within(grid)
      .getAllByRole("row")
      .filter((row) => within(row).queryAllByRole("gridcell").length > 0);
    expect(
      rows.map((row) =>
        within(row)
          .getAllByRole("gridcell")
          .map((cell) => cell.textContent),
      ),
    ).toEqual([
      ["1", "10.5"],
      ["2", "25"],
    ]);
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

  it.each([
    ["rows", Urls.dataStudioTestFixture(FIXTURE.id), "Two orders"],
    [
      "used by",
      Urls.dataStudioTestFixtureTests(FIXTURE.id),
      "No tests use this fixture",
    ],
  ])(
    "shows the fixture's entity id on the %s tab and copies it",
    async (_tabName, initialRoute, loadedText) => {
      const { click } = userEvent.setup();
      setup({ initialRoute });
      expect((await screen.findAllByText(loadedText)).length).toBeGreaterThan(
        0,
      );

      await click(
        await screen.findByRole("button", {
          name: `Copy entity ID ${FIXTURE.entity_id}`,
        }),
      );

      expect(screen.getByText("Entity ID")).toBeInTheDocument();
      expect(screen.getByText(FIXTURE.entity_id)).toBeInTheDocument();
      expect(await navigator.clipboard.readText()).toBe(FIXTURE.entity_id);
    },
  );

  describe("export", () => {
    let downloadCapture: ReturnType<typeof setupDownloadCapture>;

    beforeEach(() => {
      downloadCapture = setupDownloadCapture();
    });

    afterEach(() => {
      downloadCapture.restore();
    });

    async function exportAs(itemName: string) {
      await userEvent.click(
        await screen.findByRole("button", { name: /Export/ }),
      );
      await userEvent.click(
        await screen.findByRole("menuitem", { name: itemName }),
      );
      await waitFor(() => expect(downloadCapture.downloads).toHaveLength(1));
      return downloadCapture.downloads[0];
    }

    it("saves the rows as a CSV file, with formula cells escaped", async () => {
      setup({ fixture: FIXTURE_WITH_FORMULA });

      const download = await exportAs("CSV file");

      expect(download.fileName).toBe("Formula cells.csv");
      expect(await readBlobText(download.blob)).toBe(
        "id,note\n1,'=1+1\n2,plain\n",
      );
    });

    it("saves the whole fixture, with its id, entity id, creator and timestamps, as a JSON file", async () => {
      setup({ fixture: FIXTURE_WITH_FORMULA });

      const download = await exportAs("JSON file");

      expect(download.fileName).toBe("Formula cells.json");
      const parsedJson: unknown = JSON.parse(await readBlobText(download.blob));
      expect(parsedJson).toEqual({
        id: 7,
        entity_id: "test-fixture-1",
        name: "Formula cells",
        format: "rows",
        columns: [
          { name: "id", cast_type: "int" },
          { name: "note", cast_type: "text" },
        ],
        rows: [
          { id: 1, note: "=1+1" },
          { id: 2, note: "plain" },
        ],
        creator_id: 1,
        created_at: "2026-12-01T00:00:00Z",
        updated_at: "2026-12-01T00:00:00Z",
      });
    });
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

  it("shows the saved fixture as soon as the editor closes", async () => {
    const savedFixture = createMockTestFixture({
      ...FIXTURE,
      rows: [
        { id: 1, total: 12.5 },
        { id: 2, total: 25 },
      ],
    });
    const refetch = defer<void>();
    let getCount = 0;
    fetchMock.get(`path:/api/ee/test-fixture/${FIXTURE.id}`, async () => {
      getCount += 1;
      if (getCount === 1) {
        return FIXTURE;
      }
      await refetch.promise;
      return savedFixture;
    });
    setupUpdateTestFixtureEndpoint(
      {
        id: FIXTURE.id,
        name: FIXTURE.name,
        columns: FIXTURE.columns,
        rows: savedFixture.rows,
      },
      savedFixture,
    );
    setup();

    const input = await startEditingTotal();
    await userEvent.clear(input);
    await userEvent.type(input, "12.5{enter}");
    await userEvent.click(screen.getByRole("button", { name: "Save" }));

    expect(
      await screen.findByRole("button", { name: /Edit/ }),
    ).toBeInTheDocument();
    const grid = screen.getByRole("grid");
    expect(within(grid).getByText("12.5")).toBeInTheDocument();
    expect(within(grid).queryByText("10.5")).not.toBeInTheDocument();

    refetch.resolve();
  });

  it("cannot save before anything was edited", async () => {
    setup();

    await userEvent.click(await screen.findByRole("button", { name: /Edit/ }));

    expect(screen.getByRole("button", { name: "Save" })).toBeDisabled();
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
    setup();

    await userEvent.clear(await startEditingTotal());
    await userEvent.tab();
    await userEvent.click(screen.getByRole("button", { name: "Cancel" }));

    const grid = screen.getByRole("grid");
    expect(within(grid).getByText("10.5")).toBeInTheDocument();
    expect(screen.getByRole("button", { name: /Edit/ })).toBeInTheDocument();
    expect(
      fetchMock.callHistory.calls(`path:/api/ee/test-fixture/${FIXTURE.id}`, {
        method: "PUT",
      }),
    ).toHaveLength(0);
    expect(trackSimpleEvent).not.toHaveBeenCalled();
  });

  it("keeps empty text and a number in a text column that were opened but not changed", async () => {
    const fixture = createMockTestFixture({
      id: FIXTURE.id,
      name: FIXTURE.name,
      columns: [
        { name: "note", cast_type: "text" },
        { name: "code", cast_type: "text" },
      ],
      rows: [{ note: "", code: 5 }],
    });
    setupUpdateTestFixtureEndpoint(
      {
        id: fixture.id,
        name: "Renamed",
        columns: fixture.columns,
        rows: fixture.rows,
      },
      fixture,
    );
    setup({ fixture });

    await userEvent.click(await screen.findByRole("button", { name: /Edit/ }));
    await userEvent.click(within(screen.getByRole("grid")).getByText('""'));
    expect(
      screen.getByRole("textbox", { name: "Row 1, note" }),
    ).toBeInTheDocument();
    await userEvent.tab();
    const code = screen.getByRole("textbox", { name: "Row 1, code" });
    expect(code).toHaveFocus();
    expect(code).toHaveValue("5");
    await userEvent.tab();
    expect(screen.getByRole("button", { name: "Save" })).toBeDisabled();
    const nameInput = screen.getByDisplayValue(fixture.name);
    await userEvent.clear(nameInput);
    await userEvent.type(nameInput, "Renamed");
    await userEvent.tab();
    await userEvent.click(screen.getByRole("button", { name: "Save" }));

    expect(await screen.findByText("Test fixture updated")).toBeInTheDocument();
    expect(fetchMock.callHistory.called("update-test-fixture")).toBe(true);
  });

  it("saves a CSV import with the type of a column the fixture already has", async () => {
    const fixture = createMockTestFixture({
      id: FIXTURE.id,
      name: FIXTURE.name,
      columns: [{ name: "id", cast_type: "bigint" }],
      rows: [{ id: 1 }],
    });
    setupUpdateTestFixtureEndpoint(
      {
        id: fixture.id,
        name: fixture.name,
        columns: [{ name: "id", cast_type: "bigint" }],
        rows: [{ id: 5 }],
      },
      fixture,
    );
    setup({ fixture });

    await userEvent.click(await screen.findByRole("button", { name: /Edit/ }));
    const file = new File(["id\n5\n"], "orders.csv");
    file.text = async () => "id\n5\n";
    await userEvent.upload(screen.getByLabelText("Fixture file"), file);
    expect(
      await within(screen.getByRole("grid")).findByText("5"),
    ).toBeInTheDocument();
    await userEvent.click(screen.getByRole("button", { name: "Save" }));

    expect(await screen.findByText("Test fixture updated")).toBeInTheDocument();
    expect(fetchMock.callHistory.called("update-test-fixture")).toBe(true);
  });

  it("cannot save a fixture that holds an integer too large to keep exactly", async () => {
    setup({
      fixture: createMockTestFixture({
        ...FIXTURE,
        rows: [{ id: Number("9007199254740993"), total: 10.5 }],
      }),
    });

    await userEvent.click(await screen.findByRole("button", { name: /Edit/ }));
    const saveButton = screen.getByRole("button", { name: "Save" });
    expect(saveButton).toBeDisabled();
    await userEvent.hover(saveButton);

    expect(
      await screen.findByText(
        "Integers smaller than -9007199254740991 or larger than 9007199254740991 can't be saved exactly. Write them as text.",
      ),
    ).toBeInTheDocument();
  });

  it("saves 1e+21 typed in a double precision cell", async () => {
    const fixture = createMockTestFixture({
      id: FIXTURE.id,
      name: FIXTURE.name,
      columns: [{ name: "total", cast_type: "double precision" }],
      rows: [{ total: 10.5 }],
    });
    setupUpdateTestFixtureEndpoint(
      {
        id: fixture.id,
        name: fixture.name,
        columns: fixture.columns,
        rows: [{ total: 1e21 }],
      },
      fixture,
    );
    setup({ fixture });

    const input = await startEditingTotal();
    await userEvent.clear(input);
    await userEvent.type(input, "1e+21{enter}");
    await userEvent.click(screen.getByRole("button", { name: "Save" }));

    expect(await screen.findByText("Test fixture updated")).toBeInTheDocument();
    expect(fetchMock.callHistory.called("update-test-fixture")).toBe(true);
  });

  it("cannot save a name made only of spaces", async () => {
    setup();

    await userEvent.click(await screen.findByRole("button", { name: /Edit/ }));
    const nameInput = screen.getByDisplayValue("Two orders");
    await userEvent.clear(nameInput);
    await userEvent.type(nameInput, "   ");
    await userEvent.tab();

    expect(screen.getByRole("button", { name: "Save" })).toBeDisabled();
  });

  it("asks before leaving while a save is in flight, and keeps the edits when it fails", async () => {
    const response = defer<void>();
    setupUpdateTestFixtureEndpointError(FIXTURE.id, "Column types are wrong.", {
      respondAfter: response.promise,
    });
    setup();

    const input = await startEditingTotal();
    await userEvent.clear(input);
    await userEvent.type(input, "12.5{enter}");
    await userEvent.click(screen.getByRole("button", { name: "Save" }));
    await userEvent.click(screen.getByRole("link", { name: "Test fixtures" }));

    expect(
      await screen.findByText("Discard your changes?"),
    ).toBeInTheDocument();
    expect(screen.queryByText("Fixture list")).not.toBeInTheDocument();

    response.resolve();

    expect(
      await screen.findByText("Column types are wrong."),
    ).toBeInTheDocument();
    expect(
      within(screen.getByRole("grid")).getByText("12.5"),
    ).toBeInTheDocument();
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

  it("loads the fixture list again after the fixture is deleted", async () => {
    setupDeleteTestFixtureEndpoint(FIXTURE.id);
    setup({ initialRoute: Urls.dataStudioTestFixtures(), withListPage: true });
    const listUrl = "path:/api/ee/test-fixture";

    await userEvent.click(await screen.findByText("Two orders"));
    const dialog = await openDeleteModal();
    await userEvent.click(
      within(dialog).getByRole("button", { name: "Delete" }),
    );

    expect(await screen.findByPlaceholderText("Search...")).toBeInTheDocument();
    await waitFor(() =>
      expect(
        fetchMock.callHistory.calls(listUrl, { method: "GET" }),
      ).toHaveLength(2),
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
    expect(
      within(dialog).getByRole("button", { name: "Delete" }),
    ).toBeDisabled();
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

  describe("used by tab", () => {
    it("opens from the rows tab", async () => {
      const { router } = setup({ fixtureTests: FIXTURE_TESTS });

      await userEvent.click(
        await screen.findByRole("tab", { name: "Used by" }),
      );

      expect(router?.location.pathname).toBe(
        Urls.dataStudioTestFixtureTests(FIXTURE.id),
      );
      expect(
        await screen.findByText("Keeps only paid orders"),
      ).toBeInTheDocument();
      expect(screen.queryByRole("grid")).not.toBeInTheDocument();
    });

    it("is hidden while editing", async () => {
      setup();

      await userEvent.click(
        await screen.findByRole("button", { name: /Edit/ }),
      );

      expect(
        await screen.findByRole("button", { name: "Save" }),
      ).toBeInTheDocument();
      expect(
        screen.queryByRole("tab", { name: "Used by" }),
      ).not.toBeInTheDocument();
    });

    it("lists the tests that use the fixture, with their type", async () => {
      setup({
        fixtureTests: FIXTURE_TESTS,
        initialRoute: Urls.dataStudioTestFixtureTests(FIXTURE.id),
      });

      const table = await screen.findByRole("treegrid", {
        name: "Tests that use this fixture",
      });
      const rows = within(table).getAllByRole("row");
      expect(rows.map((row) => row.textContent)).toEqual([
        expect.stringMatching(/Counts only paid orders.*Metric test/),
        expect.stringMatching(/Sums the totals.*Measure test/),
        expect.stringMatching(/Keeps refunded orders.*Segment test/),
        expect.stringMatching(/Inserts an order.*Action test/),
        expect.stringMatching(/Keeps only paid orders.*Transform test/),
      ]);
    });

    it.each([
      ["Counts only paid orders", Urls.dataStudioMetricTest(30, 3)],
      ["Inserts an order", Urls.dataStudioActionTest(70, 7)],
      ["Keeps only paid orders", Urls.transformTest(60, 6)],
      [
        "Keeps refunded orders",
        Urls.dataTest(
          Urls.dataStudioDataModelSegment({
            databaseId: 1,
            schemaName: "PUBLIC",
            tableId: 500,
            segmentId: 50,
          }),
          5,
        ),
      ],
      [
        "Sums the totals",
        Urls.dataTest(
          Urls.dataStudioDataModelMeasure({
            databaseId: 1,
            schemaName: "PUBLIC",
            tableId: 400,
            measureId: 40,
          }),
          4,
        ),
      ],
    ])("opens %s", async (testName, url) => {
      const { router } = setup({
        fixtureTests: FIXTURE_TESTS,
        initialRoute: Urls.dataStudioTestFixtureTests(FIXTURE.id),
      });

      await userEvent.click(await screen.findByText(testName));

      expect(router?.location.pathname).toBe(url);
    });

    describe("with the library", () => {
      afterEach(() => {
        reinitialize();
      });

      it.each([
        [
          "Keeps refunded orders",
          Urls.dataTest(Urls.dataStudioPublishedTableSegment(500, 50), 5),
        ],
        [
          "Sums the totals",
          Urls.dataTest(Urls.dataStudioPublishedTableMeasure(400, 40), 4),
        ],
      ])("opens %s in the published table", async (testName, url) => {
        const { router } = setup({
          fixtureTests: FIXTURE_TESTS,
          initialRoute: Urls.dataStudioTestFixtureTests(FIXTURE.id),
          hasLibrary: true,
        });

        await userEvent.click(await screen.findByText(testName));

        expect(router?.location.pathname).toBe(url);
      });
    });

    it.each([
      ["Lists paid orders", "Question test"],
      ["Keeps orders of a deleted table", "Segment test"],
      ["Groups orders by customer", "Model test"],
      ["Lists refunds", "Question test"],
    ])(
      "does not open %s, which has no page in Data Studio",
      async (testName, typeLabel) => {
        const { router } = setup({
          fixtureTests: UNLINKED_FIXTURE_TESTS,
          initialRoute: Urls.dataStudioTestFixtureTests(FIXTURE.id),
        });

        const row = await screen.findByRole("row", {
          name: new RegExp(testName),
        });
        expect(row).toHaveTextContent(typeLabel);
        expect(row).toHaveAttribute("data-disabled", "true");

        await userEvent.click(within(row).getByText(testName));

        expect(router?.location.pathname).toBe(
          Urls.dataStudioTestFixtureTests(FIXTURE.id),
        );
      },
    );

    it("loads the tests again when the tab is opened again", async () => {
      setup({
        fixtureTests: FIXTURE_TESTS,
        initialRoute: Urls.dataStudioTestFixtureTests(FIXTURE.id),
      });
      const testsUrl = `path:/api/ee/test-fixture/${FIXTURE.id}/tests`;

      expect(
        await screen.findByText("Keeps only paid orders"),
      ).toBeInTheDocument();
      expect(fetchMock.callHistory.calls(testsUrl)).toHaveLength(1);

      await userEvent.click(screen.getByRole("tab", { name: "Rows" }));
      expect(await screen.findByRole("grid")).toBeInTheDocument();
      await userEvent.click(screen.getByRole("tab", { name: "Used by" }));

      expect(
        await screen.findByText("Keeps only paid orders"),
      ).toBeInTheDocument();
      await waitFor(() =>
        expect(fetchMock.callHistory.calls(testsUrl)).toHaveLength(2),
      );
    });

    it("counts the tests that the user cannot see", async () => {
      setup({
        fixtureTests: { ...FIXTURE_TESTS, unreadable_test_count: 2 },
        initialRoute: Urls.dataStudioTestFixtureTests(FIXTURE.id),
      });

      expect(
        await screen.findByText(
          "2 tests that you can't read use this fixture.",
        ),
      ).toBeInTheDocument();
      expect(screen.getByText("Keeps only paid orders")).toBeInTheDocument();
    });

    it("says when only tests the user cannot see use the fixture", async () => {
      setup({
        fixtureTests: createMockTestFixtureTests({ unreadable_test_count: 1 }),
        initialRoute: Urls.dataStudioTestFixtureTests(FIXTURE.id),
      });

      expect(
        await screen.findByText(
          "1 test that you can't read uses this fixture.",
        ),
      ).toBeInTheDocument();
      expect(
        screen.queryByText("No tests use this fixture"),
      ).not.toBeInTheDocument();
    });

    it("does not offer the export on the used by tab", async () => {
      setup({ initialRoute: Urls.dataStudioTestFixtureTests(FIXTURE.id) });

      expect(
        await screen.findByText("No tests use this fixture"),
      ).toBeInTheDocument();
      expect(
        screen.queryByRole("button", { name: /Export/ }),
      ).not.toBeInTheDocument();
    });

    it("says when no test uses the fixture", async () => {
      setup({ initialRoute: Urls.dataStudioTestFixtureTests(FIXTURE.id) });

      expect(
        await screen.findByText("No tests use this fixture"),
      ).toBeInTheDocument();
    });

    it("shows the error when the tests cannot be loaded", async () => {
      setup({
        fixtureTestsStatus: 500,
        initialRoute: Urls.dataStudioTestFixtureTests(FIXTURE.id),
      });

      expect(await screen.findByText("An error occurred")).toBeInTheDocument();
    });
  });
});
