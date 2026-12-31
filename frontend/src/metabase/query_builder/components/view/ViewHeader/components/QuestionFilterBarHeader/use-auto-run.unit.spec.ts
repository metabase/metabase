import { createMockMetadata } from "__support__/metadata";
import {
  createMockQueryBuilderState,
  createMockState,
} from "__support__/state";
import { act, renderHookWithProviders } from "__support__/ui";
import { checkNotNull } from "metabase/utils/types";
import * as Lib from "metabase-lib";
import { createMetadataProvider } from "metabase-lib/test-helpers";
import Question from "metabase-lib/v1/Question";
import type { Dataset } from "metabase-types/api";
import { createMockCard, createMockDataset } from "metabase-types/api/mocks";
import {
  ORDERS_ID,
  createSampleDatabase,
} from "metabase-types/api/mocks/presets";

import { QUERY_COMPLETED, RUN_QUERY } from "../../../../../store/actions";

import { useAutoRun } from "./use-auto-run";

type UpdateQuestion = (question: Question, opts?: { run?: boolean }) => void;

type SetupOpts = {
  isAutoRunEnabled?: boolean;
  result?: Dataset | null;
};

const createMetadata = (isAutoRunEnabled: boolean) =>
  createMockMetadata({
    databases: [createSampleDatabase({ auto_run_queries: isAutoRunEnabled })],
  });

const QUERY = Lib.createTestQuery(
  createMetadataProvider({ metadata: createMetadata(true) }),
  { stages: [{ source: { type: "table", id: ORDERS_ID } }] },
);
const QUERY_1 = Lib.limit(QUERY, -1, 1);
const QUERY_2 = Lib.limit(QUERY, -1, 2);
const QUERY_3 = Lib.limit(QUERY, -1, 3);

const createQueryCompletedAction = (runningTime: number) => ({
  type: QUERY_COMPLETED,
  payload: {
    card: createMockCard(),
    queryResults: [createMockDataset({ running_time: runningTime })],
  },
});

const createRunQueryAction = () => ({
  type: RUN_QUERY,
  payload: { cancelQueryController: new AbortController() },
});

const setup = ({
  isAutoRunEnabled = true,
  result = createMockDataset({ running_time: 500 }),
}: SetupOpts = {}) => {
  const question = Question.create({
    metadata: createMetadata(isAutoRunEnabled),
    dataset_query: Lib.toJsQuery(QUERY),
  });
  const updateQuestion = jest.fn<
    ReturnType<UpdateQuestion>,
    Parameters<UpdateQuestion>
  >();

  const { result: hookResult, store } = renderHookWithProviders(
    () => useAutoRun({ question, updateQuestion }),
    {
      storeInitialState: createMockState({
        qb: createMockQueryBuilderState({
          queryResults: result ? [result] : null,
        }),
      }),
    },
  );

  return { result: hookResult, store, updateQuestion };
};

describe("useAutoRun", () => {
  it("should apply and run a change at once", () => {
    const { result, updateQuestion } = setup();

    act(() => result.current.handleChange(QUERY_1));

    expect(updateQuestion).toHaveBeenCalledTimes(1);
    expect(updateQuestion).toHaveBeenCalledWith(expect.any(Question), {
      run: true,
    });
    const [appliedQuestion] = checkNotNull(updateQuestion.mock.lastCall);
    expect(appliedQuestion.datasetQuery()).toEqual(Lib.toJsQuery(QUERY_1));
  });

  it.each<{ name: string; opts: SetupOpts }>([
    {
      name: "the auto-run setting is off",
      opts: { isAutoRunEnabled: false },
    },
    {
      name: "the last run took 2 seconds or more",
      opts: { result: createMockDataset({ running_time: 2000 }) },
    },
    {
      name: "the last run failed",
      opts: { result: createMockDataset({ running_time: 500, error: "Boom" }) },
    },
    { name: "the question has not run yet", opts: { result: null } },
  ])("should apply without running when $name", ({ opts }) => {
    const { result, updateQuestion } = setup(opts);

    act(() => result.current.handleChange(QUERY_1));

    expect(updateQuestion).toHaveBeenCalledTimes(1);
    expect(updateQuestion).toHaveBeenCalledWith(expect.any(Question), {
      run: false,
    });
  });

  it("should stop and resume auto-run as runs get slow and fast again", () => {
    const { result, store, updateQuestion } = setup();

    act(() => result.current.handleChange(QUERY_1));
    expect(updateQuestion).toHaveBeenLastCalledWith(expect.any(Question), {
      run: true,
    });

    act(() => {
      store.dispatch(createQueryCompletedAction(2000));
    });
    act(() => result.current.handleChange(QUERY_2));
    expect(updateQuestion).toHaveBeenLastCalledWith(expect.any(Question), {
      run: false,
    });

    act(() => {
      store.dispatch(createQueryCompletedAction(500));
    });
    act(() => result.current.handleChange(QUERY_3));
    expect(updateQuestion).toHaveBeenLastCalledWith(expect.any(Question), {
      run: true,
    });
  });

  describe("while a run is in progress", () => {
    beforeEach(() => {
      jest.useFakeTimers();
    });

    afterEach(() => {
      jest.useRealTimers();
    });

    it("should keep running changes during the first 2 seconds", () => {
      const { result, store, updateQuestion } = setup();

      act(() => {
        store.dispatch(createRunQueryAction());
      });
      act(() => jest.advanceTimersByTime(1900));
      act(() => result.current.handleChange(QUERY_1));

      expect(result.current.isSlowRun).toBe(false);
      expect(updateQuestion).toHaveBeenLastCalledWith(expect.any(Question), {
        run: true,
      });
    });

    it("should count the run as slow once it has been going for 2 seconds", () => {
      const { result, store, updateQuestion } = setup();

      act(() => {
        store.dispatch(createRunQueryAction());
      });
      act(() => jest.advanceTimersByTime(2000));
      act(() => result.current.handleChange(QUERY_1));

      expect(result.current.isSlowRun).toBe(true);
      expect(updateQuestion).toHaveBeenLastCalledWith(expect.any(Question), {
        run: false,
      });
    });

    it("should count a new run from its own start", () => {
      const { result, store } = setup();

      act(() => {
        store.dispatch(createRunQueryAction());
      });
      act(() => jest.advanceTimersByTime(2000));
      expect(result.current.isSlowRun).toBe(true);

      act(() => {
        store.dispatch(createQueryCompletedAction(500));
        store.dispatch(createRunQueryAction());
      });
      expect(result.current.isSlowRun).toBe(false);

      act(() => jest.advanceTimersByTime(2000));
      expect(result.current.isSlowRun).toBe(true);
    });
  });

  it.each([
    { runningTime: 500, isSlowRun: false },
    { runningTime: 2000, isSlowRun: true },
  ])(
    "should report isSlowRun=$isSlowRun after a run of $runningTime ms",
    ({ runningTime, isSlowRun }) => {
      const { result } = setup({
        result: createMockDataset({ running_time: runningTime }),
      });

      expect(result.current.isSlowRun).toBe(isSlowRun);
    },
  );
});
