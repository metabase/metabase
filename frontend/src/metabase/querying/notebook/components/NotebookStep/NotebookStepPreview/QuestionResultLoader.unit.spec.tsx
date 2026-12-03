import { createMockMetadata } from "__support__/metadata";
import { setupCardQueryEndpoints } from "__support__/server-mocks";
import { act, renderWithProviders, screen, waitFor } from "__support__/ui";
import { defer } from "metabase/utils/promise";
import Question from "metabase-lib/v1/Question";
import type { Dataset } from "metabase-types/api";
import { createMockCard, createMockDataset } from "metabase-types/api/mocks";

import type { QuestionResultLoaderChildrenProps } from "./QuestionResultLoader";
import { QuestionResultLoader } from "./QuestionResultLoader";

describe("QuestionResultLoader", () => {
  it("keeps the latest question result when an earlier request finishes last", async () => {
    const firstCard = createMockCard({ id: 1 });
    const secondCard = createMockCard({ id: 2 });
    const firstQuestion = new Question(firstCard, createMockMetadata());
    const secondQuestion = new Question(secondCard, createMockMetadata());
    const firstResult = defer<Dataset>();

    setupCardQueryEndpoints(firstCard, firstResult.promise);
    setupCardQueryEndpoints(
      secondCard,
      createMockDataset({ data: { rows: [["Latest result"]], cols: [] } }),
    );

    function showResult({ result }: QuestionResultLoaderChildrenProps) {
      const value = result?.data.rows[0]?.[0];
      return (
        <div>{typeof value === "string" ? value : "Waiting for results"}</div>
      );
    }

    const { rerender } = renderWithProviders(
      <QuestionResultLoader question={firstQuestion}>
        {showResult}
      </QuestionResultLoader>,
    );
    expect(screen.getByText("Waiting for results")).toBeInTheDocument();

    rerender(
      <QuestionResultLoader question={secondQuestion}>
        {showResult}
      </QuestionResultLoader>,
    );
    expect(await screen.findByText("Latest result")).toBeInTheDocument();

    await act(async () => {
      firstResult.resolve(
        createMockDataset({ data: { rows: [["Old result"]], cols: [] } }),
      );
    });

    expect(screen.getByText("Latest result")).toBeInTheDocument();
    expect(screen.queryByText("Old result")).not.toBeInTheDocument();
  });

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
});
