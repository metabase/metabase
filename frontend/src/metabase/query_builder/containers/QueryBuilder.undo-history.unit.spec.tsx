import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";

import { type TestRouter, act, screen, waitFor, within } from "__support__/ui";
import { registerVisualizations } from "metabase/visualizations/register";
import * as Lib from "metabase-lib";
import { SAMPLE_PROVIDER } from "metabase-lib/test-helpers";
import { createMockCard } from "metabase-types/api/mocks";
import {
  ORDERS_ID,
  createSampleDatabase,
} from "metabase-types/api/mocks/presets";

import { getChipLabels } from "../components/view/sidebars/SummarySidebar/tests/wells";

import { QUERY_RUN_PATH, openSummarySidebar, setup } from "./test-utils";

registerVisualizations();

const DATABASE = createSampleDatabase({ auto_run_queries: true });

const CREATED_AT_GROUPING = "Created At: Month";
const TOTAL_GROUPING = "Total: Auto binned";

const ORDERS_CARD = createMockCard({
  id: 1,
  name: "Orders question",
  dataset_query: Lib.toJsQuery(
    Lib.createTestQuery(SAMPLE_PROVIDER, {
      stages: [{ source: { type: "table", id: ORDERS_ID } }],
    }),
  ),
});

function setupQueryBuilder() {
  return setup({
    card: ORDERS_CARD,
    database: DATABASE,
    syncWindowLocation: true,
  });
}

function getQueryRunCount() {
  return fetchMock.callHistory
    .calls()
    .filter((call) => QUERY_RUN_PATH.test(new URL(call.url).pathname)).length;
}

async function waitForQueryRun(action: () => void | Promise<void>) {
  const runCount = getQueryRunCount();
  await action();
  await waitFor(() => expect(getQueryRunCount()).toBeGreaterThan(runCount));
  await act(() => fetchMock.callHistory.flush(true));
}

async function groupBy(columnName: string) {
  const ordersSection = await within(
    screen.getByTestId("summary-field-list"),
  ).findByRole("region", { name: "Orders" });
  await waitForQueryRun(() =>
    userEvent.click(
      within(ordersSection).getByRole("button", { name: columnName }),
    ),
  );
}

const UNDO_KEYS = "{Meta>}z{/Meta}";
const REDO_KEYS = "{Meta>}{Shift>}z{/Shift}{/Meta}";

const pressUndo = () =>
  waitForQueryRun(async () => {
    await userEvent.keyboard(UNDO_KEYS);
  });

const pressRedo = () =>
  waitForQueryRun(async () => {
    await userEvent.keyboard(REDO_KEYS);
  });

function goBack(router: TestRouter) {
  return waitForQueryRun(() => act(() => router.back()));
}

describe("QueryBuilder > undo history", () => {
  afterEach(() => {
    window.history.replaceState(null, "", "/");
  });

  it("undoes and redoes groupings step by step", async () => {
    await setupQueryBuilder();
    await openSummarySidebar();
    await groupBy("Created At");
    await groupBy("Total");
    expect(getChipLabels("columns")).toEqual([TOTAL_GROUPING]);

    await pressUndo();
    expect(getChipLabels("columns")).toEqual([CREATED_AT_GROUPING]);
    await pressUndo();
    expect(getChipLabels("columns")).toEqual([]);

    await pressRedo();
    expect(getChipLabels("columns")).toEqual([CREATED_AT_GROUPING]);
    await pressRedo();
    expect(getChipLabels("columns")).toEqual([TOTAL_GROUPING]);
  });

  it("drops the redo steps after a new change", async () => {
    await setupQueryBuilder();
    await openSummarySidebar();
    await groupBy("Created At");
    await pressUndo();
    await groupBy("Total");

    const runCount = getQueryRunCount();
    await userEvent.keyboard(REDO_KEYS);
    expect(getChipLabels("columns")).toEqual([TOTAL_GROUPING]);
    expect(getQueryRunCount()).toBe(runCount);
  });

  it("leaves Cmd+Z to a focused text field", async () => {
    await setupQueryBuilder();
    await openSummarySidebar();
    await groupBy("Created At");

    const input = screen.getByRole("textbox", {
      name: "Add a grouping by name",
    });
    await userEvent.type(input, "total");
    await userEvent.keyboard(UNDO_KEYS);
    expect(getChipLabels("columns")).toEqual([CREATED_AT_GROUPING]);
  });

  it("undoes a browser Back as one more step", async () => {
    const { router } = await setupQueryBuilder();
    await openSummarySidebar();
    await groupBy("Created At");

    await goBack(router);
    expect(getChipLabels("columns")).toEqual([]);

    await pressUndo();
    expect(getChipLabels("columns")).toEqual([CREATED_AT_GROUPING]);
    await pressUndo();
    expect(getChipLabels("columns")).toEqual([]);
  });
});
