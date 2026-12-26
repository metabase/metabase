jest.unmock("@uiw/react-codemirror");

import userEvent from "@testing-library/user-event";
import { useState } from "react";

import {
  setupAdhocQueryEndpoint,
  setupDatabaseEndpointError,
  setupDatabaseListEndpoint,
  setupDatabasesEndpoints,
} from "__support__/server-mocks";
import {
  act,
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
import * as Lib from "metabase-lib";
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

type SetupOpts = {
  features?: DatabaseFeature[];
  hasDatabaseError?: boolean;
  step?: "Custom column" | "Filter" | "Summarize";
};

async function setup({
  features = COMMON_DATABASE_FEATURES,
  hasDatabaseError = false,
  step = "Custom column",
}: SetupOpts = {}) {
  const updateQuestion = jest.fn(async (_question: Question) => undefined);
  const database = createSampleDatabase({ features });
  if (hasDatabaseError) {
    setupDatabaseListEndpoint([database]);
    setupDatabaseEndpointError(database.id);
  } else {
    setupDatabasesEndpoints([database]);
  }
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
  await userEvent.click(screen.getByRole("button", { name: step }));
  if (step !== "Custom column") {
    await userEvent.click(await screen.findByText("Custom Expression"));
  }
  await waitFor(() => expect(getEditorView().contentDOM).toHaveFocus());

  return { updateQuestion };
}

const PANEL = { name: "List of expressions" };
const LIST_OPTION = "Open list of expressions";
const NUMBER_COLUMN_OPTIONS = ["ID", "Price", "Rating", LIST_OPTION];
const TEXT_COLUMN_OPTIONS = ["Category", "Ean", "Title", "Vendor", LIST_OPTION];
const UNSUPPORTED_TOOLTIP = "Not supported for this database";

function getPanel() {
  return screen.getByRole("complementary", PANEL);
}

function queryPanel() {
  return screen.queryByRole("complementary", PANEL);
}

function getSnippet(name: string) {
  return within(getPanel()).getByRole("button", {
    name: new RegExp(`^${name}`),
  });
}

async function openSnippetsTab(name = "Snippets") {
  await userEvent.click(within(getPanel()).getByRole("radio", { name }));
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
    const row = within(panel).getByRole("link", { name: /^coalesce/ });
    expect(within(row).getByText("ifnull")).toBeInTheDocument();

    await userEvent.click(row);
    expect(
      within(panel).getByRole("heading", { name: "coalesce" }),
    ).toBeInTheDocument();
    expect(within(panel).getByText("Example")).toBeInTheDocument();

    await userEvent.click(
      within(panel).getByRole("button", {
        name: "Back to the list of expressions",
      }),
    );
    expect(
      within(panel).queryByRole("heading", { name: "coalesce" }),
    ).not.toBeInTheDocument();

    await userEvent.click(
      within(panel).getByRole("button", {
        name: "Close list of expressions",
      }),
    );
    expect(queryPanel()).not.toBeInTheDocument();
  });

  it("inserts a snippet at the selection and keeps the list open without applying the formula", async () => {
    const { updateQuestion } = await setup();

    await typeText("1 + 2");
    await selectRange(4, 5);
    await userEvent.click(
      screen.getByRole("button", { name: "Open list of expressions" }),
    );
    await openSnippetsTab();
    await userEvent.click(getSnippet("Count characters"));

    expect(getEditorValue()).toBe("1 + length([Text])");
    expect(getSelectedText()).toBe("[Text]");
    expect(getPanel()).toBeInTheDocument();
    expect(updateQuestion).not.toHaveBeenCalled();
  });

  it("hides a snippet that the database doesn't support, in the list and in the search", async () => {
    await setup();

    await userEvent.click(
      screen.getByRole("button", { name: "Open list of expressions" }),
    );
    await openSnippetsTab();
    const panel = getPanel();
    expect(getSnippet("Count characters")).toBeEnabled();
    expect(
      within(panel).queryByRole("button", { name: /^Digits from text/ }),
    ).not.toBeInTheDocument();

    await userEvent.type(
      within(panel).getByRole("textbox", {
        name: "Search the list of expressions",
      }),
      "digits",
    );

    expect(
      within(panel).queryByRole("button", { name: /^Digits from text/ }),
    ).not.toBeInTheDocument();
    expect(within(panel).getByText("Didn't find any results")).toBeVisible();
  });

  it("moves the focus to the details of a function, and back to the search", async () => {
    await setup();

    await userEvent.click(
      screen.getByRole("button", { name: "Open list of expressions" }),
    );
    const panel = getPanel();
    const search = within(panel).getByRole("textbox", {
      name: "Search the list of expressions",
    });
    await userEvent.type(search, "coalesce");
    await userEvent.click(
      within(panel).getByRole("link", { name: /^coalesce/ }),
    );

    const back = within(panel).getByRole("button", {
      name: "Back to the list of expressions",
    });
    expect(back).toHaveFocus();

    await userEvent.keyboard("{Enter}");
    expect(search).toHaveFocus();

    await userEvent.keyboard("{Escape}");
    expect(queryPanel()).not.toBeInTheDocument();
  });

  it("closes only the list on Escape in the search, and keeps the formula", async () => {
    const { updateQuestion } = await setup();

    await typeText("1 + 2");
    await userEvent.click(
      screen.getByRole("button", { name: "Open list of expressions" }),
    );
    await userEvent.keyboard("{Escape}");

    expect(queryPanel()).not.toBeInTheDocument();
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
    await openSnippetsTab();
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

  it("moves through the column placeholders of a snippet with Tab and Shift+Tab, and then to its end", async () => {
    await setup();

    await userEvent.click(
      screen.getByRole("button", { name: "Open list of expressions" }),
    );
    await openSnippetsTab();
    await userEvent.click(getSnippet("Join text columns"));

    expect(getEditorValue()).toBe(`concat([Text 1], " ", [Text 2])`);
    expect(getSelectedText()).toBe("[Text 1]");
    expect(await waitForCompletions()).toEqual(TEXT_COLUMN_OPTIONS);

    await pressKey("Tab");
    expect(getSelectedText()).toBe("[Text 2]");
    expect(await waitForCompletions()).toEqual(TEXT_COLUMN_OPTIONS);

    expect(await pressKey("Tab", { shiftKey: true })).toBe(false);
    expect(getSelectedText()).toBe("[Text 1]");

    await pressKey("Tab", { times: 2 });
    const { state } = getEditorView();
    expect(state.selection.main.head).toBe(state.doc.length);
    expect(getEditorValue()).toBe(`concat([Text 1], " ", [Text 2])`);
  });

  it("suggests the columns of the type that each placeholder of a snippet names", async () => {
    await setup();

    await userEvent.click(
      screen.getByRole("button", { name: "Open list of expressions" }),
    );
    await openSnippetsTab();
    await userEvent.click(getSnippet("Multiply two columns"));

    expect(getSelectedText()).toBe("[Number 1]");
    expect(await waitForCompletions()).toEqual(NUMBER_COLUMN_OPTIONS);
    await pressKey("Enter");

    await pressKey("Tab");
    expect(getSelectedText()).toBe("[Number 2]");
    expect(await waitForCompletions()).toEqual(NUMBER_COLUMN_OPTIONS);
    await pressKey("ArrowDown");
    await pressKey("Enter");

    expect(getEditorValue()).toBe("[ID] * [Price]");
  });

  it("suggests every column for a placeholder of any column", async () => {
    await setup();

    await userEvent.click(
      screen.getByRole("button", { name: "Open list of expressions" }),
    );
    await openSnippetsTab();
    await userEvent.click(getSnippet("Label empty and filled values"));

    expect(getSelectedText()).toBe("[Column]");
    expect(await waitForCompletions()).toEqual([
      "Category",
      "Created At",
      "Ean",
      "ID",
      "Price",
      "Rating",
      "Title",
      "Vendor",
      LIST_OPTION,
    ]);
  });

  it("opens the list, not the details, around a function that a custom column can't use", async () => {
    await setup();

    await typeText("Sum([Ti");
    await waitForCompletions();
    await clickCompletion("Open list of expressions");

    const panel = await screen.findByRole("complementary", PANEL);
    expect(
      within(panel).getByRole("heading", { name: "List of expressions" }),
    ).toBeInTheDocument();
    expect(
      within(panel).queryByRole("heading", { name: "Sum" }),
    ).not.toBeInTheDocument();
  });

  it("doesn't offer the list without the database of the query", async () => {
    await setup({ hasDatabaseError: true });

    await typeText("[Ti");
    const labels = await waitForCompletions();

    expect(labels).not.toContain("Open list of expressions");
    expect(
      screen.queryByRole("button", { name: "Open list of expressions" }),
    ).not.toBeInTheDocument();
  });

  it("names a function that the database doesn't support as unsupported, and opens its details", async () => {
    await setup();

    await userEvent.click(
      screen.getByRole("button", { name: "Open list of expressions" }),
    );
    const panel = getPanel();
    const search = within(panel).getByRole("textbox", {
      name: "Search the list of expressions",
    });
    await userEvent.type(search, "coalesce");
    await userEvent.hover(
      within(panel).getByRole("link", { name: /^coalesce/ }),
    );
    expect(screen.queryByRole("tooltip")).not.toBeInTheDocument();

    await userEvent.clear(search);
    await userEvent.type(search, "regexextract");
    const unsupported = within(panel).getByRole("link", {
      name: /^regexExtract.*Not supported for this database/,
    });
    await userEvent.hover(unsupported);
    expect(await screen.findByRole("tooltip")).toHaveTextContent(
      UNSUPPORTED_TOOLTIP,
    );
    await userEvent.click(unsupported);

    expect(
      within(panel).getByText("This database doesn't support regexExtract."),
    ).toBeInTheDocument();
  });

  it("keeps the inserted formula and the open list while the new column is renamed", async () => {
    const { updateQuestion } = await setup();

    await userEvent.click(
      screen.getByRole("button", { name: "Open list of expressions" }),
    );
    await openSnippetsTab();
    await userEvent.click(getSnippet("Count characters"));
    expect(screen.getByRole("button", { name: "Run" })).toBeInTheDocument();

    await userEvent.dblClick(screen.getByText("Untitled"));
    await userEvent.type(
      screen.getByRole("textbox", { name: "Rename Untitled" }),
      "Name length{Escape}",
    );
    expect(screen.getByRole("group", { name: "Untitled" })).toBeInTheDocument();

    await userEvent.dblClick(screen.getByText("Untitled"));
    await userEvent.type(
      screen.getByRole("textbox", { name: "Rename Untitled" }),
      "Name length{Enter}",
    );
    expect(getEditorValue()).toBe("length([Text])");
    expect(getPanel()).toBeInTheDocument();
    expect(
      screen.getByRole("group", { name: "Name length" }),
    ).toBeInTheDocument();
    expect(updateQuestion).not.toHaveBeenCalled();

    const view = getEditorView();
    act(() => view.dispatch(view.state.replaceSelection("[Title]")));
    await userEvent.click(screen.getByRole("button", { name: "Run" }));
    await userEvent.click(await screen.findByRole("button", { name: "Done" }));

    await waitFor(() => expect(updateQuestion).toHaveBeenCalled());
    const [nextQuestion] = checkNotNull(updateQuestion.mock.lastCall);
    const query = nextQuestion.query();
    expect(
      Lib.expressions(query, -1).map(
        (expression) => Lib.displayInfo(query, -1, expression).displayName,
      ),
    ).toEqual(["Name length"]);
  });

  it("opens the details of the function around the cursor from the suggestions", async () => {
    await setup();

    await typeText("concat(");
    const labels = await waitForCompletions();
    expect(labels.at(-1)).toBe("Open list of expressions");
    const formula = getEditorValue();

    await clickCompletion("Open list of expressions");

    const panel = await screen.findByRole("complementary", PANEL);
    expect(
      within(panel).getByRole("heading", { name: "concat" }),
    ).toBeInTheDocument();
    expect(getEditorValue()).toBe(formula);
  });
});

