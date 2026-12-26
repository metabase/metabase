jest.unmock("@uiw/react-codemirror");

import { closeCompletion, completionStatus } from "@codemirror/autocomplete";
import userEvent from "@testing-library/user-event";

import {
  setupAdhocQueryEndpoint,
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
  createProductsQuery,
  getEditorValue,
  getEditorView,
  pressKey,
  selectRange,
  setCursorPosition,
  typeText,
  waitForCompletions,
} from "metabase/querying/components/expressions/ExpressionWidget/tests/setup";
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

type SetupOpts = {
  features?: DatabaseFeature[];
  step?: "Custom column" | "Filter" | "Summarize";
};

async function setup({
  features = [...COMMON_DATABASE_FEATURES, "datetime-diff"],
  step = "Custom column",
}: SetupOpts = {}) {
  setupDatabasesEndpoints([createSampleDatabase({ features })]);
  setupAdhocQueryEndpoint(() => createMockDataset());
  mockGetBoundingClientRect();

  const question = new Question(createMockCard(), SAMPLE_METADATA).setQuery(
    createProductsQuery(),
  );
  renderWithProviders(
    <Notebook
      question={question}
      reportTimezone="UTC"
      isDirty={false}
      isRunnable={false}
      isResultDirty={false}
      hasVisualizeButton={false}
      runQuestionQuery={async () => undefined}
      updateQuestion={async () => undefined}
    />,
  );
  await userEvent.click(screen.getByRole("button", { name: step }));
  if (step !== "Custom column") {
    await userEvent.click(await screen.findByText("Custom Expression"));
  }
  await waitFor(() => expect(getEditorView().contentDOM).toHaveFocus());
}

function getSelectedText() {
  const { state } = getEditorView();
  return state.sliceDoc(state.selection.main.from, state.selection.main.to);
}

function getSuggestions() {
  return screen.getByTestId("custom-expression-editor-suggestions");
}

const TEXT_COLUMNS = ["Category", "Ean", "Title", "Vendor"];

describe("Notebook > custom column editor > code assistance", () => {
  it("should suggest common functions in an empty formula", async () => {
    await setup();

    expect(await waitForCompletions()).toEqual([
      "case",
      "coalesce",
      "datetimeDiff",
      "concat",
      "round",
    ]);
    expect(within(getSuggestions()).getByText("Suggested")).toBeInTheDocument();
  });

  it("should find a function by its alias and insert its name with argument placeholders", async () => {
    await setup();

    await typeText("ifnull");
    const [first] = await waitForCompletions();
    expect(first).toBe("coalesce");
    const option = within(getSuggestions()).getAllByRole("option")[0];
    expect(within(option).getByText("ifnull")).toBeInTheDocument();
    await pressKey("Enter");

    expect(getEditorValue()).toBe("coalesce(value1, value2)");
    expect(getSelectedText()).toBe("value1");
  });

  it("should insert the arguments after a function name and (, and suggest the columns that fit", async () => {
    await setup();

    await typeText("lower(");

    expect(getEditorValue()).toBe("lower(value)");
    expect(getSelectedText()).toBe("value");
    const labels = await waitForCompletions();
    expect([...labels].sort()).toEqual(TEXT_COLUMNS);
    expect(
      within(getSuggestions()).getByText(
        "The column with values to convert to lower case.",
      ),
    ).toBeInTheDocument();

    await pressKey("Enter");
    expect(getEditorValue()).toBe(`lower([${labels[0]}])`);
  });

  it("should move through the arguments of a function with Tab", async () => {
    await setup();

    await typeText("datetimeDiff(");
    expect(getEditorValue()).toBe("datetimeDiff(datetime1, datetime2, unit)");
    expect(getSelectedText()).toBe("datetime1");
    expect(await waitForCompletions()).toEqual(["Created At"]);

    await pressKey("Tab");
    expect(getSelectedText()).toBe("datetime2");

    await pressKey("Tab");
    expect(getSelectedText()).toBe("unit");
    expect(completionStatus(getEditorView().state)).toBeNull();

    await pressKey("Tab");
    const { main } = getEditorView().state.selection;
    expect(main.empty).toBe(true);
    expect(main.head).toBe(getEditorValue().length);
  });

  it("should replace an argument placeholder with a typed bracket and move over its closing bracket", async () => {
    await setup();

    await typeText("lower(");
    await typeText("[Ti");
    expect(getEditorValue()).toBe("lower([Ti])");
    expect(await waitForCompletions()).toEqual(["Title"]);

    await typeText("tle])");
    expect(getEditorValue()).toBe("lower([Title])");
  });

  it("should keep a formula typed out in full as typed", async () => {
    await setup();

    const formula = 'datetimeDiff([Created At], now(), "day")';
    await typeText(formula);

    expect(getEditorValue()).toBe(formula);
  });

  it("should keep an argument placeholder after a space or a new line typed next to it", async () => {
    await setup();

    await typeText("datetimeDiff(");
    await setCursorPosition(getEditorValue().indexOf("datetime2"));
    await typeText(" \n");
    act(() => {
      closeCompletion(getEditorView());
    });
    expect(completionStatus(getEditorView().state)).toBeNull();

    const from = getEditorValue().indexOf("datetime2");
    await selectRange(from, from + "datetime2".length);
    expect(await waitForCompletions()).toEqual(["Created At"]);
  });

  it("should not suggest or insert the arguments of a function that the database can't run", async () => {
    await setup({ features: COMMON_DATABASE_FEATURES });

    expect(await waitForCompletions()).not.toContain("datetimeDiff");

    await typeText("datetimeDiff(");
    expect(getEditorValue()).toBe("datetimeDiff()");
  });
});

describe("Notebook > custom filter and summary editors > code assistance", () => {
  it("should suggest common filter functions in an empty formula", async () => {
    await setup({ step: "Filter" });

    expect(await waitForCompletions()).toEqual([
      "contains",
      "in",
      "interval",
      "isNull",
      "between",
    ]);
  });

  it("should suggest common summary functions in an empty formula, and still find other functions", async () => {
    await setup({ step: "Summarize" });

    expect(await waitForCompletions()).toEqual([
      "Count",
      "Sum",
      "CountIf",
      "Distinct",
      "Share",
    ]);

    await typeText("Media");
    expect(await waitForCompletions()).toContain("Median");
  });
});
