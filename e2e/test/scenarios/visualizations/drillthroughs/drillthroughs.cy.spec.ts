const { H } = cy;
import { SAMPLE_DB_ID, USER_GROUPS } from "e2e/support/cypress_data";
import { SAMPLE_DATABASE } from "e2e/support/cypress_sample_database";
import {
  ORDERS_BY_YEAR_QUESTION_ID,
  ORDERS_COUNT_QUESTION_ID,
} from "e2e/support/cypress_sample_instance_data";
import type { StructuredQuestionDetails } from "e2e/support/helpers";
import { checkNotNull } from "metabase/utils/types";

const { ORDERS, ORDERS_ID, PRODUCTS, PRODUCTS_ID, PEOPLE, PEOPLE_ID } =
  SAMPLE_DATABASE;
const { DATA_GROUP } = USER_GROUPS;

describe("scenarios > visualizations > drillthroughs > chart drill", () => {
  beforeEach(() => {
    H.restore();
    cy.signInAsAdmin();
  });

  it("should allow brush date filter on a line chart", () => {
    H.createQuestion(
      {
        name: "Brush Date Temporal Filter",
        query: {
          "source-table": ORDERS_ID,
          aggregation: [["count"]],
          breakout: [
            [
              "field",
              PRODUCTS.CREATED_AT,
              { "source-field": ORDERS.PRODUCT_ID, "temporal-unit": "month" },
            ],
            ["field", PRODUCTS.CATEGORY, { "source-field": ORDERS.PRODUCT_ID }],
          ],
        },
        display: "line",
      },
      { visitQuestion: true },
    );

    H.queryBuilderMain().within(() => {
      cy.findByLabelText("Legend").findByText("Gadget").should("exist");
      H.echartsContainer()
        .should("contain.text", "April 2025")
        .and("contain.text", "April 2026");
    });

    H.applyBrushToPoints(1, 3);

    // Note: Test was flaking because apparently mouseup doesn't always happen at the same position.
    //       It is enough that we assert that the filter exists.
    cy.findByTestId("qb-filters-panel").should(
      "contain",
      "Product → Created At: Month is",
    );

    H.queryBuilderMain().within(() => {
      H.echartsContainer().contains(/June \d{1,2}, 2025/); // more granular axis labels

      // confirm that product category is still broken out
      cy.findByLabelText("Legend").within(() => {
        cy.findByText("Gadget").should("exist");
        cy.findByText("Doohickey").should("exist");
        cy.findByText("Gizmo").should("exist");
        cy.findByText("Widget").should("exist");
      });
    });
  });

  ["month", "month-of-year"].forEach((granularity) => {
    it(`brush filter should work post-aggregation for ${granularity} granularity (metabase#18011)`, () => {
      cy.intercept("POST", "/api/dataset").as("dataset");

      const questionDetails: StructuredQuestionDetails = {
        name: "18011",
        database: SAMPLE_DB_ID,
        query: {
          "source-table": PRODUCTS_ID,
          aggregation: [["count"]],
          breakout: [
            ["field", PRODUCTS.CREATED_AT, { "temporal-unit": granularity }],
            ["field", PRODUCTS.CATEGORY, null],
          ],
        },
        display: "line",
      };

      H.createQuestion(questionDetails, { visitQuestion: true });

      H.queryBuilderMain().within(() => {
        cy.findByLabelText("Legend").findByText("Gadget").should("exist");
        H.echartsContainer().findByText(/Count/).should("exist");
      });
      H.applyBrushToPoints(5, 10);

      cy.wait("@dataset").its("response.body.error").should("not.exist");

      if (granularity === "month") {
        cy.findByTestId("qb-filters-panel")
          .findByText(
            "Created At: Month is Sep 1, 2025, 12:00 AM – Feb 1, 2026, 12:00 AM",
          )
          .should("exist");
      } else {
        cy.findByTestId("qb-filters-panel")
          .findByText(/^Created At: Month of year is between .+ and .+$/)
          .should("exist");
        cy.findByTestId("qb-filters-panel").should("not.contain", "Unknown");
      }

      H.cartesianChartCircle();
    });
  });

  it("should drill through combined cards with one or more added series (metabase#11442, metabase#13457)", () => {
    // Series colors come from a hash of the question names.
    const ordersByYear = (
      name: string,
      filter?: unknown[],
    ): StructuredQuestionDetails => ({
      name,
      query: {
        "source-table": ORDERS_ID,
        aggregation: [["count"]],
        breakout: [["field", ORDERS.CREATED_AT, { "temporal-unit": "year" }]],
        filter,
      },
      display: "line",
    });

    H.createQuestion(
      ordersByYear("11442_Q1", [">", ["field", ORDERS.TOTAL, null], 50]),
    ).then(({ body: { id: Q1_11442_ID } }) => {
      H.createQuestion({
        name: "11442_Q2",
        query: {
          "source-table": PRODUCTS_ID,
          aggregation: [["count"]],
          breakout: [
            ["field", PRODUCTS.CREATED_AT, { "temporal-unit": "year" }],
          ],
          filter: [">", ["field", PRODUCTS.PRICE, null], 20],
        },
        display: "line",
      }).then(({ body: Q2_11442 }) => {
        H.createQuestion(ordersByYear("13457_Q1")).then(
          ({ body: { id: Q1_13457_ID } }) => {
            H.createQuestion({
              name: "13457_Q2",
              query: {
                "source-table": ORDERS_ID,
                aggregation: [
                  ["avg", ["field", ORDERS.DISCOUNT, null]],
                  ["avg", ["field", ORDERS.QUANTITY, null]],
                ],
                breakout: [
                  ["field", ORDERS.CREATED_AT, { "temporal-unit": "year" }],
                ],
              },
              display: "line",
            }).then(({ body: Q2_13457 }) => {
              H.createDashboard().then(({ body: { id: DASHBOARD_ID } }) => {
                H.updateDashboardCards({
                  dashboard_id: DASHBOARD_ID,
                  cards: [
                    {
                      card_id: Q1_11442_ID,
                      col: 0,
                      size_x: 12,
                      size_y: 10,
                      series: [Q2_11442],
                    },
                    {
                      card_id: Q1_13457_ID,
                      col: 12,
                      size_x: 12,
                      size_y: 10,
                      series: [Q2_13457],
                    },
                  ],
                });

                H.visitDashboard(DASHBOARD_ID);
              });
            });
          },
        );
      });
    });

    cy.log("metabase#11442: one added series");
    assertSeriesDrills({
      cardIndex: 0,
      color: "#509EE3",
      underlyingRecords: "See these Orders",
    });
    assertSeriesDrills({
      cardIndex: 0,
      color: "#98D9D9",
      underlyingRecords: "See these Products",
    });

    cy.log("metabase#13457: the added card has more series than the first");
    assertSeriesDrills({
      cardIndex: 1,
      color: "#509EE3",
      underlyingRecords: "See these Orders",
    });
    assertSeriesDrills({
      cardIndex: 1,
      color: "#EF8C8C",
      underlyingRecords: "See these Orders",
    });

    cy.log(
      "metabase#11442: underlying records of an added series keep only its own filters",
    );
    H.getDashboardCard(0).within(() => {
      H.cartesianChartCircleWithColor("#98D9D9").eq(0).click();
    });
    H.popover().findByText("See these Products").click();
    cy.findByTestId("qb-filters-panel")
      .should("contain", "Price is greater than 20")
      .and("not.contain", "Total");
  });

  it("should drill through a nested query", () => {
    cy.intercept("POST", "/api/dataset").as("dataset");

    H.createQuestion({
      name: "CA People",
      query: { "source-table": PEOPLE_ID, limit: 5 },
    });
    // Build a new question off that grouping by City
    H.startNewQuestion();
    H.miniPicker().within(() => {
      cy.findByText("Our analytics").click();
      cy.contains("CA People").click();
    });

    H.addSummaryField({ metric: "Count of rows" });

    // eslint-disable-next-line metabase/no-unscoped-text-selectors -- deprecated usage
    cy.findByText("Pick a column to group by").click();
    H.popover().within(() => {
      cy.findByText("City").click();
    });

    // eslint-disable-next-line metabase/no-unscoped-text-selectors -- deprecated usage
    cy.findByText("Visualize").click();

    cy.wait("@dataset");
    // eslint-disable-next-line metabase/no-unscoped-text-selectors -- deprecated usage
    cy.contains("Count by City");

    H.chartPathWithFillColor("#509EE3").first().click();
    // eslint-disable-next-line metabase/no-unscoped-text-selectors -- deprecated usage
    cy.contains("See this CA Person").click();

    // eslint-disable-next-line metabase/no-unscoped-text-selectors -- deprecated usage
    cy.contains("City is Beaver Dams");
    // eslint-disable-next-line metabase/no-unscoped-text-selectors -- deprecated usage
    cy.contains("Dominique Leffler");
  });

  it("should drill through to a date range filter (metabase#12496)", () => {
    H.createQuestion(
      {
        name: "Orders by Created At: Week",
        query: {
          "source-table": ORDERS_ID,
          aggregation: [["count"]],
          breakout: [["field", ORDERS.CREATED_AT, { "temporal-unit": "week" }]],
        },
        display: "line",
      },
      { visitQuestion: true },
    );

    H.echartsContainer().contains("May 2028");
    // drill into a recent week
    H.cartesianChartCircle().should("have.length.gte", 4).eq(-4).click();

    H.popover().contains("See these Orders").click();

    // check that filter is applied and rows displayed
    H.assertQueryBuilderRowCount(127);

    cy.log("Filter should show the range between two dates");
    cy.findByTestId("filter-pill").contains(/^Created At: Week is .*–/); // en-dash to detect date range
  });

  it("should drill-through on filtered aggregated results (metabase#13504)", () => {
    H.openOrdersTable({ mode: "notebook" });
    H.summarize({ mode: "notebook" });
    H.popover().contains("Count of rows").click();
    cy.findByTestId("breakout-step")
      .contains("Pick a column to group by")
      .click();
    H.popover().contains("Created At").click();
    cy.findByTestId("step-summarize-0-0").within(() => {
      cy.icon("filter").click();
    });
    H.popover().within(() => {
      cy.contains("Count").click();
      cy.contains("Between").click();
    });
    H.popover()
      .should("have.length", 2)
      .last()
      .contains("Greater than")
      .click();
    H.popover().within(() => {
      cy.findByPlaceholderText("Enter a number").click().type("1");
      cy.button("Add filter").click();
    });
    H.visualize();
    cy.button("Visualization").click();
    H.leftSidebar().within(() => {
      cy.findByTestId("more-charts-toggle").click();
      cy.icon("line").click();
    });
    cy.button("Done").click();
    cy.log("Mid-point assertion");
    // at this point, filter is displaying correctly with the name
    cy.findByTestId("filter-pill").contains("Count is greater than 1");

    // drill-through
    H.cartesianChartCircle().should("have.length.gte", 10).eq(10).click();

    H.clickActionsPopover().contains("See these Orders").click();

    cy.log("Reproduced on 0.34.3, 0.35.4, 0.36.7 and 0.37.0-rc2");
    // when the bug is present, filter is missing a name (showing only "is 256")
    H.assertQueryBuilderRowCount(256);
  });

  it('should clear the graph.dimensions setting when drilling through on a chart with "graph.dimensions" set (metabase#55484)', () => {
    H.createQuestion({
      name: "55484",
      display: "line",
      query: {
        "source-table": ORDERS_ID,
        joins: [
          {
            fields: "all",
            "source-table": PRODUCTS_ID,
            condition: [
              "=",
              ["field", ORDERS.PRODUCT_ID, null],
              ["field", PRODUCTS.ID, { "join-alias": "Products" }],
            ],
            alias: "Products",
          },
        ],
        filter: [],
        aggregation: [["count"]],
        breakout: [
          ["field", PRODUCTS.CREATED_AT, { "temporal-unit": "hour" }],
          ["field", ORDERS.CREATED_AT, { "temporal-unit": "hour" }],
        ],
      },
    }).then(({ body: { id: QUESTION_ID } }) => {
      cy.visit(`/question/${QUESTION_ID}/notebook`);
      cy.button("Visualize").click();
      cy.url().should("include", `/question/${QUESTION_ID}-55484`);
      cy.findByTestId("viz-settings-button").click();
      cy.findByDisplayValue("Created At: Hour").click();
      H.popover().within(() => {
        cy.findByText("Products → Created At: Hour").click();
      });
      cy.button("Done").click();

      H.cartesianChartCircle().eq(82).click();
      H.popover().within(() => {
        cy.findByText("See these Orders").click();
      });

      cy.findByTestId("visualization-root").should(
        "have.attr",
        "data-viz-ui-name",
        "Table",
      );

      cy.button("Visualization").click();
      H.leftSidebar().within(() => {
        cy.findByTestId("more-charts-toggle").click();
        cy.icon("line").click();
      });
      cy.findByTestId("visualization-root")
        .should("have.attr", "data-viz-ui-name", "Line")
        .and("not.contain", "Something’s gone wrong")
        .and("not.contain", "Cannot read properties of undefined");
    });
  });

  it("should drill-through a custom question that joins a native SQL question (metabase#14495)", () => {
    // Restrict "normal user" (belongs to the DATA_GROUP) from writing native queries
    cy.log("Fetch permissions graph");
    cy.request("GET", "/api/permissions/graph", {}).then(
      ({ body: { groups, revision } }) => {
        // This mutates the original `groups` object => we'll pass it next to the `PUT` request
        groups[DATA_GROUP] = {
          // database_id = 1 (SAMPLE_DATABASE)
          1: { schemas: "all", native: "none" },
        };

        cy.log("Update/save permissions");
        cy.request("PUT", "/api/permissions/graph", {
          groups,
          revision,
        });
      },
    );

    H.createNativeQuestion({
      name: "14495_SQL",
      native: { query: "SELECT * FROM ORDERS", "template-tags": {} },
    }).then(({ body: { id: SQL_ID } }) => {
      const ALIAS = `Question ${SQL_ID}`;

      // Create a QB question and join it with the previously created native question
      H.createQuestion({
        name: "14495",
        query: {
          "source-table": PEOPLE_ID,
          joins: [
            {
              fields: "all",
              "source-table": `card__${SQL_ID}`,
              condition: [
                "=",
                ["field", PEOPLE.ID, null],
                [
                  "field",
                  "ID",
                  { "base-type": "type/BigInteger", "join-alias": ALIAS },
                ],
              ],
              alias: ALIAS,
            },
          ],
          aggregation: [["count"]],
          breakout: [
            ["field", PEOPLE.CREATED_AT, { "temporal-unit": "month" }],
          ],
        },
        display: "bar",
      }).then(({ body: { id: QUESTION_ID } }) => {
        cy.intercept("POST", "/api/dataset").as("dataset");

        // Switch to the normal user who has restricted SQL access
        cy.signInAsNormalUser();
        H.visitQuestion(QUESTION_ID);

        // Initial visualization has rendered and we can now drill-through
        H.chartPathWithFillColor("#509EE3")
          .should("have.length.gte", 4)
          .eq(4)
          .click();
        cy.findByText("See these People").click();

        // We should see the resulting dataset of that drill-through
        cy.wait("@dataset").then((xhr) => {
          expect(xhr.response?.body.error).not.to.exist;
        });
        cy.findByText("Macy Olson");
      });
    });
  });

  describe("chart click actions analytics", () => {
    beforeEach(() => {
      H.resetSnowplow();
      H.enableTracking();
    });

    afterEach(() => {
      H.expectNoBadSnowplowEvents();
    });

    // This list is not exhaustive. It only covers the events that were defined in a ticket defined by Product.
    // The full list can be found in frontend/src/metabase/visualizations/types/click-actions.ts
    // See: `type ClickActionSection`
    it("should track clicks on action sections", () => {
      H.visitQuestion(ORDERS_BY_YEAR_QUESTION_ID);

      H.cartesianChartCircle().eq(1).should("be.visible").click();

      H.popover()
        .findByText(/^See these/)
        .click();

      H.expectUnstructuredSnowplowEvent({
        event: "click_action",
        triggered_from: "records",
      });

      cy.go("back");
      H.cartesianChartCircle().eq(1).should("be.visible").click();
      H.popover()
        .findByText(/^See this year/)
        .click();

      H.expectUnstructuredSnowplowEvent({
        event: "click_action",
        triggered_from: "zoom",
      });

      H.cartesianChartCircle().eq(1).should("be.visible").click();
      H.popover()
        .findByText(/^Break out by/)
        .click();

      H.expectUnstructuredSnowplowEvent({
        event: "click_action",
        triggered_from: "breakout",
      });

      H.cartesianChartCircle().eq(1).should("be.visible").click();
      H.popover().findByText(">").click();

      H.expectUnstructuredSnowplowEvent({
        event: "click_action",
        triggered_from: "filter",
      });

      cy.go("back");

      H.cartesianChartCircle().eq(1).should("be.visible").click();
      H.popover()
        .findByText(/^Automatic insights/)
        .click();

      H.expectUnstructuredSnowplowEvent({
        event: "click_action",
        triggered_from: "auto",
      });

      H.popover().findByText("X-ray").click();
      H.expectUnstructuredSnowplowEvent({
        event: "x-ray_automatic_insights_clicked",
        event_detail: "x-ray",
      });

      cy.go("back");

      H.cartesianChartCircle().eq(1).should("be.visible").click();
      H.popover()
        .findByText(/^Automatic insights/)
        .click();
      H.popover().findByText("Compare to the rest").click();
      H.expectUnstructuredSnowplowEvent({
        event: "x-ray_automatic_insights_clicked",
        event_detail: "compare_to_rest",
      });
    });
  });
});

