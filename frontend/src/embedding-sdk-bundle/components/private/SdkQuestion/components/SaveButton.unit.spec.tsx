import userEvent from "@testing-library/user-event";

import { setupCollectionByIdEndpoint } from "__support__/server-mocks";
import { screen, waitFor } from "__support__/ui";
import type Question from "metabase-lib/v1/Question";
import { createMockCollection } from "metabase-types/api/mocks";

import {
  createRequiredFilterQuestions,
  renderWithSdkQuestionContext,
} from "../test-utils";

import { SaveButton, shouldShowSaveButton } from "./SaveButton";

interface SetupOpts {
  question: Question;
  originalQuestion?: Question;
}

function setup({ question, originalQuestion }: SetupOpts) {
  setupCollectionByIdEndpoint({
    collections: [createMockCollection({ id: 1, can_write: true })],
  });

  const onClick = jest.fn<void, []>();
  const { rerenderContext } = renderWithSdkQuestionContext(
    <SaveButton onClick={onClick} />,
    {
      context: {
        question,
        originalQuestion,
        originalId: question.id() ?? "new",
        isSaveEnabled: true,
        targetCollection: 1,
      },
    },
  );

  return { onClick, rerenderContext };
}

describe("shouldShowSaveButton", () => {
  it("returns false when editing the query of a read-only pre-existing saved question without a required filter", () => {
    const { preExistingOriginal, preExistingEdited } =
      createRequiredFilterQuestions();
    expect(
      shouldShowSaveButton({
        question: preExistingEdited,
        originalQuestion: preExistingOriginal.setCard({
          ...preExistingOriginal.card(),
          can_write: false,
        }),
        canWriteToTargetCollection: true,
      }),
    ).toBe(false);
  });
});

describe("SaveButton", () => {
  it("enables saving when the required filter is satisfied and disables it when violated", async () => {
    const { satisfiedQuestion, violatedQuestion } =
      createRequiredFilterQuestions();
    const { onClick, rerenderContext } = setup({
      question: satisfiedQuestion,
    });

    const button = await screen.findByRole("button", { name: "Save" });
    await waitFor(() => expect(button).toBeEnabled());

    await userEvent.click(button);
    expect(onClick).toHaveBeenCalledTimes(1);

    rerenderContext({ question: violatedQuestion });
    expect(button).toBeDisabled();

    await userEvent.click(button);
    expect(onClick).toHaveBeenCalledTimes(1);
  });
});
