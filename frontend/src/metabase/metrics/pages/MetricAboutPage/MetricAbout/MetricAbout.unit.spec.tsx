import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";

import {
  setupCardEndpoints,
  setupCardQueryMetadataEndpoint,
  setupDatabaseEndpoints,
  setupMetricDatasetEndpoint,
  setupMetricEndpoint,
} from "__support__/server-mocks";
import { createMockState } from "__support__/state";
import { renderWithProviders, screen, waitFor, within } from "__support__/ui";
import type { MetricUrlOpts } from "metabase/common/metrics/types";
import { Route } from "metabase/router";
import { registerVisualizations } from "metabase/visualizations/register";
import * as Lib from "metabase-lib";
import { SAMPLE_PROVIDER } from "metabase-lib/test-helpers";
import type { Card, Dataset, DatasetColumn, Metric } from "metabase-types/api";
import {
  createMockCard,
  createMockCardQueryMetadata,
  createMockColumn,
  createMockDataset,
  createMockDatasetData,
  createMockMetric,
  createMockMetricDimension,
  createMockNumericColumn,
} from "metabase-types/api/mocks";
import {
  ORDERS,
  ORDERS_ID,
  PRODUCTS,
  PRODUCTS_ID,
  SAMPLE_DB_ID,
  createSampleDatabase,
} from "metabase-types/api/mocks/presets";

import { MetricAbout } from "./MetricAbout";

registerVisualizations();

const SAMPLE_DB = createSampleDatabase();

const mockUrls = {
  about: ({ id }: MetricUrlOpts) => `/metric/${id}`,
  overview: ({ id }: MetricUrlOpts) => `/metric/${id}/overview`,
  query: ({ id }: MetricUrlOpts) => `/metric/${id}/query`,
  dimensions: ({ id }: MetricUrlOpts) => `/metric/${id}/dimensions`,
  dependencies: ({ id }: MetricUrlOpts) => `/metric/${id}/dependencies`,
  caching: ({ id }: MetricUrlOpts) => `/metric/${id}/caching`,
  history: ({ id }: MetricUrlOpts) => `/metric/${id}/history`,
};

function makeMetricCard(resultMetadata: DatasetColumn[]): Card {
  return createMockCard({
    id: 42,
    type: "metric",
    database_id: SAMPLE_DB_ID,
    table_id: ORDERS_ID,
    result_metadata: resultMetadata,
    dataset_query: Lib.createTestJsQuery(SAMPLE_PROVIDER, {
      stages: [
        {
          source: { type: "table", id: ORDERS_ID },
          aggregations: [{ type: "operator", operator: "count", args: [] }],
        },
      ],
    }),
  });
}

const SCALAR_DATASET = createMockDataset({
  data: createMockDatasetData({
    cols: [createMockNumericColumn({ name: "count" })],
    rows: [[150]],
  }),
});

const TIME_SERIES = createMockDataset({
  data: createMockDatasetData({
    cols: [
      createMockColumn({
        name: "created_at",
        display_name: "Created At: Month",
        base_type: "type/DateTime",
        unit: "month",
      }),
      createMockNumericColumn({ name: "count" }),
    ],
    rows: [
      ["2023-12-01T00:00:00Z", 100],
      ["2024-01-01T00:00:00Z", 150],
    ],
  }),
});

const BINNED_NUMERIC_DATASET = createMockDataset({
  data: createMockDatasetData({
    cols: [
      createMockColumn({
        name: "quantity",
        display_name: "Quantity: 8 bins",
        base_type: "type/Integer",
        effective_type: "type/Integer",
        binning_info: {
          binning_strategy: "num-bins",
          min_value: 0,
          max_value: 100,
          num_bins: 8,
          bin_width: 12.5,
        },
      }),
      createMockNumericColumn({ name: "count" }),
    ],
    rows: [
      [0, 10],
      [12.5, 20],
    ],
  }),
});

interface SetupOptions {
  metric?: Metric;
  metricDataset?: Dataset;
}

