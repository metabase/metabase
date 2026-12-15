import userEvent from "@testing-library/user-event";
import { useState } from "react";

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

export function setup() {
  const query = createQuery();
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
    return (
      <Notebook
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
    );
  }

  renderWithProviders(<StatefulNotebook />);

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

  return { query, onUpdateQuestion, getUpdatedQuery, changeHostQuery };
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

export async function typeFormula(input: HTMLElement, formula: string) {
  await userEvent.clear(input);
  await userEvent.click(input);
  await userEvent.paste(formula);
}

export async function run() {
  await userEvent.click(screen.getByRole("button", { name: "Run" }));
  return screen.findByRole("button", { name: "Done" });
}
