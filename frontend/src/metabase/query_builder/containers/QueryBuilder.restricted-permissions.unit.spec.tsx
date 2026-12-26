import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";

import { setupCardPivotQueryEndpoint } from "__support__/server-mocks";
import { mockGetBoundingClientRect, screen, within } from "__support__/ui";
import { registerVisualizations } from "metabase/visualizations/register";
import * as Lib from "metabase-lib";
import { SAMPLE_PROVIDER } from "metabase-lib/test-helpers";
import type {
  Card,
  Database,
  Dataset,
  FieldReference,
  User,
} from "metabase-types/api";
import {
  createMockCard,
  createMockCardQueryMetadata,
  createMockColumn,
  createMockDataset,
  createMockUser,
  createMockUserPermissions,
} from "metabase-types/api/mocks";
import {
  ORDERS,
  ORDERS_ID,
  createOrdersIdDatasetColumn,
  createOrdersTotalDatasetColumn,
  createSampleDatabase,
} from "metabase-types/api/mocks/presets";

import { setup, triggerVisualizationQueryChange } from "./test-utils";

registerVisualizations();

const CREATED_AT_MONTH_BREAKOUT: FieldReference = [
  "field",
  ORDERS.CREATED_AT,
  { "base-type": "type/DateTime", "temporal-unit": "month" },
];

const COUNT_AND_SUM_BY_MONTH_QUERY = Lib.toJsQuery(
  Lib.createTestQuery(SAMPLE_PROVIDER, {
    stages: [
      {
        source: { type: "table", id: ORDERS_ID },
        aggregations: [
          { type: "operator", operator: "count", args: [] },
          {
            type: "operator",
            operator: "sum",
            args: [{ type: "column", name: "TOTAL" }],
          },
        ],
        breakouts: [{ type: "column", name: "CREATED_AT", unit: "month" }],
      },
    ],
  }),
);

const PIVOT_CARD = createMockCard({
  id: 1,
  name: "Pivot question",
  display: "pivot",
  can_write: false,
  dataset_query: COUNT_AND_SUM_BY_MONTH_QUERY,
  visualization_settings: {
    "pivot_table.column_split": {
      rows: [CREATED_AT_MONTH_BREAKOUT],
      columns: [],
      values: [
        ["aggregation", 0],
        ["aggregation", 1],
      ],
    },
    // Without these settings, the pivot table adds them as it renders, and
    // the question becomes dirty.
    "pivot_table.column_widths": {
      leftHeaderWidths: [141],
      totalLeftHeaderWidths: 141,
      valueHeaderWidths: {},
    },
  },
});

const COMBO_CARD = createMockCard({
  id: 2,
  name: "Combo question",
  display: "combo",
  can_write: false,
  dataset_query: COUNT_AND_SUM_BY_MONTH_QUERY,
});

const CREATED_AT_COLUMN = createMockColumn({
  name: "CREATED_AT",
  display_name: "Created At: Month",
  base_type: "type/DateTime",
  effective_type: "type/DateTime",
  source: "breakout",
  field_ref: ["field", ORDERS.CREATED_AT, { "temporal-unit": "month" }],
  unit: "month",
});

const COUNT_COLUMN = createMockColumn({
  name: "count",
  display_name: "Count",
  base_type: "type/BigInteger",
  effective_type: "type/BigInteger",
  source: "aggregation",
  field_ref: ["aggregation", 0],
});

const SUM_COLUMN = createMockColumn({
  name: "sum",
  display_name: "Sum of Total",
  base_type: "type/Float",
  effective_type: "type/Float",
  source: "aggregation",
  field_ref: ["aggregation", 1],
});

const COUNT_AND_SUM_BY_MONTH_DATASET = createMockDataset({
  data: {
    cols: [CREATED_AT_COLUMN, COUNT_COLUMN, SUM_COLUMN],
    rows: [
      ["2025-01-01T00:00:00Z", 10, 100.5],
      ["2025-02-01T00:00:00Z", 20, 200.5],
    ],
  },
});