function setup(
  card: Card,
  dataset: Dataset = SCALAR_DATASET,
  { metric, metricDataset }: SetupOptions = {},
) {
  setupDatabaseEndpoints(SAMPLE_DB);
  setupCardEndpoints(card);
  setupCardQueryMetadataEndpoint(
    card,
    createMockCardQueryMetadata({ databases: [SAMPLE_DB] }),
  );
  setupMetricEndpoint(
    metric ?? createMockMetric({ id: card.id, name: card.name }),
  );
  setupMetricDatasetEndpoint(metricDataset ?? dataset);

  renderWithProviders(
    <Route path="/" element={<MetricAbout card={card} urls={mockUrls} />} />,
    {
      storeInitialState: createMockState(),
      withRouter: true,
      initialRoute: "/",
    },
  );
}

async function getMetricDatasetRequest(): Promise<unknown> {
  await waitFor(() => {
    expect(fetchMock.callHistory.calls("metric-dataset")).toHaveLength(1);
  });

  return fetchMock.callHistory.lastCall("metric-dataset")?.request?.json();
}

describe("MetricAbout", () => {
  it("renders the Explore button on the chart card for numeric metrics", async () => {
    setup(
      makeMetricCard([
        createMockColumn({ name: "count", base_type: "type/Integer" }),
      ]),
    );

    expect(await screen.findByTestId("explore-link")).toHaveAttribute(
      "href",
      "/explore?metricId=42",
    );
  });

  it("does not render the Explore button when the metric has no summable column", async () => {
    setup(
      makeMetricCard([
        createMockColumn({ name: "category", base_type: "type/Text" }),
      ]),
    );

    // Wait for the description section to render so the negative assertion
    // isn't trivially true (the page hasn't loaded yet).
    expect(await screen.findByText("Source")).toBeInTheDocument();
    expect(screen.queryByTestId("explore-link")).not.toBeInTheDocument();
  });

  describe("curated default dimension", () => {
    it("queries the curated default instead of the saved card query", async () => {
      const defaultDimensionId = "product-category";
      const metric = createMockMetric({
        id: 42,
        dimensions: [
          createMockMetricDimension({
            id: defaultDimensionId,
            display_name: "Product Category",
            effective_type: "type/Text",
            semantic_type: "type/Category",
            default: true,
            status: "status/active",
          }),
        ],
        dimension_mappings: [
          {
            dimension_id: defaultDimensionId,
            table_id: PRODUCTS_ID,
            target: [
              "field",
              { "source-field": ORDERS.PRODUCT_ID },
              PRODUCTS.CATEGORY,
            ],
          },
        ],
      });
      const categoryDataset = createMockDataset({
        data: createMockDatasetData({
          cols: [
            createMockColumn({
              name: "category",
              base_type: "type/Text",
              semantic_type: "type/Category",
            }),
            createMockNumericColumn({ name: "count" }),
          ],
          rows: [
            ["Doohickey", 40],
            ["Gadget", 60],
          ],
        }),
      });

      setup(
        makeMetricCard([
          createMockColumn({ name: "created_at", base_type: "type/DateTime" }),
          createMockColumn({ name: "count", base_type: "type/Integer" }),
        ]),
        TIME_SERIES,
        { metric, metricDataset: categoryDataset },
      );

      expect(await getMetricDatasetRequest()).toEqual({
        definition: expect.objectContaining({
          projections: [
            expect.objectContaining({
              projection: [
                ["dimension", expect.any(Object), defaultDimensionId],
              ],
            }),
          ],
        }),
      });
      expect(
        fetchMock.callHistory.calls("path:/api/card/42/query"),
      ).toHaveLength(0);
      expect(
        screen.queryByTestId("metric-value-preview"),
      ).not.toBeInTheDocument();
    });

    it("uses the curated time dimension for the value preview", async () => {
      const defaultDimensionId = "created-at";
      const metric = createMockMetric({
        id: 42,
        dimensions: [
          createMockMetricDimension({
            id: defaultDimensionId,
            display_name: "Created At",
            effective_type: "type/DateTime",
            semantic_type: "type/CreationTimestamp",
            default: true,
            status: "status/active",
          }),
        ],
        dimension_mappings: [
          {
            dimension_id: defaultDimensionId,
            table_id: ORDERS_ID,
            target: ["field", {}, ORDERS.CREATED_AT],
          },
        ],
      });

      setup(makeMetricCard([createMockColumn({ name: "count" })]), undefined, {
        metric,
        metricDataset: TIME_SERIES,
      });

      expect(
        await screen.findByTestId("metric-value-preview"),
      ).toHaveTextContent("150");
      expect(await getMetricDatasetRequest()).toEqual({
        definition: expect.objectContaining({
          projections: [
            expect.objectContaining({
              projection: [
                ["dimension", expect.any(Object), defaultDimensionId],
              ],
            }),
          ],
        }),
      });
      expect(
        fetchMock.callHistory.calls("path:/api/card/42/query"),
      ).toHaveLength(0);
    });

    it("uses the configured time bucket of the default time dimension", async () => {
      const defaultDimensionId = "created-at";
      const metric = createMockMetric({
        id: 42,
        dimensions: [
          createMockMetricDimension({
            id: "total",
            display_name: "Total",
            effective_type: "type/Float",
            semantic_type: null,
            status: "status/active",
          }),
          createMockMetricDimension({
            id: defaultDimensionId,
            display_name: "Created At",
            effective_type: "type/DateTime",
            semantic_type: "type/CreationTimestamp",
            default: true,
            default_temporal_unit: "week",
            status: "status/active",
          }),
        ],
        dimension_mappings: [
          {
            dimension_id: "total",
            table_id: ORDERS_ID,
            target: ["field", {}, ORDERS.TOTAL],
          },
          {
            dimension_id: defaultDimensionId,
            table_id: ORDERS_ID,
            target: ["field", {}, ORDERS.CREATED_AT],
          },
        ],
      });
      const weeklyDataset = createMockDataset({
        data: createMockDatasetData({
          cols: [
            createMockColumn({
              name: "created_at",
              display_name: "Created At: Week",
              base_type: "type/DateTime",
              unit: "week",
            }),
            createMockNumericColumn({ name: "count" }),
          ],
          rows: [
            ["2024-01-01T00:00:00Z", 100],
            ["2024-01-08T00:00:00Z", 150],
          ],
        }),
      });

      setup(makeMetricCard([createMockColumn({ name: "count" })]), undefined, {
        metric,
      });
      fetchMock.modifyRoute("metric-dataset", {
        response: (call) =>
          isWeeklyProjectionOf(String(call.options.body), defaultDimensionId)
            ? weeklyDataset
            : SCALAR_DATASET,
      });

      expect(
        await screen.findByRole("button", {
          name: "Select dimension: Created At: Week",
        }),
      ).toHaveTextContent("Created At: Week");
      expect(screen.getByTestId("visualization-root")).toHaveAttribute(
        "data-viz-ui-name",
        "Line",
      );
      expect(await getMetricDatasetRequest()).toEqual({
        definition: expect.objectContaining({
          projections: [
            expect.objectContaining({
              projection: [
                [
                  "dimension",
                  expect.objectContaining({ "temporal-unit": "week" }),
                  defaultDimensionId,
                ],
              ],
            }),
          ],
        }),
      });
    });

    it("preserves a curated joined-field label when showing a time bucket (UXW-4945)", async () => {
      const defaultDimensionId = "created-at";
      const categoryDimensionId = "product-category";
      const metric = createMockMetric({
        id: 42,
        dimensions: [
          createMockMetricDimension({
            id: defaultDimensionId,
            display_name: "Product - Created At",
            effective_type: "type/DateTime",
            semantic_type: "type/CreationTimestamp",
            default: true,
            status: "status/active",
          }),
          createMockMetricDimension({
            id: categoryDimensionId,
            display_name: "Product Category",
            effective_type: "type/Text",
            semantic_type: "type/Category",
            status: "status/active",
          }),
        ],
        dimension_mappings: [
          {
            dimension_id: defaultDimensionId,
            table_id: PRODUCTS_ID,
            target: [
              "field",
              { "source-field": ORDERS.PRODUCT_ID },
              PRODUCTS.CREATED_AT,
            ],
          },
          {
            dimension_id: categoryDimensionId,
            table_id: PRODUCTS_ID,
            target: [
              "field",
              { "source-field": ORDERS.PRODUCT_ID },
              PRODUCTS.CATEGORY,
            ],
          },
        ],
      });
      const metricDataset = createMockDataset({
        data: createMockDatasetData({
          cols: [
            createMockColumn({
              name: "created_at",
              display_name: "Product → Created At: Day",
              base_type: "type/DateTime",
              unit: "day",
            }),
            createMockNumericColumn({ name: "count" }),
          ],
          rows: [
            ["2024-01-01T00:00:00Z", 100],
            ["2024-01-02T00:00:00Z", 150],
          ],
        }),
      });

      setup(makeMetricCard([createMockColumn({ name: "count" })]), undefined, {
        metric,
        metricDataset,
      });

      const dimensionSelect = await screen.findByRole("button", {
        name: "Select dimension: Product - Created At: Day",
      });
      expect(dimensionSelect).toHaveTextContent("Product - Created At: Day");

      await userEvent.click(dimensionSelect);
      const categoryOption = await screen.findByRole("option", {
        name: /Product Category/,
      });
      expect(categoryOption).toContainElement(
        within(categoryOption).getByLabelText("label icon"),
      );
      await userEvent.click(categoryOption);

      expect(
        await screen.findByRole("button", {
          name: "Select dimension: Product Category",
        }),
      ).toBeInTheDocument();

      await waitFor(() => {
        expect(fetchMock.callHistory.calls("metric-dataset")).toHaveLength(2);
      });
      expect(
        await fetchMock.callHistory.lastCall("metric-dataset")?.request?.json(),
      ).toEqual({
        definition: expect.objectContaining({
          projections: [
            expect.objectContaining({
              projection: [
                ["dimension", expect.any(Object), categoryDimensionId],
              ],
            }),
          ],
        }),
      });
    });

    it("preserves a curated joined-field label when showing numeric bins (UXW-4945)", async () => {
      const dimensionId = "product-rating";
      const metric = createMockMetric({
        id: 42,
        dimensions: [
          createMockMetricDimension({
            id: dimensionId,
            display_name: "Product - Rating",
            effective_type: "type/Float",
            semantic_type: "type/Quantity",
            default: true,
            status: "status/active",
          }),
        ],
        dimension_mappings: [
          {
            dimension_id: dimensionId,
            table_id: PRODUCTS_ID,
            target: [
              "field",
              { "source-field": ORDERS.PRODUCT_ID },
              PRODUCTS.RATING,
            ],
          },
        ],
      });
      const metricDataset = createMockDataset({
        data: createMockDatasetData({
          cols: [
            createMockColumn({
              ...BINNED_NUMERIC_DATASET.data.cols[0],
              name: "rating",
              display_name: "Product → Rating: 8 bins",
              base_type: "type/Float",
              effective_type: "type/Float",
            }),
            createMockNumericColumn({ name: "count" }),
          ],
          rows: BINNED_NUMERIC_DATASET.data.rows,
        }),
      });

      setup(makeMetricCard([createMockColumn({ name: "count" })]), undefined, {
        metric,
        metricDataset,
      });

      const dimensionSelect = await screen.findByRole("button", {
        name: "Select dimension: Product - Rating: 8 bins",
      });
      expect(dimensionSelect).toHaveTextContent("Product - Rating: 8 bins");

      await userEvent.click(dimensionSelect);
      const ratingOption = await screen.findByRole("option", {
        name: /Product - Rating/,
      });
      expect(ratingOption).toHaveTextContent("Product - Rating");
      expect(ratingOption).not.toHaveTextContent("8 bins");
    });
  });

  describe("scalar fallback", () => {
    it("shows a scalar when the curated default cannot be charted", async () => {
      setup(
        makeMetricCard([
          createMockColumn({ name: "created_at", base_type: "type/DateTime" }),
          createMockColumn({ name: "count", base_type: "type/Integer" }),
        ]),
        TIME_SERIES,
        {
          metric: createMockMetric({
            id: 42,
            dimensions: [
              createMockMetricDimension({
                id: "user-id",
                effective_type: "type/Integer",
                semantic_type: "type/FK",
                default: true,
                status: "status/active",
              }),
            ],
            dimension_mappings: [
              {
                dimension_id: "user-id",
                table_id: ORDERS_ID,
                target: ["field", {}, ORDERS.USER_ID],
              },
            ],
          }),
          metricDataset: SCALAR_DATASET,
        },
      );

      expect(await screen.findByTestId("scalar-value")).toHaveTextContent(
        "150",
      );
      expect(
        fetchMock.callHistory.calls("path:/api/card/42/query"),
      ).toHaveLength(0);
      expect(await getMetricDatasetRequest()).toEqual(
        expect.objectContaining({
          definition: expect.not.objectContaining({
            projections: expect.anything(),
          }),
        }),
      );
    });

    it("shows a scalar when curated dimensions exist but none is the default", async () => {
      const dimensionId = "created-at";
      const metric = createMockMetric({
        id: 42,
        dimensions: [
          createMockMetricDimension({
            id: dimensionId,
            display_name: "Created At",
            effective_type: "type/DateTime",
            semantic_type: "type/CreationTimestamp",
            default: false,
            status: "status/active",
          }),
        ],
        dimension_mappings: [
          {
            dimension_id: dimensionId,
            table_id: ORDERS_ID,
            target: ["field", {}, ORDERS.CREATED_AT],
          },
        ],
      });

      setup(
        makeMetricCard([
          createMockColumn({ name: "created_at", base_type: "type/DateTime" }),
          createMockColumn({ name: "count", base_type: "type/Integer" }),
        ]),
        TIME_SERIES,
        { metric, metricDataset: SCALAR_DATASET },
      );

      expect(await screen.findByTestId("scalar-value")).toHaveTextContent(
        "150",
      );
      expect(
        screen.queryByRole("button", { name: /Select dimension:/ }),
      ).not.toBeInTheDocument();
      expect(await getMetricDatasetRequest()).toEqual(
        expect.objectContaining({
          definition: expect.not.objectContaining({
            projections: expect.anything(),
          }),
        }),
      );
    });

    it("shows a scalar when there are no curated dimensions", async () => {
      setup(
        makeMetricCard([
          createMockColumn({ name: "created_at", base_type: "type/DateTime" }),
          createMockColumn({ name: "count", base_type: "type/Integer" }),
        ]),
        TIME_SERIES,
        {
          metric: createMockMetric({ id: 42, dimensions: [] }),
          metricDataset: SCALAR_DATASET,
        },
      );

      expect(await screen.findByTestId("scalar-value")).toHaveTextContent(
        "150",
      );
      expect(
        screen.queryByRole("button", { name: /Select dimension:/ }),
      ).not.toBeInTheDocument();
      expect(await getMetricDatasetRequest()).toEqual(
        expect.objectContaining({
          definition: expect.not.objectContaining({
            projections: expect.anything(),
          }),
        }),
      );
      expect(
        fetchMock.callHistory.calls("path:/api/card/42/query"),
      ).toHaveLength(0);
    });
  });
});

function isWeeklyProjectionOf(body: string, dimensionId: string) {
  return body.includes(
    `"temporal-unit":"week"},${JSON.stringify(dimensionId)}]`,
  );
}
