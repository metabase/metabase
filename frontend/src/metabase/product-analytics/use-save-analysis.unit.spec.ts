import { act } from "@testing-library/react";

import { createMockMetadata } from "__support__/metadata";
import {
  findRequestBodies,
  setupCardCreateEndpoint,
  setupCardEndpoints,
  setupDashboardEndpoints,
} from "__support__/server-mocks";
import { createMockState } from "__support__/state";
import { renderHookWithProviders } from "__support__/ui";
import { checkNotNull } from "metabase/utils/types";
import { registerVisualizations } from "metabase/visualizations/register";
import * as Lib from "metabase-lib";
import * as LibAnalysis from "metabase-lib/analysis";
import { SAMPLE_PROVIDER } from "metabase-lib/test-helpers";
import Question from "metabase-lib/v1/Question";
import type { Card } from "metabase-types/api";
import {
  createMockCard,
  createMockDashboard,
  createMockDashboardCard,
  createMockProductAnalysis,
  createMockUser,
} from "metabase-types/api/mocks";
import {
  ORDERS_ID,
  createSampleDatabase,
} from "metabase-types/api/mocks/presets";

import {
  EVENTS_PROVIDER,
  createHabitAnalysis,
  getTableQuery,
} from "./test-utils";
import {
  JUST_CREATED_STATE,
  isJustCreated,
} from "./use-add-to-dashboard-toast";
import { useSaveAnalysis } from "./use-save-analysis";

registerVisualizations();

const METADATA = createMockMetadata({ databases: [createSampleDatabase()] });

const DATASET_QUERY = Lib.toJsQuery(getTableQuery(SAMPLE_PROVIDER, ORDERS_ID));

const ANALYSIS = createHabitAnalysis(ORDERS_ID, EVENTS_PROVIDER, {
  granularity: "week",
});

/** What a save sends, apart from where it goes. */
const CARD = {
  name: "Habit analysis on Orders",
  type: "product-analysis",
  display: "bar",
  visualization_settings: { "graph.dimensions": ["__mb_periods"] },
  product_analysis: LibAnalysis.toJsAnalysis(ANALYSIS),
} as const;

const SAVED_CARD = createMockCard({
  id: 7,
  name: "Weekly habit",
  type: "product-analysis",
  product_analysis: createMockProductAnalysis(),
});

type SetupOpts = {
  savedCard?: Card;
  isIncomplete?: boolean;
  hasUnsavedChanges?: boolean;
  canWriteToCollections?: boolean;
};

const setup = ({
  savedCard,
  isIncomplete = false,
  hasUnsavedChanges = false,
  canWriteToCollections = true,
}: SetupOpts = {}) => {
  setupCardCreateEndpoint();
  if (savedCard !== undefined) {
    setupCardEndpoints(savedCard);
  }
  const { result, router } = renderHookWithProviders(
    () =>
      useSaveAnalysis({
        savedCard,
        name: CARD.name,
        analysis: ANALYSIS,
        isIncomplete,
        datasetQuery: DATASET_QUERY,
        display: CARD.display,
        vizSettings: { "graph.dimensions": ["__mb_periods"] },
        hasUnsavedChanges,
        createdState: JUST_CREATED_STATE,
      }),
    {
      withRouter: true,
      initialRoute: "/product-analysis/new?kind=habit&table=1",
      storeInitialState: createMockState({
        currentUser: createMockUser({
          can_write_any_collection: canWriteToCollections,
        }),
      }),
    },
  );
  return { result, router: checkNotNull(router) };
};

const getQuestion = (card: Partial<Card>) =>
  new Question(
    createMockCard({ ...card, dataset_query: DATASET_QUERY }),
    METADATA,
  );

const getRequestBodies = (method: "POST" | "PUT", urlSuffix: string) =>
  findRequestBodies({ method, urlSuffix });

