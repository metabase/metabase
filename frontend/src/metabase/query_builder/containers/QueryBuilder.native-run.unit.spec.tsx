import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";

import { setupNativeQuerySnippetEndpoints } from "__support__/server-mocks";
import {
  act,
  cleanup,
  createMockDOMRect,
  fireEvent,
  mockGetBoundingClientRect,
  renderHook,
  screen,
  waitFor,
  within,
} from "__support__/ui";
import { deserializeCardFromUrl } from "metabase/common/utils/card";
import { usePageTitle } from "metabase/hooks/use-page-title";
import { defer } from "metabase/utils/promise";
import { checkNotNull } from "metabase/utils/types";
import { registerVisualizations } from "metabase/visualizations/register";
import * as Lib from "metabase-lib";
import { SAMPLE_PROVIDER } from "metabase-lib/test-helpers";
import {
  createMockColumn,
  createMockDataset,
  createMockUnsavedCard,
} from "metabase-types/api/mocks";
import { SAMPLE_DB_ID } from "metabase-types/api/mocks/presets";

import {
  TEST_NATIVE_CARD_DATASET,
  TEST_UNSAVED_NATIVE_CARD,
  setup,
} from "./test-utils";

// The global mock of NativeQueryEditor has no run button. This file runs the
// question with the real editor's button, as a user does.
jest.unmock("metabase/querying/components/NativeQueryEditor");

registerVisualizations();

describe("QueryBuilder > native question run", () => {
  it("shows the loading message in the page and the document title while an ad-hoc native question loads (metabase#40051)", async () => {
    renderHook(() => usePageTitle("Metabase", { titleIndex: 0 }));
    const response = defer<Response>();

    // the real editor loads snippets for autocomplete
    setupNativeQuerySnippetEndpoints();
    await setup({ card: TEST_UNSAVED_NATIVE_CARD });
    fetchMock.modifyRoute("dataset-post", {
      response: () => response.promise,
    });

    const editor = await screen.findByTestId("native-query-editor-container");
    const runButton = await within(editor).findByRole("button", {
      name: "Get Answer",
    });
    expect(within(runButton).getByLabelText("play icon")).toBeInTheDocument();
    // an ad-hoc native question does not run on load
    expect(fetchMock.callHistory.calls("dataset-post")).toHaveLength(0);

    await userEvent.click(runButton);

    const main = screen.getByTestId("query-builder-main");
    expect(
      await within(main).findByText("Doing science..."),
    ).toBeInTheDocument();
    await waitFor(() =>
      expect(document.title).toBe("Doing science... · Metabase"),
    );
    expect(
      within(editor).getByRole("button", { name: "Cancel" }),
    ).toBeInTheDocument();
    expect(screen.queryByLabelText("play icon")).not.toBeInTheDocument();

    const [datasetCall] = fetchMock.callHistory.calls("dataset-post");
    expect(JSON.parse(String(datasetCall.options.body))).toEqual(
      expect.objectContaining({
        stages: [
          expect.objectContaining({
            "lib/type": "mbql.stage/native",
            native: "SELECT 1",
          }),
        ],
      }),
    );

    response.resolve(
      new Response(JSON.stringify(TEST_NATIVE_CARD_DATASET), {
        status: 200,
        headers: { "Content-Type": "application/json" },
      }),
    );
    await waitFor(() => expect(document.title).toBe("Question · Metabase"));
    expect(
      within(main).queryByText("Doing science..."),
    ).not.toBeInTheDocument();
    expect(
      within(editor).queryByRole("button", { name: "Cancel" }),
    ).not.toBeInTheDocument();
  });

  it("shows database error when backend answers native question run with HTTP 500 (metabase#74699)", async () => {
    const message =
      "Query failed (#20261205_223202_00028_9jku7): Filter required for s1.partitioned_table on at least one of the partition columns: date_modified";
    setupNativeQuerySnippetEndpoints();
    await setup({ card: TEST_UNSAVED_NATIVE_CARD });
    fetchMock.modifyRoute("dataset-post", {
      response: {
        status: 500,
        body: {
          data: { rows: [], cols: [] },
          row_count: 0,
          status: "failed",
          error: message,
          error_type: "qp",
        },
      },
    });

    const editor = await screen.findByTestId("native-query-editor-container");
    await userEvent.click(
      await within(editor).findByRole("button", { name: "Get Answer" }),
    );

    const visualization = await screen.findByTestId("query-visualization-root");
    expect(
      await within(visualization).findByText("An error occurred in your query"),
    ).toBeInTheDocument();
    expect(within(visualization).getByText(message)).toBeInTheDocument();
    expect(
      within(visualization).queryByText("We're experiencing server issues"),
    ).not.toBeInTheDocument();
  });

  describe("column widths", () => {
    const QUERY = 'select 1 "first_column", 2 "second_column"';
    const CARD = createMockUnsavedCard({
      display: "table",
      dataset_query: Lib.toJsQuery(
        Lib.createTestNativeQuery(SAMPLE_PROVIDER, { query: QUERY }),
      ),
    });
    const DATASET = createMockDataset({
      database_id: SAMPLE_DB_ID,
      status: "completed",
      row_count: 1,
      json_query: CARD.dataset_query,
      data: {
        cols: ["first_column", "second_column"].map((name) =>
          createMockColumn({
            name,
            display_name: name,
            source: "native",
            base_type: "type/Integer",
            field_ref: ["field", name, { "base-type": "type/Integer" }],
          }),
        ),
        rows: [[1, 2]],
      },
    });

    afterEach(() => {
      jest.restoreAllMocks();
    });

    /** Opens the ad-hoc question at the route, and runs it as a user does */
    const setupAndRun = async (initialRoute?: string) => {
      // the data grid renders no columns at zero size
      mockGetBoundingClientRect(GRID_RECT);
      setupNativeQuerySnippetEndpoints();
      const result = await setup({
        card: CARD,
        initialRoute,
        dataset: DATASET,
      });
      // answer only the run of this query
      fetchMock.modifyRoute("dataset-post", {
        response: (call) =>
          JSON.parse(String(call.options.body)).stages?.[0]?.native === QUERY
            ? DATASET
            : 400,
      });
      const editor = await screen.findByTestId("native-query-editor-container");
      await userEvent.click(
        await within(editor).findByRole("button", { name: "Get Answer" }),
      );
      await screen.findByRole("columnheader", { name: "first_column" });
      return result;
    };

    it("should keep the width of each column after reordering and after a reload", async () => {
      const { router } = await setupAndRun();
      const firstWidth = getHeaderWidth("first_column");
      const secondWidth = getHeaderWidth("second_column");

      // a width is stored for the first column only, so there are fewer
      // stored widths than columns
      resizeHeader("first_column", 100);
      await waitFor(() =>
        expect(getHeaderWidth("first_column")).toBe(firstWidth + 100),
      );
      await waitFor(() =>
        expect(
          getUrlSettings(router.location.hash)["table.column_widths"],
        ).toEqual([firstWidth + 100]),
      );

      mockHeaderRects();
      await dragHeader({ from: "first_column", to: "second_column" });
      await waitFor(() =>
        expect(getHeaderNames()).toEqual(["second_column", "first_column"]),
      );
      expect(getHeaderWidth("first_column")).toBe(firstWidth + 100);
      expect(getHeaderWidth("second_column")).toBe(secondWidth);
      await waitFor(() =>
        expect(getUrlSettings(router.location.hash)["table.columns"]).toEqual([
          expect.objectContaining({ name: "second_column" }),
          expect.objectContaining({ name: "first_column" }),
        ]),
      );

      // reload: a new query builder opens the URL of the ad-hoc question
      const { pathname, search, hash } = router.location;
      jest.restoreAllMocks();
      cleanup();
      fetchMock.removeRoutes();
      fetchMock.clearHistory();
      await setupAndRun(`${pathname}${search}${hash}`);

      await waitFor(() =>
        expect(getHeaderNames()).toEqual(["second_column", "first_column"]),
      );
      expect(getHeaderWidth("first_column")).toBe(firstWidth + 100);
      expect(getHeaderWidth("second_column")).toBe(secondWidth);
    });
  });
});

