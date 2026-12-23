import { queryAllByRole } from "@testing-library/dom";

import { popover } from "e2e/support/helpers/e2e-ui-elements-helpers";

import { codeMirrorHelpers } from "./e2e-codemirror-helpers";

export function expressionEditorWidget() {
  return cy.findByTestId("expression-editor");
}

export function expressionEditorTextfield() {
  return CustomExpressionEditor.get();
}

export function setFormula(formula: string) {
  expressionEditorWidget().within(() => {
    CustomExpressionEditor.selectAll();
    CustomExpressionEditor.paste(formula);
  });
}

export function renameExpressionPill(name: string) {
  cy.findByRole("group", { current: true }).dblclick();
  cy.findByRole("textbox", { name: /^Rename / })
    .clear()
    .type(name, { parseSpecialCharSequences: false })
    .type("{enter}");
}

export function runNotebookExpression() {
  expressionEditorWidget().button("Run").click();
  expressionEditorWidget().button("Done").should("be.enabled");
}

export function doneNotebookExpression() {
  expressionEditorWidget().button("Done").click();
  expressionEditorWidget().should("not.exist");
}

export function applyNotebookExpression({
  formula,
  name,
}: {
  formula: string;
  name?: string;
}) {
  setFormula(formula);
  if (name) {
    renameExpressionPill(name);
  }
  runNotebookExpression();
  doneNotebookExpression();
}

export function getExpressionPreviewRows() {
  return cy
    .findByTestId("custom-column-preview-table")
    .findAllByRole("row")
    .should("have.length.greaterThan", 1)
    .and("be.visible")
    .then(($rows) =>
      $rows
        .toArray()
        .map((row) =>
          queryAllByRole(row, "gridcell").map((cell) => cell.innerText.trim()),
        )
        .filter((cells) => cells.length > 0),
    );
}

export function assertCalculatedPreview(
  calculate: (first: number, second: number) => number,
) {
  getExpressionPreviewRows().then(([row]) => {
    expect(row).to.have.length(4);
    const [first, second, result] = row.slice(1).map((text) => {
      expect(text).not.to.be.empty;
      return Number(text.replace(/[$,]/g, ""));
    });
    expect(result).to.be.closeTo(calculate(first, second), 0.01);
  });
}

export function openExpressionList() {
  expressionEditorWidget().button("Open list of expressions").click();
  return cy.findByTestId("expression-list-panel");
}

export function enterCustomColumnDetails({
  formula,
  name,
  blur = true,
  format = false,
  allowFastSet = false,
  clickDone = false,
}: {
  formula: string;

  /**
   * If set, sets the name of the custom column.
   */
  name?: string;

  /**
   * true by default. However, if you need to examine the popover in the test, it should be set to false so the popover is not dismissed.
   */
  blur?: boolean;

  /**
   * false by default. If set to true, the formula will be formatted
   * after being typed.
   */
  format?: boolean;

  /**
   *   Because CodeMirror uses a contenteditable div, and it is not possible to use cy.type() on it, we emulate .type with realPress.
   *   This does not always work, since realPress() does not support all characters. Setting this to true will enable an escape hatch
   *   that uses cy.invoke('text') under the hood, to allow for formulas that contain unsupported characters.
   *   This has some other side effects, like not triggering change handlers or not triggering autocomplte, so use it sparingly.
   */
  allowFastSet?: boolean;

  /**
   * set to true to click the done button after setting the detauls to save the custom column.
   */
  clickDone?: boolean;
}) {
  CustomExpressionEditor.get().as("formula");
  CustomExpressionEditor.clear();
  CustomExpressionEditor.type(formula, { allowFastSet });

  if (blur) {
    CustomExpressionEditor.blur();
  }

  if (format) {
    CustomExpressionEditor.format();
  }

  if (name) {
    cy.findByTestId("expression-name").clear().type(name).blur();
  }

  if (clickDone) {
    popover().button("Done").click();
  }
}

export const CustomExpressionEditor = codeMirrorHelpers(
  "custom-expression-query-editor",
  {
    formatButton() {
      return cy.findByLabelText("Auto-format");
    },
    format() {
      CustomExpressionEditor.formatButton().should("be.visible");
      CustomExpressionEditor.formatButton().click();
      return CustomExpressionEditor;
    },
    helpTextHeader() {
      return cy.findByTestId("expression-helper-popover-structure");
    },
    helpText() {
      return cy.findByTestId("expression-helper");
    },
    nameInput() {
      return cy.findByTestId("expression-name");
    },
    functionBrowser() {
      return cy.findByTestId("expression-editor-function-browser");
    },
    completions() {
      return cy.findByTestId("custom-expression-editor-suggestions");
    },
    completion(name: string) {
      return CustomExpressionEditor.completions()
        .findAllByRole("option")
        .contains(name);
    },
    readyCompletion(name: string) {
      CustomExpressionEditor.completion(name).should("be.visible");
      // CodeMirror ignores clicks and navigation for 75 ms after opening the list.
      cy.tick(75);
      return CustomExpressionEditor.completion(name);
    },
    blur() {
      cy.findByTestId("expression-editor").click("bottomRight", {
        force: true,
      });
      return CustomExpressionEditor;
    },
  },
);
