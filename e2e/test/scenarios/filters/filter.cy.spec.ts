import {
  SAMPLE_DB_ID,
  SAMPLE_DB_SCHEMA_ID,
  USER_GROUPS,
  WRITABLE_DB_ID,
} from "e2e/support/cypress_data";
import { SAMPLE_DATABASE } from "e2e/support/cypress_sample_database";
import { checkNotNull } from "metabase/utils/types";
import type { Dataset } from "metabase-types/api";

const { H } = cy;

const {
  ORDERS,
  ORDERS_ID,
  PRODUCTS,
  PRODUCTS_ID,
  PEOPLE,
  PEOPLE_ID,
  REVIEWS,
  REVIEWS_ID,
} = SAMPLE_DATABASE;

describe("scenarios > filters", () => {
  beforeEach(() => {
    H.restore();
    cy.signInAsAdmin();
  });

  it("should filter a joined, summarized question before and after the aggregation (metabase#13534, metabase#11957, metabase#24994)", () => {
    H.mockFullAppEmbedding();

    H.visitQuestionAdhoc({
      dataset_query: {
        database: SAMPLE_DB_ID,
        type: "query",
        query: {
          "source-table": ORDERS_ID,
          joins: [
            {
              fields: "all",
              alias: "Products",
              "source-table": PRODUCTS_ID,
              condition: [
                "=",
                ["field", ORDERS.PRODUCT_ID, null],
                ["field", PRODUCTS.ID, { "join-alias": "Products" }],
              ],
            },
          ],
          aggregation: [["count"]],
          breakout: [
            ["field", PRODUCTS.CATEGORY, { "join-alias": "Products" }],
          ],
        },
      },
      display: "table",
    });
    H.assertQueryBuilderRowCount(4);

    cy.log("filter the joined column before the aggregation");
    H.filter();
    H.popover().within(() => {
      cy.findByText("Products").click();
      cy.findByText("Category").click();
      cy.findByText("Is").click();
    });
    cy.findByRole("menu").findByText("Is not").click();
    H.popover().within(() => {
      cy.findByText("Gizmo").click();
      cy.button("Apply filter").click();
    });
    H.queryBuilderFiltersPanel()
      .findByText("Products → Category is not Gizmo")
      .should("be.visible");
    H.assertQueryBuilderRowCount(3);
    H.tableInteractiveBody().within(() => {
      cy.findByText("3,976").should("be.visible"); // Doohickey
      cy.findByText("4,939").should("be.visible"); // Gadget
      cy.findByText("5,061").should("be.visible"); // Widget
      cy.findByText("Gizmo").should("not.exist");
    });

    cy.log("filter the aggregation, in a new stage");
    H.filter();
    H.popover().within(() => {
      cy.findByText("Summaries").click();
      cy.findByText("Count").click();
    });
    H.selectFilterOperator("Greater than");
    H.popover().within(() => {
      cy.findByPlaceholderText("Enter a number").type("4000");
      cy.button("Apply filter").click();
    });
    H.queryBuilderFiltersPanel()
      .findByText(/^Count is greater than 4,?000$/)
      .should("be.visible");
    H.assertQueryBuilderRowCount(2);
    H.tableInteractiveBody().findByText("Doohickey").should("not.exist");

    cy.log(
      "edit the first-stage filter of a question with an aggregation filter",
    );
    H.queryBuilderFiltersPanel()
      .findByText("Products → Category is not Gizmo")
      .click();
    H.popover().within(() => {
      cy.findByRole("checkbox", { name: "Gizmo" }).should("be.checked");
      cy.findByText("Widget").click();
      cy.button("Update filter").click();
    });
    H.queryBuilderFiltersPanel()
      .findByText("Products → Category is not 2 selections")
      .should("be.visible");
    H.assertQueryBuilderRowCount(1);
    H.tableInteractiveBody().findByText("Gadget").should("be.visible");

    cy.log("removing the first-stage filter keeps the aggregation filter");
    H.queryBuilderFiltersPanel()
      .findByText("Products → Category is not 2 selections")
      .icon("close")
      .click();
    H.queryBuilderFiltersPanel().within(() => {
      cy.findByText(/^Count is greater than 4,?000$/).should("be.visible");
      cy.findByText("Products → Category is not 2 selections").should(
        "not.exist",
      );
    });
    H.assertQueryBuilderRowCount(3);
    H.tableInteractiveBody().within(() => {
      cy.findByText("4,784").should("be.visible"); // Gizmo
      cy.findByText("Doohickey").should("not.exist");
    });

    cy.log("filter the aggregation from its column header");
    H.tableHeaderClick("Count");
    H.popover().findByText("Filter by this column").click();
    H.selectFilterOperator("Equal to");
    H.clickActionsPopover().within(() => {
      cy.findByPlaceholderText("Enter a number").type("4939");
      cy.realPress("Tab");
      cy.button("Add filter").should("be.enabled").click();
    });
    H.queryBuilderFiltersPanel()
      .findByText(/^Count is equal to 4,?939$/)
      .should("be.visible");
    H.assertQueryBuilderRowCount(1);
    H.tableInteractiveBody().findByText("Gadget").should("be.visible");
  });

  it("should filter an aggregation from its column header on a question with one stage (metabase#30312)", () => {
    H.createQuestion(
      {
        query: {
          "source-table": ORDERS_ID,
          aggregation: [["count"]],
          breakout: [
            [
              "field",
              ORDERS.CREATED_AT,
              { "base-type": "type/DateTime", "temporal-unit": "month" },
            ],
          ],
          limit: 5,
        },
        display: "table",
      },
      { visitQuestion: true },
    );

    H.tableHeaderClick("Count");
    H.popover().findByText("Filter by this column").click();
    H.selectFilterOperator("Equal to");
    H.clickActionsPopover().within(() => {
      cy.findByPlaceholderText("Enter a number").type("10");
      cy.realPress("Tab");
      cy.button("Add filter").should("be.enabled").click();
    });

    H.filterPill("Count = 10").should("be.visible");
    H.queryBuilderFiltersPanel()
      .findAllByTestId("filter-pill")
      .should("have.length", 1);
    H.queryBuilderMain().findByText("No results").should("be.visible");
  });

  it("should add a filter to the first stage of a question summarized twice (metabase#15620)", () => {
    H.mockFullAppEmbedding();

    H.visitQuestionAdhoc({
      dataset_query: {
        database: SAMPLE_DB_ID,
        type: "query",
        query: {
          "source-query": {
            "source-table": PRODUCTS_ID,
            aggregation: [["count"]],
            breakout: [
              ["field", PRODUCTS.CREATED_AT, { "temporal-unit": "month" }],
            ],
          },
          aggregation: [
            ["avg", ["field", "count", { "base-type": "type/Integer" }]],
          ],
        },
      },
    });

    cy.findByTestId("scalar-value").contains("5.41");
    H.filter();
    H.popover().within(() => {
      cy.findByText("Category").click();
      cy.findByText("Gizmo").click();
      cy.button("Apply filter").click();
    });
    H.openNotebook();

    H.verifyNotebookQuery("Products", [
      {
        filters: ["Category is Gizmo"],
        aggregations: ["Count"],
        breakouts: ["Created At: Month"],
      },
      {
        aggregations: ["Average of Count"],
      },
    ]);
  });

  it("post-aggregation filter shouldn't affect the drill-through options (metabase#18770)", () => {
    H.createQuestion(
      {
        name: "18770",
        query: {
          "source-query": {
            aggregation: [["count"]],
            "source-table": ORDERS_ID,
            breakout: [
              ["field", PRODUCTS.TITLE, { "source-field": ORDERS.PRODUCT_ID }],
            ],
          },
          filter: [">", ["field", "count", { "base-type": "type/Integer" }], 0],
        },
      },
      { visitQuestion: true },
    );

    H.openNotebook();
    // It is important to manually trigger "visualize" in order to generate the `result_metadata`
    // Otherwise, we might get false negative even when this issue gets resolved.
    // In order to do that, we have to change the breakout field first or it will never generate and send POST /api/dataset request.
    cy.findAllByTestId("notebook-cell-item")
      .contains(/Products? → Title/)
      .click();
    H.popover().findByText("Category").click();
    cy.findAllByTestId("notebook-cell-item").contains(/Products? → Category/);

    H.visualize();

    cy.findAllByTestId("cell-data")
      .filter(":contains(4,784)")
      .should("have.length", 1);

    // Querying the cell again to ensure the dom node stability
    H.tableInteractiveBody().findByText("4,784").click();
    H.popover().within(() => {
      cy.findByText("Filter by this value").should("be.visible");
      cy.findAllByRole("button")
        .should("have.length", 7)
        .and("contain", "See these Orders")
        .and("contain", "Break out by")
        .and("contain", "Copy value")
        .and("contain", "<")
        .and("contain", ">")
        .and("contain", "=")
        .and("contain", "≠");
    });
  });

  it("revises a notebook filter with Ask AI and applies the generated formula", () => {
    H.setupAnthropicLlmProvider();
    cy.intercept("POST", "/api/custom-expression/generate", {
      expression: "[ID] < 4",
      name: "First three orders",
    }).as("reviseFilter");
    H.openOrdersTable({ mode: "notebook" });
    H.filter({ mode: "notebook" });
    H.popover().findByText("Custom expression").click();
    cy.findByRole("radio", { name: "Write an expression" }).click();
    H.setFormula("[ID] < 2");
    cy.findByRole("radio", { name: "Ask AI" }).click();
    cy.findByRole("textbox", { name: "Prompt for AI" }).type(
      "Include the first three orders",
    );
    H.expressionEditorWidget().button("Run").click();
    cy.wait("@reviseFilter").its("request.body").should("include", {
      mode: "filter",
      source: "[ID] < 2",
    });
    H.doneNotebookExpression();
    H.visualize();
    H.assertQueryBuilderRowCount(3);
  });

  it("should combine GUI and custom expression filters in the notebook and remove one of them (metabase#16198)", () => {
    H.openOrdersTable({ mode: "notebook" });

    H.filter({ mode: "notebook" });
    H.addFilterBarFilter({
      column: "Quantity",
      operator: "greater than",
      values: ["2"],
    });

    H.getNotebookStep("filter").find(".ProseMirror").focus();
    H.popover().findByText("Custom expression").click();
    H.applyNotebookExpression({ formula: "[Total] < [Product → Price]" });

    H.getNotebookStep("filter").icon("play").click();
    cy.findByTestId("custom-column-preview-table")
      .findByText("In result")
      .should("be.visible");
    H.getExpressionPreviewRows().then((rows) => {
      const outcomes = rows.map((row) => {
        const [first, second, result] = row.slice(-3);
        expect(first).to.be.oneOf(["Matches", "Excluded"]);
        expect(second).to.be.oneOf(["Matches", "Excluded"]);
        expect(result).to.equal(
          first === "Matches" && second === "Matches" ? "Included" : "Excluded",
        );
        return result;
      });
      expect(outcomes).to.include.members(["Included", "Excluded"]);
    });
    cy.findByTestId("preview-root")
      .findByText("Preview")
      .parent()
      .icon("close")
      .click();

    H.getNotebookStep("filter").find(".ProseMirror").focus();
    H.addFilterBarFilter({ column: "ID", operator: "is", values: ["1"] });

    H.getNotebookStep("filter").within(() => {
      H.filterPill("Quantity > 2").findByLabelText("Remove filter").click();
    });

    H.getNotebookStep("filter").within(() => {
      H.filterPill("Quantity > 2").should("not.exist");
      H.filterPill(/^Total is less than/).should("be.visible");
      H.filterPill("ID = 1").should("be.visible");
    });

    H.visualize((response) => {
      expect(checkNotNull(response).body.data.rows).to.be.empty;
    });
    H.assertQueryBuilderRowCount(0);
  });

  it("should add and edit filters from a column header without replacing other filters (metabase#16621, metabase#24664)", () => {
    H.mockFullAppEmbedding();

    H.openProductsTable({ limit: 3 });

    H.tableHeaderClick("Category");
    H.popover().within(() => {
      cy.findByText("Filter by this column").click();
      cy.findByPlaceholderText("Search the list").type("Gadget");
      cy.findByText("Gadget").click();
      cy.button("Add filter").click();
    });
    H.queryBuilderFiltersPanel().findByText("Category is Gadget").click();
    H.popover().within(() => {
      cy.findByText("Gizmo").click();
      cy.button("Update filter").click();
    });
    H.queryBuilderFiltersPanel()
      .findByText("Category is 2 selections")
      .should("be.visible");

    H.tableHeaderClick("Category");
    H.popover().within(() => {
      cy.findByText("Filter by this column").click();
      cy.findByText("Doohickey").click();
      cy.button("Add filter").click();
    });
    H.queryBuilderFiltersPanel().findByText("Category is Doohickey").click();
    H.popover().within(() => {
      cy.findByText("Widget").click();
      cy.button("Update filter").click();
    });

    H.queryBuilderFiltersPanel()
      .findAllByTestId("filter-pill")
      .should("have.length", 2)
      .and("contain", "Category is 2 selections");

    assertPillValues({
      index: 0,
      checked: ["Gadget", "Gizmo"],
      unchecked: ["Doohickey", "Widget"],
    });
    assertPillValues({
      index: 1,
      checked: ["Doohickey", "Widget"],
      unchecked: ["Gadget", "Gizmo"],
    });
  });

  it("should filter by excluded and relative dates (metabase#21979, metabase#12457)", () => {
    H.mockFullAppEmbedding();

    H.openProductsTable({ mode: "notebook" });

    H.filter({ mode: "notebook" });
    H.popover().within(() => {
      cy.findByText("Created At").click();
      cy.findByText("Exclude…").click();
      cy.findByText("Days of the week…").click();
      cy.findByLabelText("Monday").click();
      cy.button("Add filter").click();
    });
    H.getNotebookStep("filter")
      .findByText("Created At excludes Mondays")
      .should("be.visible");

    H.visualize();
    // "Practical Bronze Computer" is created on a Monday
    H.assertQueryBuilderRowCount(170);
    H.queryBuilderMain()
      .findByText("Practical Bronze Computer")
      .should("not.exist");

    H.queryBuilderFiltersPanel()
      .findByText("Created At excludes Mondays")
      .click();
    H.popover().within(() => {
      cy.findByLabelText("Monday").click();
      cy.findByLabelText("Thursday").click();
      cy.button("Update filter").click();
    });
    H.assertQueryBuilderRowCount(180);
    H.queryBuilderMain()
      .findByText("Practical Bronze Computer")
      .should("be.visible");
    H.queryBuilderFiltersPanel()
      .findByText("Created At excludes Thursdays")
      .should("be.visible");

    cy.log(
      "a relative date filter survives a round trip through a custom expression",
    );
    H.openOrdersTable({ mode: "notebook" });
    H.filter({ mode: "notebook" });
    H.popover().within(() => {
      cy.findByText("Created At").click();
      cy.findByText("Relative date range…").click();
      cy.findByText("Previous").click();
      cy.findByLabelText(/^Include/).click();
      cy.button("Add filter").click();
    });

    H.getNotebookStep("filter")
      .findByText("Created At is in the previous 30 days or today")
      .click();
    H.clauseStepPopover().within(() => {
      cy.button("Back").click();
      cy.button("Back").click();
      cy.findByText("Custom Expression").click();
    });
    H.doneNotebookExpression();

    H.getNotebookStep("filter")
      .findByText("Created At is in the previous 30 days or today")
      .click();
    H.popover()
      .findByTestId("include-current-interval-option")
      .should("have.attr", "aria-checked", "true");
  });

  it("should convert GUI filters to custom expressions and keep the results (metabase#14959)", () => {
    H.mockFullAppEmbedding();

    H.openReviewsTable();
    H.tableHeaderClick("Reviewer");
    H.popover().findByText("Filter by this column").click();
    H.selectFilterOperator("Is empty");
    H.popover().button("Add filter").click();
    H.queryBuilderMain().contains("Showing 0 rows");

    H.queryBuilderFiltersPanel().findByText("Reviewer is empty").click();
    H.popover().within(() => {
      cy.icon("chevronleft").click();
      cy.findByText("Custom Expression").click();
    });
    H.popover().contains("isEmpty([Reviewer])");
    H.setFormula("NOT IsEmpty([Reviewer])");
    H.expressionEditorWidget().button("Done").click();
    H.queryBuilderMain().contains("Showing 1,112 rows");

    cy.log("is empty on a numeric column converts to isNull");
    H.tableHeaderClick("Rating");
    H.popover().findByText("Filter by this column").click();
    H.selectFilterOperator("Is empty");
    H.popover().button("Add filter").click();
    H.queryBuilderMain().contains("Showing 0 rows");

    H.queryBuilderFiltersPanel().findByText("Rating is empty").click();
    H.popover().within(() => {
      cy.icon("chevronleft").click();
      cy.findByText("Custom Expression").click();
    });
    H.popover().contains("isNull([Rating])");
    H.popover().button("Back to the list of columns").click();
    H.popover().findByText("Custom Expression").click();
    H.setFormula("NOT IsNull([Rating])");
    H.expressionEditorWidget().button("Done").click();
    H.queryBuilderFiltersPanel()
      .should("contain.text", "Reviewer")
      .and("contain.text", "Rating");
    H.queryBuilderMain().contains("Showing 1,112 rows");

    cy.log("case-insensitive filters keep their option");
    H.visitQuestionAdhoc({
      dataset_query: {
        type: "query",
        query: {
          "source-table": REVIEWS_ID,
          filter: [
            "contains",
            ["field", REVIEWS.REVIEWER, null],
            "MULLER",
            { "case-sensitive": false },
          ],
        },
        database: SAMPLE_DB_ID,
      },
      display: "table",
    });
    H.queryBuilderMain().findByText("wilma-muller").should("be.visible");

    H.queryBuilderFiltersPanel().findByText("Reviewer contains MULLER").click();
    H.popover().within(() => {
      cy.icon("chevronleft").click();
      cy.findByText("Custom Expression").click();
    });
    H.popover().contains('contains([Reviewer], "MULLER", "case-insensitive")');
    H.expressionEditorWidget().button("Done").click();
    H.expressionEditorWidget().should("not.exist");
    H.assertQueryBuilderRowCount(1);
    H.queryBuilderMain().findByText("wilma-muller").should("be.visible");
  });

  it("should filter remapped, coerced and custom datetime columns (metabase#13235, QUE-2567)", () => {
    H.mockFullAppEmbedding();

    cy.request("PUT", `/api/field/${ORDERS.PRODUCT_ID}`, {
      has_field_values: "list",
    });
    cy.request("POST", `/api/field/${ORDERS.PRODUCT_ID}/dimension`, {
      name: "Product ID",
      type: "external",
      human_readable_field_id: PRODUCTS.TITLE,
    });
    cy.request("PUT", `/api/field/${ORDERS.QUANTITY}`, {
      coercion_strategy: "Coercion/UNIXSeconds->DateTime",
      semantic_type: null,
    });

    cy.log("filter by a remapped value");
    H.openOrdersTable();
    H.filter();
    H.popover().within(() => {
      cy.findByText("Product ID").click();
      cy.findByText("Aerodynamic Linen Coat").click();
      cy.intercept("POST", "/api/dataset").as("remappedFilterQuery");
      cy.button("Apply filter").click();
    });
    cy.wait("@remappedFilterQuery");
    H.queryBuilderMain().within(() => {
      cy.findAllByText("148.23").should("have.length.at.least", 1); // one of the subtotals for this product
      cy.findAllByText("Fantastic Wool Shirt").should("not.exist");
    });

    cy.log("edit date filters on a coerced column and on custom expressions");
    H.createQuestion(
      {
        query: {
          "source-table": ORDERS_ID,
          expressions: {
            Foo: [
              "datetime-add",
              [
                "field",
                ORDERS.CREATED_AT,
                {
                  "base-type": "type/DateTime",
                  "effective-type": "type/DateTime",
                },
              ],
              5,
              "day",
            ],
            Bar: ["datetime", "2028-12-24"],
          },
        },
      },
      { visitQuestion: true },
    );
    ["Foo", "Bar", "Quantity"].forEach((columnName) => {
      H.filter();
      H.popover().within(() => {
        cy.findByText(columnName).click();
        cy.findByText("Previous 12 months").click();
      });
    });

    cy.findAllByTestId("filter-pill").should("have.length", 3);
    ["Foo", "Bar", "Quantity"].forEach((columnName) => {
      H.queryBuilderFiltersPanel()
        .findByText(`${columnName} is in the previous 12 months`)
        .click();
      H.popover().within(() => {
        cy.findByText("Previous").should("be.visible");
        cy.findByText("Current").should("be.visible");
        cy.findByText("Next").should("be.visible");
      });
    });
  });

  it("should search the values of a key that points to a large text column without crashing (metabase#32985)", () => {
    cy.request("PUT", `/api/field/${REVIEWS.REVIEWER}`, {
      semantic_type: "type/PK",
    });
    cy.request("PUT", `/api/field/${PEOPLE.EMAIL}`, {
      semantic_type: "type/FK",
    });
    cy.request("PUT", `/api/field/${PEOPLE.EMAIL}`, {
      fk_target_field_id: REVIEWS.REVIEWER,
    });
    H.createQuestion(
      { query: { "source-table": PEOPLE_ID, limit: 2 } },
      { visitQuestion: true },
    );

    H.tableHeaderClick("Email");
    H.popover().within(() => {
      cy.findByText("Filter by this column").click();
      cy.findByPlaceholderText("Search by Email or enter an ID").type("foo");
    });
    H.popover()
      .should("have.length", 2)
      .last()
      .findByText("No matching Email found.")
      .should("be.visible");
  });

  it("should filter a native question by a time column (metabase#22730)", () => {
    H.createNativeQuestion(
      {
        name: "22730",
        native: {
          query:
            "select '14:02:13'::time \"time\", 'before-row' \"name\" union all select '14:06:13'::time \"time\", 'after-row' ",
        },
      },
      { visitQuestion: true },
    );

    cy.findByTestId("qb-header-action-panel")
      .findByText("Explore results")
      .click();

    H.tableHeaderClick("time");
    H.popover().within(() => {
      cy.findByText("Filter by this column").click();
      cy.findByDisplayValue("00:00").clear().type("14:03");
      cy.button("Add filter").click();
    });

    H.assertQueryBuilderRowCount(1);
    H.tableInteractiveBody().within(() => {
      cy.findByText("before-row").should("be.visible");
      cy.findByText("after-row").should("not.exist");
    });
  });

  it("should handle the keyboard in the filter bar expression editor (metabase#16210)", () => {
    cy.clock(Date.now(), ["Date"]);
    H.openReviewsTable({ mode: "notebook" });
    H.filter({ mode: "notebook" });
    H.popover().findByText("Custom expression").click();

    cy.log("Enter does not submit an invalid expression");
    H.enterCustomColumnDetails({
      formula: "[Rating] > 2E{enter}",
      blur: false,
    });
    H.expressionEditorWidget().button("Run").click();
    H.expressionEditorWidget()
      .findByText("Missing exponent")
      .should("be.visible");
    H.getNotebookStep("filter").findByTestId("filter-pill").should("not.exist");

    cy.log("arrow keys move the highlighted suggestion");
    H.enterCustomColumnDetails({ formula: "c", blur: false });
    H.CustomExpressionEditor.readyCompletion("case");
    H.CustomExpressionEditor.completions()
      .findByRole("option", { selected: true })
      .should("contain.text", "case");
    cy.realPress("ArrowDown");
    H.CustomExpressionEditor.completions()
      .findByRole("option", { selected: true })
      .should("contain.text", "ceil");

    cy.log("suggestions highlight the matching characters");
    H.enterCustomColumnDetails({ formula: "[B", blur: false });
    H.CustomExpressionEditor.completion("Body").should("be.visible");
    H.CustomExpressionEditor.type("{backspace}p", { focus: false });
    H.CustomExpressionEditor.completion("Product ID")
      .findByText("P")
      .should("be.visible");
    H.CustomExpressionEditor.completion("Product ID")
      .findByText("roduct ID")
      .should("be.visible");

    cy.log("Tab accepts a suggestion and then leaves the formula");
    H.openOrdersTable({ mode: "notebook" });
    H.filter({ mode: "notebook" });
    H.popover().findByText("Custom expression").click();
    H.CustomExpressionEditor.clear();
    H.CustomExpressionEditor.focus().type("[Ta");
    H.CustomExpressionEditor.readyCompletion("Tax");
    cy.realPress("Tab");
    H.CustomExpressionEditor.value().should("equal", "=[Tax]");
    cy.focused().should("have.attr", "role", "textbox");
    H.CustomExpressionEditor.type("> 42");
    cy.realPress("Tab");
    H.expressionEditorWidget()
      .button("Open list of expressions")
      .should("be.focused");
    H.CustomExpressionEditor.value().should("equal", "=[Tax]> 42");
  });

  it("should handle the keyboard in the inline and chart filter editors (metabase#16210)", () => {
    H.mockFullAppEmbedding();
    cy.clock(Date.now(), ["Date"]);
    H.openReviewsTable({ mode: "notebook" });
    H.filter({ mode: "notebook" });
    H.popover().findByText("Custom Expression").click();

    H.CustomExpressionEditor.shouldBeFocused();
    H.CustomExpressionEditor.readyCompletion("contains");
    H.CustomExpressionEditor.completions()
      .findByRole("option", { selected: true })
      .should("contain.text", "contains");
    cy.realPress("ArrowDown");
    H.CustomExpressionEditor.completions()
      .findByRole("option", { selected: true })
      .findByText("in")
      .should("be.visible");
    cy.realPress("Escape");
    H.CustomExpressionEditor.completions().should("not.exist");
    H.CustomExpressionEditor.clear().type("[Rat");
    H.CustomExpressionEditor.readyCompletion("Rating");
    cy.realPress("Tab");
    H.CustomExpressionEditor.value().should("contain", "[Rating]");
    H.CustomExpressionEditor.type(" + 1 > 4", { focus: false });
    cy.realPress([H.metaKey, "Enter"]);
    cy.findByTestId("custom-column-preview-table").should("be.visible");
    H.doneNotebookExpression();
    H.visualize();

    H.queryBuilderFiltersPanel()
      .findByText(/Rating.*4/)
      .click();
    H.setFormula("[Rating] + 1 > 5");
    H.CustomExpressionEditor.shouldBeFocused();
    cy.realPress("Tab");
    H.expressionEditorWidget().button("Done").should("be.focused");
    cy.realPress("Enter");
    H.queryBuilderFiltersPanel()
      .findByText(/Rating.*5/)
      .should("be.visible");
  });

  it("offers real field values and applies the selected value as a quoted filter", () => {
    H.mockFullAppEmbedding();
    cy.clock(Date.now(), ["Date"]);
    H.openProductsTable({ mode: "notebook" });
    H.filter({ mode: "notebook" });
    H.clauseStepPopover().findByText("Custom Expression").click();
    H.CustomExpressionEditor.type('[Category] = "Gi');
    H.CustomExpressionEditor.readyCompletion("Gizmo").click();
    H.CustomExpressionEditor.value().should("contain", '[Category] = "Gizmo"');
    H.runNotebookExpression();
    cy.findByTestId("custom-column-preview-table")
      .findAllByText("Gizmo")
      .should("be.visible");
    H.doneNotebookExpression();
    H.visualize((response) => {
      const { cols, rows }: Dataset["data"] = checkNotNull(response).body.data;
      const index = cols.findIndex((col) => col.id === PRODUCTS.CATEGORY);
      expect(index).to.be.at.least(0);
      expect(rows).not.to.be.empty;
      expect(rows.every((row) => row[index] === "Gizmo")).to.equal(true);
    });
    H.tableInteractive()
      .should("contain.text", "Gizmo")
      .and("not.contain.text", "Widget");
  });

  describe("layout", () => {
    const assertLongPillFitsWindow = () => {
      // The string must not contain spaces.
      const longString = "ABCDEFGHIJKLMNOPQRSTUVWXYZ".repeat(10);

      H.visitQuestionAdhoc({
        dataset_query: {
          database: SAMPLE_DB_ID,
          type: "query",
          query: {
            "source-table": REVIEWS_ID,
            fields: [
              ["field", REVIEWS.REVIEWER, { "base-type": "type/Text" }],
              ["field", REVIEWS.RATING, { "base-type": "type/Integer" }],
            ],
            filter: [
              "=",
              ["field", REVIEWS.BODY, { "base-type": "type/Text" }],
              longString,
            ],
          },
          parameters: [],
        },
      });

      cy.findByTestId("filter-pill").then(($pill) => {
        const pillWidth = $pill[0].getBoundingClientRect().width;
        cy.window().its("innerWidth").should("be.gt", pillWidth);
      });
    };

    it("filter pill should not overflow the window width when the filter string is very long (metabase#44435)", () => {
      assertLongPillFitsWindow();
    });

    it("legacy filter pill should not overflow the window width when the filter string is very long (metabase#44435)", () => {
      H.mockFullAppEmbedding();

      assertLongPillFitsWindow();
    });

    it("user shouldn't need to scroll to add filter (metabase#14307)", () => {
      H.mockFullAppEmbedding();

      cy.viewport(1280, 720);
      H.openPeopleTable({ mode: "notebook" });
      H.filter({ mode: "notebook" });
      H.popover().findByText("State").click({ force: true });
      H.popover().findByText("AL").click();
      cy.button("Add filter").isVisibleInPopover();
    });

    it("should render the item selected with the keyboard in view", () => {
      H.mockFullAppEmbedding();

      cy.viewport(1280, 320);
      H.openReviewsTable({ mode: "notebook" });
      H.filter({ mode: "notebook" });

      Cypress._.times(7, () => cy.realPress("ArrowDown"));

      H.popover()
        .findByRole("tree")
        .then((el) => {
          cy.wrap(el[0].scrollTop).should("be.greaterThan", 0);
        });

      H.popover().findByText("Created At").should("be.visible");
    });

    it("should render an outline on the custom expression item in the filter popover (QUE-1359)", () => {
      H.mockFullAppEmbedding();

      H.openReviewsTable({ mode: "notebook" });
      H.filter({ mode: "notebook" });

      Cypress._.times(10, () => cy.realPress("ArrowDown"));

      H.popover()
        .findByText("Custom Expression")
        .parent()
        .then((el) => {
          cy.wrap(window.getComputedStyle(el[0]).outline).should(
            "contain",
            "solid",
          );
        });
    });

    it("tooltip content should not overflow the tooltip (metabase#50731)", () => {
      H.mockFullAppEmbedding();

      cy.viewport(800, 800);
      H.openOrdersTable();
      cy.icon("filter").click();
      cy.icon("label").realHover();

      H.popover()
        .should("be.visible")
        .and(($element) => {
          const [container] = $element;
          const descendants = container.querySelectorAll("*");

          descendants.forEach((descendant) => {
            H.assertDescendantNotOverflowsContainer(descendant, container);
          });
        });
    });

    it("should keep the popover width while typing (metabase#49321)", () => {
      H.mockFullAppEmbedding();

      H.openProductsTable({ mode: "notebook" });
      H.filter({ mode: "notebook" });

      H.popover().within(() => {
        cy.findByText("Title").click();
        cy.findByText("Is").click();
      });
      // eslint-disable-next-line metabase/no-unsafe-element-filtering
      H.popover().last().findByText("Contains").click();

      H.popover().then(($popover) => {
        const { width } = $popover[0].getBoundingClientRect();
        cy.wrap(width).as("initialWidth");
      });

      H.popover()
        .findByPlaceholderText("Enter some text")
        .type("aaaaaaaaaa, bbbbbbbbbbb,");

      cy.get<number>("@initialWidth").then((initialWidth) => {
        H.popover().should(($popover) => {
          const { width } = $popover[0].getBoundingClientRect();
          expect(width).to.eq(initialWidth);
        });
      });
    });

    it("should not overflow the filter popover, even when there are a lot of values (metabase#48851)", () => {
      const manyValues = Array(20)
        .fill(0)
        .map(() => Math.round(Math.random() * 1000_000_000_000).toString(36))
        .join(", ");

      cy.viewport(1050, 500);
      H.openProductsTable();
      H.tableHeaderClick("Title");

      H.popover().within(() => {
        cy.findByText("Filter by this column").click();
        cy.findByText("Is").click();
      });

      H.popover().eq(1).findByText("Contains").click();
      H.popover().should("have.length", 1);
      H.popover()
        .findByPlaceholderText("Enter some text")
        .type(manyValues, { force: true, timeout: 0 });

      H.popover().button("Add filter").should("be.visible");
    });

    it("it should not lose padding when switching filter types (metabase#58923)", () => {
      cy.viewport(800, 800);
      H.openPeopleTable();
      H.tableHeaderClick("Name");

      H.popover().findByText("Filter by this column").click();
      stringFilterPicker()
        .findByLabelText("Filter operator")
        .should("have.text", "Is")
        .click();
      H.menu().findByText("Contains").click();

      stringFilterPicker()
        .findByLabelText("Filter operator")
        .should("have.text", "Contains")
        .click();
      H.menu().findByText("Is").click();
      stringFilterPicker()
        .findByLabelText("Filter operator")
        .should("have.text", "Is");

      stringFilterPicker()
        .findByPlaceholderText("Search by Name")
        .then((input) => {
          stringFilterPicker()
            .button("Add filter")
            .parent()
            .then((footer) => {
              const { bottom } = input[0].getBoundingClientRect();
              const { top } = footer[0].getBoundingClientRect();

              cy.wrap(top - bottom).should("be.gt", 16);
            });
        });
    });

    it("should not overflow the last filter value with the info icon (metabase#45410)", () => {
      H.mockFullAppEmbedding();

      H.openPeopleTable({ mode: "notebook" });
      H.filter({ mode: "notebook" });
      H.clauseStepPopover().within(() => {
        cy.findByText("Email").click();
        cy.findByPlaceholderText("Search by Email")
          .type("abc@example.com,abc2@example.com")
          .blur();
        cy.findByText("abc2@example.com")
          .next("button")
          .then(([removeButton]) => {
            cy.icon("info").then(([infoIcon]) => {
              const removeButtonRect = removeButton.getBoundingClientRect();
              const infoIconRect = infoIcon.getBoundingClientRect();
              expect(removeButtonRect.right).to.be.lte(infoIconRect.left);
            });
          });
      });
    });

    it("should display long column names in search results (metabase#31340)", () => {
      const LONG_COLUMN_NAME =
        "Some very very very very long column name that should have a line break";

      cy.intercept("PUT", "/api/field/*").as("fieldUpdate");
      cy.intercept("GET", `/api/field/${PEOPLE.PASSWORD}/search/*`).as(
        "search",
      );

      H.DataModel.visit({
        databaseId: SAMPLE_DB_ID,
        schemaId: SAMPLE_DB_SCHEMA_ID,
        tableId: PEOPLE_ID,
        fieldId: PEOPLE.PASSWORD,
      });
      H.DataModel.FieldSection.getNameInput()
        .focus()
        .clear()
        .type(LONG_COLUMN_NAME)
        .blur();
      cy.wait("@fieldUpdate");

      H.createQuestion(
        { query: { "source-table": PEOPLE_ID, limit: 2 } },
        { visitQuestion: true },
      );

      H.tableHeaderClick(LONG_COLUMN_NAME);
      H.popover().findByText("Filter by this column").click();
      H.selectFilterOperator("Is");
      H.popover().within(() => {
        cy.findByPlaceholderText(`Search by ${LONG_COLUMN_NAME}`).type(
          "nonexistingvalue",
        );
        cy.wait("@search");
      });

      H.popover()
        .should("have.length", 2)
        .last()
        .findByText(`No matching ${LONG_COLUMN_NAME} found.`)
        .should("be.visible")
        .and(([message]) => {
          expect(message.scrollWidth).to.be.lte(message.clientWidth);
        });
    });
  });
});

