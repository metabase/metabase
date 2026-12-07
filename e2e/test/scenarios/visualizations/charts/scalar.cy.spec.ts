const { H } = cy;
import Color from "color";

import { SAMPLE_DATABASE } from "e2e/support/cypress_sample_database";
import type { StructuredQuestionDetails } from "e2e/support/helpers";

const { ORDERS, ORDERS_ID, PRODUCTS } = SAMPLE_DATABASE;

const BIG_NUMBER_AGGREGATION = [
  "aggregation-options",
  ["*", ["count"], 10000],
  { name: "Mega Count", "display-name": "Mega Count" },
];

const AGGREGATIONS = [
  ["count"],
  ["sum", ["field", ORDERS.TOTAL, null]],
  BIG_NUMBER_AGGREGATION,
];

describe("scenarios > visualizations > scalar", () => {
  beforeEach(() => {
    H.restore();
    cy.signInAsAdmin();
  });

  it("should render human readable numbers on every screen size (metabase#12629)", () => {
    // The mobile size sits between two compacted sizes, so each value check runs on a page that showed a different value before.
    const SCREEN_SIZES: [string, [number, number]][] = [
      ["tablet", [900, 600]],
      ["mobile", [600, 400]],
      ["desktop", [1200, 800]],
      ["hd", [1920, 1280]],
    ];

    H.createQuestionAndDashboard({
      questionDetails: {
        name: "12629",
        query: {
          "source-table": ORDERS_ID,
          aggregation: [
            // @ts-expect-error the `Aggregation` type has no arithmetic expressions
            ["*", 1000000, ["sum", ["field", ORDERS.TOTAL, null]]],
          ],
        },
        display: "scalar",
      },
      cardDetails: {
        size_x: 5,
        size_y: 4,
      },
    }).then(({ body: { dashboard_id } }) => {
      SCREEN_SIZES.forEach(([size, [width, height]]) => {
        cy.log(`${size} screen size`);
        cy.viewport(width, height);
        H.visitDashboard(dashboard_id);
        // cards on mobile take up the full viewport width so there is enough room to display the uncompacted value
        // If https://github.com/metabase/metabase/issues/6201 is completed this may change but in this instance showing
        // the uncompacted value for mobile is the expected behaviour.
        H.getDashboardCard()
          .findByText(size === "mobile" ? "1,510,621,683,050.63" : "1.5T")
          .should("be.visible");
      });
    });
  });

  it("should not auto-select chart type when opening and saving a native question with parameters that have default values (metabase#33208)", () => {
    H.createNativeQuestion(
      {
        native: {
          query:
            "select distinct category from products where {{category}} order by category",
          "template-tags": {
            category: {
              type: "dimension",
              name: "category",
              id: "82e3e985-5bd8-4503-a628-15201bad321b",
              "display-name": "Category",
              required: true,
              // @ts-expect-error the `TemplateTag` type allows only a single string default
              default: ["Doohickey", "Gizmo"],
              "field-id": PRODUCTS.CATEGORY,
              "widget-type": "string/=",
            },
          },
        },
        display: "scalar",
      },
      { visitQuestion: true },
    );

    // The default value for the category parameter is ["Doohickey","Gizmo"], which means the query results should have two rows, meaning
    // scalar is not a sensible chart type. Normally the chart type would be automatically changed to table, but this shouldn't happen.
    cy.findByTestId("scalar-value").should("be.visible");

    cy.intercept("POST", "/api/card/*/query").as("cardQuery");

    cy.findByTestId("query-builder-main").findByText("Open Editor").click();
    H.NativeEditor.focus().type(" ");
    H.saveSavedQuestion();
    H.runNativeQuery({ wait: false });
    cy.wait("@cardQuery");

    // The run button shows the refresh icon when the query completes
    cy.findByTestId("native-query-editor-container")
      .icon("refresh")
      .should("be.visible");
    cy.findByTestId("scalar-value").should("be.visible");
    H.tableInteractive().should("not.exist");
  });
});

