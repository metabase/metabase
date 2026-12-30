import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";
import { type ReactNode, useState } from "react";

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
import { Button, Modal } from "metabase/ui";
import { checkNotNull } from "metabase/utils/types";
import { registerVisualizations } from "metabase/visualizations/register";
import * as Lib from "metabase-lib";
import { SAMPLE_METADATA, SAMPLE_PROVIDER } from "metabase-lib/test-helpers";
import Question from "metabase-lib/v1/Question";
import type { Dataset } from "metabase-types/api";
import {
  createMockCard,
  createMockColumn,
  createMockDataset,
} from "metabase-types/api/mocks";
import {
  ORDERS_ID,
  createSampleDatabase,
} from "metabase-types/api/mocks/presets";

import { Notebook } from "../Notebook";

import {
  TOTAL_ABOVE_100,
  createOrdersQueryWithExpressions,
} from "./orders-fixtures";

registerVisualizations();

const CLOSE_MODAL_TITLE = "Keep editing your custom expression?";
const UNSAVED_CHANGES_MESSAGE =
  /The unsaved changes to the formula you're editing will be lost/;

function createOrdersQuery() {
  return Lib.createTestQuery(SAMPLE_PROVIDER, {
    stages: [{ source: { type: "table", id: ORDERS_ID } }],
  });
}

function createOrdersQueryWithDependentColumn() {
  return Lib.createTestQuery(SAMPLE_PROVIDER, {
    stages: [
      {
        source: { type: "table", id: ORDERS_ID },
        expressions: [
          { name: "Double tax", value: doubled("TAX") },
          { name: "Doubled", value: doubled("SUBTOTAL") },
          {
            name: "Dependent",
            value: {
              type: "operator",
              operator: "+",
              args: [
                { type: "column", name: "Doubled" },
                { type: "literal", value: 1 },
              ],
            },
          },
        ],
      },
    ],
  });
}

/** Builds an equal query as a new object, as the notebook does when its layout changes. */
function rebuild(query: Lib.Query) {
  return Lib.fromJsQuery(SAMPLE_PROVIDER, Lib.toJsQuery(query));
}

type SetupOpts = {
  query?: Lib.Query;
  getDataset?: (requestBody: string) => Dataset | Promise<Dataset>;
  renderHost?: (notebook: ReactNode) => ReactNode;
  onVisualize?: (mode: string) => void;
};

function setup({
  query = createOrdersQuery(),
  getDataset = () => createMockDataset(),
  renderHost = (notebook) => notebook,
  onVisualize,
}: SetupOpts = {}) {
  const onUpdateQuestion = jest.fn<void, [Question]>();
  setupDatabasesEndpoints([createSampleDatabase()]);
  setupAdhocQueryEndpoint((call) => getDataset(String(call.options.body)));
  mockGetBoundingClientRect();

  function StatefulNotebook() {
    const [question, setQuestion] = useState(() =>
      new Question(createMockCard(), SAMPLE_METADATA).setQuery(query),
    );
    return (
      <>
        <button>Outside the notebook</button>
        <button
          onClick={() =>
            setQuestion((question) =>
              question.setQuery(rebuild(question.query())),
            )
          }
        >
          Rebuild the query
        </button>
        {renderHost(
          <Notebook
            question={question}
            reportTimezone="UTC"
            isDirty={false}
            isRunnable={onVisualize != null}
            isResultDirty={false}
            hasVisualizeButton={onVisualize != null}
            runQuestionQuery={async () => undefined}
            setQueryBuilderMode={onVisualize}
            updateQuestion={async (question) => {
              onUpdateQuestion(question);
              setQuestion(question);
            }}
          />,
        )}
      </>
    );
  }

  renderWithProviders(<StatefulNotebook />);

  function getExpressionNames() {
    const [question] = checkNotNull(onUpdateQuestion.mock.lastCall);
    const recentQuery = question.query();
    return Lib.expressions(recentQuery, 0).map(
      (expression) => Lib.displayInfo(recentQuery, 0, expression).displayName,
    );
  }

  return { onUpdateQuestion, getExpressionNames };
}

function getExpressionStep() {
  return screen.getByTestId("step-expression-0-0");
}

function queryEditor() {
  return screen.queryByTestId("expression-editor");
}

function getInput() {
  return screen.findByTestId("custom-expression-query-editor");
}

async function openNewColumn() {
  await userEvent.click(screen.getByRole("button", { name: "Custom column" }));
  return getInput();
}

async function openNewColumnInStep() {
  await userEvent.click(
    within(getExpressionStep()).getByRole("button", {
      name: "Add a custom column",
    }),
  );
  return getInput();
}

async function openColumn(name: string) {
  await userEvent.click(within(getExpressionStep()).getByText(name));
  return getInput();
}

async function typeFormula(input: HTMLElement, formula: string) {
  await userEvent.clear(input);
  await userEvent.click(input);
  await userEvent.paste(formula);
}

