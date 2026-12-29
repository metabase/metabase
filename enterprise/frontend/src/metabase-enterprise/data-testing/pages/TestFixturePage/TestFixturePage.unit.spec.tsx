import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";

import { readBlobText, setupDownloadCapture } from "__support__/downloads";
import { setupEnterpriseOnlyPlugin } from "__support__/enterprise";
import {
  setupGetTestFixtureEndpoint,
  setupGetTestFixtureEndpointError,
  setupListTestFixtureTestsEndpoint,
  setupListTestFixtureTestsEndpointError,
} from "__support__/server-mocks";
import { mockSettings } from "__support__/settings";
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

import { TestFixturePage, TestFixtureTestsPage } from "./TestFixturePage";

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
};

function setup({
  fixture = FIXTURE,
  fixtureTests = createMockTestFixtureTests(),
  fixtureTestsStatus,
  initialRoute = Urls.dataStudioTestFixture({ id: FIXTURE.id }),
}: SetupOpts = {}) {
  mockGetBoundingClientRect({ width: 1000, height: 600 });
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
    </>,
    { withRouter: true, initialRoute },
  );
}

describe("TestFixturePage", () => {
  it("shows the fixture's columns with their types in one grid", async () => {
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
    ["rows", Urls.dataStudioTestFixture({ id: FIXTURE.id }), "Two orders"],
    [
      "used by",
      Urls.dataStudioTestFixtureTests({ id: FIXTURE.id }),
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

  it("links back to the Fixtures tab of Tests", async () => {
    setup();

    expect(await screen.findByRole("link", { name: "Tests" })).toHaveAttribute(
      "href",
      "/data-studio/test-fixtures",
    );
  });

  it("shows the error when the fixture cannot be loaded", async () => {
    setup({ initialRoute: Urls.dataStudioTestFixture({ id: 99 }) });

    expect(await screen.findByText("Not found.")).toBeInTheDocument();
  });

  it("says a fixture URL without a numeric id is not found", async () => {
    setup({ initialRoute: "/data-studio/test-fixtures/not-a-number" });

    expect(await screen.findByText("Not found.")).toBeInTheDocument();
    expect(
      fetchMock.callHistory.called("path:/api/ee/test-fixture/not-a-number"),
    ).toBe(false);
  });

  describe("used by tab", () => {
    it("opens from the rows tab", async () => {
      const { router } = setup({ fixtureTests: FIXTURE_TESTS });

      await userEvent.click(
        await screen.findByRole("tab", { name: "Used by" }),
      );

      expect(router?.location.pathname).toBe(
        Urls.dataStudioTestFixtureTests(FIXTURE),
      );
      expect(
        await screen.findByText("Keeps only paid orders"),
      ).toBeInTheDocument();
      expect(screen.queryByRole("grid")).not.toBeInTheDocument();
    });

    it("lists the tests that use the fixture, with their type", async () => {
      setup({
        fixtureTests: FIXTURE_TESTS,
        initialRoute: Urls.dataStudioTestFixtureTests({ id: FIXTURE.id }),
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
      ["Counts only paid orders", Urls.dataStudioMetricTest({ id: 30 }, 3)],
      ["Inserts an order", Urls.dataStudioActionTest({ id: 70 }, 7)],
      ["Keeps only paid orders", Urls.transformTest({ id: 60 }, 6)],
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
        initialRoute: Urls.dataStudioTestFixtureTests({ id: FIXTURE.id }),
      });

      await userEvent.click(await screen.findByText(testName));

      expect(router?.location.pathname).toBe(url);
    });

    describe("with the library", () => {
      beforeEach(() => {
        mockSettings({
          "token-features": createMockTokenFeatures({ library: true }),
        });
        setupEnterpriseOnlyPlugin("library");
      });

      afterEach(() => {
        reinitialize();
      });

      it.each([
        [
          "Keeps refunded orders",
          Urls.dataTest(
            Urls.dataStudioPublishedTableSegment(500, { id: 50 }),
            5,
          ),
        ],
        [
          "Sums the totals",
          Urls.dataTest(
            Urls.dataStudioPublishedTableMeasure(400, { id: 40 }),
            4,
          ),
        ],
      ])("opens %s in the published table", async (testName, url) => {
        const { router } = setup({
          fixtureTests: FIXTURE_TESTS,
          initialRoute: Urls.dataStudioTestFixtureTests({ id: FIXTURE.id }),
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
          initialRoute: Urls.dataStudioTestFixtureTests({ id: FIXTURE.id }),
        });

        const row = await screen.findByRole("row", {
          name: new RegExp(testName),
        });
        expect(row).toHaveTextContent(typeLabel);
        expect(row).toHaveAttribute("data-disabled", "true");

        await userEvent.click(within(row).getByText(testName));

        expect(router?.location.pathname).toBe(
          Urls.dataStudioTestFixtureTests({ id: FIXTURE.id }),
        );
      },
    );

    it("loads the tests again when the tab is opened again", async () => {
      setup({
        fixtureTests: FIXTURE_TESTS,
        initialRoute: Urls.dataStudioTestFixtureTests({ id: FIXTURE.id }),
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
        initialRoute: Urls.dataStudioTestFixtureTests({ id: FIXTURE.id }),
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
        initialRoute: Urls.dataStudioTestFixtureTests({ id: FIXTURE.id }),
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
      setup({
        initialRoute: Urls.dataStudioTestFixtureTests({ id: FIXTURE.id }),
      });

      expect(
        await screen.findByText("No tests use this fixture"),
      ).toBeInTheDocument();
      expect(
        screen.queryByRole("button", { name: /Export/ }),
      ).not.toBeInTheDocument();
    });

    it("says when no test uses the fixture", async () => {
      setup({
        initialRoute: Urls.dataStudioTestFixtureTests({ id: FIXTURE.id }),
      });

      expect(
        await screen.findByText("No tests use this fixture"),
      ).toBeInTheDocument();
    });

    it("shows the error when the tests cannot be loaded", async () => {
      setup({
        fixtureTestsStatus: 500,
        initialRoute: Urls.dataStudioTestFixtureTests({ id: FIXTURE.id }),
      });

      expect(await screen.findByText("An error occurred")).toBeInTheDocument();
    });
  });
});
