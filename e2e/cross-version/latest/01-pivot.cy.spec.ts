import { Q1_NAME, XV_DATABASE_NAME } from "../constants";

import * as X from "./helpers";

const { H } = cy;

describe("Cross-version questions - pivot", () => {
  it("setup: creates a pivot table", { tags: ["@source"] }, () => {
    cy.signIn("admin", { skipCache: true });

    cy.log("-- Create a pivot table --");
    // Intentionally start from the root collection to prevent ambiguity
    // in the collection picker when we attempt to save the question
    cy.visit("/collection/root");
    H.newButton("Question").click();
    X.selectFromPopover(XV_DATABASE_NAME);
    X.selectFromPopover("People");

    cy.log(
      "-- Add filter: Narrow down the states that start with K (only two) --",
    );
    X.addNotebookFilter({
      filterBar: () => {
        H.getNotebookStep("filter").find(".ProseMirror").focus();
        H.addFilterBarFilter({
          column: "State",
          operator: "starts with",
          values: ["K"],
        });
        H.getNotebookStep("filter").within(() => {
          H.filterPill("State starts with K").should("be.visible");
        });
      },
      filterPicker: () => {
        H.getNotebookStep("filter")
          .findByText("Add filters to narrow your answer")
          .click();
        X.selectFromPopover("State");
        cy.findByLabelText("Filter operator").click();
        X.selectFromPopover("Starts with");
        cy.findByLabelText("Filter value").type("K").blur();
        cy.button("Add filter").click();
      },
    });

    cy.log("-- Add aggregation --");
    H.addSummaryField({ metric: "Count of rows" });

    cy.log("-- Add breakouts --");
    H.addSummaryGroupingField({ field: "State" });
    H.addSummaryGroupingField({ field: "Source" });
    H.addSummaryGroupingField({ field: "Created At" });

    H.visualize();

    cy.log("-- Render as pivot table --");
    cy.intercept("POST", "/api/dataset/pivot").as("pivot");
    H.openVizTypeSidebar();
    H.vizTypeSidebar().within(() => {
      cy.findAllByRole("option").filter(":contains(Pivot Table)").click();
      cy.wait("@pivot");
      cy.button("Done").click();
    });

    H.vizTypeSidebar().should("not.exist");
    X.assertRowCount("155");

    X.saveQuestion(Q1_NAME);
  });

  it("verify: pivot table is preserved", { tags: ["@target"] }, () => {
    cy.signIn("admin", { skipCache: true });

    X.visitRootCollectionAndWait();

    cy.log(`-- ${Q1_NAME}: Assert that the pivot table viz is preserved --`);
    cy.findAllByTestId("collection-entry-name")
      .filter(`:contains(${Q1_NAME})`)
      .click();

    X.assertRowCount("155");

    cy.findAllByTestId("pivot-table-cell")
      .should("contain", "State")
      .should("contain", "Created At: Month")
      .and("contain", "Organic")
      .and("contain", "Row totals")
      .and("contain", "KS");
  });
});
