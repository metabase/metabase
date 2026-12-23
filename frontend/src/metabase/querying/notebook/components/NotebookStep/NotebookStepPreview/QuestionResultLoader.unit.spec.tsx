import fetchMock from "fetch-mock";

import { createMockMetadata } from "__support__/metadata";
import {
  setupAdhocQueryEndpoint,
  setupCardQueryEndpoints,
} from "__support__/server-mocks";
import { renderWithProviders, screen, waitFor } from "__support__/ui";
import Question from "metabase-lib/v1/Question";
import {
  createMockCard,
  createMockDataset,
  createMockUnsavedCard,
} from "metabase-types/api/mocks";

import type { QuestionResultLoaderChildrenProps } from "./QuestionResultLoader";
import { QuestionResultLoader } from "./QuestionResultLoader";

describe("QuestionResultLoader", () => {
  it("should load a result given a question", async () => {
    const card = createMockCard({ id: 1 });
    const question = new Question(card, createMockMetadata());
    const dataset = createMockDataset();
    setupCardQueryEndpoints(question.card(), dataset);

    const childrenFn = jest.fn(
      ({ loading, result }: QuestionResultLoaderChildrenProps) => (
        <div data-testid="content">
          {loading ? "loading" : result ? "loaded" : "no result"}
        </div>
      ),
    );

    renderWithProviders(
      <QuestionResultLoader question={question}>
        {childrenFn}
      </QuestionResultLoader>,
    );

    // Initial render should show loading
    expect(screen.getByTestId("content")).toHaveTextContent("loading");

    // Wait for the result to load
    await waitFor(() => {
      expect(screen.getByTestId("content")).toHaveTextContent("loaded");
    });

    // Verify children was called with correct state
    expect(childrenFn).toHaveBeenCalledWith(
      expect.objectContaining({
        loading: false,
        result: expect.objectContaining({ data: dataset.data }),
      }),
    );
  });

  it("sends the edited question id as question-id on an ad-hoc run", async () => {
    const question = new Question(
      createMockUnsavedCard(),
      createMockMetadata(),
    );
    setupAdhocQueryEndpoint(createMockDataset());

    renderWithProviders(
      <QuestionResultLoader question={question} editedQuestionId={5}>
        {({ loading }) => <div>{loading ? "loading" : "done"}</div>}
      </QuestionResultLoader>,
    );

    expect(await screen.findByText("done")).toBeInTheDocument();
    const [call] = fetchMock.callHistory.calls("path:/api/dataset");
    expect(new URL(call.url).searchParams.get("question-id")).toBe("5");
  });
});
