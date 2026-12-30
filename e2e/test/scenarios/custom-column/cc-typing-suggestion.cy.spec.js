const { H } = cy;

describe("scenarios > question > join expression", () => {
  beforeEach(() => {
    H.restore();
    cy.signInAsAdmin();

    H.openOrdersTable({ mode: "notebook" });
    H.join();
    H.joinTable("Reviews");
    H.popover().findByText("Custom Expression").click();
  });

  it("keeps the help popover interactive above the join expression editor (metabase#52711, metabase#41305)", () => {
    H.enterCustomColumnDetails({ formula: "concat(", blur: false });

    H.CustomExpressionEditor.helpText().within(() => {
      cy.findByText("Example").realClick();
      cy.findByText("Learn more").trigger("mousemove");
      cy.findByText(
        "Combine two or more strings of text together.",
      ).rightclick();
    });
    H.CustomExpressionEditor.helpText().should("be.visible");
    H.expressionEditorWidget().should("be.visible");
  });

  it("collapses help to make room for completions and lets the user reopen it", () => {
    cy.viewport(1280, 700);
    H.enterCustomColumnDetails({ formula: "concat(", blur: false });
    H.CustomExpressionEditor.helpText().should("be.visible");
    H.CustomExpressionEditor.type("[", { focus: false });
    cy.findByRole("listbox").should("be.visible");
    H.CustomExpressionEditor.helpText().should("not.exist");

    H.CustomExpressionEditor.helpTextHeader().click();
    H.CustomExpressionEditor.helpText().should("be.visible");
    cy.findByRole("listbox").should("not.exist");
    H.CustomExpressionEditor.type("I", { focus: false });
    cy.findByRole("listbox").should("be.visible");
    H.CustomExpressionEditor.helpText().should("not.exist");
  });

  it("moves the help popover with the cursor", () => {
    H.enterCustomColumnDetails({
      formula: 'contains("foo", "bar", "baz"',
      blur: false,
    });
    verifyHelptextPosition('"baz"');
    H.CustomExpressionEditor.type("{leftarrow}".repeat(8), { focus: false });
    verifyHelptextPosition('"bar"');
    H.CustomExpressionEditor.get().findByText('"foo"').click();
    verifyHelptextPosition('"foo"');
  });

  it("keeps focus in the join expression when pressing Tab (#49342)", () => {
    H.enterCustomColumnDetails({ formula: "1 = 1", blur: false });
    cy.realPress("Tab");
    H.CustomExpressionEditor.get().should("have.focus");
  });
});

function verifyHelptextPosition(text) {
  H.CustomExpressionEditor.get()
    .findByText(text)
    .then(($text) => {
      H.CustomExpressionEditor.helpText().should(($helpText) => {
        const { left: textLeft } = $text[0].getBoundingClientRect();
        const { left: helpTextLeft } = $helpText[0].getBoundingClientRect();

        expect(helpTextLeft).to.be.closeTo(textLeft, 5);
      });
    });
}
