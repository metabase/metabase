import { type ComponentProps, useState } from "react";

import {
  act,
  mockGetBoundingClientRect,
  renderWithProviders,
  screen,
  within,
} from "__support__/ui";
import type * as Lib from "metabase-lib";
import { SAMPLE_METADATA } from "metabase-lib/test-helpers";
import Question from "metabase-lib/v1/Question";
import { createMockCard } from "metabase-types/api/mocks";

import { Notebook } from "../Notebook";

type RenderPreviewNotebookOpts = {
  query: Lib.Query;
  metadata?: Lib.JsMetadata;
  FilterBarStep?: ComponentProps<typeof Notebook>["FilterBarStep"];
};

/** Renders the notebook of a question that takes its updates. Set up the endpoints first. */
export function renderPreviewNotebook({
  query,
  metadata = SAMPLE_METADATA,
  FilterBarStep,
}: RenderPreviewNotebookOpts) {
  const updateQuestion = jest.fn<void, [Question]>();
  let setHostQuestion: (
    update: (question: Question) => Question,
  ) => void = () => undefined;
  // the grid renders only the rows that fit its viewport
  mockGetBoundingClientRect({ height: 1000 });

  function StatefulNotebook() {
    const [question, setQuestion] = useState(() =>
      new Question(createMockCard(), metadata).setQuery(query),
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
          updateQuestion(question);
          setQuestion(question);
        }}
        FilterBarStep={FilterBarStep}
      />
    );
  }

  const { store } = renderWithProviders(<StatefulNotebook />);

  /** Changes the query from outside the notebook, as another view of the question can. */
  function changeHostQuery(change: (query: Lib.Query) => Lib.Query) {
    act(() =>
      setHostQuestion((question) =>
        question.setQuery(change(question.query())),
      ),
    );
  }

  return { store, updateQuestion, changeHostQuery };
}

export async function getPreviewHeaders() {
  const table = await screen.findByRole("grid", { name: "Preview" });
  return within(table)
    .getAllByTestId("header-cell")
    .map((cell) => cell.textContent);
}

export function getPreviewBodyRows() {
  const table = screen.getByTestId("custom-column-preview-table");
  return within(table).getAllByRole("row").slice(1);
}

export function getPreviewRows() {
  return getPreviewBodyRows().map((row) =>
    within(row)
      .getAllByTestId("cell-data")
      .map((cell) => cell.textContent),
  );
}