describe("Notebook > custom filter and summary editors > list of expressions", () => {
  it("opens a filter's list on Functions from the info button, and inserts a condition", async () => {
    const { updateQuestion } = await setup({ step: "Filter" });

    await userEvent.click(
      screen.getByRole("button", { name: "Open list of expressions" }),
    );
    expect(
      within(getPanel()).getByRole("radio", { name: "Functions" }),
    ).toBeChecked();
    await openSnippetsTab("Conditions");
    await userEvent.click(getSnippet("Dates in a given year"));

    expect(getEditorValue()).toBe("year([Date]) = 2026");
    expect(getSelectedText()).toBe("[Date]");
    expect(getPanel()).toBeInTheDocument();
    expect(updateQuestion).not.toHaveBeenCalled();
  });

  it("opens a summary's list from the suggestions, and inserts an aggregation", async () => {
    await setup({ step: "Summarize" });

    await waitForCompletions();
    await clickCompletion("Open list of expressions");
    await openSnippetsTab("Aggregations");
    expect(
      within(getPanel()).getByRole("link", { name: /^Sum\s/ }),
    ).toBeInTheDocument();
    await userEvent.click(getSnippet("Total of a column"));

    expect(getEditorValue()).toBe("Sum([Number])");
    expect(getSelectedText()).toBe("[Number]");
  });

  it("opens the details of the aggregation around the cursor from the suggestions, and goes back to Aggregations", async () => {
    const { updateQuestion } = await setup({ step: "Summarize" });

    await typeText("Sum(");
    await waitForCompletions();
    const formula = getEditorValue();
    await clickCompletion("Open list of expressions");

    const panel = await screen.findByRole("complementary", PANEL);
    expect(within(panel).getByRole("heading", { name: "Sum" })).toBeVisible();
    expect(
      within(panel).getByRole("button", {
        name: "Back to the list of expressions",
      }),
    ).toHaveFocus();

    await userEvent.keyboard("{Enter}");
    expect(
      within(panel).getByRole("radio", { name: "Aggregations" }),
    ).toBeChecked();
    expect(
      within(panel).getByRole("textbox", {
        name: "Search the list of expressions",
      }),
    ).toHaveFocus();
    expect(within(panel).getByRole("link", { name: /^Sum\s/ })).toBeVisible();

    await userEvent.keyboard("{Escape}");

    expect(queryPanel()).not.toBeInTheDocument();
    expect(
      screen.queryByText("Keep editing your custom expression?"),
    ).not.toBeInTheDocument();
    expect(getEditorView().contentDOM).toHaveFocus();
    expect(getEditorValue()).toBe(formula);
    expect(updateQuestion).not.toHaveBeenCalled();
  });

  it("opens the list, not the details, around a function that a filter can't use", async () => {
    await setup({ step: "Filter" });

    await typeText("Offset([Ti");
    await waitForCompletions();
    await clickCompletion("Open list of expressions");

    const panel = await screen.findByRole("complementary", PANEL);
    expect(
      within(panel).getByRole("heading", { name: "List of expressions" }),
    ).toBeInTheDocument();
    expect(
      within(panel).queryByRole("heading", { name: "Offset" }),
    ).not.toBeInTheDocument();
  });
});

