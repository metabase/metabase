import type { ReactElement } from "react";

import { EmbeddingSdkMode } from "embedding-sdk-bundle/lib/modes/EmbeddingSdkMode";
import { getEmbeddingMode } from "embedding-sdk-bundle/lib/modes/getEmbeddingMode";
import { renderWithSDKProviders } from "embedding-sdk-bundle/test/__support__/ui";
import { createMockSdkConfig } from "embedding-sdk-bundle/test/mocks/config";
import {
  createMockLoginStatusState,
  createMockSdkState,
} from "embedding-sdk-bundle/test/mocks/state";
import { setupSdkState } from "embedding-sdk-bundle/test/server-mocks/sdk-init";
import { useLocale } from "metabase/common/hooks/use-locale";
import {
  BEFORE_RULE,
  createRequiredFilterFixture,
} from "metabase/querying/required-filter/test-utils";
import * as Lib from "metabase-lib";
import Question from "metabase-lib/v1/Question";
import type { ParameterValuesMap } from "metabase-types/api";
import { createMockCard } from "metabase-types/api/mocks";

import { SdkQuestionContext, type SdkQuestionContextType } from "./context";

export function LocaleReadyMarker() {
  const { isLocaleLoading } = useLocale();
  return isLocaleLoading ? null : <div data-testid="locale-ready" />;
}

export function createRequiredFilterQuestions() {
  const { database, metadata, tableQuery, defaultedQuery } =
    createRequiredFilterFixture();

  const violatedQuestion = new Question(
    createMockCard({
      id: undefined,
      dataset_query: Lib.toJsQuery(tableQuery),
    }),
    metadata,
  );

  const satisfiedQuestion = new Question(
    createMockCard({
      id: undefined,
      dataset_query: Lib.toJsQuery(defaultedQuery),
    }),
    metadata,
  );

  const preExistingOriginal = new Question(
    createMockCard({
      id: 42,
      created_at: BEFORE_RULE,
      dataset_query: Lib.toJsQuery(tableQuery),
    }),
    metadata,
  );

  const preExistingEdited = preExistingOriginal.setQuery(
    Lib.limit(tableQuery, 0, 10),
  );

  return {
    database,
    violatedQuestion,
    satisfiedQuestion,
    preExistingOriginal,
    preExistingEdited,
  };
}

export function createMockSdkQuestionContext(
  overrides: Partial<SdkQuestionContextType> = {},
): SdkQuestionContextType {
  const updateQuestion = jest.fn<Promise<void>, [Question, { run?: boolean }?]>(
    async () => undefined,
  );

  return {
    question: undefined,
    originalQuestion: undefined,
    parameterValues: {},
    queryResults: undefined,
    isQuestionLoading: false,
    isQueryRunning: false,
    queryQuestion: jest.fn<
      Promise<Question | undefined>,
      [{ ignoreCache?: boolean }?]
    >(async () => overrides.question),
    updateQuestion,
    updateAndNormalizeQuestion: updateQuestion,
    updateParameterValues: jest.fn<Promise<void>, [ParameterValuesMap]>(
      async () => undefined,
    ),
    replaceQuestion: jest.fn<void, [Question]>(),
    navigateToNewCard: null,
    plugins: null,
    mode: getEmbeddingMode({ queryMode: EmbeddingSdkMode }),
    originalId: overrides.question?.id() ?? null,
    token: null,
    lastVisibleStageIndex: 0,
    resetQuestion: jest.fn<void, []>(),
    onReset: jest.fn<void, []>(),
    onCreate: jest.fn<Promise<Question>, [Question]>(
      async (nextQuestion) => nextQuestion,
    ),
    onSave: jest.fn<Promise<void>, [Question]>(async () => undefined),
    ...overrides,
  };
}

interface RenderWithSdkQuestionContextOpts {
  context?: Partial<SdkQuestionContextType>;
  isGuestEmbed?: boolean;
}

export function renderWithSdkQuestionContext(
  ui: ReactElement,
  {
    context: contextOverrides,
    isGuestEmbed = false,
  }: RenderWithSdkQuestionContextOpts = {},
) {
  const { state } = setupSdkState(
    isGuestEmbed
      ? {
          sdkState: createMockSdkState({
            initStatus: createMockLoginStatusState({ status: "success" }),
            isGuestEmbed: true,
          }),
        }
      : undefined,
  );

  const contextValue = createMockSdkQuestionContext(contextOverrides);

  const renderResult = renderWithSDKProviders(
    <SdkQuestionContext.Provider value={contextValue}>
      {ui}
    </SdkQuestionContext.Provider>,
    {
      componentProviderProps: {
        authConfig: createMockSdkConfig({ isGuest: isGuestEmbed }),
      },
      storeInitialState: state,
    },
  );

  const rerenderContext = (
    nextOverrides: Partial<SdkQuestionContextType>,
    nextUi: ReactElement = ui,
  ) => {
    renderResult.rerender(
      <SdkQuestionContext.Provider
        value={{ ...contextValue, ...nextOverrides }}
      >
        {nextUi}
      </SdkQuestionContext.Provider>,
    );
  };

  return {
    ...renderResult,
    context: contextValue,
    rerenderContext,
  };
}
