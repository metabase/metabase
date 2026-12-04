import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";

import {
  setupAlertsEndpoints,
  setupCardEndpoints,
  setupCardQueryEndpoints,
  setupCardQueryMetadataEndpoint,
  setupGenerateCustomExpressionEndpoint,
} from "__support__/server-mocks";
import { type TestRouter, act, screen, waitFor, within } from "__support__/ui";
import { serializeCardForUrl } from "metabase/common/utils/card";
import { navigate } from "metabase/router";
import { defer } from "metabase/utils/promise";
import { registerVisualizations } from "metabase/visualizations/register";
import * as Lib from "metabase-lib";
import { SAMPLE_PROVIDER } from "metabase-lib/test-helpers";
import type {
  Card,
  GenerateCustomExpressionResponse,
  Settings,
  TableId,
  UnsavedCard,
} from "metabase-types/api";
import {
  createMockCard,
  createMockCardQueryMetadata,
  createMockDataset,
  createMockUnsavedCard,
} from "metabase-types/api/mocks";
import {
  ORDERS_ID,
  PRODUCTS_ID,
  createSampleDatabase,
} from "metabase-types/api/mocks/presets";

import { setup } from "./test-utils";

registerVisualizations();

const DATABASE = createSampleDatabase({ auto_run_queries: true });

const QUERY_RUN_PATH = /^\/api\/(card\/\d+\/query|dataset)$/;

const GENERATE_FORMULA_PATH = "path:/api/metabot/custom-expression/generate";

const GROUPING = "Created At: Month";

const AI_SETTINGS: Partial<Settings> = {
  "metabot-enabled?": true,
  "llm-mini-model-configured?": true,
};

const GENERATED_FORMULA: GenerateCustomExpressionResponse = {
  expression: "Average([Total])",
  name: "Average total",
};

function createTableQuery(tableId: TableId) {
  return Lib.toJsQuery(
    Lib.createTestQuery(SAMPLE_PROVIDER, {
      stages: [{ source: { type: "table", id: tableId } }],
    }),
  );
}

const ORDERS_CARD = createMockCard({
  id: 1,
  name: "Orders question",
  dataset_query: createTableQuery(ORDERS_ID),
});

const TRASHED_CARD = createMockCard({
  id: 2,
  name: "Trashed question",
  archived: true,
  dataset_query: createTableQuery(PRODUCTS_ID),
});

const UNSAVED_PRODUCTS_CARD = createMockUnsavedCard({
  dataset_query: createTableQuery(PRODUCTS_ID),
});

const UNSAVED_ORDERS_CARD = createMockUnsavedCard({
  dataset_query: createTableQuery(ORDERS_ID),
});

type SetupOpts = {
  card: Card | UnsavedCard;
  initialRoute?: string;
  settings?: Partial<Settings>;
};

function setupQueryBuilder(opts: SetupOpts) {
  return setup({ ...opts, database: DATABASE, syncWindowLocation: true });
}

function getUnsavedCardUrl(card: UnsavedCard) {
  return `/question#${serializeCardForUrl(card)}`;
}

/** Mocks what the query builder loads for a saved card other than the one `setup` opens. */
function setupSavedCardEndpoints(card: Card) {
  setupCardEndpoints(card);
  setupCardQueryMetadataEndpoint(
    card,
    createMockCardQueryMetadata({ databases: [DATABASE] }),
  );
  setupCardQueryEndpoints(card, createMockDataset());
  setupAlertsEndpoints(card, []);
}

function getQueryRunCount() {
  return fetchMock.callHistory
    .calls()
    .filter((call) => QUERY_RUN_PATH.test(new URL(call.url).pathname)).length;
}

/**
 * Runs `action`, then waits until the query run that it starts has finished,
 * so the assertions see the settled page.
 */
async function waitForQueryRun(action: () => void | Promise<void>) {
  const runCount = getQueryRunCount();
  await action();
  await waitFor(() => expect(getQueryRunCount()).toBeGreaterThan(runCount));
  await act(() => fetchMock.callHistory.flush(true));
}

function goBack(router: TestRouter) {
  return waitForQueryRun(() => act(() => router.back()));
}