describe("scenarios > filters > field filters without create-queries permission", () => {
  beforeEach(() => {
    H.restore();
    cy.signInAsAdmin();
    cy.updateCollectionGraph({
      [USER_GROUPS.ALL_USERS_GROUP]: { root: "read" },
    });

    H.createNativeQuestionAndDashboard({
      questionDetails: {
        name: "Question",
        native: {
          query: "select * from products where {{category}} and {{vendor}}",
          "template-tags": {
            category: {
              id: "6b8b10ef-0104-1047-1e5v-2492d5954555",
              name: "category",
              "display-name": "CATEGORY",
              type: "dimension",
              "field-id": PRODUCTS.CATEGORY,
              "widget-type": "string/=",
            },
            vendor: {
              id: "6b8b10ef-0104-1047-1e5v-2492d5964545",
              name: "vendor",
              "display-name": "VENDOR",
              type: "dimension",
              "field-id": PRODUCTS.VENDOR,
              "widget-type": "string/=",
            },
          },
        },
      },
    }).then(({ body: { card_id, dashboard_id } }) => {
      cy.wrap(card_id).as("questionId");
      cy.wrap(dashboard_id).as("dashboardId");
    });

    cy.signIn("nodata");
  });

  it("should filter a native question by Vendor and Category from the question link and from a dashboard (metabase#12654)", () => {
    cy.log("from the question link");
    H.visitQuestion("@questionId");
    filterByVendorAndCategory();

    cy.log("from a dashboard");
    H.visitDashboard("@dashboardId");
    H.getDashboardCard().findByText("Question").click();
    filterByVendorAndCategory();
  });

  function filterByVendorAndCategory() {
    H.queryBuilderMain()
      .findByText("This question is written in SQL.")
      .should("be.visible");

    H.filterWidget({ name: "VENDOR" }).click();
    H.popover().within(() => {
      cy.findByPlaceholderText("Search the list").type("Balistreri-Muller");
      cy.findByText("Balistreri-Muller").click();
      cy.button("Add filter").click();
    });
    H.filterWidget({ name: "CATEGORY" }).click();
    H.popover().within(() => {
      cy.findByText("Widget").click();
      cy.button("Add filter").click();
    });

    H.queryBuilderHeader().findByTestId("run-button").click();

    H.assertQueryBuilderRowCount(1);
    H.tableInteractiveBody().within(() => {
      cy.findByText("Widget").should("be.visible");
      cy.findByText("Balistreri-Muller").should("be.visible");
      cy.findByText("Gizmo").should("not.exist");
      cy.findByText("McClure-Lockman").should("not.exist");
    });
  }
});

