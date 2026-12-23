const { H } = cy;

describe("scenarios > question > join expression", () => {
  beforeEach(() => {
    H.restore();
    cy.signInAsAdmin();

    H.openOrdersTable({ mode: "notebook" });
  });

  it("keeps the help popover interactive above the join expression editor (metabase#52711, metabase#41305)", () => {
    H.join();
    H.joinTable("Reviews");
    H.popover().findByText("Custom Expression").click();
    H.enterCustomColumnDetails({ formula: "concat(", blur: false });

    H.CustomExpressionEditor.helpText().within(() => {
      cy.findByText("Example").realClick();
      cy.findByText(
        "Combine two or more strings of text together.",
      ).rightclick();
    });
    H.CustomExpressionEditor.helpText().should("be.visible");
    H.expressionEditorWidget().should("be.visible");
  });
});
