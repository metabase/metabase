/* eslint-disable i18next/no-literal-string */
import userEvent from "@testing-library/user-event";
import { getInstanceByDom } from "echarts/core";
import fetchMock from "fetch-mock";
import type { ComponentPropsWithoutRef } from "react";

import { setupEnterprisePlugins } from "__support__/enterprise";
import {
  setupAdhocQueryMetadataEndpoint,
  setupAlertsEndpoints,
  setupBookmarksEndpoints,
  setupCardDataset,
  setupCardQueryEndpoints,
  setupCardQueryMetadataEndpoint,
  setupCardsEndpoints,
  setupCollectionByIdEndpoint,
  setupCollectionsEndpoints,
  setupDatabasesEndpoints,
  setupFieldValuesEndpoint,
  setupGetUserKeyValueEndpoint,
  setupModelIndexEndpoints,
  setupPropertiesEndpoints,
  setupRecentViewsAndSelectionsEndpoints,
  setupRecentViewsEndpoints,
  setupSearchEndpoints,
  setupTimelinesEndpoints,
  setupUserMetabotPermissionsEndpoint,
} from "__support__/server-mocks";
import { mockSettings } from "__support__/settings";
import { createMockState } from "__support__/state";
import {
  act,
  fireEvent,
  renderWithProviders,
  screen,
  waitFor,
  waitForLoaderToBeRemoved,
  within,
} from "__support__/ui";
import { LOAD_COMPLETE_FAVICON } from "metabase/common/hooks/constants";
import { serializeCardForUrl } from "metabase/common/utils/card";
import { NewItemMenu } from "metabase/nav/components/NewItemMenu";
import type { State } from "metabase/redux/store";
import { Route } from "metabase/router";
import { checkNotNull } from "metabase/utils/types";
import { ECHARTS_TOOLTIP_CONTAINER_CLASS } from "metabase/viz-core";
import * as Lib from "metabase-lib";
import { DEFAULT_TEST_QUERY, SAMPLE_PROVIDER } from "metabase-lib/test-helpers";
import type {
  Bookmark,
  Card,
  CardQueryMetadata,
  Collection,
  Database,
  Dataset,
  Settings,
  Timeline,
  TokenFeatures,
  UnsavedCard,
  User,
} from "metabase-types/api";
import {
  createMockCard,
  createMockCardQueryMetadata,
  createMockCollection,
  createMockColumn,
  createMockDataset,
  createMockFieldValues,
  createMockModelIndex,
  createMockSettings,
  createMockTokenFeatures,
  createMockUnsavedCard,
  createMockUser,
  createMockUserPermissions,
} from "metabase-types/api/mocks";
import {
  ORDERS,
  ORDERS_ID,
  SAMPLE_DB_ID,
  createSampleDatabase,
} from "metabase-types/api/mocks/presets";

import { getIsRunning } from "../store/selectors";

import { QueryBuilder } from "./QueryBuilder";

export const TEST_DB = createSampleDatabase();

export const TEST_CARD = createMockCard({
  id: 1,
  name: "Test card",
  type: "model",
  dataset_query: Lib.toJsQuery(
    Lib.createTestQuery(SAMPLE_PROVIDER, DEFAULT_TEST_QUERY),
  ),
});

export const TEST_TIME_SERIES_WITH_DATE_BREAKOUT_CARD = createMockCard({
  ...TEST_CARD,
  type: "question",
  dataset_query: Lib.toJsQuery(
    Lib.createTestQuery(SAMPLE_PROVIDER, {
      stages: [
        {
          source: { type: "table", id: ORDERS_ID },
          aggregations: [{ type: "operator", operator: "count", args: [] }],
          breakouts: [{ type: "column", name: "CREATED_AT" }],
        },
      ],
    }),
  ),
});

