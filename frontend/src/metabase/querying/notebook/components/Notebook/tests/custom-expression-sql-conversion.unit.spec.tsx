jest.unmock("@uiw/react-codemirror");

import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";

import {
  setupAdhocQueryEndpoint,
  setupDatabasesEndpoints,
} from "__support__/server-mocks";
import {
  act,
  fireEvent,
  mockGetBoundingClientRect,
  renderWithProviders,
  screen,
  waitFor,
} from "__support__/ui";
import { getDiffControls } from "metabase/querying/components/CodeMirrorEditor/test-utils";
import {
  type AiFormulaGenerator,
  AiFormulaGeneratorProvider,
} from "metabase/querying/components/expressions/AiFormulaGenerator";
import {
  getEditorValue,
  getEditorView,
  pasteText,
  pressKey,
} from "metabase/querying/components/expressions/ExpressionWidget/tests/setup";
import { registerVisualizations } from "metabase/visualizations/register";
import * as Lib from "metabase-lib";
import { SAMPLE_METADATA, SAMPLE_PROVIDER } from "metabase-lib/test-helpers";
import Question from "metabase-lib/v1/Question";
import { createMockCard, createMockDataset } from "metabase-types/api/mocks";
import {
  ORDERS_ID,
  createSampleDatabase,
} from "metabase-types/api/mocks/presets";

import { Notebook } from "../Notebook";

registerVisualizations();

const DISCOUNT_CASE = `CASE WHEN discount IS NULL THEN 'No discount applied'
    WHEN discount >= 10 THEN 'Discount of ten dollars or more'
    ELSE 'Discount under ten dollars' END`;
const CONVERTED_DISCOUNT_CASE = `case(
  isNull([Discount]),
  "No discount applied",
  [Discount] >= 10,
  "Discount of ten dollars or more",
  "Discount under ten dollars"
)`;
const HINT = /Custom expressions use their own syntax/;

type SetupOpts = {
  step?: "Custom column" | "Filter";
  generator?: AiFormulaGenerator;
};

async function setup({ step = "Custom column", generator }: SetupOpts = {}) {
  setupDatabasesEndpoints([createSampleDatabase()]);
  setupAdhocQueryEndpoint(() => createMockDataset());
  mockGetBoundingClientRect();

  const query = Lib.createTestQuery(SAMPLE_PROVIDER, {
    stages: [{ source: { type: "table", id: ORDERS_ID } }],
  });
  const question = new Question(createMockCard(), SAMPLE_METADATA).setQuery(
    query,
  );
  const notebook = (
    <Notebook
      question={question}
      reportTimezone="UTC"
      isDirty={false}
      isRunnable={false}
      isResultDirty={false}
      hasVisualizeButton={false}
      runQuestionQuery={async () => undefined}
      updateQuestion={async () => undefined}
    />
  );
  renderWithProviders(
    generator ? (
      <AiFormulaGeneratorProvider generator={generator}>
        {notebook}
      </AiFormulaGeneratorProvider>
    ) : (
      notebook
    ),
  );
  await userEvent.click(screen.getByRole("button", { name: step }));
  if (step !== "Custom column") {
    await userEvent.click(await screen.findByText("Custom Expression"));
  }
  if (generator) {
    await userEvent.click(
      await screen.findByRole("radio", { name: "Write an expression" }),
    );
  }
  await waitFor(() => expect(getEditorView().contentDOM).toHaveFocus());
}

async function runFormula(formula: string) {
  await pasteText(formula);
  await userEvent.click(screen.getByRole("button", { name: "Run" }));
  expect(await screen.findByRole("alert")).toHaveTextContent(
    "Custom expressions use their own syntax: [Column] for columns, and functions like isNull([Column]).",
  );
}

function getConvertButton() {
  return screen.getByRole("button", { name: "Convert to a custom expression" });
}

function getEditor() {
  return screen.getByTestId("expression-editor");
}

function queryDiffControls() {
  return getEditor().querySelector(".cm-diff-controls");
}

function getDatasetRequestCount() {
  return fetchMock.callHistory.calls("path:/api/dataset").length;
}

function pressDiffShortcut(key: "y" | "x") {
  fireEvent.keyDown(getEditorView().contentDOM, {
    key,
    ctrlKey: true,
    altKey: true,
  });
}

async function replaceProposal(text: string) {
  await act(async () => {
    const view = getEditorView();
    view.dispatch({
      changes: { from: 0, to: view.state.doc.length, insert: text },
    });
  });
}

function getOriginalChunk() {
  return getEditor().querySelector(".cm-deletedChunk");
}

