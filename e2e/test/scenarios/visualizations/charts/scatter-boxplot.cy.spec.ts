const { H } = cy;
import { SAMPLE_DB_ID } from "e2e/support/cypress_data";
import { SAMPLE_DATABASE } from "e2e/support/cypress_sample_database";

const { ORDERS, ORDERS_ID } = SAMPLE_DATABASE;

describe("scenarios > visualizations > scatter and box plot", () => {
  beforeEach(() => {
    H.restore();
    cy.signInAsNormalUser();
  });

  it("should render scatter plot with native query data (metabase#55880)", () => {
    H.visitQuestionAdhoc({
      visualization_settings: {
        "graph.dimensions": ["X"],
        "graph.metrics": ["Y"],
      },
      dataset_query: {
        type: "native",
        native: {
          query: `select * from (
  select 1415 x, 1 y
  union all select 20, 2
  union all select 900, 3
  union all select 115, 4
) as subquery
where x < {{param}}`,
          "template-tags": {
            param: {
              type: "number",
              name: "param",
              id: "144103a1-ebd4-4477-a7fa-f08cfd808d5e",
              "display-name": "Param",
              required: true,
              default: "30",
            },
          },
        },
        database: SAMPLE_DB_ID,
      },
      display: "scatter",
    });

    // Renders a scatter chart with numeric x-axis
    H.chartPathWithFillColor("#88BF4D").should("have.length", 1);
    H.echartsContainer().findByText("20");

    H.saveQuestion("55880", { wrapId: true });

    // Change filter value so values include numbers that can be parsed as valid dates
    cy.findByPlaceholderText("Param").clear().type("1500");
    H.runNativeQuery();

    // Still renders a scatter chart with numeric x-axis
    H.echartsContainer().findByText("1,500");
    H.chartPathWithFillColor("#88BF4D").should("have.length", 4);

    // The saved question loads again with its default parameter value
    H.visitQuestion("@questionId");
    H.chartPathWithFillColor("#88BF4D").should("have.length", 1);
    H.echartsContainer().findByText("20");
  });

  it("should render a box plot in dashboard and support drill-through on boxes and outliers", () => {
    H.createQuestionAndDashboard({
      questionDetails: {
        name: "BoxPlot Dashboard Test",
        query: {
          "source-table": ORDERS_ID,
          aggregation: [["count"]],
          breakout: [
            ["field", ORDERS.CREATED_AT, { "temporal-unit": "year" }],
            [
              "field",
              ORDERS.TOTAL,
              { binning: { strategy: "num-bins", "num-bins": 50 } },
            ],
          ],
        },
        display: "boxplot",
        visualization_settings: {
          "graph.dimensions": ["CREATED_AT"],
        },
      },
    }).then(({ body: dashcard }) => {
      H.visitDashboard(dashcard.dashboard_id);
    });

    H.echartsContainer().should("be.visible");
    // Verify boxplot renders in dashboard context (5 boxes: 2025-2029)
    H.BoxPlot.getBoxes().should("have.length", 5);
    H.BoxPlot.getMeanMarkers().should("have.length", 5);

    // Click on a box to trigger drill-through (click left to avoid mean marker overlap)
    H.BoxPlot.getBoxes().first().click("left");

    // Click "See these Orders" to drill down
    H.popover().findByText("See these Orders").click();

    // Should navigate to filtered table view with dimension filter applied
    H.filterPill(
      "Created At between January 1, 2025 - December 31, 2025",
    ).should("be.visible");
    H.queryBuilderFiltersPanel()
      .findAllByTestId("filter-pill")
      .should("have.length", 1);

    // Verify we're viewing a table with results
    H.tableInteractiveBody().contains("79.37").should("exist");

    // Go back to dashboard
    cy.findByLabelText("Back to Test Dashboard").click();

    // Click on an outlier point
    H.BoxPlot.getPoints().first().click();

    // Should show drill options
    H.popover().within(() => {
      cy.findByText("See these Orders").should("exist");
    });

    H.popover().findByText("See these Orders").click();

    // Should filter to specific dimension and show table
    H.filterPill(
      "Created At between January 1, 2029 - December 31, 2029",
    ).should("be.visible");
    H.queryBuilderFiltersPanel()
      .findAllByTestId("filter-pill")
      .should("have.length", 1);

    // Verify we're viewing a table with results
    H.tableInteractiveBody().contains("97.44").should("exist");
  });
});