describe("Notebook > custom column editor > keyboard", () => {
  it("moves the focus from the formula to the list of expressions and to the action with Tab, and back with Shift+Tab, and opens the list from the keyboard", async () => {
    await setup();
    await typeText("1 + 2");

    await userEvent.tab();
    const listButton = screen.getByRole("button", { name: LIST_OPTION });
    expect(listButton).toHaveFocus();
    await userEvent.tab();
    expect(screen.getByRole("button", { name: "Run" })).toHaveFocus();
    expect(getEditorValue()).toBe("1 + 2");

    await userEvent.tab({ shift: true });
    expect(listButton).toHaveFocus();
    await userEvent.tab({ shift: true });
    expect(getEditorView().contentDOM).toHaveFocus();

    await userEvent.tab();
    await userEvent.keyboard(" ");
    expect(getPanel()).toBeInTheDocument();
  });

  it("applies a formula once from the keyboard after Run", async () => {
    const { updateQuestion } = await setup();
    await typeText("1 + 2");

    await userEvent.tab();
    await userEvent.tab();
    await userEvent.keyboard("{Enter}");
    const doneButton = await screen.findByRole("button", { name: "Done" });
    expect(doneButton).toHaveFocus();
    await userEvent.keyboard("{Enter}");

    await waitFor(() =>
      expect(screen.queryByTestId("expression-editor")).not.toBeInTheDocument(),
    );
    expect(updateQuestion).toHaveBeenCalledTimes(1);
  });
});