const PIVOT_DATASET = createMockDataset({
  data: {
    cols: [
      CREATED_AT_COLUMN,
      createMockColumn({
        name: "pivot-grouping",
        display_name: "pivot-grouping",
        base_type: "type/Integer",
        effective_type: "type/Integer",
        source: "breakout",
        field_ref: ["expression", "pivot-grouping"],
      }),
      COUNT_COLUMN,
      SUM_COLUMN,
    ],
    rows: [
      ["2025-01-01T00:00:00Z", 0, 10, 100.5],
      ["2025-02-01T00:00:00Z", 0, 20, 200.5],
      [null, 1, 30, 301],
    ],
  },
});

// Like the "readonly" user of the e2e tests: it can query data, but it can
// only view the collections.
const READ_ONLY_USER = createMockUser({
  can_write_any_collection: false,
  permissions: createMockUserPermissions({
    can_create_queries: true,
    can_create_native_queries: true,
  }),
});

// A user who could save a question, so the Save button only depends on
// whether the question changed.
const COLLECTION_WRITER_USER = createMockUser({
  can_write_any_collection: true,
  permissions: createMockUserPermissions({
    can_create_queries: true,
    can_create_native_queries: true,
  }),
});

// Like the "nodata" user of the e2e tests: it can curate collections, but it
// cannot create queries.
const NO_DATA_USER = createMockUser({
  can_write_any_collection: true,
  permissions: createMockUserPermissions({
    can_create_queries: false,
    can_create_native_queries: false,
  }),
});

const ORDERS_CARD = createMockCard({
  id: 3,
  name: "Orders",
  display: "table",
  dataset_query: Lib.toJsQuery(
    Lib.createTestQuery(SAMPLE_PROVIDER, {
      stages: [{ source: { type: "table", id: ORDERS_ID } }],
    }),
  ),
});

const ORDERS_DATASET = createMockDataset({
  data: {
    cols: [createOrdersIdDatasetColumn(), createOrdersTotalDatasetColumn()],
    rows: [
      [1, 39.72],
      [2, 117.03],
    ],
  },
});

// What a card query returns when the user's data access is blocked
const MISSING_PERMISSIONS_DATASET = createMockDataset({
  status: "failed",
  error: "You do not have permissions to run this query.",
  error_type: "missing-required-permissions",
  data: { cols: [], rows: [] },
});

// Without data permissions, the metadata of the question has no tables, so
// the question cannot be edited
const NO_DATA_DATABASE = createSampleDatabase({ tables: [] });

interface SetupOpts {
  card: Card;
  dataset: Dataset;
  currentUser: User;
  database?: Database;
}

async function setupQuestion({
  card,
  dataset,
  currentUser,
  database = createSampleDatabase(),
}: SetupOpts) {
  mockGetBoundingClientRect();
  if (card.display === "pivot") {
    setupCardPivotQueryEndpoint(card, dataset);
  }
  return setup({
    card,
    dataset,
    currentUser,
    database,
    metadata: createMockCardQueryMetadata({ databases: [database] }),
  });
}

function headerActionPanel() {
  return screen.getByTestId("qb-header-action-panel");
}

function queryBuilderHeader() {
  return screen.getByTestId("qb-header");
}