async function run() {
  await userEvent.click(screen.getByRole("button", { name: "Run" }));
  return screen.findByRole("button", { name: "Done" });
}

function getRemoveIcon(name: string) {
  return within(getExpressionStep()).getByRole("button", {
    name: `Remove ${name}`,
  });
}

function getDatasetRequestBodies() {
  return fetchMock.callHistory
    .calls("path:/api/dataset")
    .map((call) => String(call.options.body));
}

describe("Notebook > custom column editor", () => {
  it("should open an untitled draft with Cancel when adding a column", async () => {
    const { onUpdateQuestion } = setup();

    const input = await openNewColumn();

    expect(input).toHaveFocus();
    expect(
      within(getExpressionStep()).getByText("Untitled"),
    ).toBeInTheDocument();
    expect(screen.getByRole("button", { name: "Cancel" })).toBeInTheDocument();

    await userEvent.click(screen.getByRole("button", { name: "Cancel" }));

    expect(queryEditor()).not.toBeInTheDocument();
    expect(onUpdateQuestion).not.toHaveBeenCalled();
  });

  it("should keep the lines of a formula until Run, then format it and preview it without changing the question", async () => {
    const { onUpdateQuestion } = setup();

    const input = await openNewColumn();
    await typeFormula(input, "[Subtotal] +\n[Tax]");
    expect(input).toHaveValue("[Subtotal] +\n[Tax]");

    await run();

    expect(input).toHaveValue("[Subtotal] + [Tax]");
    expect(
      await within(getExpressionStep()).findByText("Subtotal + Tax"),
    ).toBeInTheDocument();
    expect(await screen.findByTestId("preview-root")).toBeInTheDocument();
    expect(onUpdateQuestion).not.toHaveBeenCalled();
  });

  it("should run the formula on Mod+Enter", async () => {
    setup();

    const input = await openNewColumn();
    await typeFormula(input, "[Subtotal] + 1");
    await userEvent.keyboard("{Control>}{Enter}{/Control}");

    expect(
      await screen.findByRole("button", { name: "Done" }),
    ).toBeInTheDocument();
    expect(await screen.findByTestId("preview-root")).toBeInTheDocument();
  });

  it("should apply the formula of the last Run once on Done", async () => {
    const { onUpdateQuestion, getExpressionNames } = setup();

    const input = await openNewColumn();
    await typeFormula(input, "[Subtotal] + 1");
    await run();
    await typeFormula(input, "[Subtotal] + 2");
    const doneButton = await run();
    await userEvent.click(doneButton);

    await waitFor(() => expect(queryEditor()).not.toBeInTheDocument());
    expect(onUpdateQuestion).toHaveBeenCalledTimes(1);
    expect(getExpressionNames()).toEqual(["Subtotal + 2"]);
  });

  it("should close the preview of the applied column together with the editor on Done", async () => {
    setup();

    const input = await openNewColumn();
    await typeFormula(input, "[Subtotal] + 1");
    await userEvent.click(await run());

    await waitFor(() => expect(queryEditor()).not.toBeInTheDocument());
    expect(screen.queryByTestId("preview-root")).not.toBeInTheDocument();
    expect(getDatasetRequestBodies()).toHaveLength(1);
  });

  it("should close the preview of an unchanged column on Done, also one opened before the editor, and keep the preview of another step", async () => {
    const { onUpdateQuestion } = setup({
      query: createOrdersQueryWithExpressions(),
    });
    const getDataStep = () => screen.getByTestId("step-data-0-0");
    for (const step of [getDataStep(), getExpressionStep()]) {
      await userEvent.click(within(step).getByTestId("step-preview-button"));
    }

    await openColumn("Tax plus one");
    expect(screen.getAllByTestId("preview-root")).toHaveLength(2);
    await userEvent.click(screen.getByRole("button", { name: "Done" }));

    await waitFor(() => expect(queryEditor()).not.toBeInTheDocument());
    expect(getDataStep()).toContainElement(screen.getByTestId("preview-root"));
    expect(onUpdateQuestion).not.toHaveBeenCalled();
  });

  it("should close an empty untitled draft from its pill at once, and ask first when it has a formula", async () => {
    const { onUpdateQuestion } = setup();
    const getDraftPill = () =>
      within(getExpressionStep()).getByRole("group", { name: "Untitled" });

    await openNewColumn();
    await userEvent.click(getDraftPill());
    await waitFor(() => expect(queryEditor()).not.toBeInTheDocument());
    expect(screen.queryByText(CLOSE_MODAL_TITLE)).not.toBeInTheDocument();

    const input = await openNewColumnInStep();
    await typeFormula(input, "[Subtotal] + 1");
    getDraftPill().focus();
    await userEvent.keyboard("{Enter}");
    expect(screen.queryByText(CLOSE_MODAL_TITLE)).not.toBeInTheDocument();
    expect(queryEditor()).toBeInTheDocument();

    await userEvent.click(getDraftPill());
    await userEvent.click(
      await screen.findByRole("button", { name: "Keep editing" }),
    );
    expect(input).toHaveValue("[Subtotal] + 1");

    await userEvent.click(getDraftPill());
    await userEvent.click(
      await screen.findByRole("button", { name: "Discard changes" }),
    );
    await waitFor(() => expect(queryEditor()).not.toBeInTheDocument());
    expect(onUpdateQuestion).not.toHaveBeenCalled();
  });

  it("should show Done for an unchanged column and Run after an edit, and close it on Escape without asking", async () => {
    setup({ query: createOrdersQueryWithExpressions() });

    const input = await openColumn("Tax plus one");
    expect(input).toHaveValue("[Tax] + 1");
    expect(screen.getByRole("button", { name: "Done" })).toBeInTheDocument();

    await typeFormula(input, "[Tax] + 2");
    expect(screen.getByRole("button", { name: "Run" })).toBeInTheDocument();

    await typeFormula(input, "[Tax] + 1");
    expect(screen.getByRole("button", { name: "Done" })).toBeInTheDocument();

    await userEvent.keyboard("{Escape}");

    expect(screen.queryByText(CLOSE_MODAL_TITLE)).not.toBeInTheDocument();
    expect(queryEditor()).not.toBeInTheDocument();
  });

  it("should close an unchanged column on Done without running it or changing the question", async () => {
    const { onUpdateQuestion } = setup({
      query: createOrdersQueryWithExpressions(),
    });

    await openColumn("Tax plus one");
    await userEvent.click(screen.getByRole("button", { name: "Done" }));

    await waitFor(() => expect(queryEditor()).not.toBeInTheDocument());
    expect(onUpdateQuestion).not.toHaveBeenCalled();
    expect(getDatasetRequestBodies()).toHaveLength(0);
  });

  it("should ask before the open pill closes a changed column, also after Run, and close an unchanged one at once", async () => {
    const { onUpdateQuestion } = setup({
      query: createOrdersQueryWithExpressions(),
    });
    const clickPill = () =>
      userEvent.click(within(getExpressionStep()).getByText("Tax plus one"));

    const input = await openColumn("Tax plus one");
    await typeFormula(input, "[Tax] + 2");
    await clickPill();
    await userEvent.click(
      await screen.findByRole("button", { name: "Keep editing" }),
    );
    expect(input).toHaveValue("[Tax] + 2");

    await run();
    expect(await screen.findByTestId("preview-root")).toBeInTheDocument();
    await clickPill();
    await userEvent.click(
      await screen.findByRole("button", { name: "Discard changes" }),
    );

    await waitFor(() => expect(queryEditor()).not.toBeInTheDocument());
    expect(onUpdateQuestion).not.toHaveBeenCalled();
    expect(screen.queryByTestId("preview-root")).not.toBeInTheDocument();
    expect(await openColumn("Tax plus one")).toHaveValue("[Tax] + 1");

    await clickPill();

    await waitFor(() => expect(queryEditor()).not.toBeInTheDocument());
    expect(screen.queryByText(CLOSE_MODAL_TITLE)).not.toBeInTheDocument();
    expect(onUpdateQuestion).not.toHaveBeenCalled();
  });

  it("should close a column whose run edit was undone on Done, and drop the preview of that Run", async () => {
    const { onUpdateQuestion } = setup({
      query: createOrdersQueryWithExpressions(),
    });

    const input = await openColumn("Tax plus one");
    await typeFormula(input, "[Tax] + 2");
    await run();
    expect(await screen.findByTestId("preview-root")).toBeInTheDocument();
    await typeFormula(input, "[Tax] + 1");
    await userEvent.click(screen.getByRole("button", { name: "Done" }));

    await waitFor(() => expect(queryEditor()).not.toBeInTheDocument());
    expect(onUpdateQuestion).not.toHaveBeenCalled();
    expect(screen.queryByTestId("preview-root")).not.toBeInTheDocument();
  });

  it("should keep invalid text and show the error after Run, until the next edit", async () => {
    setup();

    const input = await openNewColumn();
    await typeFormula(input, "[Subtotal] +\n");
    await userEvent.click(screen.getByRole("button", { name: "Run" }));

    expect(await screen.findByRole("alert")).toBeInTheDocument();
    expect(input).toHaveValue("[Subtotal] +\n");

    await userEvent.type(input, "1");

    expect(screen.queryByRole("alert")).not.toBeInTheDocument();
  });

  it("should show Cancel for an emptied column, and keep its formula on Cancel", async () => {
    const { onUpdateQuestion } = setup({
      query: createOrdersQueryWithExpressions(),
    });

    const input = await openColumn("Tax plus one");
    await userEvent.clear(input);
    await userEvent.click(screen.getByRole("button", { name: "Cancel" }));

    expect(queryEditor()).not.toBeInTheDocument();
    expect(onUpdateQuestion).not.toHaveBeenCalled();
    expect(
      within(getExpressionStep()).getByText("Tax plus one"),
    ).toBeInTheDocument();
  });

  it("should ask before discarding a changed draft on Escape, and give the focus back to the formula when the user keeps editing", async () => {
    setup();

    const input = await openNewColumn();
    await typeFormula(input, "[Subtotal] + 1");
    await userEvent.keyboard("{Escape}");

    const modal = await screen.findByRole("dialog", {
      name: CLOSE_MODAL_TITLE,
    });
    await userEvent.click(
      within(modal).getByRole("button", { name: "Keep editing" }),
    );
    expect(input).toHaveValue("[Subtotal] + 1");
    await waitFor(() => expect(input).toHaveFocus());

    await userEvent.keyboard("{Escape}");
    await screen.findByRole("dialog", { name: CLOSE_MODAL_TITLE });
    await userEvent.keyboard("{Escape}");
    await waitFor(() =>
      expect(screen.queryByText(CLOSE_MODAL_TITLE)).not.toBeInTheDocument(),
    );
    await waitFor(() => expect(input).toHaveFocus());

    await userEvent.keyboard("{Escape}");
    await userEvent.click(
      await screen.findByRole("button", { name: "Discard changes" }),
    );

    await waitFor(() => expect(queryEditor()).not.toBeInTheDocument());
    expect(
      within(getExpressionStep()).queryByText("Untitled"),
    ).not.toBeInTheDocument();
  });

  it("should give the focus to the formula when the user keeps editing after Escape on a button", async () => {
    setup();

    const input = await openNewColumn();
    await typeFormula(input, "[Subtotal] + 1");
    act(() => screen.getByRole("button", { name: "Run" }).focus());
    await userEvent.keyboard("{Escape}");
    await userEvent.click(
      await screen.findByRole("button", { name: "Keep editing" }),
    );

    await waitFor(() => expect(input).toHaveFocus());
  });

  it("should leave the editor open after a click outside", async () => {
    setup();

    const input = await openNewColumn();
    await typeFormula(input, "[Subtotal] + 1");
    await userEvent.click(
      screen.getByRole("button", { name: "Outside the notebook" }),
    );

    expect(screen.queryByText(CLOSE_MODAL_TITLE)).not.toBeInTheDocument();
    expect(queryEditor()).toBeInTheDocument();
  });

  it("should ask before opening another column with a changed draft, and open it after Discard", async () => {
    setup({ query: createOrdersQueryWithExpressions() });

    const input = await openColumn("Tax plus one");
    await typeFormula(input, "[Tax] + 2");
    await userEvent.click(
      within(getExpressionStep()).getByText("Double subtotal"),
    );
    await userEvent.click(
      await screen.findByRole("button", { name: "Discard changes" }),
    );

    await waitFor(async () =>
      expect(await getInput()).toHaveValue("[Subtotal] * 2"),
    );
    expect(screen.getAllByTestId("expression-editor")).toHaveLength(1);
  });

  it("should ask before removing the edited column with a changed draft", async () => {
    const { getExpressionNames } = setup({
      query: createOrdersQueryWithExpressions(),
    });

    const input = await openColumn("Tax plus one");
    await typeFormula(input, "[Tax] + 2");
    await userEvent.click(
      within(getExpressionStep()).getByRole("button", {
        name: "Remove Tax plus one",
      }),
    );
    await userEvent.click(
      await screen.findByRole("button", { name: "Discard changes" }),
    );

    await waitFor(() =>
      expect(getExpressionNames()).toEqual(["Double subtotal"]),
    );
    expect(queryEditor()).not.toBeInTheDocument();
  });

  it("should wait for discard confirmation before visualizing with a changed draft", async () => {
    const onVisualize = jest.fn<void, [string]>();
    setup({ onVisualize });
    const input = await openNewColumn();
    await typeFormula(input, "[Tax] + 1");

    await userEvent.click(screen.getByRole("button", { name: "Visualize" }));
    const discard = await screen.findByRole("button", {
      name: "Discard changes",
    });
    expect(onVisualize).not.toHaveBeenCalled();

    await userEvent.click(discard);
    expect(onVisualize).toHaveBeenCalledWith("view");
    expect(queryEditor()).not.toBeInTheDocument();
  });

  it("should ask before removing the step of a changed draft, and remove it once after Discard", async () => {
    const onVisualize = jest.fn<void, [string]>();
    const { onUpdateQuestion, getExpressionNames } = setup({
      query: createOrdersQueryWithExpressions(),
      onVisualize,
    });

    const input = await openNewColumnInStep();
    await typeFormula(input, "123 + 45");
    await run();
    const removeStep = within(getExpressionStep()).getByRole("img", {
      name: "Remove step",
    });
    await userEvent.click(removeStep);
    await userEvent.click(
      await screen.findByRole("button", { name: "Keep editing" }),
    );

    expect(input).toHaveValue("123 + 45");
    expect(screen.getByTestId("preview-root")).toBeInTheDocument();
    expect(onUpdateQuestion).not.toHaveBeenCalled();

    await userEvent.click(removeStep);
    await userEvent.click(
      await screen.findByRole("button", { name: "Discard changes" }),
    );

    await waitFor(() => expect(getExpressionNames()).toEqual([]));
    expect(onUpdateQuestion).toHaveBeenCalledTimes(1);
    expect(queryEditor()).not.toBeInTheDocument();

    await userEvent.click(screen.getByRole("button", { name: "Visualize" }));

    expect(screen.queryByText(CLOSE_MODAL_TITLE)).not.toBeInTheDocument();
    expect(onVisualize).toHaveBeenCalledWith("view");
  });

  it("should remove other columns at once, and ask before removing the last column of a step with a changed draft", async () => {
    const { getExpressionNames } = setup({
      query: createOrdersQueryWithExpressions(),
    });

    const input = await openNewColumnInStep();
    await typeFormula(input, "123 + 45");
    await userEvent.click(getRemoveIcon("Double subtotal"));

    await waitFor(() => expect(getExpressionNames()).toEqual(["Tax plus one"]));
    expect(screen.queryByText(CLOSE_MODAL_TITLE)).not.toBeInTheDocument();
    expect(input).toHaveValue("123 + 45");

    await userEvent.click(getRemoveIcon("Tax plus one"));
    await userEvent.click(
      await screen.findByRole("button", { name: "Keep editing" }),
    );

    expect(getExpressionNames()).toEqual(["Tax plus one"]);
    expect(input).toHaveValue("123 + 45");

    await userEvent.click(getRemoveIcon("Tax plus one"));
    await userEvent.click(
      await screen.findByRole("button", { name: "Discard changes" }),
    );

    await waitFor(() => expect(getExpressionNames()).toEqual([]));
    expect(queryEditor()).not.toBeInTheDocument();
  });

  it("should remove an unrelated column at once, and ask before removing a source of the changed column", async () => {
    const { onUpdateQuestion, getExpressionNames } = setup({
      query: createOrdersQueryWithDependentColumn(),
    });

    const input = await openColumn("Dependent");
    await typeFormula(input, "[Doubled] + 1 + 2");
    await userEvent.click(getRemoveIcon("Double tax"));

    await waitFor(() =>
      expect(getExpressionNames()).toEqual(["Doubled", "Dependent"]),
    );
    expect(screen.queryByRole("dialog")).not.toBeInTheDocument();
    expect(await getInput()).toBe(input);
    expect(input).toHaveValue("[Doubled] + 1 + 2");

    await userEvent.click(getRemoveIcon("Doubled"));
    const dialog = await screen.findByRole("dialog", {
      name: "Remove Doubled?",
    });
    expect(
      within(dialog).getByText(UNSAVED_CHANGES_MESSAGE),
    ).toBeInTheDocument();
    await userEvent.click(
      within(dialog).getByRole("button", { name: "Cancel" }),
    );

    expect(onUpdateQuestion).toHaveBeenCalledTimes(1);
    expect(getExpressionNames()).toEqual(["Doubled", "Dependent"]);
    expect(await getInput()).toBe(input);
    expect(input).toHaveValue("[Doubled] + 1 + 2");

    await userEvent.click(getRemoveIcon("Doubled"));
    await userEvent.click(
      await screen.findByRole("button", { name: "Remove" }),
    );

    await waitFor(() => expect(getExpressionNames()).toEqual([]));
    expect(onUpdateQuestion).toHaveBeenCalledTimes(2);
    expect(queryEditor()).not.toBeInTheDocument();
    expect(screen.queryByRole("dialog")).not.toBeInTheDocument();
  });

  it("should ask before removing a column that a filter uses, and remove both on Remove", async () => {
    const { onUpdateQuestion, getExpressionNames } = setup({
      query: Lib.createTestQuery(SAMPLE_PROVIDER, {
        stages: [
          {
            source: { type: "table", id: ORDERS_ID },
            expressions: [{ name: "Doubled", value: doubled("SUBTOTAL") }],
            filters: [
              {
                type: "operator",
                operator: ">",
                args: [
                  { type: "column", name: "Doubled" },
                  { type: "literal", value: 100 },
                ],
              },
            ],
          },
        ],
      }),
    });

    await userEvent.click(getRemoveIcon("Doubled"));
    const dialog = await screen.findByRole("dialog", {
      name: "Remove Doubled?",
    });
    expect(
      within(dialog).queryByText(UNSAVED_CHANGES_MESSAGE),
    ).not.toBeInTheDocument();
    expect(onUpdateQuestion).not.toHaveBeenCalled();
    await userEvent.click(
      within(dialog).getByRole("button", { name: "Remove" }),
    );

    await waitFor(() => expect(getExpressionNames()).toEqual([]));
    const [question] = checkNotNull(onUpdateQuestion.mock.lastCall);
    expect(Lib.filters(question.query(), 0)).toHaveLength(0);
  });

  it("should put the preview back on the saved query after Cancel", async () => {
    setup({ query: createOrdersQueryWithExpressions() });

    await userEvent.click(
      within(getExpressionStep()).getByTestId("step-preview-button"),
    );
    await waitFor(() => expect(getDatasetRequestBodies()).toHaveLength(1));

    const input = await openNewColumnInStep();
    await typeFormula(input, "[Subtotal] + 5");
    await run();
    await waitFor(() => expect(getDatasetRequestBodies()).toHaveLength(2));
    expect(getDatasetRequestBodies()[1]).toContain("Subtotal + 5");

    await userEvent.click(
      within(getExpressionStep()).getByRole("button", {
        name: "Remove Subtotal + 5",
      }),
    );
    await userEvent.click(
      await screen.findByRole("button", { name: "Discard changes" }),
    );

    await waitFor(() => expect(getDatasetRequestBodies()).toHaveLength(3));
    expect(getDatasetRequestBodies()[2]).not.toContain("Subtotal + 5");
    expect(screen.getByTestId("preview-root")).toBeInTheDocument();
  });
});

