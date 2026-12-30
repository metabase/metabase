import { SAMPLE_DB_ID, SAMPLE_DB_SCHEMA_ID } from "e2e/support/cypress_data";
import { SAMPLE_DATABASE } from "e2e/support/cypress_sample_database";

const { H } = cy;
const { TableSection } = H.DataModel;
const { ORDERS, ORDERS_ID } = SAMPLE_DATABASE;

const MODAL_TITLE = "Required filter and default segment";

function openRequiredFilterModal() {
  TableSection.get().findByRole("button", { name: "Required filter" }).click();
  return cy.findByRole("dialog", { name: MODAL_TITLE }).should("be.visible");
}

function selectRequiredField(fieldName: string) {
  cy.findByRole("dialog", { name: MODAL_TITLE })
    .findByLabelText("Field that must be filtered on")
    .click();
  H.selectDropdown().findByRole("option", { name: fieldName }).click();
  cy.wait("@updateTable").its("response.statusCode").should("eq", 200);
}

function fillBetweenFilter(min: string, max: string) {
  H.popover().within(() => {
    cy.findByPlaceholderText("Min").type(min);
    cy.findByPlaceholderText("Max").type(max);
    cy.findByRole("button", { name: "Add filter" }).click();
  });
}

function requiredFilterPill(columnName: string) {
  return H.queryBuilderFiltersPanel().findByRole("button", {
    name: `${columnName} (required)`,
  });
}

function closeRequiredFilterModal() {
  cy.findByRole("dialog", { name: MODAL_TITLE })
    .findByRole("button", { name: "Close" })
    .click();
  cy.findByRole("dialog", { name: MODAL_TITLE }).should("not.exist");
}

describe("scenarios > admin > datamodel > required filters", () => {
  beforeEach(() => {
    H.restore();
    cy.signInAsAdmin();

    cy.intercept("PUT", `/api/table/${ORDERS_ID}`).as("updateTable");
    cy.intercept({ method: "POST", pathname: "/api/dataset" }).as("dataset");
  });

  it("enforces a required filter without a default value and locks it once applied", () => {
    H.DataModel.visit({
      databaseId: SAMPLE_DB_ID,
      schemaId: SAMPLE_DB_SCHEMA_ID,
      tableId: ORDERS_ID,
    });

    cy.log("Configure Total as a required filter with no default value");
    openRequiredFilterModal();
    selectRequiredField("Total");
    closeRequiredFilterModal();

    cy.log("Open Orders in the query builder and confirm the query is blocked");
    TableSection.getQueryBuilderLink().click();
    H.queryBuilderHeader().findByText("Orders").should("be.visible");
    requiredFilterPill("Total").should("be.visible");
    H.main()
      .should(
        "contain.text",
        "Pick a value for Total above to run this question",
      )
      .findByRole("button", { name: "Total" })
      .should("be.visible");
    cy.get("@dataset.all").should("have.length", 0);

    cy.log(
      "Apply the required filter from the filter bar pill and verify locking",
    );
    requiredFilterPill("Total").click();
    fillBetweenFilter("100", "150");

    cy.wait("@dataset").its("response.statusCode").should("eq", 202);
    cy.findByTestId("question-row-count").should("be.visible");
    H.tableInteractiveBody().findAllByRole("row").should("not.be.empty");
    requiredFilterPill("Total").should("not.exist");
    H.filterPill("Total between 100 and 150")
      .should("be.visible")
      .findByRole("button", { name: "Remove filter" })
      .should("not.exist");
  });

  it("applies a required filter default and default segment to new questions, locking only the required filter", () => {
    H.createSegment({
      name: "Large quantity",
      definition: {
        type: "query",
        database: SAMPLE_DB_ID,
        query: {
          "source-table": ORDERS_ID,
          filter: [">", ["field", ORDERS.QUANTITY, null], 5],
        },
      },
    });

    H.DataModel.visit({
      databaseId: SAMPLE_DB_ID,
      schemaId: SAMPLE_DB_SCHEMA_ID,
      tableId: ORDERS_ID,
    });

    cy.log(
      "Configure Total with a default filter and Large quantity as the default segment",
    );
    openRequiredFilterModal();
    selectRequiredField("Total");
    fillBetweenFilter("100", "110");
    cy.wait("@updateTable").its("response.statusCode").should("eq", 200);

    cy.findByRole("dialog", { name: MODAL_TITLE })
      .findByLabelText("Default segment")
      .click();
    H.selectDropdown().findByRole("option", { name: "Large quantity" }).click();
    cy.wait("@updateTable").its("response.statusCode").should("eq", 200);
    closeRequiredFilterModal();

    cy.log(
      "Open Orders and verify both defaults apply while only the segment is removable",
    );
    TableSection.getQueryBuilderLink().click();
    cy.wait("@dataset").its("response.statusCode").should("eq", 202);
    cy.findByTestId("question-row-count").should("be.visible");
    H.tableInteractiveBody().findAllByRole("row").should("not.be.empty");

    H.filterPill("Total between 100 and 110")
      .should("be.visible")
      .findByRole("button", { name: "Remove filter" })
      .should("not.exist");

    H.tableInteractive()
      .invoke("attr", "data-rows-count")
      .then((countWithSegment) => {
        const initialRows = Number(countWithSegment);
        expect(initialRows).to.be.greaterThan(0);

        H.filterPill("Large quantity")
          .should("be.visible")
          .findByRole("button", { name: "Remove filter" })
          .click();

        cy.wait("@dataset").its("response.statusCode").should("eq", 202);
        H.filterPill("Large quantity").should("not.exist");
        H.filterPill("Total between 100 and 110")
          .should("be.visible")
          .findByRole("button", { name: "Remove filter" })
          .should("not.exist");
        H.tableInteractive()
          .invoke("attr", "data-rows-count")
          .should((countWithoutSegment) => {
            expect(Number(countWithoutSegment)).to.be.greaterThan(initialRows);
          });
      });
  });
});
