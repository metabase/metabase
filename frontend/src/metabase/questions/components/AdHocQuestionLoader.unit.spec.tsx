import userEvent from "@testing-library/user-event";
import { Suspense, startTransition, useEffect, useState } from "react";

import { act, render, screen } from "__support__/ui";
import { delay } from "__support__/utils";
import * as Card from "metabase/common/utils/card";
import { defer } from "metabase/utils/promise";
import * as Lib from "metabase-lib";
import {
  DEFAULT_TEST_QUERY,
  SAMPLE_METADATA,
  SAMPLE_PROVIDER,
} from "metabase-lib/test-helpers";
import Question from "metabase-lib/v1/Question";
import type { UnsavedCard } from "metabase-types/api";

import { AdHocQuestionLoaderView } from "./AdHocQuestionLoader";

const getQuestionHash = (question: Question) => {
  return Card.serializeCardForUrl(question.card(), {
    includeDisplayIsLocked: true,
  });
};

const buildQuestion = (card: UnsavedCard) =>
  new Question(card, SAMPLE_METADATA);

describe("AdHocQuestionLoader", () => {
  let loadMetadataSpy: jest.Mock;
  let mockChild: jest.Mock;

  beforeEach(() => {
    jest.resetAllMocks();
    mockChild = jest.fn().mockReturnValue(<div />);
    loadMetadataSpy = jest.fn();
  });

  it("publishes loaded metadata through the visible question builder while a preview is suspended", async () => {
    const query = Lib.createTestQuery(SAMPLE_PROVIDER, DEFAULT_TEST_QUERY);
    const questionHash = getQuestionHash(
      Question.create({ metadata: SAMPLE_METADATA }).setQuery(query),
    );
    const metadata = defer<void>();
    const preview = defer<void>();
    const loadMetadataForCard = () => metadata.promise;
    const onQuestionLoaded = jest.fn<void, [string]>();
    const buildVisibleQuestion = (card: UnsavedCard) =>
      new Question({ ...card, name: "Visible question" }, SAMPLE_METADATA);
    const buildPreviewQuestion = (card: UnsavedCard) =>
      new Question({ ...card, name: "Preview question" }, SAMPLE_METADATA);

    function Preview(): never {
      throw preview.promise;
    }

    function LoadedQuestion({ question }: { question: Question }) {
      const name = question.displayName() ?? "";
      useEffect(() => onQuestionLoaded(name), [name]);
      return <div>{name}</div>;
    }

    function Harness() {
      const [withPreview, setWithPreview] = useState(false);
      return (
        <>
          <button onClick={() => startTransition(() => setWithPreview(true))}>
            Preview metadata
          </button>
          <Suspense fallback={<div>Preview loading</div>}>
            <AdHocQuestionLoaderView
              questionHash={questionHash}
              buildQuestion={
                withPreview ? buildPreviewQuestion : buildVisibleQuestion
              }
              loadMetadataForCard={loadMetadataForCard}
            >
              {({ question }) =>
                question ? (
                  <LoadedQuestion question={question} />
                ) : (
                  <div>Question loading</div>
                )
              }
            </AdHocQuestionLoaderView>
            {withPreview && <Preview />}
          </Suspense>
        </>
      );
    }

    render(<Harness />);
    expect(screen.getByText("Question loading")).toBeVisible();
    await userEvent.click(
      screen.getByRole("button", { name: "Preview metadata" }),
    );
    await act(async () => metadata.resolve());
    expect(await screen.findByText("Visible question")).toBeVisible();
    expect(onQuestionLoaded).toHaveBeenCalledWith("Visible question");
    expect(onQuestionLoaded).not.toHaveBeenCalledWith("Preview question");
  });

  it("should load a question given a questionHash", async () => {
    const q = Question.create({ metadata: SAMPLE_METADATA }).setQuery(
      Lib.createTestQuery(SAMPLE_PROVIDER, DEFAULT_TEST_QUERY),
    );

    render(
      <AdHocQuestionLoaderView
        questionHash={getQuestionHash(q)}
        buildQuestion={buildQuestion}
        loadMetadataForCard={loadMetadataSpy}
      >
        {mockChild}
      </AdHocQuestionLoaderView>,
    );
    expect(mockChild.mock.calls[0][0].loading).toEqual(true);
    expect(mockChild.mock.calls[0][0].error).toEqual(null);

    await delay(0);

    const calls = mockChild.mock.calls;
    const { question, loading, error } = calls[calls.length - 1][0];
    expect(Lib.areQueriesEqual(question.datasetQuery(), q.datasetQuery())).toBe(
      true,
    );
    expect(loading).toEqual(false);
    expect(error).toEqual(null);
  });

  it("should call loadMetadataForCard when question hash changes", async () => {
    const q = Question.create({ metadata: SAMPLE_METADATA }).setQuery(
      Lib.createTestQuery(SAMPLE_PROVIDER, DEFAULT_TEST_QUERY),
    );
    const questionHash = getQuestionHash(q);

    // Create a different valid question with a different limit
    const q2 = Question.create({ metadata: SAMPLE_METADATA })
      .setQuery(Lib.createTestQuery(SAMPLE_PROVIDER, DEFAULT_TEST_QUERY))
      .updateSettings({ "table.pivot": true });
    const newQuestionHash = getQuestionHash(q2);

    const deserializeCardSpy = jest.spyOn(Card, "deserializeCardFromUrl");

    const { rerender } = render(
      <AdHocQuestionLoaderView
        questionHash={questionHash}
        buildQuestion={buildQuestion}
        loadMetadataForCard={loadMetadataSpy}
      >
        {mockChild}
      </AdHocQuestionLoaderView>,
    );

    // Initial load
    await delay(0);
    expect(loadMetadataSpy).toHaveBeenCalledTimes(1);
    expect(deserializeCardSpy).toHaveBeenCalledWith(questionHash);

    // Rerender with different hash
    rerender(
      <AdHocQuestionLoaderView
        questionHash={newQuestionHash}
        buildQuestion={buildQuestion}
        loadMetadataForCard={loadMetadataSpy}
      >
        {mockChild}
      </AdHocQuestionLoaderView>,
    );

    await delay(0);

    // Should have called loadMetadataForCard again with the new card
    expect(loadMetadataSpy).toHaveBeenCalledTimes(2);
    expect(deserializeCardSpy).toHaveBeenCalledWith(newQuestionHash);
  });

  it("should show loading state while question is being loaded", async () => {
    const q = Question.create({ metadata: SAMPLE_METADATA }).setQuery(
      Lib.createTestQuery(SAMPLE_PROVIDER, DEFAULT_TEST_QUERY),
    );
    const questionHash = getQuestionHash(q);

    // Make loadMetadataForCard hang so we can observe loading state
    let resolveLoad: () => void;
    loadMetadataSpy.mockImplementation(
      () =>
        new Promise<void>((resolve) => {
          resolveLoad = resolve;
        }),
    );

    render(
      <AdHocQuestionLoaderView
        questionHash={questionHash}
        buildQuestion={buildQuestion}
        loadMetadataForCard={loadMetadataSpy}
      >
        {mockChild}
      </AdHocQuestionLoaderView>,
    );

    // Initially loading
    expect(mockChild.mock.calls[0][0].loading).toEqual(true);

    await delay(0);

    // Still loading because promise hasn't resolved
    let lastCall = mockChild.mock.calls[mockChild.mock.calls.length - 1][0];
    expect(lastCall.loading).toEqual(true);

    // Resolve the load
    resolveLoad!();
    await delay(0);

    // Now loading should be false
    lastCall = mockChild.mock.calls[mockChild.mock.calls.length - 1][0];
    expect(lastCall.loading).toEqual(false);
  });
});