function doubled(name: string) {
  return {
    type: "operator" as const,
    operator: "*" as const,
    args: [
      { type: "column" as const, name },
      { type: "literal" as const, value: 2 },
    ],
  };
}

function setupTwoStages() {
  return setup({
    query: Lib.createTestQuery(SAMPLE_PROVIDER, {
      stages: [
        {
          source: { type: "table", id: ORDERS_ID },
          expressions: [{ name: "Foo", value: doubled("SUBTOTAL") }],
          aggregations: [{ type: "operator", operator: "count", args: [] }],
          breakouts: [{ type: "column", name: "Foo" }],
        },
        { expressions: [{ name: "Bar", value: doubled("Foo") }] },
      ],
    }),
  });
}

describe("Notebook > custom column editor > rename across stages", () => {
  it("should close a clean editor in a later stage when a column it uses is renamed", async () => {
    setupTwoStages();

    const laterStep = screen.getByTestId("step-expression-1-0");
    await userEvent.click(within(laterStep).getByText("Bar"));
    expect(await getInput()).toHaveValue("[Foo] * 2");

    await userEvent.dblClick(
      within(screen.getByTestId("step-expression-0-0")).getByText("Foo"),
    );
    await userEvent.type(
      screen.getByRole("textbox", { name: "Rename Foo" }),
      " total{Enter}",
    );

    expect(queryEditor()).not.toBeInTheDocument();
    await userEvent.click(within(laterStep).getByText("Bar"));
    expect(await getInput()).toHaveValue("[Foo total] * 2");
  });

  it("should not rename a column while a later stage has a formula with unapplied changes", async () => {
    const { onUpdateQuestion } = setupTwoStages();

    const laterStep = screen.getByTestId("step-expression-1-0");
    await userEvent.click(within(laterStep).getByText("Bar"));
    const input = await getInput();
    await typeFormula(input, "[Foo] * 3");
    await userEvent.dblClick(
      within(screen.getByTestId("step-expression-0-0")).getByText("Foo"),
    );

    expect(
      screen.queryByRole("textbox", { name: "Rename Foo" }),
    ).not.toBeInTheDocument();
    expect(input).toHaveValue("[Foo] * 3");
    expect(onUpdateQuestion).not.toHaveBeenCalled();
  });
});

