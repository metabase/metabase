import { useReducer, useRef, useState } from "react";
import { useAsyncFn, useUnmount } from "react-use";

import type { SdkComponentPerformance } from "embedding-sdk-bundle/analytics/sdk-first-component-performance/event";
import { useSdkComponentPerformance } from "embedding-sdk-bundle/analytics/sdk-first-component-performance/react";
import {
  loadQuestionSdk,
  runQuestionOnNavigateSdk,
  runQuestionQueryForComponent,
  updateQuestionSdk,
} from "embedding-sdk-bundle/lib/sdk-question";
import { useSdkDispatch, useSdkSelector } from "embedding-sdk-bundle/store";
import { setError } from "embedding-sdk-bundle/store/reducer";
import { getIsGuestEmbed } from "embedding-sdk-bundle/store/selectors";
import type {
  LoadSdkQuestionParams,
  NavigateToNewCardParams,
  SdkQuestionState,
  SqlParameterValues,
} from "embedding-sdk-bundle/types/question";
import { isStaticEmbeddingEntityLoadingError } from "metabase/utils/errors/is-static-embedding-entity-loading-error";
import type { StaticEmbeddingEntityError } from "metabase/utils/errors/types";
import type Question from "metabase-lib/v1/Question";
import type {
  ParameterValuesMap,
  QueryVisualizationDisplayType,
} from "metabase-types/api";
import type { EntityToken } from "metabase-types/api/entity";

type LoadQuestionResult = Promise<
  SdkQuestionState & { originalQuestion?: Question }
>;

export interface LoadQuestionHookResult {
  question?: Question;
  originalQuestion?: Question;
  parameterValues?: ParameterValuesMap;

  queryResults?: any[];

  isQuestionLoading: boolean;
  isQueryRunning: boolean;

  queryQuestion(options?: {
    ignoreCache?: boolean;
  }): Promise<Question | undefined>;

  loadAndQueryQuestion(): LoadQuestionResult;

  updateQuestion(
    question: Question,
    options?: { run?: boolean },
  ): Promise<void>;
  updateParameterValues(parameterValues: ParameterValuesMap): Promise<void>;

  /**
   * Replaces both the question and originalQuestion object directly.
   * Unlike updateQuestion, this does not turn the question into an ad-hoc question.
   */
  replaceQuestion(question: Question): void;

  renameQuestion(renamedCard: RenamedCard): void;

  navigateToNewCard:
    | ((params: NavigateToNewCardParams) => Promise<void>)
    | null;
}

type RenamedCard = { id: number; name: string };

type QuestionState = SdkQuestionState & { renamedCard?: RenamedCard };

type UseLoadQuestionParams = LoadSdkQuestionParams & {
  isGuestEmbed: boolean;
  token: EntityToken | null | undefined;
  initialVisualization?: QueryVisualizationDisplayType;
};

