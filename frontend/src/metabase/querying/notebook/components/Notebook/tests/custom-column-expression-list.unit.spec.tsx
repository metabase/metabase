jest.unmock("@uiw/react-codemirror");

import userEvent from "@testing-library/user-event";
import { useState } from "react";

import {
  setupAdhocQueryEndpoint,
  setupDatabasesEndpoints,
} from "__support__/server-mocks";
import {
  mockGetBoundingClientRect,
  renderWithProviders,
  screen,
  waitFor,
  within,
} from "__support__/ui";
import {
  clickCompletion,
  createProductsQuery,
  getEditorValue,
  getEditorView,
  pressKey,
  selectRange,
  typeText,
  waitForCompletions,
} from "metabase/querying/components/expressions/ExpressionWidget/tests/setup";
import { checkNotNull } from "metabase/utils/types";
import { registerVisualizations } from "metabase/visualizations/register";
import { SAMPLE_METADATA } from "metabase-lib/test-helpers";
import Question from "metabase-lib/v1/Question";
import type { DatabaseFeature } from "metabase-types/api";
import {
  COMMON_DATABASE_FEATURES,
  createMockCard,
  createMockDataset,
} from "metabase-types/api/mocks";
import { createSampleDatabase } from "metabase-types/api/mocks/presets";

import { Notebook } from "../Notebook";

registerVisualizations();

async function setup({
  features = COMMON_DATABASE_FEATURES,
}: { features?: DatabaseFeature[] } = {}) {
  const updateQuestion = jest.fn(async () => undefined);
  setupDatabasesEndpoints([createSampleDatabase({ features })]);
  setupAdhocQueryEndpoint(() => createMockDataset());
  mockGetBoundingClientRect();

  const question = new Question(createMockCard(), SAMPLE_METADATA).setQuery(
    createProductsQuery(),
  );

  function NotebookWithSidePanel() {
    const [sidePanel, setSidePanel] = useState<HTMLDivElement | null>(null);
    return (
      <>
        <Notebook
          question={question}
          reportTimezone="UTC"
          isDirty={false}
          isRunnable={false}
          isResultDirty={false}
          hasVisualizeButton={false}
          sidePanelContainer={sidePanel}
          runQuestionQuery={async () => undefined}
          updateQuestion={updateQuestion}
        />
        <div ref={setSidePanel} />
      </>
    );
  }

  renderWithProviders(<NotebookWithSidePanel />);
  await userEvent.click(screen.getByRole("button", { name: "Custom column" }));
  await waitFor(() => expect(getEditorView().contentDOM).toHaveFocus());

  return { updateQuestion };
}

function getPanel() {
  return screen.getByTestId("expression-list-panel");
}

function getSnippet(name: string) {
  return checkNotNull(
    within(getPanel())
      .getByText(name)
      .closest<HTMLButtonElement>("[data-testid=expression-list-snippet]"),
  );
}

function getSelectedText() {
  const { state } = getEditorView();
  return state.sliceDoc(state.selection.main.from, state.selection.main.to);
}