export const TEST_TIME_SERIES_WITH_CUSTOM_DATE_BREAKOUT_CARD = createMockCard({
  ...TEST_CARD,
  type: "question",
  dataset_query: Lib.toJsQuery(
    Lib.createTestQuery(SAMPLE_PROVIDER, {
      stages: [
        {
          source: { type: "table", id: ORDERS_ID },
          expressions: [
            {
              name: "Custom Created At",
              value: { type: "column", name: "CREATED_AT" },
            },
          ],
          aggregations: [{ type: "operator", operator: "count", args: [] }],
          breakouts: [{ type: "column", name: "Custom Created At" }],
        },
      ],
    }),
  ),
});

export const TEST_CARD_VISUALIZATION = createMockCard({
  ...TEST_CARD,
  dataset_query: Lib.toJsQuery(
    Lib.createTestQuery(SAMPLE_PROVIDER, {
      stages: [{ source: { type: "table", id: ORDERS_ID } }],
    }),
  ),
});

export const TEST_MODEL_CARD = createMockCard({
  dataset_query: Lib.toJsQuery(
    Lib.createTestQuery(SAMPLE_PROVIDER, {
      stages: [{ source: { type: "table", id: ORDERS_ID }, limit: 1 }],
    }),
  ),
  type: "model",
  display: "table",
  description: "Test description",
});

export const TEST_MODEL_CARD_SLUG = [
  TEST_MODEL_CARD.id,
  TEST_MODEL_CARD.name.toLowerCase(),
].join("-");

const TEST_NATIVE_QUERY = Lib.createTestNativeQuery(SAMPLE_PROVIDER, {
  query: "SELECT 1",
});

export const TEST_NATIVE_CARD = createMockCard({
  query_type: "native",
  dataset_query: Lib.toJsQuery(TEST_NATIVE_QUERY),
});

export const TEST_NATIVE_CARD_DATASET = createMockDataset({
  json_query: Lib.toJsQuery(TEST_NATIVE_QUERY),
  database_id: SAMPLE_DB_ID,
  status: "completed",
  row_count: 1,
  running_time: 35,
});

export const TEST_UNSAVED_NATIVE_CARD = createMockUnsavedCard({
  dataset_query: Lib.toJsQuery(TEST_NATIVE_QUERY),
});

export const TEST_STRUCTURED_CARD = createMockCard({
  name: "Orders question",
  dataset_query: Lib.toJsQuery(
    Lib.createTestQuery(SAMPLE_PROVIDER, {
      stages: [{ source: { type: "table", id: ORDERS_ID }, limit: 1 }],
    }),
  ),
});

export const TEST_UNSAVED_STRUCTURED_CARD = createMockUnsavedCard({
  dataset_query: Lib.toJsQuery(
    Lib.createTestQuery(SAMPLE_PROVIDER, {
      stages: [{ source: { type: "table", id: ORDERS_ID } }],
    }),
  ),
});

export const TEST_MODEL_DATASET_COLUMN = createMockColumn({
  name: "ID",
  source: "fields",
  display_name: "ID",
  description: "test",
  field_ref: ["field", ORDERS.ID, null],
});

export const TEST_MODEL_DATASET = createMockDataset({
  data: {
    rows: [["1"]],
    cols: [TEST_MODEL_DATASET_COLUMN],
  },
  database_id: SAMPLE_DB_ID,
  status: "completed",
  context: "question",
  row_count: 1,
  running_time: 35,
});

export const TEST_COLLECTION = createMockCollection();

const TestQueryBuilder = (
  props: ComponentPropsWithoutRef<typeof QueryBuilder>,
) => {
  return (
    <div data-testid="test-container">
      <link rel="icon" />
      <QueryBuilder {...props} />
    </div>
  );
};

const TestHome = () => <NewItemMenu trigger={<button>New</button>} />;

const TestRedirect = () => <div />;

const isSavedCard = (card: Card | UnsavedCard | null): card is Card => {
  return card !== null && "id" in card;
};