describe("scenarios > visualizations > trend chart (SmartScalar)", () => {
  beforeEach(() => {
    H.restore();
    cy.signInAsAdmin();
  });

  it("should keep full date granularity for native questions and let users pick a coarser granularity (metabase#69525)", () => {
    H.createNativeQuestion(
      {
        name: "69525",
        native: {
          query:
            "SELECT CAST('2023-06-30 12:00:00' AS TIMESTAMP) AS parsed_date, 733.93 AS amount\nUNION ALL SELECT CAST('2024-06-30 12:00:00' AS TIMESTAMP), 794.29",
        },
        display: "smartscalar",
      },
      { visitQuestion: true },
    );

    cy.log("the full date is shown by default, not collapsed to the year");
    cy.findByTestId("scalar-period")
      .findByText("June 30, 2024, 12:00 PM")
      .should("be.visible");

    H.openVizSettingsSidebar();
    cy.findByTestId("chartsettings-sidebar").findByText("Display").click();
    H.leftSidebar().findByTestId("PARSED_DATE-settings-button").click();

    cy.log("the date format controls are available for the full date");
    H.popover().within(() => {
      cy.findByText("Date granularity").should("be.visible");
      cy.findByText("Date style").should("be.visible");
      cy.findByText("Show the time").should("be.visible");
    });

    cy.log(
      "a coarser granularity collapses the date and hides format controls",
    );
    H.popover().findByDisplayValue("Full date").click();
    H.popover().findByRole("option", { name: "Year" }).click();

    cy.findByTestId("scalar-period").findByText("2024").should("be.visible");
    H.popover().within(() => {
      cy.findByText("Date granularity").should("be.visible");
      cy.findByText("Date style").should("not.exist");
      cy.findByText("Show the time").should("not.exist");
    });

    cy.log("quarter and month granularities keep the relevant period");
    H.popover().findByDisplayValue("Year").click();
    H.popover().findByRole("option", { name: "Quarter and year" }).click();
    cy.findByTestId("scalar-period").findByText("Q2 2024").should("be.visible");

    H.popover().findByDisplayValue("Quarter and year").click();
    H.popover().findByRole("option", { name: "Month and year" }).click();
    cy.findByTestId("scalar-period")
      .findByText("June 2024")
      .should("be.visible");

    cy.log("switching back to the full date restores everything");
    H.popover().findByDisplayValue("Month and year").click();
    H.popover().findByRole("option", { name: "Full date" }).click();
    cy.findByTestId("scalar-period")
      .findByText("June 30, 2024, 12:00 PM")
      .should("be.visible");
    H.popover().within(() => {
      cy.findByText("Date style").should("be.visible");
      cy.findByText("Show the time").should("be.visible");
    });
  });

  it("should support quick-filter drill thru (metabase#46168)", () => {
    H.createQuestion(
      {
        name: "46168",
        query: {
          "source-table": ORDERS_ID,
          aggregation: AGGREGATIONS,
          breakout: [
            ["field", ORDERS.CREATED_AT, { "temporal-unit": "month" }],
          ],
        },
        display: "smartscalar",
      },
      { visitQuestion: true },
    );

    cy.findByTestId("scalar-period")
      .findByText("Apr 2029")
      .should("be.visible");
    cy.findByTestId("scalar-container").findByText("344").click();

    H.popover().within(() => {
      // Validate expected filter options
      cy.findByText("Filter by this value").should("be.visible");
      cy.findByText(">").should("be.visible");
      cy.findByText("<").should("be.visible");
      cy.findByText("=").should("be.visible");
      cy.findByText("≠").should("be.visible");

      // Apply the drill
      cy.findByText(">").click();
    });

    // Validate that the filter was applied
    cy.findByTestId("scalar-period")
      .findByText("Mar 2029")
      .should("be.visible");
    cy.findByTestId("scalar-container").findByText("527").should("be.visible");

    cy.log("compare with another column");
    H.openVizSettingsSidebar();
    cy.findByTestId("chartsettings-sidebar").findByText("Data").click();
    cy.findByTestId("chartsettings-sidebar")
      .findByText("Previous month")
      .click();
    H.menu().findByText("Value from another column…").click();
    H.selectDropdown().findByText("Mega Count").click();
    H.menu().button("Done").click();

    cy.findByTestId("scalar-previous-value").within(() => {
      cy.findByText(/vs\. Mega Count/).should("be.visible");
      cy.findByText("(5,270,000)").should("be.visible");
    });
  });
});

