import { screen } from "__support__/ui";
import type Question from "metabase-lib/v1/Question";
import type { Dataset } from "metabase-types/api";
import { createMockColumn, createMockDataset } from "metabase-types/api/mocks";

import {
  LocaleReadyMarker,
  createRequiredFilterQuestions,
  renderWithSdkQuestionContext,
} from "../test-utils";

import { QuestionVisualization } from "./Visualization";

interface SetupOpts {
  question: Question;
  originalQuestion?: Question;
  queryResults?: (Dataset | undefined)[];
  isGuestEmbed?: boolean;
}

function setup({
  question,
  originalQuestion,
  queryResults,
  isGuestEmbed = false,
}: SetupOpts) {
  renderWithSdkQuestionContext(
    <>
      <LocaleReadyMarker />
      <QuestionVisualization />
    </>,
    {
      context: { question, originalQuestion, queryResults },
      isGuestEmbed,
    },
  );
}

describe("QuestionVisualization required filter handling", () => {
  it("shows the required-filter empty state instead of the native-SQL prompt when blocked", async () => {
    const { violatedQuestion } = createRequiredFilterQuestions();
    setup({ question: violatedQuestion });

    expect(
      await screen.findByText(
        "Add a filter on Created At to run this question",
      ),
    ).toBeInTheDocument();
    expect(
      screen.queryByRole("button", { name: "Created At" }),
    ).not.toBeInTheDocument();
    expect(screen.queryByText(/To run your code/)).not.toBeInTheDocument();
    expect(screen.queryByTestId("loading-indicator")).not.toBeInTheDocument();
  });

  it("hides stale results from a previous query when the current question violates a required filter", async () => {
    const { violatedQuestion } = createRequiredFilterQuestions();
    const staleResult = createMockDataset({
      data: {
        cols: [createMockColumn({ name: "STALE_COL", display_name: "Stale" })],
        rows: [["stale-row-value"]],
      },
    });
    setup({
      question: violatedQuestion,
      queryResults: [staleResult],
    });

    expect(
      await screen.findByText(
        "Add a filter on Created At to run this question",
      ),
    ).toBeInTheDocument();
    expect(screen.queryByText("stale-row-value")).not.toBeInTheDocument();
  });

  it("skips the required-filter empty state for guest embeds", async () => {
    const { violatedQuestion } = createRequiredFilterQuestions();
    setup({
      question: violatedQuestion,
      queryResults: [undefined],
      isGuestEmbed: true,
    });

    await screen.findByTestId("locale-ready");
    expect(
      screen.queryByText("Add a filter on Created At to run this question"),
    ).not.toBeInTheDocument();
    expect(screen.getByTestId("query-visualization-root")).toBeInTheDocument();
  });

  it("keeps showing the loader when editing a pre-existing saved question without a required filter", async () => {
    const { preExistingOriginal, preExistingEdited } =
      createRequiredFilterQuestions();
    setup({
      question: preExistingEdited,
      originalQuestion: preExistingOriginal,
      queryResults: undefined,
    });

    await screen.findByTestId("locale-ready");
    expect(screen.getByTestId("loading-indicator")).toBeInTheDocument();
    expect(
      screen.queryByText("Add a filter on Created At to run this question"),
    ).not.toBeInTheDocument();
  });
});
