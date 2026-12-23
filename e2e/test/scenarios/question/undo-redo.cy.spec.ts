const { H } = cy;
import { SAMPLE_DB_ID } from "e2e/support/cypress_data";
import { SAMPLE_DATABASE } from "e2e/support/cypress_sample_database";

const { PRODUCTS, PRODUCTS_ID } = SAMPLE_DATABASE;

const NATIVE_QUERY =
  "SELECT CATEGORY, COUNT(*) AS C FROM PRODUCTS WHERE 1=1 [[AND CATEGORY = {{cat}}]] GROUP BY CATEGORY";

const DRILL_FILTER_TEXT = "Subtotal is equal to 37.648145389078365";

const undo = () => cy.realPress([H.metaKey, "z"]);
const redo = () => cy.realPress([H.metaKey, "Shift", "z"]);

describe("scenarios > question > undo and redo", () => {
  beforeEach(() => {
    H.restore();
    cy.signInAsAdmin();
  });

  it("undoes and redoes a grouping in the summarize sidebar", () => {
    H.openOrdersTable();
    cy.intercept("POST", "/api/dataset").as("summaryQuery");
    H.summarize();

    H.clickSummaryField("Created At", { section: "Orders" });
    cy.wait("@summaryQuery");
    H.assertSummaryWellItems("columns", ["Created At: Month"]);

    undo();
    cy.wait("@summaryQuery");
    H.assertSummaryWellItems("columns", []);

    redo();
    cy.wait("@summaryQuery");
    H.assertSummaryWellItems("columns", ["Created At: Month"]);

    cy.log("Ctrl+Y also redoes");
    undo();
    H.assertSummaryWellItems("columns", []);
    cy.realPress(["Control", "y"]);
    H.assertSummaryWellItems("columns", ["Created At: Month"]);
  });

  it("leaves Cmd+Z to a summarize input that has text", () => {
    H.openOrdersTable();
    H.summarize();
    H.clickSummaryField("Created At", { section: "Orders" });
    H.assertSummaryWellItems("columns", ["Created At: Month"]);

    H.summaryWell("columns")
      .findByLabelText("Add a grouping by name")
      .as("groupingInput")
      .type("tot");
    undo();
    H.assertSummaryWellItems("columns", ["Created At: Month"]);

    cy.log("with the input empty, Cmd+Z undoes the page change");
    cy.get("@groupingInput").clear();
    undo();
    H.assertSummaryWellItems("columns", []);
  });

  it("undoes and redoes a notebook change", () => {
    H.openOrdersTable({ mode: "notebook" });

    cy.button("Row limit").click();
    cy.findByPlaceholderText("Enter a limit").type("10").blur();

    undo();
    cy.findByPlaceholderText("Enter a limit").should("not.exist");

    redo();
    cy.findByPlaceholderText("Enter a limit").should("have.value", "10");
  });

  it("undoes and redoes a drill", () => {
    H.openOrdersTable();

    H.tableInteractiveBody().findAllByText("37.65").first().click();
    H.popover().findByText("=").click();
    cy.findByTestId("filter-pill").should("have.text", DRILL_FILTER_TEXT);

    undo();
    cy.findByTestId("filter-pill").should("not.exist");

    redo();
    cy.findByTestId("filter-pill").should("have.text", DRILL_FILTER_TEXT);
  });

  it("undoes and redoes a change of the visualization type", () => {
    H.visitQuestionAdhoc({
      dataset_query: {
        database: SAMPLE_DB_ID,
        type: "query",
        query: {
          "source-table": PRODUCTS_ID,
          aggregation: [["count"]],
          breakout: [["field", PRODUCTS.CATEGORY, null]],
        },
      },
      display: "bar",
    });
    H.echartsContainer().should("be.visible");

    H.openVizTypeSidebar();
    H.vizTypeSidebar().findByTestId("Table-button").click();
    H.tableInteractive().should("be.visible");

    undo();
    H.echartsContainer().should("be.visible");
    H.tableInteractive().should("not.exist");

    redo();
    H.tableInteractive().should("be.visible");
  });

  it("undoes a SQL variable value and keeps the SQL text", () => {
    H.visitQuestionAdhoc({
      dataset_query: {
        database: SAMPLE_DB_ID,
        type: "native",
        native: {
          query: NATIVE_QUERY,
          "template-tags": {
            cat: {
              id: "5f2a9c1e-0000-4000-8000-000000000001",
              name: "cat",
              "display-name": "Cat",
              type: "text",
            },
          },
        },
      },
      display: "table",
    });

    H.filterWidget().findByRole("textbox").type("Gizmo{enter}");
    H.filterWidget().findByRole("textbox").should("have.value", "Gizmo");

    H.NativeEditor.type(" --x");
    H.NativeEditor.blur();

    undo();
    H.filterWidget().findByRole("textbox").should("have.value", "");
    H.NativeEditor.get().should("contain.text", "--x");

    redo();
    H.filterWidget().findByRole("textbox").should("have.value", "Gizmo");
    H.NativeEditor.get().should("contain.text", "--x");

    cy.log("Cmd+Z with nothing to undo blocks the browser undo");
    undo();
    H.filterWidget().findByRole("textbox").should("have.value", "");
    // The browser undo is document-wide and would undo the SQL edit.
    // Cypress on macOS does not start it, so the test checks that the key is blocked.
    const isUndoKeyPrevented: boolean[] = [];
    cy.window().then((win) =>
      win.addEventListener("keydown", (event) => {
        if (event.key.toLowerCase() === "z") {
          isUndoKeyPrevented.push(event.defaultPrevented);
        }
      }),
    );
    undo();
    cy.wrap(isUndoKeyPrevented).should("deep.equal", [true]);
    H.NativeEditor.get().should("contain.text", "--x");
  });
});