describe("useSaveAnalysis", () => {
  it("doesn't save an analysis that still has setup to do", () => {
    const { result } = setup({ isIncomplete: true });

    expect(result.current.canSave).toBe(true);
    expect(result.current.isSaveDisabled).toBe(true);

    act(() => result.current.handleSave());

    expect(result.current.saveModal).toBeUndefined();
  });

  it("creates a card from the analysis, and opens it", async () => {
    const { result, router } = setup();

    act(() => result.current.handleSave());
    await act(() =>
      result.current.handleCreate(
        getQuestion({
          name: "Weekly habit",
          description: "Who comes back",
          collection_id: 5,
          dashboard_id: null,
        }),
      ),
    );

    expect(await getRequestBodies("POST", "/api/card")).toEqual([
      {
        ...CARD,
        name: "Weekly habit",
        description: "Who comes back",
        collection_id: 5,
        size: { size_x: expect.any(Number), size_y: expect.any(Number) },
      },
    ]);
    expect(router.location.pathname).toBe("/product-analysis/1");
    expect(isJustCreated(router.location.state)).toBe(true);
  });

  it("opens a dashboard it creates the card in, in edit mode, at the card", async () => {
    setupDashboardEndpoints(
      createMockDashboard({
        id: 3,
        name: "Growth",
        dashcards: [createMockDashboardCard({ id: 9, card_id: 1 })],
      }),
    );
    const { result, router } = setup();

    act(() => result.current.handleSave());
    await act(() =>
      result.current.handleCreate(
        getQuestion({ name: "Weekly habit", dashboard_id: 3 }),
        { dashboardTabId: 4 },
      ),
    );

    expect(await getRequestBodies("POST", "/api/card")).toMatchObject([
      { dashboard_id: 3, dashboard_tab_id: 4 },
    ]);
    expect(router.location.pathname).toBe("/dashboard/3-growth");
    expect(router.location.search).toBe("?tab=4");
    expect(router.location.hash).toBe("#edit&scrollTo=9");
  });

  it("replaces a saved card's analysis", async () => {
    const { result } = setup({
      savedCard: SAVED_CARD,
      hasUnsavedChanges: true,
    });

    act(() => result.current.handleSave());
    await act(() => result.current.handleReplace());

    expect(await getRequestBodies("PUT", `/api/card/${SAVED_CARD.id}`)).toEqual(
      [
        {
          display: CARD.display,
          visualization_settings: CARD.visualization_settings,
          product_analysis: CARD.product_analysis,
        },
      ],
    );
    expect(result.current.saveModal).toBeUndefined();
  });

  it("renames a saved card, unless the name is the same", async () => {
    const { result } = setup({ savedCard: SAVED_CARD });

    await act(() => result.current.handleRename(SAVED_CARD.name));
    await act(() => result.current.handleRename("Monthly habit"));

    expect(await getRequestBodies("PUT", `/api/card/${SAVED_CARD.id}`)).toEqual(
      [{ name: "Monthly habit" }],
    );
  });

  it("doesn't save a saved analysis without unsaved changes", () => {
    const { result } = setup({ savedCard: SAVED_CARD });

    expect(result.current.canSave).toBe(false);
  });

  it("saves a saved analysis with unsaved changes", () => {
    const { result } = setup({
      savedCard: SAVED_CARD,
      hasUnsavedChanges: true,
    });

    expect(result.current.canSave).toBe(true);
    expect(result.current.isSaveDisabled).toBe(false);
  });

  it("lets a viewer who can't edit the card save a copy, but not rename it", () => {
    const { result } = setup({
      savedCard: { ...SAVED_CARD, can_write: false },
      hasUnsavedChanges: true,
    });

    expect(result.current.canSave).toBe(true);
    expect(result.current.canRename).toBe(false);
  });

  it("doesn't save without a collection to save into", () => {
    const { result } = setup({ canWriteToCollections: false });

    expect(result.current.canSave).toBe(false);
  });

  it("doesn't save or rename an archived analysis", () => {
    const { result } = setup({
      savedCard: { ...SAVED_CARD, archived: true },
      hasUnsavedChanges: true,
    });

    expect(result.current.canSave).toBe(false);
    expect(result.current.canRename).toBe(false);
  });
});