describe("Notebook > custom column editor > removal across stages", () => {
  it("asks before a filter step removal moves the edited column to another stage", async () => {
    const { onUpdateQuestion } = setup({
      query: Lib.createTestQuery(SAMPLE_PROVIDER, {
        stages: [
          {
            source: { type: "table", id: ORDERS_ID },
            filters: [TOTAL_ABOVE_100],
          },
          { expressions: [{ name: "Doubled", value: doubled("SUBTOTAL") }] },
        ],
      }),
    });
    const laterStep = screen.getByTestId("step-expression-1-0");
    await userEvent.click(within(laterStep).getByText("Doubled"));
    const input = await getInput();
    await typeFormula(input, "[Subtotal] * 3");

    const remove = within(screen.getByTestId("step-filter-0-0")).getByRole(
      "img",
      { name: "Remove step" },
    );
    await userEvent.click(remove);
    await userEvent.click(
      await screen.findByRole("button", { name: "Keep editing" }),
    );
    expect(input).toHaveValue("[Subtotal] * 3");
    expect(onUpdateQuestion).not.toHaveBeenCalled();

    await userEvent.click(remove);
    await userEvent.click(
      await screen.findByRole("button", { name: "Discard changes" }),
    );
    expect(
      await within(getExpressionStep()).findByText("Doubled"),
    ).toBeInTheDocument();
    expect(input).not.toBeInTheDocument();
  });

  it("asks before deleting a summary and the draft in the next stage", async () => {
    const { onUpdateQuestion } = setup({
      query: Lib.createTestQuery(SAMPLE_PROVIDER, {
        stages: [
          {
            source: { type: "table", id: ORDERS_ID },
            aggregations: [{ type: "operator", operator: "count" }],
          },
        ],
      }),
    });
    await userEvent.click(
      checkNotNull(
        screen.getAllByRole("button", { name: "Custom column" }).at(-1),
      ),
    );
    const input = await getInput();
    await typeFormula(input, "[Count] + 1");
    await userEvent.click(
      within(screen.getByTestId("step-summarize-0-0")).getByRole("img", {
        name: "Remove step",
      }),
    );
    await userEvent.click(
      await screen.findByRole("button", { name: "Keep editing" }),
    );
    expect(input).toHaveValue("[Count] + 1");
    expect(onUpdateQuestion).not.toHaveBeenCalled();
  });

  it("should ask before removing a column that a later stage uses, and close the changed editor of that stage on Remove", async () => {
    const { onUpdateQuestion } = setupTwoStages();

    const laterStep = screen.getByTestId("step-expression-1-0");
    await userEvent.click(within(laterStep).getByText("Bar"));
    await typeFormula(await getInput(), "[Foo] * 3");
    await userEvent.click(getRemoveIcon("Foo"));
    const dialog = await screen.findByRole("dialog", { name: "Remove Foo?" });
    expect(
      within(dialog).getByText(UNSAVED_CHANGES_MESSAGE),
    ).toBeInTheDocument();
    await userEvent.click(
      within(dialog).getByRole("button", { name: "Remove" }),
    );

    await waitFor(() => expect(onUpdateQuestion).toHaveBeenCalledTimes(1));
    expect(queryEditor()).not.toBeInTheDocument();
    expect(screen.queryByText(CLOSE_MODAL_TITLE)).not.toBeInTheDocument();
  });

  it("should ask before removing a step that removes the changed column of a later stage, and remove it once after Discard", async () => {
    const { onUpdateQuestion } = setupTwoStages();

    const laterStep = screen.getByTestId("step-expression-1-0");
    await userEvent.click(within(laterStep).getByText("Bar"));
    const input = await getInput();
    await typeFormula(input, "[Foo] * 3");
    const removeStep = within(getExpressionStep()).getByRole("img", {
      name: "Remove step",
    });
    await userEvent.click(removeStep);
    await userEvent.click(
      await screen.findByRole("button", { name: "Keep editing" }),
    );

    expect(input).toHaveValue("[Foo] * 3");
    expect(onUpdateQuestion).not.toHaveBeenCalled();

    await userEvent.click(removeStep);
    await userEvent.click(
      await screen.findByRole("button", { name: "Discard changes" }),
    );

    await waitFor(() => expect(onUpdateQuestion).toHaveBeenCalledTimes(1));
    const [question] = checkNotNull(onUpdateQuestion.mock.lastCall);
    const query = question.query();
    expect(
      Lib.stageIndexes(query).flatMap((stageIndex) =>
        Lib.expressions(query, stageIndex),
      ),
    ).toEqual([]);
    expect(queryEditor()).not.toBeInTheDocument();
  });

  it("should remove a step that keeps the changed column at once, and keep its draft", async () => {
    const { onUpdateQuestion, getExpressionNames } = setup({
      query: Lib.createTestQuery(SAMPLE_PROVIDER, {
        stages: [
          {
            source: { type: "table", id: ORDERS_ID },
            expressions: [{ name: "Doubled", value: doubled("SUBTOTAL") }],
            filters: [
              {
                type: "operator",
                operator: ">",
                args: [
                  { type: "column", name: "TAX" },
                  { type: "literal", value: 1 },
                ],
              },
            ],
          },
        ],
      }),
    });

    const input = await openColumn("Doubled");
    await typeFormula(input, "[Subtotal] * 3");
    await userEvent.click(
      within(screen.getByTestId("step-filter-0-0")).getByRole("img", {
        name: "Remove step",
      }),
    );

    await waitFor(() => expect(onUpdateQuestion).toHaveBeenCalledTimes(1));
    const [question] = checkNotNull(onUpdateQuestion.mock.lastCall);
    expect(Lib.filters(question.query(), 0)).toEqual([]);
    expect(getExpressionNames()).toEqual(["Doubled"]);
    expect(screen.queryByText(CLOSE_MODAL_TITLE)).not.toBeInTheDocument();
    expect(input).toHaveValue("[Subtotal] * 3");
  });
});