function goForward(router: TestRouter) {
  return waitForQueryRun(() => act(() => router.forward()));
}

async function findSummarizeButton() {
  return within(await screen.findByTestId("qb-header")).findByRole("button", {
    name: /Summarize/,
  });
}

function getSidebarGroupings() {
  return within(screen.getByTestId("summary-well-columns"))
    .queryAllByTestId("summary-well-item")
    .map((chip) => chip.textContent);
}

async function openSummarySidebar() {
  await userEvent.click(await findSummarizeButton());
  await screen.findByTestId("summary-sidebar");
}

async function groupByCreatedAt() {
  const ordersSection = await within(
    screen.getByTestId("summary-field-list"),
  ).findByRole("region", { name: "Orders" });
  await waitForQueryRun(() =>
    userEvent.click(
      within(ordersSection).getByRole("button", { name: "Created At" }),
    ),
  );
  expect(getSidebarGroupings()).toEqual([GROUPING]);
}

/** Opens a question from a link, as a search result does, and groups it by Created At. */
async function openQuestionAndGroup(router: TestRouter, url: string) {
  await waitForQueryRun(() => act(() => router.navigate(url)));
  await openSummarySidebar();
  await groupByCreatedAt();
}

describe("QueryBuilder > Summarize sidebar and browser history", () => {
  afterEach(() => {
    window.history.replaceState(null, "", "/");
  });

  it("keeps the sidebar open while Back and Forward undo and redo a grouping", async () => {
    const { router } = await setupQueryBuilder({ card: ORDERS_CARD });
    await openSummarySidebar();
    await groupByCreatedAt();

    await goBack(router);
    expect(getSidebarGroupings()).toEqual([]);

    await goForward(router);
    expect(getSidebarGroupings()).toEqual([GROUPING]);
  });

  it("keeps the sidebar closed after the user closes it, while Back and Forward undo and redo a grouping", async () => {
    const { router } = await setupQueryBuilder({ card: ORDERS_CARD });
    await openSummarySidebar();
    await groupByCreatedAt();
    await userEvent.click(await findSummarizeButton());
    expect(screen.queryByTestId("summary-sidebar")).not.toBeInTheDocument();

    await goBack(router);
    expect(screen.queryByTestId("qb-save-button")).not.toBeInTheDocument();
    expect(screen.queryByTestId("summary-sidebar")).not.toBeInTheDocument();

    await goForward(router);
    expect(screen.getByTestId("qb-save-button")).toBeInTheDocument();
    expect(screen.queryByTestId("summary-sidebar")).not.toBeInTheDocument();
  });

  it("closes the sidebar when Back reaches a trashed question that was opened before", async () => {
    setupSavedCardEndpoints(ORDERS_CARD);
    const { router } = await setupQueryBuilder({ card: TRASHED_CARD });
    await openQuestionAndGroup(router, `/question/${ORDERS_CARD.id}`);

    await goBack(router);
    expect(getSidebarGroupings()).toEqual([]);

    await goBack(router);
    expect(screen.getByDisplayValue(TRASHED_CARD.name)).toBeInTheDocument();
    expect(screen.queryByTestId("summary-sidebar")).not.toBeInTheDocument();
    expect(
      within(screen.getByTestId("qb-header")).queryByRole("button", {
        name: /Summarize/,
      }),
    ).not.toBeInTheDocument();
  });

  it("closes the sidebar when Back reaches an unsaved question that was opened before", async () => {
    const { router } = await setupQueryBuilder({ card: UNSAVED_PRODUCTS_CARD });
    await openQuestionAndGroup(router, getUnsavedCardUrl(UNSAVED_ORDERS_CARD));

    await goBack(router);
    expect(getSidebarGroupings()).toEqual([]);

    await goBack(router);
    expect(screen.queryByTestId("summary-sidebar")).not.toBeInTheDocument();
    expect(await findSummarizeButton()).toBeInTheDocument();
  });

  it("keeps the sidebar open on Back for a question that is opened a second time", async () => {
    const { router } = await setupQueryBuilder({ card: ORDERS_CARD });
    const questionUrl = window.location.pathname;
    act(() => router.navigate("/redirect"));
    await waitFor(() =>
      expect(
        screen.queryByTestId("query-builder-root"),
      ).not.toBeInTheDocument(),
    );
    await openQuestionAndGroup(router, questionUrl);

    await goBack(router);
    expect(getSidebarGroupings()).toEqual([]);
  });

  it("keeps the sidebar open on Back after Back and Forward between the notebook and the results", async () => {
    const { router } = await setupQueryBuilder({
      card: ORDERS_CARD,
      initialRoute: `/question/${ORDERS_CARD.id}/notebook`,
    });
    await waitForQueryRun(async () =>
      userEvent.click(await screen.findByRole("button", { name: "Visualize" })),
    );
    act(() => router.back());
    await screen.findByRole("button", { name: "Visualize" });
    act(() => router.forward());
    await openSummarySidebar();
    await groupByCreatedAt();

    await goBack(router);
    expect(getSidebarGroupings()).toEqual([]);
  });

  it("closes the sidebar when Back reaches the trashed state of a question that was restored", async () => {
    const { router } = await setupQueryBuilder({
      card: { ...ORDERS_CARD, archived: true, can_restore: true },
    });
    await waitForQueryRun(() =>
      userEvent.click(
        within(screen.getByTestId("archive-banner")).getByRole("button", {
          name: /revert icon/,
        }),
      ),
    );
    await openSummarySidebar();
    await groupByCreatedAt();

    await goBack(router);
    expect(screen.getByTestId("archive-banner")).toBeInTheDocument();
    expect(screen.queryByTestId("summary-sidebar")).not.toBeInTheDocument();
  });

  it("closes the sidebar on Forward between history entries that an earlier release wrote", async () => {
    const { router } = await setupQueryBuilder({ card: ORDERS_CARD });
    [UNSAVED_PRODUCTS_CARD, UNSAVED_ORDERS_CARD].forEach((card) =>
      act(() => navigate(getUnsavedCardUrl(card), { state: { card } })),
    );
    await goBack(router);
    await openSummarySidebar();

    await goForward(router);
    expect(screen.queryByTestId("summary-sidebar")).not.toBeInTheDocument();
  });

  it("cancels a pending formula request on Back and on Forward, and Enter sends the kept prompt again", async () => {
    const firstResponse = defer<GenerateCustomExpressionResponse>();
    setupGenerateCustomExpressionEndpoint(firstResponse.promise);
    const { router } = await setupQueryBuilder({
      card: ORDERS_CARD,
      settings: AI_SETTINGS,
    });
    await openSummarySidebar();
    await groupByCreatedAt();
    const valueInput = screen.getByRole("textbox", {
      name: "Add a value by name",
    });
    await userEvent.type(valueInput, "revenue per customer");
    await userEvent.keyboard("{Enter}");
    await screen.findByRole("option", { name: /Generating/ });

    await waitForQueryRun(() => {
      act(() => router.back());
      firstResponse.resolve(GENERATED_FORMULA);
    });
    expect(getSidebarGroupings()).toEqual([]);
    expect(screen.queryByText(GENERATED_FORMULA.name)).not.toBeInTheDocument();
    expect(screen.queryByRole("alert")).not.toBeInTheDocument();

    const secondResponse = defer<GenerateCustomExpressionResponse>();
    setupGenerateCustomExpressionEndpoint(secondResponse.promise);
    await userEvent.type(valueInput, "{Enter}");
    await screen.findByRole("option", { name: /Generating/ });

    await waitForQueryRun(() => {
      act(() => router.forward());
      secondResponse.resolve(GENERATED_FORMULA);
    });
    expect(getSidebarGroupings()).toEqual([GROUPING]);
    expect(screen.queryByText(GENERATED_FORMULA.name)).not.toBeInTheDocument();

    setupGenerateCustomExpressionEndpoint(GENERATED_FORMULA);
    await waitForQueryRun(() => userEvent.type(valueInput, "{Enter}"));
    expect(screen.getByText(GENERATED_FORMULA.name)).toBeInTheDocument();
    expect(screen.queryByTestId("formula-editor")).not.toBeInTheDocument();
    expect(fetchMock.callHistory.calls(GENERATE_FORMULA_PATH)).toHaveLength(3);
  });
});
