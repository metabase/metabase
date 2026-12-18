const { H } = cy;

import { SAMPLE_DB_ID } from "e2e/support/cypress_data";
import { SAMPLE_DATABASE } from "e2e/support/cypress_sample_database";

const {
  ACCOUNTS,
  ACCOUNTS_ID,
  PRODUCTS,
  PRODUCTS_ID,
  ORDERS_ID,
  ORDERS,
  PEOPLE,
} = SAMPLE_DATABASE;

const testQuery = {
  type: "query",
  query: {
    "source-table": PRODUCTS_ID,
    aggregation: [["count"]],
    breakout: [["field", PRODUCTS.CATEGORY, null]],
  },
  database: SAMPLE_DB_ID,
};

const twoRingQuery = {
  database: 1,
  type: "query",
  query: {
    "source-table": ORDERS_ID,
    aggregation: [["count"]],
    breakout: [
      [
        "field",
        ORDERS.CREATED_AT,
        { "base-type": "type/DateTime", "temporal-unit": "day-of-week" },
      ],
      [
        "field",
        PRODUCTS.CATEGORY,
        { "base-type": "type/Text", "source-field": ORDERS.PRODUCT_ID },
      ],
    ],
  },
};

const threeRingQuery = {
  database: 1,
  type: "query",
  query: {
    "source-table": ORDERS_ID,
    aggregation: [["count"]],
    breakout: [
      [
        "field",
        ORDERS.CREATED_AT,
        { "base-type": "type/DateTime", "temporal-unit": "year" },
      ],
      [
        "field",
        PEOPLE.SOURCE,
        { "base-type": "type/Text", "source-field": ORDERS.USER_ID },
      ],
      [
        "field",
        PRODUCTS.CATEGORY,
        { "base-type": "type/Text", "source-field": ORDERS.PRODUCT_ID },
      ],
    ],
  },
};

