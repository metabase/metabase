const { H } = cy;
import { SAMPLE_DB_ID } from "e2e/support/cypress_data";
import { SAMPLE_DATABASE } from "e2e/support/cypress_sample_database";

const { ORDERS, ORDERS_ID, PRODUCTS } = SAMPLE_DATABASE;

const TREEMAP_QUERY = `
SELECT 'Legumes' AS category, 'Chickpeas' AS item, 50 AS sales
UNION ALL SELECT 'Legumes', 'Lentils', 40
UNION ALL SELECT 'Legumes', 'Black Beans', 30
UNION ALL SELECT 'Grains', 'Quinoa', 35
UNION ALL SELECT 'Grains', 'Brown Rice', 45
UNION ALL SELECT 'Nuts', 'Almonds', 40
UNION ALL SELECT 'Nuts', 'Walnuts', 35;
`;

function treemapBreadcrumb() {
  return cy.findByTestId("treemap-breadcrumb");
}

describe("scenarios > visualizations > treemap", () => {
  beforeEach(() => {
    H.restore();
    cy.signInAsNormalUser();
  });

  it("should save a treemap and render it after a reload", () => {
    H.visitQuestionAdhoc({
      display: "table",
      dataset_query: {
        type: "native",
        native: { query: TREEMAP_QUERY },
        database: SAMPLE_DB_ID,
      },
    });

    cy.log("Switch to the Treemap visualization");
    H.openVizTypeSidebar();
    cy.findByTestId("Treemap-button").click();

    cy.log("Top-level groups and leaf tiles render");
    H.echartsContainer()
      .should("contain", "Legumes")
      .and("contain", "Grains")
      .and("contain", "Nuts")
      .and("contain", "Chickpeas");
    treemapBreadcrumb().should("contain", "Total");

    cy.log("Saving the question works");
    cy.intercept("POST", "/api/card").as("createCard");
    cy.findByTestId("qb-save-button").click();
    cy.findByPlaceholderText("What is the name of your question?").type(
      "My Treemap",
    );
    cy.findByTestId("save-question-modal").findByText("Save").click();
    cy.wait("@createCard").its("request.body.display").should("eq", "treemap");
    H.checkSavedToCollectionQuestionToast();

    cy.log("The saved treemap renders after a reload");
    cy.reload();
    H.echartsContainer()
      .should("contain", "Legumes")
      .and("contain", "Grains")
      .and("contain", "Chickpeas");
    treemapBreadcrumb().should("contain", "Total");
  });

  it("should drill through from a tile", () => {
    H.visitQuestionAdhoc({
      display: "treemap",
      dataset_query: {
        type: "query",
        database: SAMPLE_DB_ID,
        query: {
          "source-table": ORDERS_ID,
          aggregation: [["count"]],
          breakout: [
            ["field", PRODUCTS.CATEGORY, { "source-field": ORDERS.PRODUCT_ID }],
          ],
        },
      },
    });

    cy.log("One-level treemap renders the category tiles");
    H.echartsContainer()
      .should("contain", "Doohickey")
      .and("contain", "Widget");

    cy.log("Clicking a tile drills through to a filtered view");
    cy.intercept("POST", "/api/dataset").as("dataset");
    H.echartsContainer().findByText("Doohickey").click();
    H.popover().findByText("See these Orders").click();

    cy.wait("@dataset");
    cy.findByTestId("qb-filters-panel")
      .findByText("Product → Category is Doohickey")
      .should("be.visible");
  });
});