export function useLoadQuestion({
  questionId,
  token,
  options,
  // Passed when navigating from `InteractiveDashboard` or `EditableDashboard`
  deserializedCard,
  initialSqlParameters,
  targetDashboardId,
  initialVisualization,
}: UseLoadQuestionParams): LoadQuestionHookResult {
  const dispatch = useSdkDispatch();

  // Keep track of the latest question and query results.
  // They can be updated from the below actions.
  const [questionState, mergeQuestionState] = useReducer(questionReducer, {});
  const { question, originalQuestion, queryResults, parameterValues } =
    questionState;

  const isGuestEmbed = useSdkSelector(getIsGuestEmbed);
  const componentPerformance = useSdkComponentPerformance();

  /**
   * Token change isn't an indicator to re-run the query. When users are refreshing
   * the guest embeds token, the token will change, but not questionId. So we can
   * rely on questionId that will change the loadAndQueryQuestion value and trigger
   * the query again.
   *
   * As a reference, dashboards don't use this approach. It detects if the
   * dashboardId has changed before triggering the query. So, the idea is quite similar.
   */
  const tokenRef = useRef(token);
  tokenRef.current = token;

  const controllerRef = useRef<AbortController>(undefined);

  function nextSignal() {
    // Cancel the previous query when a new one is started.
    controllerRef.current?.abort();
    controllerRef.current = new AbortController();

    return controllerRef.current.signal;
  }

  // Cancel the running query when the component unmounts.
  useUnmount(() => {
    controllerRef.current?.abort();
  });

  // Avoid re-running the query if the parameters haven't changed.
  const sqlParameterKey = getParameterDependencyKey(initialSqlParameters);

  const shouldLoadQuestion = questionId != null || deserializedCard != null;
  const [isLoadInFlight, setIsLoadInFlight] = useState(shouldLoadQuestion);

  const isQuestionLoading = isLoadInFlight || !shouldLoadQuestion;

  const [, loadAndQueryQuestion] = useAsyncFn(async () => {
    if (!shouldLoadQuestion) {
      return {};
    }

    setIsLoadInFlight(true);

    const questionState = await dispatch(
      loadQuestionSdk({
        options,
        deserializedCard,
        questionId,
        token: tokenRef.current,
        initialSqlParameters,
        targetDashboardId,
      }),
    ).catch((error: unknown) => {
      if (isStaticEmbeddingEntityLoadingError(error, { isGuestEmbed })) {
        showGuestEmbedError(error);
      }
      clearQuestion();
      return null;
    });

    if (!questionState) {
      return {};
    }

    // A fresh load has the name from the server
    mergeQuestionState({ ...questionState, renamedCard: undefined });
    componentPerformance?.recordMark("metadata_end");

    try {
      const results = await runQuestionQueryForComponent({
        question: questionState.question,
        isGuestEmbed,
        token: tokenRef.current,
        originalQuestion: questionState.originalQuestion,
        parameterValues: questionState.parameterValues,
        signal: nextSignal(),
        dispatch,
        initialVisualization,
        onQueryStart: () => componentPerformance?.recordMark("query_start"),
        onQueryEnd: (result) =>
          finishSdkComponentPerformanceAtQueryEnd(componentPerformance, result),
      });

      const queryError = results.queryResults?.[0]?.error;

      if (isStaticEmbeddingEntityLoadingError(queryError, { isGuestEmbed })) {
        showGuestEmbedError(queryError);
        clearQuestion();
        return {};
      }

      if (queryError) {
        finishSdkComponentPerformanceAtQueryEnd(componentPerformance, {
          error: queryError,
        });
      }

      mergeQuestionState(results);

      setIsLoadInFlight(false);
      return { ...results, originalQuestion };
    } catch {
      // Ignore cancelled requests (e.g. when the component unmounts, or when a
      // controlled `sqlParameters` push cancels the in-flight query via the
      // shared `controllerRef`). React simulates unmounting on strict mode,
      // therefore the aborted query would be shown as an error without this.
      setIsLoadInFlight(false);
      return {};
    }

    function showGuestEmbedError(error: StaticEmbeddingEntityError) {
      dispatch(
        setError({
          status: error.status,
          message: error.data,
        }),
      );
    }

    function clearQuestion() {
      setIsLoadInFlight(false);
      mergeQuestionState({
        question: undefined,
        originalQuestion: undefined,
        queryResults: undefined,
        parameterValues: undefined,
      });
    }
  }, [
    dispatch,
    options,
    deserializedCard,
    isGuestEmbed,
    sqlParameterKey,
    questionId,
    targetDashboardId,
    initialVisualization,
    componentPerformance,
  ]);

  const [runQuestionState, queryQuestion] = useAsyncFn(
    async (options?: { ignoreCache?: boolean }) => {
      if (!question) {
        return;
      }

      try {
        const state = await runQuestionQueryForComponent({
          question,
          isGuestEmbed,
          token,
          originalQuestion,
          parameterValues,
          signal: nextSignal(),
          dispatch,
          ignoreCache: options?.ignoreCache,
        });

        mergeQuestionState(state);

        return state.question;
      } catch {
        // The query was cancelled, so there is no finished run to report.
        return;
      }
    },
    [
      dispatch,
      question,
      isGuestEmbed,
      token,
      originalQuestion,
      parameterValues,
    ],
  );

  const [updateQuestionState, updateQuestion] = useAsyncFn(
    async (nextQuestion: Question, options: { run?: boolean }) => {
      const { run = false } = options ?? {};

      if (!question) {
        return;
      }

      const state = await dispatch(
        updateQuestionSdk({
          nextQuestion,
          previousQuestion: question,
          originalQuestion,
          nextParameterValues: parameterValues ?? {},
          signal: nextSignal(),
          optimisticUpdateQuestion: (question) =>
            mergeQuestionState({ question }),
          shouldRunQueryOnQuestionChange: run,
          shouldStartAdHocQuestion: true,
          isGuestEmbed,
          token,
        }),
      );

      mergeQuestionState(state);
    },
    [
      dispatch,
      question,
      originalQuestion,
      parameterValues,
      isGuestEmbed,
      token,
    ],
  );

  const [updateParameterValuesState, updateParameterValues] = useAsyncFn(
    async (nextParameterValues: ParameterValuesMap) => {
      if (!question) {
        return;
      }

      mergeQuestionState({
        parameterValues: nextParameterValues,
      });

      const state = await dispatch(
        updateQuestionSdk({
          nextQuestion: question,
          previousQuestion: question,
          originalQuestion,
          nextParameterValues,
          signal: nextSignal(),
          optimisticUpdateQuestion: (question) =>
            mergeQuestionState({ question }),
          shouldRunQueryOnQuestionChange: true,
          shouldStartAdHocQuestion: false,
          isGuestEmbed,
          token,
        }),
      );

      mergeQuestionState(state);
    },
    [
      dispatch,
      question,
      originalQuestion,
      parameterValues,
      isGuestEmbed,
      token,
    ],
  );

  const [navigateToNewCardState, navigateToNewCard] = useAsyncFn(
    async (params: NavigateToNewCardParams) => {
      const state = await dispatch(
        runQuestionOnNavigateSdk({
          ...params,
          isGuestEmbed,
          token,
          originalQuestion,
          parameterValues,
          signal: nextSignal(),
          onQuestionChange: (question) => mergeQuestionState({ question }),
          onClearQueryResults: () =>
            mergeQuestionState({ queryResults: [null] }),
        }),
      );
      if (!state) {
        return;
      }

      mergeQuestionState(state);
    },
    [dispatch, originalQuestion, isGuestEmbed, token, parameterValues],
  );

  const isQueryRunning =
    runQuestionState.loading ||
    updateQuestionState.loading ||
    updateParameterValuesState.loading ||
    navigateToNewCardState.loading;

  const replaceQuestion = (question: Question) =>
    mergeQuestionState({ question, originalQuestion: question });

  const renameQuestion = (renamedCard: RenamedCard) =>
    mergeQuestionState({ renamedCard });

  return {
    question,
    originalQuestion,
    parameterValues,

    queryResults,

    isQuestionLoading,
    isQueryRunning,

    queryQuestion,
    replaceQuestion,
    renameQuestion,
    loadAndQueryQuestion,
    updateQuestion,
    updateParameterValues,
    navigateToNewCard,
  };
}

// The query end is the last mark of the performance event, so we send the event there
function finishSdkComponentPerformanceAtQueryEnd(
  componentPerformance: SdkComponentPerformance | null,
  result: { error?: unknown },
) {
  componentPerformance?.recordMark("query_end");
  componentPerformance?.finish(
    result.error != null
      ? { result: "failure", error: "query" }
      : { result: "success" },
  );
}

// A query that started before a rename returns the question with the old name
const questionReducer = (state: QuestionState, next: QuestionState) => {
  const merged = { ...state, ...next };
  const { renamedCard } = merged;

  const applyRename = (question?: Question) =>
    renamedCard &&
    question?.id() === renamedCard.id &&
    question.displayName() !== renamedCard.name
      ? question.setDisplayName(renamedCard.name)
      : question;

  return {
    ...merged,
    question: applyRename(merged.question),
    originalQuestion: applyRename(merged.originalQuestion),
  };
};

export const getParameterDependencyKey = (
  parameters?: SqlParameterValues,
): string =>
  Object.entries(parameters ?? {})
    .sort(([keyA], [keyB]) => keyA.localeCompare(keyB))
    .map(([key, value]) => `${key}=${value}`)
    .join(":");
