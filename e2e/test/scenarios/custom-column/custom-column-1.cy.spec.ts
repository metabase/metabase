const { H } = cy;
import { SAMPLE_DATABASE } from "e2e/support/cypress_sample_database";

const { ORDERS, ORDERS_ID } = SAMPLE_DATABASE;

describe("scenarios > question > custom column", () => {
  beforeEach(() => {
    H.restore();
    cy.signInAsNormalUser();
  });

  it("can see x-ray options when a custom column is present (#16680)", () => {
    H.createQuestion(
      {
        name: "16680",
        display: "line",
        query: {
          "source-table": ORDERS_ID,
          aggregation: [["count"]],
          breakout: [
            ["expression", "TestColumn"],
            ["field", ORDERS.CREATED_AT, { "temporal-unit": "month" }],
          ],
          expressions: { TestColumn: ["+", 1, 1] },
        },
      },
      { visitQuestion: true },
    );
    cy.intercept("GET", "/api/automagic-dashboards/**/cell/**/compare/**").as(
      "xray",
    );

    H.cartesianChartCircle().eq(5).click();
    H.popover()
      .findByText(/Automatic Insights/i)
      .click();
    H.popover().findByText(/X-ray/i).should("be.visible");
    H.popover()
      .findByText(/Compare to the rest/i)
      .click();

    cy.wait("@xray").its("response.statusCode").should("eq", 200);
    cy.location("pathname").should("match", /^\/auto\/dashboard\//);
    cy.findAllByTestId("dashcard-container").should("have.length.gt", 0);
  });

  it("should allow to use `if` function", () => {
    H.openProductsTable({ mode: "notebook" });

    cy.log("custom columns");
    H.getNotebookStep("data").button("Custom column").click();
    H.applyNotebookExpression({
      formula: 'if([ID] = 1, "First", [ID] = 2, "Second", "Other")',
      name: "If",
    });
    H.getNotebookStep("expression").button("Filter").click();
    H.addFilterBarFilter({ column: "If", operator: "is", values: ["Other"] });
    H.visualize();
    H.assertQueryBuilderRowCount(198);
    H.openNotebook();
    H.getNotebookStep("filter").within(() => {
      H.filterPill("If is Other").findByLabelText("Remove filter").click();
    });
    H.getNotebookStep("filter")
      .find(".ProseMirror")
      .should("be.focused")
      .blur();
    H.getNotebookStep("expression").button("Remove If").click();

    cy.log("filters");
    H.getNotebookStep("filter").find(".ProseMirror").focus();
    H.popover().findByText("Custom expression").click();
    H.enterCustomColumnDetails({
      formula: 'if([Category] = "Gadget", 1, [Category] = "Widget", 2) = 2',
    });
    H.expressionEditorWidget().button("Done").click();
    H.blurFilterBar();
    H.visualize();
    H.assertQueryBuilderRowCount(54);
    H.openNotebook();
    H.getNotebookStep("filter").within(() => {
      H.filterPill("If is equal to 2").findByLabelText("Remove filter").click();
    });
    H.getNotebookStep("filter")
      .find(".ProseMirror")
      .should("be.focused")
      .blur();

    cy.log("aggregations");
    H.getNotebookStep("filter").button("Summarize").click();
    H.clauseStepPopover().findByText("Custom Expression").click();
    H.applyNotebookExpression({
      formula: 'sum(if([Category] = "Gadget", 1, 2))',
      name: "SumIf",
    });

    H.visualize();
    cy.findByTestId("scalar-value").should("have.text", "347");
  });

  it("keeps a snippet draft, previews the calculation and saves the applied column", () => {
    cy.clock(Date.now(), ["Date"]);
    H.openOrdersTable({ mode: "notebook" });
    H.addCustomColumn();
    H.openExpressionList().within(() => {
      cy.findByText("Snippets").click();
      cy.findByRole("button", { name: /^Multiply two columns/ }).click();
    });
    H.CustomExpressionEditor.readyCompletion("Tax").click();
    H.CustomExpressionEditor.value().should("contain", "[Tax] * [Number 2]");
    cy.realPress("Tab");
    H.CustomExpressionEditor.readyCompletion("Total").click();
    H.CustomExpressionEditor.value().should("contain", "[Tax] * [Total]");
    H.getNotebookStep("expression")
      .findByRole("group", { current: true })
      .click();
    H.modal().button("Keep editing").click();
    H.CustomExpressionEditor.value().should("contain", "[Tax] * [Total]");
    H.renameExpressionPill("Tax product");
    H.runNotebookExpression();
    H.assertCalculatedPreview((tax, total) => tax * total);
    H.doneNotebookExpression();
    cy.findByTestId("preview-root").should("not.exist");
    H.visualize();
    H.saveQuestion("Order tax calculation");
    cy.reload();
    cy.findByTestId("table-scroll-container").scrollTo("right");
    H.tableHeaderColumn("Tax product").should("be.visible");
    H.openNotebook();
    H.getNotebookStep("expression").findByText("Tax product").click();
    H.CustomExpressionEditor.value().should("contain", "[Tax] * [Total]");
  });

  it("keeps references after a rename and protects a dependent draft before removal", () => {
    H.createQuestion(
      {
        query: {
          "source-table": ORDERS_ID,
          expressions: {
            Doubled: ["*", ["field", ORDERS.SUBTOTAL, null], 2],
            Adjusted: ["+", ["expression", "Doubled"], 1],
          },
        },
      },
      { visitQuestion: true },
    );
    H.openNotebook();
    H.getNotebookStep("expression").findByText("Doubled").dblclick();
    cy.findByRole("textbox", { name: "Rename Doubled" })
      .clear()
      .type("Base{enter}");
    H.getNotebookStep("expression").findByText("Adjusted").click();
    H.CustomExpressionEditor.value().should("contain", "[Base] + 1");
    H.setFormula("[Base] + 2");
    H.getNotebookStep("expression").button("Remove Base").click();
    H.modal().button("Cancel").click();
    H.CustomExpressionEditor.value().should("contain", "[Base] + 2");
    H.runNotebookExpression();
    H.doneNotebookExpression();
    H.visualize();
    H.saveSavedQuestion();
    cy.reload();
    H.openNotebook();
    H.getNotebookStep("expression").findByText("Adjusted").click();
    H.CustomExpressionEditor.value().should("contain", "[Base] + 2");
  });
});
