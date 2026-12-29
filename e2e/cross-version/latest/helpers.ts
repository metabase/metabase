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

type FilterBarFilter = Parameters<typeof H.addFilterBarFilter>[0];

/**
 * Adds a filter in the notebook filter step. Versions with the filter bar get `filterBarFilter`; older versions
 * click the "Add filters to narrow your answer" button and run `addLegacyFilter`.
 */
export function addNotebookFilter({
  filterBarFilter,
  addLegacyFilter,
}: {
  filterBarFilter: FilterBarFilter;
  addLegacyFilter: () => void;
}) {
  const legacyButtonText = "Add filters to narrow your answer";

  H.getNotebookStep("filter")
    .should(($step) => {
      const hasFilterBar = $step.find(".ProseMirror").length > 0;
      const hasLegacyButton = $step.text().includes(legacyButtonText);
      expect(hasFilterBar || hasLegacyButton, "filter step is rendered").to.be
        .true;
    })
    .then(($step) => {
      if ($step.find(".ProseMirror").length > 0) {
        cy.wrap($step).find(".ProseMirror").focus();
        H.addFilterBarFilter(filterBarFilter);
      } else {
        cy.wrap($step).findByText(legacyButtonText).click();
        addLegacyFilter();
      }
    });
}

export function joinTables(baseTable: string, joinTable: string) {
  selectFromPopover(XV_DATABASE_NAME);
  selectFromPopover(baseTable);

  H.join();

  selectFromPopover(XV_DATABASE_NAME);
  selectFromPopover(joinTable);
}