function assertSeriesDrills({
  cardIndex,
  color,
  underlyingRecords,
}: {
  cardIndex: number;
  color: string;
  underlyingRecords: string;
}) {
  H.getDashboardCard(cardIndex).within(() => {
    H.cartesianChartCircleWithColor(color).eq(0).click();
  });
  H.popover().within(() => {
    cy.findByText("See this year by quarter").should("be.visible");
    cy.findByText(underlyingRecords).should("be.visible");
  });
  // The popover closes on Escape only when the focus is in it
  H.popover().find(":focus").should("exist");
  cy.realPress("Escape");
  H.popover({ skipVisibilityCheck: true }).should("not.exist");
}

describe("scenarios > visualizations > drillthroughs > table drills", () => {
  beforeEach(() => {
    H.restore();
    cy.signInAsAdmin();
    cy.viewport(1500, 800);
  });

  it("should open cell and header drills through the development watermark", () => {
    cy.intercept("/api/session/properties", (req) => {
      req.continue((res) => {
        res.body["token-features"].development_mode = true;
      });
    });
    H.openReviewsTable({ limit: 3 });
    H.tableInteractive().should("be.visible");
    cy.findByTestId("development-watermark").should("exist");

    cy.get(".test-Table-FK").findByText("1").first().click();
    H.popover().within(() => {
      cy.findByText("View this Product's Reviews").should("be.visible");
      cy.findByText("View details").should("be.visible");
    });

    H.tableHeaderClick("Rating");
    cy.findByTestId("click-actions-popover-content-for-Rating").within(() => {
      cy.findByText("Filter by this column").should("be.visible");
      cy.findByText("Sum over time").should("be.visible");
    });
  });

  it("should allow a category pivot drill on a single-stage query (metabase#52236)", () => {
    H.visitQuestionAdhoc({
      name: "pivot drill query",
      dataset_query: {
        database: SAMPLE_DB_ID,
        query: {
          "source-table": ORDERS_ID,
          aggregation: [["count"]],
          breakout: [
            ["field", PRODUCTS.CATEGORY, { "join-alias": "Products" }],
          ],
          joins: [
            {
              alias: "Products",
              condition: [
                "=",
                ["field", ORDERS.PRODUCT_ID, null],
                ["field", PRODUCTS.ID, { "join-alias": "Products" }],
              ],
              fields: "all",
              "source-table": PRODUCTS_ID,
            },
          ],
        },
        type: "query",
      },
      display: "table",
    });
    cy.get("[data-testid=cell-data]").contains("4,939").first().click();
    H.popover().within(() => {
      cy.findByText("Break out by…").click();
      cy.findByText("Category").click();
      cy.findByText("Vendor").click();
    });
    cy.findAllByTestId("filter-pill")
      .first()
      .should("have.text", "Products → Category is Gadget");
    cy.get("[data-testid=cell-data]")
      .contains("Barrows-Johns")
      .should("be.visible");
  });

  it("the breakout popover should fit within the window (metabase#43075)", () => {
    cy.viewport(1000, 300);
    H.createQuestion(
      {
        query: {
          "source-table": PRODUCTS_ID,
          aggregation: [["count"]],
          breakout: [["field", PRODUCTS.CATEGORY, null]],
        },
      },
      { visitQuestion: true },
    );

    cy.findAllByTestId("cell-data").contains("54").click();
    H.popover().findByText("Break out by…").click();
    H.popover().findByText("Category").click();
    H.popover().findByText("Vendor").should("exist");

    cy.document().should((doc) => {
      expect(doc.documentElement.scrollHeight).to.be.lte(
        doc.documentElement.offsetHeight,
      );
    });
  });

  it("should be able extract dates based on a custom column (metabase#40061)", () => {
    cy.signInAsNormalUser();
    H.visitQuestionAdhoc({
      display: "table",
      dataset_query: {
        type: "query",
        database: SAMPLE_DB_ID,
        query: {
          "source-table": ORDERS_ID,
          expressions: {
            "Created At 2": [
              "field",
              ORDERS.CREATED_AT,
              { "base-type": "type/DateTime" },
            ],
          },
          aggregation: [["count"]],
          breakout: [
            ["expression", "Created At 2", { "base-type": "type/DateTime" }],
          ],
        },
      },
    });
    cy.findByTestId("table-header").findByText("Created At 2: Day").click();
    H.popover().findByText("Extract day, month…").click();
    H.popover().findByText("Year").click();
    cy.findByTestId("table-header").findByText("Year").should("exist");
    H.tableInteractiveBody().findAllByText("2,025").should("not.be.empty");
  });
});