describe("Notebook > custom column editor > preview", () => {
  function createValueDataset(expressionName: string, value: string) {
    return createMockDataset({
      data: {
        rows: [[value]],
        cols: [
          createMockColumn({
            name: expressionName,
            display_name: expressionName,
            base_type: "type/Text",
            field_ref: ["expression", expressionName],
            source: "fields",
          }),
        ],
      },
    });
  }

  it("should ignore the rows of an earlier Run that arrive after a later one", async () => {
    let resolveFirstRun: (dataset: Dataset) => void = () => undefined;
    setup({
      getDataset: (requestBody) => {
        if (requestBody.includes("Subtotal + 1")) {
          return new Promise((resolve) => {
            resolveFirstRun = resolve;
          });
        }
        return createValueDataset("Subtotal + 2", "Second run");
      },
    });

    const input = await openNewColumn();
    await typeFormula(input, "[Subtotal] + 1");
    await run();
    await typeFormula(input, "[Subtotal] + 2");
    await run();
    expect(await screen.findByText("Second run")).toBeInTheDocument();

    resolveFirstRun(createValueDataset("Subtotal + 1", "First run"));

    await waitFor(() => expect(getDatasetRequestBodies()).toHaveLength(2));
    expect(screen.getByText("Second run")).toBeInTheDocument();
    expect(screen.queryByText("First run")).not.toBeInTheDocument();
  });
  it("should show the last Run again on Mod+Enter, and run the formula again after the query changes", async () => {
    setup({ query: createOrdersQueryWithExpressions() });

    const input = await openColumn("Tax plus one");
    await typeFormula(input, "50 + 3");
    await run();
    await waitFor(() => expect(getDatasetRequestBodies()).toHaveLength(1));
    expect(getDatasetRequestBodies()[0]).toContain("Double subtotal");

    await userEvent.click(input);
    await userEvent.keyboard("{Control>}{Enter}{/Control}");
    expect(getDatasetRequestBodies()).toHaveLength(1);

    await userEvent.click(
      within(screen.getByTestId("preview-root")).getByRole("img", {
        name: "close icon",
      }),
    );
    await userEvent.click(getRemoveIcon("Double subtotal"));
    await waitFor(() =>
      expect(
        within(getExpressionStep()).queryByText("Double subtotal"),
      ).not.toBeInTheDocument(),
    );
    await userEvent.click(input);
    await userEvent.keyboard("{Control>}{Enter}{/Control}");

    await waitFor(() => expect(getDatasetRequestBodies()).toHaveLength(2));
    expect(getDatasetRequestBodies()[1]).toContain("Tax plus one");
    expect(getDatasetRequestBodies()[1]).not.toContain("Double subtotal");
  });
  it("should keep the preview of a Run when the notebook builds the same query again", async () => {
    setup();

    const input = await openNewColumn();
    await typeFormula(input, "[Subtotal] + 1");
    await run();
    await waitFor(() => expect(getDatasetRequestBodies()).toHaveLength(1));

    await userEvent.click(
      screen.getByRole("button", { name: "Rebuild the query" }),
    );
    await userEvent.click(input);
    await userEvent.keyboard("{Control>}{Enter}{/Control}");

    expect(screen.getByRole("button", { name: "Done" })).toBeInTheDocument();
    expect(screen.getByTestId("preview-root")).toBeInTheDocument();
    expect(getDatasetRequestBodies()).toHaveLength(1);
  });
});

