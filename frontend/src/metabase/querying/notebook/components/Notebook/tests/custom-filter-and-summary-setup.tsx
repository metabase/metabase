import userEvent from "@testing-library/user-event";
import { type ComponentProps, useState } from "react";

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
  type AiFormulaGenerator,
  AiFormulaGeneratorProvider,
  type AiFormulaRequest,
  type AiFormulaResult,
} from "metabase/querying/components/expressions/AiFormulaGenerator";
import { defer } from "metabase/utils/promise";
import { checkNotNull } from "metabase/utils/types";
import * as Lib from "metabase-lib";
import { SAMPLE_METADATA, SAMPLE_PROVIDER } from "metabase-lib/test-helpers";
import Question from "metabase-lib/v1/Question";
import { createMockCard, createMockDataset } from "metabase-types/api/mocks";
import {
  ORDERS_ID,
  createSampleDatabase,
} from "metabase-types/api/mocks/presets";

import { Notebook } from "../Notebook";

export const CLOSE_MODAL_TITLE = "Keep editing your custom expression?";

export function createQuery() {
  return Lib.createTestQuery(SAMPLE_PROVIDER, {
    stages: [
      {
        source: { type: "table", id: ORDERS_ID },
        filters: [
          {
            type: "operator",
            operator: ">",
            args: [
              { type: "column", name: "QUANTITY" },
              { type: "literal", value: 2 },
            ],
          },
          {
            type: "operator",
            operator: ">",
            args: [
              {
                type: "operator",
                operator: "+",
                args: [
                  { type: "column", name: "SUBTOTAL" },
                  { type: "column", name: "TAX" },
                ],
              },
              { type: "literal", value: 100 },
            ],
          },
        ],
        aggregations: [
          { type: "operator", operator: "count" },
          {
            name: "Average order",
            value: {
              type: "operator",
              operator: "/",
              args: [
                {
                  type: "operator",
                  operator: "sum",
                  args: [{ type: "column", name: "TOTAL" }],
                },
                { type: "operator", operator: "count" },
              ],
            },
          },
          {
            type: "operator",
            operator: "*",
            args: [
              {
                type: "operator",
                operator: "max",
                args: [{ type: "column", name: "TOTAL" }],
              },
              { type: "literal", value: 2 },
            ],
          },
          {
            name: "Total sum",
            value: {
              type: "operator",
              operator: "sum",
              args: [{ type: "column", name: "TOTAL" }],
            },
          },
        ],
        breakouts: [{ type: "column", name: "CREATED_AT", unit: "month" }],
      },
      {
        filters: [
          {
            type: "operator",
            operator: ">",
            args: [
              { type: "column", name: "count" },
              { type: "literal", value: 5 },
            ],
          },
        ],
      },
    ],
  });
}

export function getClauseNames(query: Lib.Query) {
  const getNames = (clauses: Lib.Clause[], stageIndex: number) =>
    clauses.map(
      (clause) => Lib.displayInfo(query, stageIndex, clause).displayName,
    );
  return {
    filters: getNames(Lib.filters(query, 0), 0),
    aggregations: getNames(Lib.aggregations(query, 0), 0),
    breakouts: getNames(Lib.breakouts(query, 0), 0),
    nextStageFilters: getNames(Lib.filters(query, 1), 1),
  };
}

/** Answers requests to AI only when the test calls `answer`, or when the request is aborted. */
function createAiGenerator() {
  const requests: AiFormulaRequest[] = [];
  const respond: ((result: AiFormulaResult) => void)[] = [];
  const generator: AiFormulaGenerator = {
    access: "available",
    generate: (request, signal) => {
      requests.push(request);
      const response = defer<AiFormulaResult>();
      signal.addEventListener("abort", () =>
        response.resolve({ status: "cancelled" }),
      );
      respond.push(response.resolve);
      return response.promise;
    },
  };
  async function answer(result: AiFormulaResult) {
    await act(async () => checkNotNull(respond.at(-1))(result));
  }
  return { generator, requests, answer };
}

export function setup({
  hasAi = false,
  hasSidePanel = false,
  query = createQuery(),
  FilterBarStep,
}: {
  hasAi?: boolean;
  hasSidePanel?: boolean;
  query?: Lib.Query;
  FilterBarStep?: ComponentProps<typeof Notebook>["FilterBarStep"];
} = {}) {
  const ai = createAiGenerator();
  const onUpdateQuestion = jest.fn<void, [Question]>();
  let setHostQuestion: (
    update: (question: Question) => Question,
  ) => void = () => undefined;
  setupDatabasesEndpoints([createSampleDatabase()]);
  setupAdhocQueryEndpoint(() => createMockDataset());
  mockGetBoundingClientRect();

  function StatefulNotebook() {
    const [question, setQuestion] = useState(() =>
      new Question(createMockCard(), SAMPLE_METADATA).setQuery(query),
    );
    setHostQuestion = setQuestion;
    const [sidePanel, setSidePanel] = useState<HTMLDivElement | null>(null);
    return (
      <>
        <Notebook
          FilterBarStep={FilterBarStep}
          sidePanelContainer={sidePanel}
          question={question}
          reportTimezone="UTC"
          isDirty={false}
          isRunnable={false}
          isResultDirty={false}
          hasVisualizeButton={false}
          runQuestionQuery={async () => undefined}
          updateQuestion={async (question) => {
            onUpdateQuestion(question);
            setQuestion(question);
          }}
        />
        {hasSidePanel && <div ref={setSidePanel} />}
      </>
    );
  }

  renderWithProviders(
    hasAi ? (
      <AiFormulaGeneratorProvider generator={ai.generator}>
        <StatefulNotebook />
      </AiFormulaGeneratorProvider>
    ) : (
      <StatefulNotebook />
    ),
  );

  function getUpdatedQuery() {
    const [question] = checkNotNull(onUpdateQuestion.mock.lastCall);
    return question.query();
  }

  /** Changes the query from outside the notebook, as another view of the question can. */
  function changeHostQuery(change: (query: Lib.Query) => Lib.Query) {
    act(() =>
      setHostQuestion((question) =>
        question.setQuery(change(question.query())),
      ),
    );
  }

  return {
    query,
    onUpdateQuestion,
    getUpdatedQuery,
    changeHostQuery,
    aiRequests: ai.requests,
    answerAi: ai.answer,
  };
}

export function getFilterStep() {
  return screen.getByTestId("step-filter-0-0");
}

export function getSummarizeStep() {
  return screen.getByTestId("step-summarize-0-0");
}

export function queryEditor() {
  return screen.queryByTestId("expression-editor");
}

export async function openClause(step: HTMLElement, name: string) {
  await userEvent.click(within(step).getByText(name));
  const input = await screen.findByTestId("custom-expression-query-editor");
  await waitFor(() => expect(input).not.toHaveValue(""));
  return input;
}

export async function openNewClause(step: HTMLElement) {
  await userEvent.click(within(step).getAllByLabelText("add icon")[0]);
  await userEvent.click(await screen.findByText("Custom Expression"));
  return screen.findByTestId("custom-expression-query-editor");
}

export async function typeFormula(input: HTMLElement, formula: string) {
  await userEvent.clear(input);
  await userEvent.click(input);
  await userEvent.paste(formula);
}

export async function run() {
  await userEvent.click(screen.getByRole("button", { name: "Run" }));
  return screen.findByRole("button", { name: "Done" });
}

export async function askAi(prompt: string) {
  const input = await screen.findByRole("textbox", { name: "Prompt for AI" });
  await userEvent.type(input, prompt);
  await userEvent.click(screen.getByRole("button", { name: "Run" }));
}