describe("scenarios > visualizations > drillthroughs > dashcard title click", () => {
  beforeEach(() => {
    H.restore();
    cy.signInAsAdmin();
  });

  it("should open a scalar question with an active filter", () => {
    // Convert the "Orders, Count" question to a scalar with a filter applied
    cy.request("PUT", `/api/card/${ORDERS_COUNT_QUESTION_ID}`, {
      dataset_query: {
        database: SAMPLE_DB_ID,
        query: {
          aggregation: [["count"]],
          filter: [
            ">",
            ["field", ORDERS.TOTAL, { "base-type": "type/Float" }],
            100,
          ],
          "source-table": ORDERS_ID,
        },
        type: "query",
      },
      display: "scalar",
    });
    H.createDashboard({ name: "Scalar w Filter Dash" }).then(
      ({ body: { id: dashboard_id } }) => {
        H.addOrUpdateDashboardCard({
          card_id: ORDERS_COUNT_QUESTION_ID,
          dashboard_id,
          card: {},
        });
        H.visitDashboard(dashboard_id);
      },
    );

    H.dashboardGrid().findByText("Orders, Count").click();

    cy.location("pathname").should(
      "eq",
      `/question/${ORDERS_COUNT_QUESTION_ID}-orders-count`,
    );
    H.queryBuilderMain().findByText("5,755").should("be.visible");
  });

  it("should open a line chart with two breakouts", () => {
    H.createQuestionAndDashboard({
      questionDetails: {
        name: "Multiscalar Question",
        query: {
          "source-table": PEOPLE_ID,
          aggregation: [["count"]],
          breakout: [
            ["field", PEOPLE.SOURCE, { "base-type": "type/Text" }],
            [
              "field",
              PEOPLE.CREATED_AT,
              { "base-type": "type/DateTime", "temporal-unit": "month" },
            ],
          ],
        },
        display: "line",
      },
      dashboardDetails: { name: "Multiscalar Dash" },
      cardDetails: { size_x: 21, size_y: 12 },
    }).then(({ body: { dashboard_id, card_id } }) => {
      H.visitDashboard(dashboard_id);
      cy.intercept("POST", `/api/card/${card_id}/query`).as("cardQuery");
      H.getDashboardCard().findByText("Multiscalar Question").click();
      cy.wait("@cardQuery");
    });

    H.queryBuilderMain().findByText("Affiliate").should("exist");
    H.cartesianChartCircle().should("have.length.of.at.least", 100);
  });

  it("should respect visualization type when entering a question from a dashboard (metabase#13415)", () => {
    const QUESTION_NAME = "13415";

    H.createQuestionAndDashboard({
      questionDetails: {
        name: QUESTION_NAME,
        query: {
          "source-table": ORDERS_ID,
          aggregation: [["count"]],
          breakout: [
            ["field", PRODUCTS.CATEGORY, { "source-field": ORDERS.PRODUCT_ID }],
            ["field", ORDERS.CREATED_AT, { "temporal-unit": "year" }],
          ],
        },
      },
      dashboardDetails: {
        // Add filter with the default value to the dashboard
        parameters: [
          {
            id: "91bace6e",
            name: "Category",
            slug: "category",
            type: "category",
            default: ["Doohickey"],
          },
        ],
      },
    }).then(({ body: { dashboard_id, card_id } }) => {
      H.addOrUpdateDashboardCard({
        card_id: checkNotNull(card_id),
        dashboard_id,
        card: {
          parameter_mappings: [
            {
              parameter_id: "91bace6e",
              card_id: checkNotNull(card_id),
              target: [
                "dimension",
                [
                  "field",
                  PRODUCTS.CATEGORY,
                  { "source-field": ORDERS.PRODUCT_ID },
                ],
                { "stage-number": 0 },
              ],
            },
          ],
        },
      });

      H.visitDashboard(dashboard_id);
      cy.findByTestId("dashcard").findByText(QUESTION_NAME).click();
      cy.findByTestId("qb-filters-panel")
        .findByText("Product → Category is Doohickey")
        .should("be.visible");
      H.tableInteractive().findByText("177").should("be.visible"); // Doohickeys for 2025
    });
  });
});
