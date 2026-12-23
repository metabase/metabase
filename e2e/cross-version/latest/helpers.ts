import { XV_DATABASE_NAME } from "../constants";

const { H } = cy;

export function saveQuestion(name: string) {
  cy.log(`-- Save question: ${name}`);
  cy.intercept("POST", "/api/card").as("saveQuestion");
  cy.findByTestId("qb-header").button("Save").click();
  cy.findByTestId("save-question-modal").within(() => {
    cy.findByLabelText("Name").clear().type(name);
    cy.findByLabelText(/Where do you want to save this/).click();
  });
  H.entityPickerModal().within(() => {
    H.entityPickerModalLevel(0).findByText("Our analytics").click();
    cy.findByTestId("entity-picker-select-button").click();
  });
  H.entityPickerModal().should("not.exist");
  cy.findByTestId("save-question-modal").within(() => {
    cy.findByLabelText(/Where do you want to save this/).should(
      "contain.text",
      "Our analytics",
    );
    cy.button("Save").click();
    cy.wait("@saveQuestion");
  });
  cy.findByTestId("save-question-modal").should("not.exist");
}

export function assertRowCount(count: string) {
  cy.findByTestId("question-row-count").should(
    "have.text",
    `Showing ${count} rows`,
  );
}

export function selectFromPopover(item: string) {
  H.popover().contains(item).should("be.visible").click();
}

/**
 * Visits the root collection and waits for the collection items API response
 * before returning, ensuring the collection table is fully rendered.
 */
export function visitRootCollectionAndWait() {
  cy.intercept("GET", "/api/collection/root/items?*").as("rootCollectionItems");
  cy.visit("/collection/root");
  cy.wait("@rootCollectionItems");
  cy.findByTestId("collection-table").should("exist");
}

export function joinTables(baseTable: string, joinTable: string) {
  selectFromPopover(XV_DATABASE_NAME);
  selectFromPopover(baseTable);

  H.join();

  selectFromPopover(XV_DATABASE_NAME);
  selectFromPopover(joinTable);
}

/**
 * Adds a filter in the notebook filter step of the version under test: with the filter bar where the step has one,
 * and with the filter picker on older versions, which run these specs too.
 */
export function addNotebookFilter({
  filterBar,
  filterPicker,
}: {
  filterBar: () => void;
  filterPicker: () => void;
}) {
  H.getNotebookStep("filter").then(($step) => {
    const hasFilterBar =
      $step.find("[data-testid=notebook-filter-bar]").length > 0;
    if (hasFilterBar) {
      filterBar();
    } else {
      filterPicker();
    }
  });
}