describe("Notebook > custom column editor > list of expressions", () => {
  it("opens the list from the info button and shows the details of a function", async () => {
    await setup();

    await userEvent.click(
      screen.getByRole("button", { name: "Open list of expressions" }),
    );
    const panel = getPanel();
    await userEvent.type(
      within(panel).getByRole("textbox", {
        name: "Search the list of expressions",
      }),
      "ifnull",
    );
    const [row] = within(panel).getAllByTestId("expression-list-function");
    expect(within(row).getByText("ifnull")).toBeInTheDocument();

    await userEvent.click(row);
    const detail = within(panel).getByTestId("expression-list-function-detail");
    expect(within(detail).getByText("Example")).toBeInTheDocument();
    expect(within(panel).getByRole("heading")).toHaveTextContent("coalesce");

    await userEvent.click(
      within(panel).getByRole("button", {
        name: "Back to the list of expressions",
      }),
    );
    expect(
      within(panel).queryByTestId("expression-list-function-detail"),
    ).not.toBeInTheDocument();

    await userEvent.click(
      within(panel).getByRole("button", {
        name: "Close the list of expressions",
      }),
    );
    expect(
      screen.queryByTestId("expression-list-panel"),
    ).not.toBeInTheDocument();
  });

  it("inserts a snippet at the selection and keeps the list open without applying the formula", async () => {
    const { updateQuestion } = await setup();

    await typeText("1 + 2");
    await selectRange(4, 5);
    await userEvent.click(
      screen.getByRole("button", { name: "Open list of expressions" }),
    );
    const panel = getPanel();
    await userEvent.click(within(panel).getByText("Snippets"));
    await userEvent.click(within(panel).getByText("Count characters"));

    expect(getEditorValue()).toBe("1 + length([Text])");
    expect(getSelectedText()).toBe("[Text]");
    expect(getPanel()).toBeInTheDocument();
    expect(updateQuestion).not.toHaveBeenCalled();
  });

  it("shows a snippet that the database doesn't support as disabled, and doesn't insert it", async () => {
    await setup();

    await typeText("1 + 2");
    await userEvent.click(
      screen.getByRole("button", { name: "Open list of expressions" }),
    );
    const panel = getPanel();
    await userEvent.click(within(panel).getByText("Snippets"));
    expect(getSnippet("Count characters")).toBeEnabled();
    const unsupported = getSnippet("Digits from text");
    expect(unsupported).toBeDisabled();

    await userEvent.click(unsupported);
    unsupported.focus();

    expect(unsupported).not.toHaveFocus();
    expect(getEditorValue()).toBe("1 + 2");
  });

  it("closes only the list on Escape in the search, and keeps the formula", async () => {
    const { updateQuestion } = await setup();

    await typeText("1 + 2");
    await userEvent.click(
      screen.getByRole("button", { name: "Open list of expressions" }),
    );
    await userEvent.keyboard("{Escape}");

    expect(
      screen.queryByTestId("expression-list-panel"),
    ).not.toBeInTheDocument();
    expect(
      screen.queryByText("Keep editing your custom expression?"),
    ).not.toBeInTheDocument();
    expect(getEditorValue()).toBe("1 + 2");
    expect(updateQuestion).not.toHaveBeenCalled();
  });

  it("never selects brackets inside a string of a snippet as a placeholder", async () => {
    await setup({ features: [...COMMON_DATABASE_FEATURES, "regex"] });

    await userEvent.click(
      screen.getByRole("button", { name: "Open list of expressions" }),
    );
    await userEvent.click(within(getPanel()).getByText("Snippets"));
    await userEvent.click(getSnippet("Digits from text"));

    expect(getEditorValue()).toBe(`regexExtract([Text], "[0-9]+")`);
    expect(getSelectedText()).toBe("[Text]");

    await waitForCompletions();
    await pressKey("Enter");
    await pressKey("Tab");

    expect(getSelectedText()).toBe("");
    await typeText("x");
    expect(getEditorValue()).toContain(`"[0-9]+"`);
  });

  it("moves through the column placeholders of a snippet with Tab", async () => {
    await setup();

    await userEvent.click(
      screen.getByRole("button", { name: "Open list of expressions" }),
    );
    await userEvent.click(within(getPanel()).getByText("Snippets"));
    await userEvent.click(getSnippet("Join text columns"));

    expect(getEditorValue()).toBe(`concat([Text 1], " ", [Text 2])`);
    expect(getSelectedText()).toBe("[Text 1]");

    await pressKey("Tab");
    expect(getSelectedText()).toBe("[Text 2]");
  });

  it("opens the details of the function around the cursor from the suggestions", async () => {
    await setup();

    await typeText("concat(");
    const labels = await waitForCompletions();
    expect(labels.at(-1)).toBe("Open list of expressions");
    const formula = getEditorValue();

    await clickCompletion("Open list of expressions");

    const panel = await screen.findByTestId("expression-list-panel");
    expect(
      within(panel).getByTestId("expression-list-function-detail"),
    ).toBeInTheDocument();
    expect(within(panel).getByRole("heading")).toHaveTextContent("concat");
    expect(getEditorValue()).toBe(formula);
  });
});