interface SetupOpts {
  card: Card | UnsavedCard | null;
  bookmarks?: Bookmark[];
  dataset?: Dataset;
  database?: Database;
  echoQueryParameters?: boolean;
  initialRoute?: string;
  metadata?: CardQueryMetadata;
  timelines?: Timeline[];
  timelinesResponse?: () => Promise<Timeline[]>;
  withUndos?: boolean;
  currentUser?: User;
  /**
   * Overrides of the instance settings, in the store and in
   * GET /api/session/properties.
   */
  settings?: Partial<Settings>;
  /**
   * Set to false to look at the page while the question is still loading.
   */
  waitForLoad?: boolean;
  hasAcknowledgedModelModal?: boolean;
  collections?: Collection[];
  tokenFeatures?: Partial<TokenFeatures>;
  /**
   * The query builder reads `window.location` to decide whether a URL update
   * adds a history entry, as it does in a browser. The memory test router
   * leaves `window.location` alone, so back and forward land on duplicate
   * entries. This keeps `window.location` in step with the router. Reset it in
   * `afterEach` with `window.history.replaceState(null, "", "/")`.
   */
  syncWindowLocation?: boolean;
  hasEnterprisePlugins?: boolean;
}

export const setup = async ({
  card,
  bookmarks = [],
  dataset = createMockDataset(),
  database = TEST_DB,
  echoQueryParameters = false,
  initialRoute = `/question${
    card == null
      ? ""
      : isSavedCard(card)
        ? `/${card.id}`
        : `#${serializeCardForUrl(card)}`
  }`,
  metadata = createMockCardQueryMetadata({ databases: [database] }),
  timelines = [],
  timelinesResponse,
  withUndos = false,
  currentUser = createMockUser({
    permissions: createMockUserPermissions({
      can_create_queries: true,
      can_create_native_queries: true,
    }),
  }),
  settings = {},
  waitForLoad = true,
  hasAcknowledgedModelModal = false,
  collections = [TEST_COLLECTION],
  tokenFeatures,
  syncWindowLocation = false,
  hasEnterprisePlugins = false,
}: SetupOpts) => {
  const instanceSettings = mockSettings({
    "site-url": "http://localhost:3000",
    ...(tokenFeatures && {
      "token-features": createMockTokenFeatures(tokenFeatures),
    }),
    ...settings,
  });
  if (hasEnterprisePlugins) {
    setupEnterprisePlugins();
  }

  setupUserMetabotPermissionsEndpoint();
  setupDatabasesEndpoints([database]);
  setupCardDataset({ dataset });
  setupSearchEndpoints([]);
  setupPropertiesEndpoints(createMockSettings(settings));
  setupCollectionsEndpoints({ collections: [] });
  setupBookmarksEndpoints(bookmarks);
  setupTimelinesEndpoints(timelinesResponse ?? timelines);
  setupCollectionByIdEndpoint({ collections });
  setupFieldValuesEndpoint(
    createMockFieldValues({ field_id: Number(ORDERS.QUANTITY) }),
  );
  setupRecentViewsEndpoints([]);
  setupRecentViewsAndSelectionsEndpoints([]);
  setupGetUserKeyValueEndpoint({
    namespace: "user_acknowledgement",
    key: "turn_into_model_modal",
    value: hasAcknowledgedModelModal,
  });

  setupAdhocQueryMetadataEndpoint(metadata);

  if (isSavedCard(card)) {
    setupCardsEndpoints([card]);
    setupCardQueryMetadataEndpoint(card, metadata);
    setupCardQueryEndpoints(card, dataset, {
      echoParameters: echoQueryParameters,
    });
    setupAlertsEndpoints(card, []);
    setupModelIndexEndpoints(card.id, []);
  }

  if (card === null) {
    fetchMock.get("path:/api/model-index", [createMockModelIndex()]);
  }

  const mockEventListener = jest.spyOn(window, "addEventListener");

  if (syncWindowLocation) {
    window.history.replaceState(null, "", initialRoute);
  }

  const { container, router, store } = renderWithProviders(
    <>
      <Route>
        <Route path="/" element={<TestHome />} />
        <Route path="/model">
          <Route path="query" element={<TestQueryBuilder />} />
          <Route path="columns" element={<TestQueryBuilder />} />
          <Route path="metadata" element={<TestQueryBuilder />} />
          <Route path="notebook" element={<TestQueryBuilder />} />
          <Route path=":slug" element={<TestQueryBuilder />} />
          <Route path=":slug/query" element={<TestQueryBuilder />} />
          <Route path=":slug/columns" element={<TestQueryBuilder />} />
          <Route path=":slug/metadata" element={<TestQueryBuilder />} />
          <Route path=":slug/notebook" element={<TestQueryBuilder />} />
          <Route path=":slug/:objectId" element={<TestQueryBuilder />} />
        </Route>
        <Route path="/question">
          <Route index element={<TestQueryBuilder />} />
          <Route path="notebook" element={<TestQueryBuilder />} />
          <Route path=":slug" element={<TestQueryBuilder />} />
          <Route path=":slug/notebook" element={<TestQueryBuilder />} />
        </Route>
        <Route path="/redirect" element={<TestRedirect />} />
      </Route>
    </>,
    {
      withRouter: true,
      withUndos,
      initialRoute,
      storeInitialState: createMockState({
        currentUser,
        settings: instanceSettings,
      }),
    },
  );

  if (syncWindowLocation) {
    checkNotNull(router).onLocationChange(({ pathname, search, hash }) => {
      window.history.replaceState(null, "", `${pathname}${search}${hash}`);
    });
  }

  const result = {
    container,
    router: checkNotNull(router),
    mockEventListener,
    store,
  };

  if (!waitForLoad) {
    return result;
  }

  await waitForLoaderToBeRemoved();
  const opensSavedQuestion =
    isSavedCard(card) &&
    /^\/(question|model)\//.test(initialRoute) &&
    !initialRoute.includes("/notebook");
  if (opensSavedQuestion) {
    await waitForQueryToFinish(store);
  } else {
    await waitForQueryToStart();
  }

  return result;
};

/**
 * True when `actual` has every key of `expected`, recursively. Arrays must have
 * the same length, so an extra clause in the request does not match.
 */
export function matchesShape(actual: unknown, expected: unknown): boolean {
  if (Array.isArray(expected)) {
    return (
      Array.isArray(actual) &&
      actual.length === expected.length &&
      expected.every((item, index) => matchesShape(actual[index], item))
    );
  }
  if (typeof expected === "object" && expected !== null) {
    if (typeof actual !== "object" || actual === null) {
      return false;
    }
    return Object.entries(expected).every(([key, value]) =>
      matchesShape(Object.getOwnPropertyDescriptor(actual, key)?.value, value),
    );
  }
  return actual === expected;
}

/**
 * QueryBuilder starts running a question from a timer, after its loader is gone.
 * The timer fires here inside act(), so the start of the run cannot update the
 * page after the test.
 */
export const waitForQueryToStart = async () => {
  await act(() => new Promise((resolve) => setTimeout(resolve, 0)));
};

const QUERY_RUN_PATH = /^\/api\/(card\/\d+\/query|dataset)$/;

/**
 * A saved question runs its query as it opens. The loader can be gone before
 * the question is even loaded, so this waits for the run's request and then for
 * the run to end, and the result cannot update the page after the test.
 */
export const waitForQueryToFinish = async (store: {
  getState: () => State;
}) => {
  await waitFor(() =>
    expect(
      fetchMock.callHistory
        .calls()
        .some((call) => QUERY_RUN_PATH.test(new URL(call.url).pathname)),
    ).toBe(true),
  );
  await waitFor(() => expect(getIsRunning(store.getState())).toBe(false));
};

export const triggerNativeQueryChange = async () => {
  await waitForNativeQueryEditorReady();

  const inputArea = within(
    screen.getByTestId("mock-native-query-editor"),
  ).getByRole("textbox");

  await userEvent.click(inputArea);
  await userEvent.type(inputArea, "0");
  await userEvent.tab();
};

export const triggerMetadataChange = async () => {
  await waitFor(() => {
    expect(screen.getByLabelText("Display name")).toBeInTheDocument();
  });

  const columnDisplayName = screen.getByLabelText("Display name");

  await userEvent.click(columnDisplayName);
  await userEvent.type(columnDisplayName, "X");
  await userEvent.tab();
};

export const triggerVisualizationQueryChange = async () => {
  await userEvent.click(screen.getByText("Filter"));

  const popover = screen.getByRole("dialog");
  await userEvent.click(within(popover).getByText("Total"));
  const maxInput = within(popover).getByPlaceholderText("Max");
  await userEvent.type(maxInput, "1000");
  await userEvent.click(await screen.findByText("Apply filter"));
};

export const triggerNotebookQueryChange = async () => {
  await userEvent.click(await screen.findByText("Row limit"));

  const rowLimitInput = await within(
    screen.getByTestId("step-limit-0-0"),
  ).findByPlaceholderText("Enter a limit");

  await userEvent.click(rowLimitInput);
  await userEvent.type(rowLimitInput, "1");
  await userEvent.tab();
};

/**
 * Reverts triggerNotebookQueryChange call
 */
export const revertNotebookQueryChange = async () => {
  const limitStep = screen.getByTestId("step-limit-0-0");
  const limitInput =
    await within(limitStep).findByPlaceholderText("Enter a limit");

  await userEvent.click(limitInput);
  await userEvent.type(limitInput, "{backspace}");
  await userEvent.tab();
};

export const waitForSaveChangesToBeEnabled = async () => {
  await waitFor(() => {
    expect(screen.getByRole("button", { name: "Save changes" })).toBeEnabled();
  });
};

export const waitForSaveChangesToBeDisabled = async () => {
  await waitFor(() => {
    expect(screen.getByRole("button", { name: "Save changes" })).toBeDisabled();
  });
};

export const waitForSaveToBeEnabled = async () => {
  await waitFor(() => {
    expect(screen.getByText("Save")).toBeEnabled();
  });
};

export const saveQuestion = async () => {
  await waitForSaveToBeEnabled();
  await userEvent.click(screen.getByText("Save"));
  await userEvent.click(
    within(screen.getByTestId("save-question-modal")).getByText("Save"),
  );
  await waitFor(() => {
    expect(screen.queryByTestId("save-question-modal")).not.toBeInTheDocument();
  });
};

export const waitForNativeQueryEditorReady = async () => {
  await waitFor(() => {
    expect(screen.getByTestId("mock-native-query-editor")).toBeInTheDocument();
  });
};

export const waitForFaviconReady = async (container: HTMLElement) => {
  await waitFor(() => {
    const faviconLink = container.querySelector("link[rel=icon]");
    expect(faviconLink).toHaveAttribute("href", LOAD_COMPLETE_FAVICON);
  });
};

export type ChartPoint = { x: number; y: number };
export type ChartInstance = NonNullable<ReturnType<typeof getInstanceByDom>>;
export type ChartElement = { type: string; style?: { fill?: unknown } };

export async function getChartInstance() {
  const chart = await screen.findByTestId("chart-container");
  await waitFor(() => expect(getInstanceByDom(chart)).toBeDefined());
  return checkNotNull(getInstanceByDom(chart));
}

export function getSeriesColor(instance: ChartInstance, seriesIndex: number) {
  const { series } = instance.getOption();
  const seriesOption = Array.isArray(series) ? series[seriesIndex] : undefined;
  return checkNotNull(seriesOption?.itemStyle?.color);
}

/**
 * The coordinates of a point that hits a chart element. zrender finds the
 * hovered element by geometry rather than by DOM target. Matching elements are
 * ordered from left to right.
 */
export function getChartElementPoint(
  instance: ChartInstance,
  isTarget: (element: ChartElement) => boolean,
  index: number,
): ChartPoint {
  const zr = instance.getZr();
  const elements = zr.storage
    .getDisplayList()
    .filter((element) => isTarget(element))
    .map((element) => {
      const rect = element.getBoundingRect().clone();
      rect.applyTransform(element.getComputedTransform());
      return { element, rect };
    })
    .filter(({ rect }) => rect.width > 0 && rect.height > 0)
    .sort((a, b) => a.rect.x - b.rect.x || a.rect.y - b.rect.y);
  const { element, rect } = checkNotNull(elements.at(index));
  const STEPS = 20;
  for (let i = 1; i < STEPS; i++) {
    for (let j = 1; j < STEPS; j++) {
      const x = rect.x + (rect.width * i) / STEPS;
      const y = rect.y + (rect.height * j) / STEPS;
      if (zr.handler.findHover(x, y).target === element) {
        return { x, y };
      }
    }
  }
  throw new Error(`No point hits the chart element at ${index}`);
}

export function moveChartPointer(
  instance: ChartInstance,
  { x, y }: ChartPoint,
  { click }: { click: boolean },
) {
  const root = instance.getZr().painter.getViewportRoot();
  fireEvent.mouseMove(root, { clientX: x, clientY: y });
  if (click) {
    fireEvent.mouseDown(root, { clientX: x, clientY: y });
    fireEvent.mouseUp(root, { clientX: x, clientY: y });
    fireEvent.click(root, { clientX: x, clientY: y });
  }
}

export function assertTooltipRow(
  tooltip: HTMLElement,
  { name, value, color }: TooltipRow,
) {
  // a tooltip row is a table row with no accessible name
  const row = checkNotNull(within(tooltip).getByText(name).closest("tr"));
  expect(within(row).getByText(value)).toBeInTheDocument();
  if (color) {
    // the series color is a styled marker with no role or label
    expect(row.querySelector("td span")).toHaveClass(
      `marker-${color.replace("#", "")}`,
    );
  }
}

export interface TooltipRow {
  name: string;
  value: string;
  color?: string;
}

/**
 * Checks the tooltip header, its rows, and that the tooltip is drawn in a
 * fixed container, so it is not clipped by the chart. ECharts redraws its
 * tooltip as it updates, so each try queries it again.
 */
export async function assertTooltip({
  header,
  rows,
}: {
  header: string;
  rows: TooltipRow[];
}) {
  await waitFor(() => {
    const tooltip = screen.getByTestId("echarts-tooltip");
    expect(
      within(tooltip).getByTestId("echarts-tooltip-header").textContent,
    ).toBe(header);
    rows.forEach((row) => assertTooltipRow(tooltip, row));
    const container = checkNotNull(
      tooltip.closest(`.${ECHARTS_TOOLTIP_CONTAINER_CLASS}`),
    );
    expect(window.getComputedStyle(container).position).toBe("fixed");
  });
}

/** Closes the open drill popover, as a user does before the next click */
export async function closeDrillPopover() {
  if (screen.queryByTestId("click-actions-view")) {
    await userEvent.keyboard("{Escape}");
    await waitFor(() =>
      expect(
        screen.queryByTestId("click-actions-view"),
      ).not.toBeInTheDocument(),
    );
  }
}

/**
 * Clicks the cell with the text. With `rowId` and `column`, clicks the cell of
 * that column, by header name, in the row whose first cell is `rowId`.
 */
export async function clickCell(
  text: string,
  { rowId, column }: { rowId?: string; column?: string } = {},
) {
  await closeDrillPopover();
  await screen.findAllByTestId("cell-data");
  const rows = screen
    .getAllByRole("row")
    .map((row) => within(row).queryAllByRole("gridcell"))
    .filter((cells) => cells.length > 0);
  // the row index column has a header but no grid cells
  const headers = screen
    .getAllByRole("columnheader")
    .map((header) => header.textContent)
    .filter((name) => name !== "");
  const cell =
    rowId !== undefined && column !== undefined
      ? rows.find((cells) => cells[0].textContent === rowId)?.[
          headers.indexOf(column)
        ]
      : rows.flat().find((cell) => cell.textContent === text);
  expect(cell).toBeDefined();
  expect(cell?.textContent).toBe(text);
  await userEvent.click(checkNotNull(cell));
  return screen.findByTestId("click-actions-view");
}

export function expectTexts(container: HTMLElement, texts: string[]) {
  texts.forEach((text) => {
    expect(within(container).getByText(text)).toBeInTheDocument();
  });
}

export function expectHeaderIcons(container: HTMLElement) {
  ["arrow_down", "arrow_up", "gear"].forEach((icon) => {
    expect(
      within(container).getByLabelText(`${icon} icon`),
    ).toBeInTheDocument();
  });
}
