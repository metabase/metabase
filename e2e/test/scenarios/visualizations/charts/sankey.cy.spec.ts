const { H } = cy;
import { SAMPLE_DB_ID } from "e2e/support/cypress_data";

const SANKEY_QUERY = `
SELECT 'Social Media' AS source, 'Landing Page' AS target, 30000 AS metric
UNION ALL
SELECT 'Email Campaign', 'Landing Page', 20000
UNION ALL
SELECT 'Paid Search', 'Landing Page', 25000
UNION ALL
SELECT 'Landing Page', 'Signup Form', 60000
UNION ALL
SELECT 'Signup Form', 'Free Trial', 40000
UNION ALL
SELECT 'Signup Form', 'Abandoned Signup', 20000
UNION ALL
SELECT 'Free Trial', 'Onboarding', 30000
UNION ALL
SELECT 'Free Trial', 'Churned During Trial', 10000
UNION ALL
SELECT 'Onboarding', 'Active Users', 25000
UNION ALL
SELECT 'Onboarding', 'Churned After Onboarding', 5000
UNION ALL
SELECT 'Active Users', 'Paid Subscription', 20000
UNION ALL
SELECT 'Active Users', 'Cancelled Subscription', 5000;
`;

const GRAY_EDGE_COLOR = "#81898e";

describe("scenarios > visualizations > sankey", () => {
  beforeEach(() => {
    H.restore();
    cy.signInAsNormalUser();
  });

  it("should save a sankey chart with its settings and render it when it is opened again", () => {
    cy.intercept("POST", "/api/card").as("createQuestion");
    H.visitQuestionAdhoc({
      display: "table",
      dataset_query: {
        type: "native",
        native: {
          query: SANKEY_QUERY,
        },
        database: SAMPLE_DB_ID,
      },
    });

    H.openVizTypeSidebar();
    cy.findByTestId("Sankey-button").click();
    H.echartsContainer().findByText("Social Media");

    H.openVizSettingsSidebar();
    cy.findByTestId("chartsettings-sidebar").within(() => {
      cy.findByText("Display").click();
      cy.findByText("Gray").click();
      cy.findByLabelText("Show edge labels").click({ force: true });
      cy.findByText("Compact").click();
    });
    H.sankeyEdge(GRAY_EDGE_COLOR).should("have.length", 12);
    H.echartsContainer().findByText("60.0k");

    cy.findByTestId("qb-save-button").click();
    cy.findByPlaceholderText("What is the name of your question?").type(
      "My Sankey chart",
    );
    cy.findByTestId("save-question-modal").findByText("Save").click();
    H.checkSavedToCollectionQuestionToast();

    cy.wait("@createQuestion").then(({ request, response }) => {
      expect(request.body.display).to.equal("sankey");
      expect(request.body.visualization_settings).to.include({
        "sankey.edge_color": "gray",
        "sankey.show_edge_labels": true,
        "sankey.label_value_formatting": "compact",
      });

      // open the saved question again, which reruns its query on the backend
      H.visitQuestion(response?.body.id);
    });

    H.echartsContainer().within(() => {
      cy.findByText("Landing Page").should("exist");
      cy.findByText("Paid Subscription").should("exist");
      cy.findByText("60.0k").should("exist");
    });
    H.sankeyEdge(GRAY_EDGE_COLOR).should("have.length", 12);
  });

  it("should send the clicked node's own value to a mapped dashboard filter for both source and target column mappings, and drill through from a node (metabase#78113)", () => {
    cy.intercept("/api/session/properties", (req) => {
      req.continue((res) => {
        res.body["token-features"].development_mode = false;
      });
    });

    const CROSSFILTER_QUERY = `
SELECT 'Start A' AS source, 'Middle X' AS target, 1 AS amount
UNION ALL
SELECT 'Start B', 'Middle X', 2
UNION ALL
SELECT 'Start C', 'Middle Y', 3
UNION ALL
SELECT 'Middle X', 'End', 3
UNION ALL
SELECT 'Middle Y', 'End', 3;
`;

    const TEXT_FILTER = {
      id: "fd8e98d1",
      name: "Text filter",
      slug: "text_filter",
      type: "string/=",
      sectionId: "string",
    };

    const crossfilterOn = (columnName: string) => ({
      click_behavior: {
        type: "crossfilter",
        parameterMapping: {
          [TEXT_FILTER.id]: {
            id: TEXT_FILTER.id,
            source: { type: "column", id: columnName, name: columnName },
            target: { type: "parameter", id: TEXT_FILTER.id },
          },
        },
      },
    });

    const clickNode = (cardIndex: number, nodeName: string) =>
      H.getDashboardCard(cardIndex)
        .findByTestId("chart-container")
        .findByText(nodeName)
        .click();

    H.createNativeQuestion({
      name: "Sankey crossfilter",
      native: {
        query: CROSSFILTER_QUERY,
      },
      display: "sankey",
      visualization_settings: {
        "sankey.source": "SOURCE",
        "sankey.target": "TARGET",
        "sankey.value": "AMOUNT",
      },
    }).then(({ body: card }) => {
      H.createNativeQuestion({
        name: "Sankey Question",
        native: {
          query: SANKEY_QUERY,
        },
        display: "sankey",
        visualization_settings: {
          "graph.show_values": true,
          "graph.label_value_formatting": "compact",
        },
      }).then(({ body: drillCard }) => {
        H.createDashboard({
          name: "Sankey crossfilter dashboard",
          parameters: [TEXT_FILTER],
        }).then(({ body: dashboard }) => {
          H.updateDashboardCards({
            dashboard_id: dashboard.id,
            cards: [
              {
                card_id: card.id,
                row: 0,
                col: 0,
                size_x: 12,
                size_y: 8,
                visualization_settings: crossfilterOn("TARGET"),
              },
              {
                card_id: card.id,
                row: 0,
                col: 12,
                size_x: 12,
                size_y: 8,
                visualization_settings: crossfilterOn("SOURCE"),
              },
              {
                card_id: drillCard.id,
                row: 8,
                col: 0,
                size_x: 12,
                size_y: 8,
              },
            ],
          });

          H.visitDashboard(dashboard.id);
        });
      });
    });

    cy.log(
      "TARGET mapping: a start node sends its own name, not its downstream neighbor's",
    );
    clickNode(0, "Start A");
    cy.location("search").should("eq", "?text_filter=Start+A");

    cy.log("TARGET mapping: a receiving node keeps working");
    clickNode(0, "End");
    cy.location("search").should("eq", "?text_filter=End");

    cy.log(
      "SOURCE mapping: a receiving node sends its own name, not an upstream neighbor's",
    );
    clickNode(1, "Middle X");
    cy.location("search").should("eq", "?text_filter=Middle+X");

    cy.log("SOURCE mapping: a start node keeps working");
    clickNode(1, "Start A");
    cy.location("search").should("eq", "?text_filter=Start+A");

    cy.log("drill through from a node");
    H.getDashboardCard(2).within(() => {
      cy.findByText("Sankey Question").should("be.visible");
      H.echartsContainer().findByText("Social Media");
      H.chartPathWithFillColor("#ED8535").first().click();
    });
    H.popover().within(() => {
      cy.findByText("=").should("be.visible");
      cy.findByText("≠").should("be.visible");

      cy.findByText("Is Paid Subscription").click();
    });

    cy.findAllByTestId("filter-pill").should("have.length", 1);
    cy.findByTestId("filter-pill").within(() => {
      cy.findByText("TARGET is Paid Subscription").should("be.visible");
    });
  });
});