describe("QueryBuilder > users with restricted permissions", () => {
  describe("raw data toggle (metabase#11994)", () => {
    it.each([
      ["a read-only user", READ_ONLY_USER],
      ["a user who can write to collections", COLLECTION_WRITER_USER],
    ])(
      "does not show the raw data toggle for a pivot question, nor offer to save it, for %s",
      async (_userDescription, currentUser) => {
        await setupQuestion({
          card: PIVOT_CARD,
          dataset: PIVOT_DATASET,
          currentUser,
        });

        expect(await screen.findByTestId("pivot-table")).toBeInTheDocument();
        expect(
          fetchMock.callHistory.calls(`card-${PIVOT_CARD.id}-pivot-query`),
        ).toHaveLength(1);
        expect(
          screen.queryByLabelText("Switch to data"),
        ).not.toBeInTheDocument();
        expect(
          within(queryBuilderHeader()).queryByText(/Save/),
        ).not.toBeInTheDocument();
      },
    );

    it.each([
      ["a read-only user", READ_ONLY_USER],
      ["a user who can write to collections", COLLECTION_WRITER_USER],
    ])(
      "shows a combo question as raw data without changing the URL or offering to save it, for %s",
      async (_userDescription, currentUser) => {
        const { router } = await setupQuestion({
          card: COMBO_CARD,
          dataset: COUNT_AND_SUM_BY_MONTH_DATASET,
          currentUser,
        });
        const questionLocation = { ...router.location };

        expect(screen.queryByTestId("table-root")).not.toBeInTheDocument();
        await userEvent.click(screen.getByLabelText("Switch to data"));

        expect(await screen.findByTestId("table-root")).toBeInTheDocument();
        expect(router.location.pathname).toBe(questionLocation.pathname);
        expect(router.location.search).toBe(questionLocation.search);
        expect(router.location.hash).toBe(questionLocation.hash);
        expect(
          within(queryBuilderHeader()).queryByText(/Save/),
        ).not.toBeInTheDocument();
      },
    );

    it("offers to save the combo question once the user changes it", async () => {
      await setupQuestion({
        card: COMBO_CARD,
        dataset: COUNT_AND_SUM_BY_MONTH_DATASET,
        currentUser: COLLECTION_WRITER_USER,
      });

      await triggerVisualizationQueryChange();

      expect(
        await within(queryBuilderHeader()).findByText("Save"),
      ).toBeInTheDocument();
    });
  });

  describe("users without data permissions (metabase#22447, metabase#22449, metabase#22450)", () => {
    it("lets them view a question and change its visualization, but not save it or refresh it", async () => {
      await setupQuestion({
        card: ORDERS_CARD,
        dataset: ORDERS_DATASET,
        currentUser: NO_DATA_USER,
        database: NO_DATA_DATABASE,
      });

      expect(await screen.findByText("117.03")).toBeInTheDocument();

      const footer = screen.getByTestId("view-footer");
      expect(within(footer).getByTestId("viz-settings-button")).toBeVisible();
      await userEvent.click(within(footer).getByText("Visualization"));

      expect(screen.getByTestId("display-options-sensible")).toBeVisible();
      await userEvent.click(screen.getByTestId("more-charts-toggle"));
      await userEvent.click(screen.getByTestId("Line-button"));
      await userEvent.click(
        within(screen.getByTestId("Line-container")).getByLabelText(
          "gear icon",
        ),
      );
      expect(await screen.findByText("Line options")).toBeVisible();

      const saveButton = screen.getByTestId("qb-save-button");
      expect(saveButton).toHaveAttribute("data-disabled");
      await userEvent.hover(saveButton);
      expect(
        await screen.findByText(
          "You don't have permission to save this question.",
        ),
      ).toBeVisible();
      expect(
        within(headerActionPanel()).queryByLabelText("refresh icon"),
      ).not.toBeInTheDocument();
    });

    it("lets users who can query the data save and refresh the same question", async () => {
      await setupQuestion({
        card: ORDERS_CARD,
        dataset: ORDERS_DATASET,
        currentUser: NO_DATA_USER,
      });

      expect(await screen.findByText("117.03")).toBeInTheDocument();

      await userEvent.click(screen.getByText("Visualization"));
      await userEvent.click(screen.getByTestId("more-charts-toggle"));
      await userEvent.click(screen.getByTestId("Line-button"));

      expect(screen.getByTestId("qb-save-button")).not.toHaveAttribute(
        "data-disabled",
      );
      expect(
        within(headerActionPanel()).getByLabelText("refresh icon"),
      ).toBeInTheDocument();
    });

    it("hides the visualization settings and the refresh button when their data access is blocked", async () => {
      await setupQuestion({
        card: ORDERS_CARD,
        dataset: MISSING_PERMISSIONS_DATASET,
        currentUser: NO_DATA_USER,
        database: NO_DATA_DATABASE,
      });

      expect(
        await within(screen.getByTestId("query-builder-main")).findByText(
          "Sorry, you don't have permission to run this query.",
        ),
      ).toBeVisible();
      const footer = screen.getByTestId("view-footer");
      expect(
        within(footer).queryByTestId("viz-settings-button"),
      ).not.toBeInTheDocument();
      expect(
        within(footer).queryByText("Visualization"),
      ).not.toBeInTheDocument();
      expect(
        within(headerActionPanel()).queryByLabelText("refresh icon"),
      ).not.toBeInTheDocument();
    });
  });
});
