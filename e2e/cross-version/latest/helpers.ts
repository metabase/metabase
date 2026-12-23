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

type FilterBarFilter = Parameters<typeof H.addFilterBarFilter>[0];

/**
 * Adds a filter in the filter step of the notebook. Versions with the filter bar get `filterBarFilter`; older
 * versions open the filter picker, and `addFilterPickerFilter` adds the same filter in it.
 */
export function addNotebookFilter({
  filterBarFilter,
  addFilterPickerFilter,
}: {
  filterBarFilter: FilterBarFilter;
  addFilterPickerFilter: () => void;
}) {
  H.getNotebookStep("filter").then(($step) => {
    const $filterBar = $step.find("[data-testid=notebook-filter-bar]");
    if ($filterBar.length > 0) {
      cy.wrap($filterBar).find(".ProseMirror").focus();
      H.addFilterBarFilter(filterBarFilter);
    } else {
      cy.wrap($step).findByText("Add filters to narrow your answer").click();
      addFilterPickerFilter();
    }
  });
}