describe("scenarios > visualizations > trend chart on dashboards and public questions", () => {
  const TREND_QUERY = {
    "source-table": ORDERS_ID,
    aggregation: [["count"]],
    breakout: [["field", ORDERS.CREATED_AT, { "temporal-unit": "month" }]],
  };

  beforeEach(() => {
    H.restore();
    cy.signInAsAdmin();
  });

  it("should navigate to the question by clicking the dashcard title", () => {
    H.createQuestionAndDashboard({
      questionDetails: {
        name: "Trend title nav",
        query: TREND_QUERY,
        display: "smartscalar",
      },
      cardDetails: { size_x: 8, size_y: 4 },
    }).then(({ body: { dashboard_id } }) => {
      H.visitDashboard(dashboard_id);
    });

    // a real pointer press: regressions here (e.g. the link re-rendering
    // mid-press) do not reproduce with synthetic clicks
    cy.findByTestId("scalar-title").findByText("Trend title nav").realClick();

    cy.location("pathname").should("match", /^\/question\//);
    H.queryBuilderHeader()
      .findByDisplayValue("Trend title nav")
      .should("be.visible");
  });

  it("should list every comparison on a dashcard tall enough for them (metabase#84105)", () => {
    const questionDetails: StructuredQuestionDetails = {
      name: "Trend with three comparisons",
      query: TREND_QUERY,
      display: "smartscalar",
      visualization_settings: {
        "scalar.comparisons": [
          { id: "1", type: "previousPeriod" },
          { id: "2", type: "periodsAgo", value: 2 },
          { id: "3", type: "periodsAgo", value: 3 },
        ],
      },
    };

    H.createQuestionAndDashboard({
      questionDetails,
      cardDetails: { size_x: 12, size_y: 8 },
    }).then(({ body: { dashboard_id, card_id } }) => {
      H.updateDashboardCards({
        dashboard_id,
        cards: [
          { card_id, row: 0, col: 0, size_x: 12, size_y: 8 },
          { card_id, row: 8, col: 0, size_x: 12, size_y: 3 },
        ],
      });
      H.visitDashboard(dashboard_id);
    });

    cy.log("the tall card lists every comparison");
    H.getDashboardCard(0).within(() => {
      cy.findByTestId("scalar-comparison-list")
        .findAllByTestId("scalar-previous-value")
        .should("have.length", 3)
        .each(($line) => {
          cy.wrap($line).should("be.visible");
        });
      cy.findByText("+2").should("not.exist");
    });

    cy.log("the short card keeps the first comparison and a badge");
    H.getDashboardCard(1).within(() => {
      cy.findByTestId("scalar-comparison-list").should("not.exist");
      cy.findByTestId("scalar-previous-value").should("be.visible");
      cy.findByText("+2").should("be.visible");
    });
  });

  it("should show the description icon and a focus ring on keyboard focus", () => {
    H.createQuestionAndDashboard({
      questionDetails: {
        name: "Trend keyboard",
        description: "Trend keyboard description",
        query: TREND_QUERY,
        display: "smartscalar",
        visualization_settings: {
          "scalar.comparisons": [
            { id: "1", type: "previousPeriod" },
            { id: "2", type: "periodsAgo", value: 2 },
          ],
        },
      },
      cardDetails: { size_x: 8, size_y: 4 },
    }).then(({ body: { dashboard_id } }) => {
      H.visitDashboard(dashboard_id);
    });

    // The tab order and the tooltips are covered in SmartScalar.unit.spec.tsx.
    // The checks here are CSS, which jsdom does not apply.
    // the hover-hidden description icon is the next tab stop after the
    // title link; focusing it reveals it
    cy.findByTestId("scalar-title").findByTestId("legend-label").focus();
    cy.realPress("Tab");

    cy.focused().should("have.css", "opacity", "1");

    // the comparison row is the tab stop after the icon
    cy.realPress("Tab");

    // moving keyboard focus back to the title link shows a visible ring
    cy.realPress(["Shift", "Tab"]);
    cy.realPress(["Shift", "Tab"]);
    cy.findByTestId("scalar-title")
      .findByTestId("legend-label")
      .should("have.focus")
      .then(($link) => {
        const styles = getComputedStyle($link[0]);
        const focusColor = getComputedStyle(
          $link[0].ownerDocument.documentElement,
        )
          .getPropertyValue("--mb-color-input-focus")
          .trim();

        expect(styles.outlineStyle).to.equal("solid");
        expect(parseFloat(styles.outlineWidth)).to.be.greaterThan(0);
        expect(Color(styles.outlineColor).hex()).to.equal(
          Color(focusColor).hex(),
        );
      });
  });

  it("should show the full comparison list in public question views", () => {
    H.createQuestion({
      name: "Public trend",
      query: TREND_QUERY,
      display: "smartscalar",
      visualization_settings: {
        "scalar.comparisons": [
          { id: "1", type: "previousPeriod" },
          { id: "2", type: "periodsAgo", value: 2 },
          { id: "3", type: "staticNumber", value: 500, label: "Goal" },
        ],
      },
    }).then(({ body: { id } }) => {
      H.visitPublicQuestion(id);
    });

    // the standalone question view lists every comparison instead of the
    // dashboard-style compact row with a "+N" badge
    cy.findByTestId("scalar-comparison-list")
      .children()
      .should("have.length", 3);
    cy.findByTestId("scalar-period").should("have.text", "Apr 2029");
    cy.findByTestId("scalar-content").findByText("+2").should("not.exist");
  });
});

describe("scenarios > visualizations > progress chart", () => {
  beforeEach(() => {
    H.restore();
    cy.signInAsAdmin();
  });

  it("should render small progress bar and gauge cards on a dashboard, and the progress bar in query builder (metabase#40658, metabase#41243, metabase#15980)", () => {
    const QUESTION_NAME = "40658";
    const questionDetails: StructuredQuestionDetails = {
      name: QUESTION_NAME,
      query: { "source-table": ORDERS_ID, aggregation: [["count"]] },
      display: "progress",
    };
    const gaugeQuestionDetails: StructuredQuestionDetails = {
      name: "15980",
      query: { "source-table": ORDERS_ID, aggregation: [["count"]] },
      display: "gauge",
      visualization_settings: {
        "gauge.segments": [
          { min: 0, max: 10000, color: "#ED6E6E", label: "" },
          { min: 10000, max: 30000, color: "#84BB4C", label: "Goal" },
        ],
      },
    };

    // Small dashboard cards trigger both regressions. A small gauge shows its
    // segment labels in a tooltip on hover (metabase#15980).
    H.createQuestion(gaugeQuestionDetails).then(
      ({ body: { id: gaugeCardId } }) => {
        H.createQuestionAndDashboard({ questionDetails }).then(
          ({ body: { card_id, dashboard_id } }) => {
            H.updateDashboardCards({
              dashboard_id,
              cards: [
                { card_id, row: 0, col: 0, size_x: 5, size_y: 4 },
                { card_id: gaugeCardId, row: 0, col: 5, size_x: 5, size_y: 4 },
              ],
            });

            H.visitDashboard(dashboard_id);
          },
        );
      },
    );

    cy.log("gauge: hover a segment without a label, then one with a label");
    H.getDashboardCard(1).findByTestId("gauge-arc-0").trigger("mousemove");

    // The value text covers the center of this arc
    H.getDashboardCard(1)
      .findByTestId("gauge-arc-1")
      .trigger("mousemove", { force: true });
    H.tooltip().should("contain", "Goal").and("contain", "10,000 - 30,000");

    H.getDashboardCard(1).findByTestId("gauge-arc-1").should("be.visible");

    H.getDashboardCard(1)
      .findByTestId("gauge-arc-1")
      .trigger("mouseout", { force: true });
    H.tooltip().should("not.exist");

    cy.log("progress bar: dashboard render");
    H.getDashboardCard(0).within(() => {
      cy.findByText("18,760").should("be.visible");
      cy.findByText("Goal 0").should("be.visible");
      cy.findByText("Goal exceeded").should("be.visible");
    });

    cy.log("progress bar: query builder render");
    H.getDashboardCard(0).findByText(QUESTION_NAME).click();
    H.queryBuilderMain().within(() => {
      cy.findByText("18,760").should("be.visible");
      cy.findByText("Goal 0").should("be.visible");
      cy.findByText("Goal exceeded").should("be.visible");
    });
  });
});