describe(
  "scenarios > filters > unsupported column types",
  { tags: "@external" },
  () => {
    beforeEach(() => {
      H.restore("postgres-writable");
      H.resetTestTable({ type: "postgres", table: "many_data_types" });
      cy.signInAsAdmin();
      H.resyncDatabase({ dbId: WRITABLE_DB_ID, tableName: "many_data_types" });
      cy.intercept("POST", "/api/dataset").as("dataset");
    });

    it("should allow using is-null and not-null operators with unsupported data types (metabase#45252,metabase#38111)", () => {
      H.mockFullAppEmbedding();

      H.getTableId({ name: "many_data_types" }).then((tableId) => {
        H.openTable({
          database: WRITABLE_DB_ID,
          table: tableId,
          mode: "notebook",
        });
      });

      cy.log("filter picker - new filter");
      H.filter({ mode: "notebook" });
      H.popover().within(() => {
        cy.findByText("Binary").scrollIntoView().click();
        cy.findByLabelText("Is empty").click();
        cy.button("Add filter").click();
      });
      H.visualize();
      cy.wait("@dataset");
      H.assertQueryBuilderRowCount(0);

      cy.log("filter picker - existing filter");
      cy.findByTestId("qb-filters-panel").findByText("Binary is empty").click();
      H.popover().within(() => {
        cy.findByLabelText("Not empty").click();
        cy.button("Update filter").click();
        cy.wait("@dataset");
      });
      cy.findByTestId("qb-filters-panel")
        .findByText("Binary is not empty")
        .should("be.visible");
      H.assertQueryBuilderRowCount(2);

      cy.log("filter picker - existing filter");
      H.queryBuilderHeader()
        .button(/Filter/)
        .click();
      H.popover().within(() => {
        cy.findByText("Binary").click();
        cy.findByLabelText("Is empty").click();
        cy.button("Apply filter").click();
      });
      cy.wait("@dataset");
      H.assertQueryBuilderRowCount(0);

      cy.log("filter picker - json column");
      H.queryBuilderFiltersPanel()
        .findByText("Binary is empty")
        .icon("close")
        .click();
      cy.wait("@dataset");
      H.queryBuilderHeader()
        .button(/Filter/)
        .click();
      H.popover().within(() => {
        cy.findByText("Jsonb").click();
        cy.findByLabelText("Not empty").click();
        cy.button("Apply filter").click();
      });
      cy.wait("@dataset");
      H.assertQueryBuilderRowCount(2);
    });

    it("should filter by empty values of unsupported data types in the filter bar (metabase#45252,metabase#38111)", () => {
      H.getTableId({ name: "many_data_types" }).then((tableId) => {
        H.openTable({
          database: WRITABLE_DB_ID,
          table: tableId,
          mode: "notebook",
        });
      });

      H.filter({ mode: "notebook" });
      H.addFilterBarFilter({ column: "Binary", operator: "empty" });
      H.visualize();
      cy.wait("@dataset");
      H.assertQueryBuilderRowCount(0);

      H.focusFilterBar();
      H.blurFilterBar();
      H.editFilterPillPart("Binary empty", "empty");
      H.popover().findByText("not empty").click();
      H.blurFilterBar();
      cy.wait("@dataset");
      H.filterPill("Binary not empty").should("be.visible");
      H.assertQueryBuilderRowCount(2);

      H.focusFilterBar();
      H.addFilterBarFilter({ column: "Binary", operator: "empty" });
      cy.wait("@dataset");
      H.assertQueryBuilderRowCount(0);

      cy.log("json column");
      removeFilterBarPill("Binary empty");
      cy.wait("@dataset");
      H.assertQueryBuilderRowCount(2);
      H.focusFilterBar();
      H.addFilterBarFilter({ column: "Jsonb", operator: "not empty" });
      cy.wait("@dataset");
      H.filterPill("Jsonb not empty").should("be.visible");
      H.assertQueryBuilderRowCount(2);
    });
  },
);

function assertPillValues({
  index,
  checked,
  unchecked,
}: {
  index: number;
  checked: string[];
  unchecked: string[];
}) {
  H.queryBuilderFiltersPanel()
    .findAllByTestId("filter-pill")
    .should("have.length", 2)
    .eq(index)
    .click();
  H.popover().within(() => {
    checked.forEach((value) =>
      cy.findByRole("checkbox", { name: value }).should("be.checked"),
    );
    unchecked.forEach((value) =>
      cy.findByRole("checkbox", { name: value }).should("not.be.checked"),
    );
  });
  cy.realPress("Escape");
  cy.get(H.POPOVER_ELEMENT).should("not.exist");
}

const removeFilterBarPill = (text: string) => {
  H.filterPill(text).findByLabelText("Remove filter").click();
  H.queryBuilderFiltersPanel().find(".ProseMirror").should("be.focused").blur();
};

function stringFilterPicker() {
  return cy.findByTestId("string-filter-picker");
}
