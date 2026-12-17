import { createMockMetadata } from "__support__/metadata";
import { runQuestionQuery } from "metabase/querying/run-query";
import * as Lib from "metabase-lib";
import { DEFAULT_TEST_QUERY, SAMPLE_PROVIDER } from "metabase-lib/test-helpers";
import Question from "metabase-lib/v1/Question";
import { createMockCard, createMockDataset } from "metabase-types/api/mocks";
import { createSampleDatabase } from "metabase-types/api/mocks/presets";

import { runQuestionQueryForComponent } from "./run-question-query";

jest.mock("metabase/querying/run-query", () => ({
  runQuestionQuery: jest.fn(),
}));

const TEST_DATASET = createMockDataset();

const setup = () => {
  jest.mocked(runQuestionQuery).mockResolvedValue([TEST_DATASET]);

  const question = new Question(
    createMockCard({
      dataset_query: Lib.createTestJsQuery(SAMPLE_PROVIDER, DEFAULT_TEST_QUERY),
    }),
    createMockMetadata({ databases: [createSampleDatabase()] }),
  );
  const onQueryEnd = jest.fn<void, [unknown]>();

  return { question, onQueryEnd };
};

describe("runQuestionQueryForComponent", () => {
  afterEach(() => {
    jest.restoreAllMocks();
  });

  it("calls onQueryEnd once when the runner throws after the query resolved", async () => {
    const { question, onQueryEnd } = setup();
    const error = new Error("display reset failed");
    jest
      .spyOn(Question.prototype, "maybeResetDisplay")
      .mockImplementation(() => {
        throw error;
      });

    const state = await runQuestionQueryForComponent({
      question,
      isGuestEmbed: false,
      token: null,
      dispatch: jest.fn(),
      onQueryEnd,
    });

    expect(state.queryResults).toEqual([{ error }]);
    expect(onQueryEnd).toHaveBeenCalledTimes(1);
    expect(onQueryEnd).toHaveBeenCalledWith(TEST_DATASET);
  });
});