describe("Notebook > custom expression editor > SQL conversion", () => {
  it("reviews a large conversion and inserts it on Accept without running it", async () => {
    await setup();
    await runFormula(DISCOUNT_CASE);

    await userEvent.click(getConvertButton());

    await waitFor(() => expect(queryDiffControls()).toBeInTheDocument());
    getDiffControls(getEditor());
    expect(getEditorValue()).toBe(CONVERTED_DISCOUNT_CASE);
    expect(getOriginalChunk()).toHaveTextContent(/CASE WHEN discount IS NULL/);
    expect(screen.queryByText(HINT)).not.toBeInTheDocument();
    expect(screen.getByRole("button", { name: "Run" })).toBeDisabled();

    pressDiffShortcut("y");

    await waitFor(() => expect(queryDiffControls()).not.toBeInTheDocument());
    expect(getEditorValue()).toBe(CONVERTED_DISCOUNT_CASE);
    expect(screen.getByRole("button", { name: "Run" })).toBeEnabled();
    expect(screen.queryByText(HINT)).not.toBeInTheDocument();
    expect(getDatasetRequestCount()).toBe(0);
  });

  it("keeps the original formula on Reject and on Escape", async () => {
    await setup();
    await runFormula(DISCOUNT_CASE);

    await userEvent.click(getConvertButton());
    await waitFor(() => expect(queryDiffControls()).toBeInTheDocument());
    await userEvent.click(screen.getByRole("button", { name: /Reject/ }));

    expect(queryDiffControls()).not.toBeInTheDocument();
    expect(getEditorValue()).toBe(DISCOUNT_CASE);
    expect(await screen.findByText(HINT)).toBeInTheDocument();

    await userEvent.click(getConvertButton());
    await waitFor(() => expect(queryDiffControls()).toBeInTheDocument());
    await pressKey("Escape");

    expect(queryDiffControls()).not.toBeInTheDocument();
    expect(getEditorValue()).toBe(DISCOUNT_CASE);
    expect(getEditor()).toBeInTheDocument();
  });

  it("keeps an edited proposal that doesn't compile in the review with its error, and accepts it once it is fixed", async () => {
    await setup();
    await runFormula(DISCOUNT_CASE);
    await userEvent.click(getConvertButton());
    await waitFor(() => expect(queryDiffControls()).toBeInTheDocument());

    await replaceProposal("bogus(");
    pressDiffShortcut("y");

    expect(await screen.findByRole("alert")).toBeInTheDocument();
    expect(queryDiffControls()).toBeInTheDocument();
    expect(getEditorValue()).toBe("bogus(");

    await replaceProposal("");
    expect(screen.queryByRole("alert")).not.toBeInTheDocument();
    await userEvent.click(screen.getByRole("button", { name: /Accept/ }));
    expect(await screen.findByRole("alert")).toBeInTheDocument();
    expect(queryDiffControls()).toBeInTheDocument();

    await replaceProposal("[Discount] * 2");
    await userEvent.click(screen.getByRole("button", { name: /Accept/ }));

    await waitFor(() => expect(queryDiffControls()).not.toBeInTheDocument());
    expect(getEditorValue()).toBe("[Discount] * 2");
    expect(screen.queryByRole("alert")).not.toBeInTheDocument();
    expect(getDatasetRequestCount()).toBe(0);
  });

  it("rejects the review with the keyboard shortcut", async () => {
    await setup();
    await runFormula(DISCOUNT_CASE);

    await userEvent.click(getConvertButton());
    await waitFor(() => expect(queryDiffControls()).toBeInTheDocument());
    pressDiffShortcut("x");

    expect(queryDiffControls()).not.toBeInTheDocument();
    expect(getEditorValue()).toBe(DISCOUNT_CASE);
  });

  it("inserts a small conversion at once without running it", async () => {
    await setup();
    await runFormula("discount IS NULL");

    await userEvent.click(getConvertButton());

    await waitFor(() => expect(getEditorValue()).toBe("isNull([Discount])"));
    expect(queryDiffControls()).not.toBeInTheDocument();
    expect(screen.getByRole("button", { name: "Run" })).toBeEnabled();
    expect(getDatasetRequestCount()).toBe(0);
  });

  it("offers the local conversion without sending the formula to AI when AI is available", async () => {
    const generate = jest.fn<
      ReturnType<AiFormulaGenerator["generate"]>,
      Parameters<AiFormulaGenerator["generate"]>
    >();
    await setup({ generator: { access: "available", generate } });
    await runFormula(DISCOUNT_CASE);

    await userEvent.click(getConvertButton());
    await waitFor(() => expect(queryDiffControls()).toBeInTheDocument());
    pressDiffShortcut("y");

    await waitFor(() => expect(getEditorValue()).toBe(CONVERTED_DISCOUNT_CASE));
    expect(generate).not.toHaveBeenCalled();
    expect(getDatasetRequestCount()).toBe(0);
  });

  it("does not offer a conversion that changes which rows match a SQL NULL comparison", async () => {
    await setup();
    const source = "CASE WHEN discount <> NULL THEN 1 ELSE 0 END";
    await runFormula(source);

    expect(getEditorValue()).toBe(source);
    expect(
      screen.queryByRole("button", { name: "Convert to a custom expression" }),
    ).not.toBeInTheDocument();
  });

  it("shows the hint without the action when the conversion doesn't compile", async () => {
    await setup();
    await runFormula("CASE WHEN price IS NULL THEN 1 ELSE 0 END");

    expect(
      screen.queryByRole("button", { name: "Convert to a custom expression" }),
    ).not.toBeInTheDocument();
  });

  it("offers only a conversion that fits a filter", async () => {
    await setup({ step: "Filter" });
    await runFormula(DISCOUNT_CASE);

    expect(
      screen.queryByRole("button", { name: "Convert to a custom expression" }),
    ).not.toBeInTheDocument();

    await act(async () => {
      const view = getEditorView();
      view.dispatch({
        changes: { from: 0, to: view.state.doc.length, insert: "" },
      });
    });
    await runFormula("discount IS NOT NULL");
    await userEvent.click(getConvertButton());

    await waitFor(() => expect(getEditorValue()).toBe("notNull([Discount])"));
  });
});
