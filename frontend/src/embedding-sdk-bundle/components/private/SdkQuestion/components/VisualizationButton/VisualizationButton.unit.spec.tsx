import userEvent from "@testing-library/user-event";

import { screen } from "__support__/ui";
import type Question from "metabase-lib/v1/Question";

import {
  createRequiredFilterQuestions,
  renderWithSdkQuestionContext,
} from "../../test-utils";

import { VisualizationButton } from "./VisualizationButton";

interface SetupOpts {
  question: Question;
  originalQuestion?: Question;
}

function setup({ question, originalQuestion }: SetupOpts) {
  const queryQuestion = jest.fn<
    Promise<Question | undefined>,
    [{ ignoreCache?: boolean }?]
  >(async () => question);

  renderWithSdkQuestionContext(<VisualizationButton />, {
    context: {
      question,
      originalQuestion,
      queryQuestion,
      originalId: question.id() ?? "new",
    },
  });

  return { queryQuestion };
}

describe("VisualizationButton", () => {
  it("does not render when the question has a required-filter violation", () => {
    const { violatedQuestion } = createRequiredFilterQuestions();
    setup({ question: violatedQuestion });

    expect(
      screen.queryByRole("button", { name: "Visualize" }),
    ).not.toBeInTheDocument();
  });

  it("renders and runs the query when the required filter is satisfied", async () => {
    const { satisfiedQuestion } = createRequiredFilterQuestions();
    const { queryQuestion } = setup({ question: satisfiedQuestion });

    const button = screen.getByRole("button", { name: "Visualize" });
    await userEvent.click(button);

    expect(queryQuestion).toHaveBeenCalledTimes(1);
  });

  it("renders when editing a pre-existing saved question without a required filter", () => {
    const { preExistingOriginal, preExistingEdited } =
      createRequiredFilterQuestions();
    setup({
      question: preExistingEdited,
      originalQuestion: preExistingOriginal,
    });

    expect(
      screen.getByRole("button", { name: "Visualize" }),
    ).toBeInTheDocument();
  });
});