describe("scenarios > visualizations > pie chart", () => {
  beforeEach(() => {
    H.restore();
    cy.signInAsNormalUser();
  });

  it("should keep the chart centered and not truncate legend titles when enabling percentages (metabase#48123) (metabase#48207)", () => {
    H.visitQuestionAdhoc({
      dataset_query: testQuery,
      display: "pie",
      visualization_settings: {
        "pie.percent_visibility": "off",
      },
    });

    // the spacer balances the legend, so its width is the legend's
    cy.findByTestId("chart-legend").then(([legend]) => {
      const legendWidth = legend.getBoundingClientRect().width;

      cy.findByTestId("chart-legend-spacer").then(([spacer]) => {
        const spacerWidth = spacer.getBoundingClientRect().width;

        expect(legendWidth).to.be.equal(spacerWidth);
      });
    });

    H.openVizSettingsSidebar();

    H.leftSidebar().within(() => {
      cy.findByText("Display").click();
      cy.findByText("In legend").click();
    });

    cy.findByTestId("chart-legend")
      .findByTestId("legend-item-Widget")
      .should("contain", "%");
    cy.findByTestId("chart-legend")
      .findByText("Widget")
      .should(([element]) => {
        // When text is truncated, offsetWidth will be less than scrollWidth
        expect(element.offsetWidth).to.eq(element.scrollWidth);
      });
  });

  it("should drill through from slices of both rings", () => {
    H.visitQuestionAdhoc({
      dataset_query: twoRingQuery,
      display: "pie",
    });

    ensurePieChartRendered(
      [
        "Sunday",
        "Monday",
        "Tuesday",
        "Wednesday",
        "Thursday",
        "Friday",
        "Saturday",
      ],
      ["Doohickey", "Gadget", "Gizmo", "Widget"],
    );

    H.echartsContainer().within(() => {
      cy.findByText("Saturday").as("saturdaySlice").trigger("mousemove");
    });

    cy.get("@saturdaySlice").click({ force: true });

    H.popover().within(() => {
      cy.findByText("=").click();
    });

    cy.findByTestId("qb-filters-panel").within(() => {
      cy.findByText("Count is equal to 2661").should("be.visible");
    });

    cy.go("back");

    ensurePieChartRendered(
      [
        "Sunday",
        "Monday",
        "Tuesday",
        "Wednesday",
        "Thursday",
        "Friday",
        "Saturday",
      ],
      ["Doohickey", "Gadget", "Gizmo", "Widget"],
    );

    H.echartsContainer().within(() => {
      cy.findAllByText("Doohickey")
        .first()
        .as("doohickeySlice")
        .trigger("mousemove");
    });

    cy.get("@doohickeySlice").click({ force: true });

    H.popover().within(() => {
      cy.findByText("=").click();
    });

    cy.findByTestId("qb-filters-panel").within(() => {
      cy.findByText("Count is equal to 603").should("be.visible");
    });
  });

  it("should apply correct filter when drilling through an 'empty' slice (VIZ-210)", () => {
    cy.signInAsAdmin();
    cy.request("PUT", `/api/table/${ACCOUNTS_ID}`, { data_layer: "internal" });
    cy.signInAsNormalUser();

    H.visitQuestionAdhoc({
      display: "pie",
      dataset_query: {
        type: "query",
        database: SAMPLE_DB_ID,
        query: {
          aggregation: [["count"]],
          breakout: [["field", ACCOUNTS.SOURCE, { "base-type": "type/Text" }]],
          "source-table": ACCOUNTS_ID,
        },
      },
      visualization_settings: {
        "pie.show_labels": true,
      },
    });

    H.echartsContainer().findByText("(empty)").click();

    H.popover().findByText("See these Accounts").click();
    cy.wait("@dataset");

    cy.findByTestId("qb-filters-panel")
      .findByText("Source is empty")
      .should("be.visible");

    H.assertQueryBuilderRowCount(835);
  });

  it("should handle card and dashcard click behavior correctly (metabase#15250)", () => {
    const urlClickBehavior = {
      type: "link",
      linkType: "url",
      linkTemplate: "question/{{count}}",
    };

    H.createQuestionAndDashboard({
      questionDetails: {
        query: threeRingQuery.query,
        display: "pie",
        visualization_settings: {
          click_behavior: urlClickBehavior,
        },
      },
    }).then(({ body: { card_id, dashboard_id } }) => {
      H.createQuestion({
        name: "15250",
        query: {
          "source-table": PRODUCTS_ID,
          aggregation: [["count"]],
          breakout: [["field-id", PRODUCTS.CATEGORY]],
        },
        display: "pie",
      }).then(({ body: { id: categoryCardId } }) => {
        H.updateDashboardCards({
          dashboard_id,
          cards: [
            { card_id, row: 0, col: 0, size_x: 30, size_y: 15 },
            {
              card_id: categoryCardId,
              row: 15,
              col: 0,
              size_x: 21,
              size_y: 10,
              visualization_settings: { click_behavior: urlClickBehavior },
            },
          ],
        });

        H.visitDashboard(dashboard_id);
      });
    });

    cy.log("card click behavior on a three-ring pie");
    confirmSliceClickBehavior("2028", 6578);
    confirmSliceClickBehavior("Affiliate", 1270, 0);
    confirmSliceClickBehavior("Doohickey", 282, 0);

    confirmSliceClickBehavior("2027", 5834);
    confirmSliceClickBehavior("Organic", 1180, 1);
    confirmSliceClickBehavior("Gizmo", 354, 8);

    cy.log("dashcard click behavior on the first pie row (metabase#15250)");
    H.getDashboardCard(1).within(() => {
      H.pieSliceWithColor("#88BF4D")
        .first()
        .as("doohickeySlice")
        .trigger("mousemove");
    });

    H.assertEChartsTooltip({
      header: "Category",
      rows: [
        { color: "#88BF4D", name: "Doohickey", value: "42" },
        { color: "#F9D45C", name: "Gadget", value: "53" },
        { color: "#A989C5", name: "Gizmo", value: "51" },
        { color: "#F2A86F", name: "Widget", value: "54" },
      ],
    });

    cy.get("@doohickeySlice").click();
    cy.location("pathname").should("eq", "/question/42");
  });

  it("should show tooltips with reasonable width for pie charts with long text labels (metabase#63026)", () => {
    const query = `select '${"a".repeat(1000)}' as category, 45 as count
union all select 'Short name', 25 as count
union all select 'Medium length category', 30 as count`;

    H.visitQuestionAdhoc({
      display: "pie",
      dataset_query: {
        type: "native",
        native: {
          query,
        },
        database: SAMPLE_DB_ID,
      },
      visualization_settings: {
        "pie.show_labels": true,
      },
    });

    H.chartPathWithFillColor("#88BF4D").trigger("mousemove");

    cy.get("[data-testid='echarts-tooltip']")
      .should("be.visible")
      .then(($tooltip) => {
        const width = $tooltip.width();
        expect(width).to.be.lte(550);
      });
  });
});

function ensurePieChartRendered(innerRows: string[], outerRows: string[]) {
  cy.findByTestId("query-visualization-root").within(() => {
    H.pieSlices().should(
      "have.length",
      innerRows.length + innerRows.length * outerRows.length,
    );

    innerRows.forEach((name) => {
      cy.findAllByTestId("legend-item").contains(name).should("be.visible");
    });
  });
}

function confirmSliceClickBehavior(
  sliceLabel: string,
  value: number,
  elementIndex?: number,
) {
  H.getDashboardCard(0)
    .findByTestId("chart-container")
    .within(() => {
      if (elementIndex == null) {
        cy.findByText(sliceLabel).click({ force: true });
      } else {
        // eslint-disable-next-line metabase/no-unsafe-element-filtering
        cy.findAllByText(sliceLabel).eq(elementIndex).click({ force: true });
      }
    });

  cy.location("pathname").should("eq", `/question/${value}`);
  H.main().within(() => {
    cy.findByText("We're a little lost...");
  });
  cy.go("back");
}