// wide enough for the data grid to render all its columns
const GRID_RECT = { width: 4000, height: 800 };
const HEADER_WIDTH = 100;

function getHeaderWidth(name: string) {
  return parseFloat(screen.getByRole("columnheader", { name }).style.width);
}

function getHeaderNames() {
  return within(screen.getByTestId("table-root"))
    .getAllByTestId("header-cell")
    .map((cell) => cell.textContent);
}

/** The visualization settings of the ad-hoc question in the URL */
function getUrlSettings(hash: string) {
  return deserializeCardFromUrl(hash.replace(/^#/, "")).visualization_settings;
}

function resizeHeader(name: string, by: number) {
  const header = screen.getByRole("columnheader", { name });
  const handle = within(header).getByTestId(/^resize-handle-/);
  const startX = 500;
  fireEvent.mouseDown(handle, { button: 0, clientX: startX, clientY: 10 });
  fireEvent.mouseMove(document, { clientX: startX + by / 2, clientY: 10 });
  fireEvent.mouseMove(document, { clientX: startX + by, clientY: 10 });
  fireEvent.mouseUp(document, { clientX: startX + by, clientY: 10 });
}

const isSortableHandle = (element: HTMLElement) =>
  element.getAttribute("aria-roledescription") === "sortable";

/** dnd-kit gives the drag handle of a header that can be dragged a role */
const getSortableHandles = (container: HTMLElement = document.body) =>
  within(container).queryAllByRole("button").filter(isSortableHandle);

/**
 * jsdom has no layout. Gives every element that holds one draggable header a
 * rect from the position of the header in the header row, so dnd-kit can find
 * the header under the pointer.
 */
function mockHeaderRects() {
  jest
    .spyOn(Element.prototype, "getBoundingClientRect")
    .mockImplementation(function (this: Element) {
      const handles =
        this instanceof HTMLElement ? getSortableHandles(this) : [];
      if (handles.length !== 1) {
        return createMockDOMRect(GRID_RECT);
      }
      const x = getSortableHandles().indexOf(handles[0]) * HEADER_WIDTH;
      return createMockDOMRect({
        x,
        y: 0,
        top: 0,
        left: x,
        width: HEADER_WIDTH,
        height: 36,
        right: x + HEADER_WIDTH,
        bottom: 36,
      });
    });
}

function getHeaderX(name: string) {
  const index = getSortableHandles().findIndex(
    (handle) => handle.textContent === name,
  );
  return index * HEADER_WIDTH + HEADER_WIDTH / 2;
}

async function dragHeader({ from, to }: { from: string; to: string }) {
  const handle = checkNotNull(
    getSortableHandles().find((handle) => handle.textContent === from),
  );
  const startX = getHeaderX(from);
  const endX = getHeaderX(to);
  fireEvent.mouseDown(handle, { button: 0, clientX: startX, clientY: 10 });
  fireEvent.mouseMove(document, { clientX: startX + 20, clientY: 10 });
  fireEvent.mouseMove(document, { clientX: endX, clientY: 10 });
  fireEvent.mouseUp(document, { clientX: endX, clientY: 10 });
  await act(() => new Promise((resolve) => setTimeout(resolve, 0)));
}