describe("Notebook > custom column editor > in a modal", () => {
  function setupInModal() {
    const onClose = jest.fn<void, []>();
    const result = setup({
      renderHost: (notebook) => (
        <Modal.Root opened onClose={onClose}>
          <Modal.Overlay data-testid="modal-overlay" />
          <Modal.Content>
            <Modal.Header>
              <Modal.Title>Edit question</Modal.Title>
              <Modal.CloseButton aria-label="Close" />
            </Modal.Header>
            <Modal.Body>
              {notebook}
              <Button onClick={onClose}>Close the question</Button>
            </Modal.Body>
          </Modal.Content>
        </Modal.Root>
      ),
    });
    return { ...result, onClose };
  }

  it("should not close the modal on Escape, a backdrop click or its buttons while the draft has changes", async () => {
    const { onClose } = setupInModal();

    const input = await openNewColumn();
    await typeFormula(input, "[Subtotal] + 1");

    await userEvent.keyboard("{Escape}");
    await userEvent.click(
      await screen.findByRole("button", { name: "Keep editing" }),
    );
    await userEvent.click(
      screen.getByRole("button", { name: "Close the question" }),
    );
    await userEvent.click(
      await screen.findByRole("button", { name: "Keep editing" }),
    );
    await userEvent.click(screen.getByRole("button", { name: "Close" }));
    await userEvent.click(
      await screen.findByRole("button", { name: "Keep editing" }),
    );
    await userEvent.click(screen.getByTestId("modal-overlay"));

    expect(onClose).not.toHaveBeenCalled();
    expect(queryEditor()).toBeInTheDocument();
  });

  it("should continue the close after the draft is discarded", async () => {
    const { onClose } = setupInModal();

    const input = await openNewColumn();
    await typeFormula(input, "[Subtotal] + 1");
    await userEvent.click(
      screen.getByRole("button", { name: "Close the question" }),
    );
    await userEvent.click(
      await screen.findByRole("button", { name: "Discard changes" }),
    );

    await waitFor(() => expect(onClose).toHaveBeenCalledTimes(1));
  });
});
