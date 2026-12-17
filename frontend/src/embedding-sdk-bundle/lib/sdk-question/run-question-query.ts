import _ from "underscore";

import { getGuestEmbedFilteredParameters } from "embedding-sdk-bundle/lib/get-guest-embed-filtered-parameters";
import type { SdkQuestionState } from "embedding-sdk-bundle/types/question";
import { isAbortError } from "metabase/api/client";
import { PLUGIN_CUSTOM_VIZ } from "metabase/plugins";
import { runQuestionQuery } from "metabase/querying/run-query";
import type { Dispatch } from "metabase/redux/store";
import { isStaticEmbeddingEntityLoadingError } from "metabase/utils/errors/is-static-embedding-entity-loading-error";
import { getSensibleDisplays, visualizations } from "metabase/viz-core";
import type Question from "metabase-lib/v1/Question";
import type {
  Dataset,
  DatasetData,
  ParameterValuesMap,
  QueryVisualizationDisplayType,
} from "metabase-types/api";
import type { EntityToken } from "metabase-types/api/entity";

interface RunQuestionQueryParams {
  question: Question;
  isGuestEmbed: boolean;
  token: EntityToken | null | undefined;
  originalQuestion?: Question;
  parameterValues?: ParameterValuesMap;
  signal?: AbortSignal;
  dispatch: Dispatch;
  initialVisualization?: QueryVisualizationDisplayType;
  ignoreCache?: boolean;
  /** Called just before the query request starts. Not called when the question runs no query. */
  onQueryStart?: () => void;
  /** Called with the result when the query request resolves, unless it was cancelled. It does not wait for the custom visualizations. */
  onQueryEnd?: (result: Dataset | { error: unknown }) => void;
}

export async function runQuestionQuerySdk(
  params: RunQuestionQueryParams,
): Promise<SdkQuestionState> {
  let {
    question,
    isGuestEmbed,
    token,
    originalQuestion,
    parameterValues,
    signal,
    dispatch,
    initialVisualization,
    ignoreCache = false,
    onQueryStart,
    onQueryEnd,
  } = params;

  if (question.isSaved()) {
    const type = question.type();

    if (type === "question") {
      question = question.lockDisplay();
    }
  }

  const isQueryDirty = originalQuestion
    ? question.isQueryDirtyComparedTo(originalQuestion)
    : true;

  let queryResults;

  if (shouldRunCardQuery({ question, isGuestEmbed })) {
    onQueryStart?.();

    const filteredParameters = getGuestEmbedFilteredParameters(
      question,
      parameterValues,
    );

    const display = question.display();

    // We try to load both the `initialVisualization` override (if provided) and
    // the saved question's current display in case the override fails to load
    // or is not enabled
    const customDisplaysToLoad = [
      ...new Set(
        [display, initialVisualization].filter(
          PLUGIN_CUSTOM_VIZ.isCustomVizDisplay,
        ),
      ),
    ];

    const loadCustomDisplays = async () =>
      new Set(
        (
          await Promise.all(
            customDisplaysToLoad.map((customDisplay) =>
              PLUGIN_CUSTOM_VIZ.loadCustomVizPluginForDisplay(
                dispatch,
                customDisplay,
              ),
            ),
          )
        ).flatMap((result) =>
          result.status === "loaded" ? [result.display] : [],
        ),
      );

    // The query and the custom-viz load are independent, so run them
    // concurrently.
    const [results, loadedDisplays] = await Promise.all([
      runQuestionQuery(question, {
        dispatch,
        signal,
        ignoreCache,
        isDirty: isQueryDirty,
        token,
        ...(isGuestEmbed && {
          queryParamsOverride: {
            parameters: JSON.stringify(filteredParameters),
          },
        }),
      }).then((results) => {
        if (!signal?.aborted) {
          onQueryEnd?.(results[0]);
        }
        return results;
      }),
      loadCustomDisplays(),
    ]);
    queryResults = results;

    const isDisplayAvailable = (d: QueryVisualizationDisplayType) =>
      PLUGIN_CUSTOM_VIZ.isCustomVizDisplay(d)
        ? loadedDisplays.has(d)
        : visualizations.has(d);

    const initialDisplay =
      initialVisualization && isDisplayAvailable(initialVisualization)
        ? initialVisualization
        : null;

    // Default values for rows/cols are needed because the `data` is missing in the case of Guest Embed
    const [{ data = isGuestEmbed ? { rows: [], cols: [] } : undefined }] =
      queryResults;

    // `data` may be a partial (guest embed) or absent (error result); the
    // viz helpers tolerate it, matching the prior untyped behavior.
    const datasetData = data as DatasetData;

    if (initialDisplay) {
      // Mirrors picking the visualization from the chart-type dropdown:
      // lock it so the data shape doesn't auto-reset it.
      question = question.setDisplay(initialDisplay).lockDisplay();
    } else {
      question = question.maybeResetDisplay(
        datasetData,
        getSensibleDisplays([{ card: question.card(), data: datasetData }]),
        undefined,
      );
    }
  }

  return { question, queryResults };
}

interface RunQuestionQueryForComponentParams extends RunQuestionQueryParams {
  /** Reject on a guest embed entity error (for example an expired token), so the caller can show its message. */
  shouldRejectGuestEntityError?: boolean;
}

/**
 * Runs the query like `runQuestionQuerySdk`, for the SDK question components.
 * A failed query does not reject: the question keeps its card and the error
 * becomes its result, as in the query builder, so the component shows it.
 * A cancelled query still rejects.
 *
 * The imperative `queryQuestion` keeps `runQuestionQuerySdk`, which rejects on
 * every failure.
 */
export async function runQuestionQueryForComponent({
  shouldRejectGuestEntityError = false,
  ...params
}: RunQuestionQueryForComponentParams): Promise<SdkQuestionState> {
  // The runner can throw after it reported the result.
  const onQueryEnd = _.once((result: Dataset | { error: unknown }) =>
    params.onQueryEnd?.(result),
  );

  try {
    return await runQuestionQuerySdk({ ...params, onQueryEnd });
  } catch (error) {
    const isGuestEntityError = isStaticEmbeddingEntityLoadingError(error, {
      isGuestEmbed: params.isGuestEmbed,
    });

    if (
      isAbortError(error) ||
      (shouldRejectGuestEntityError && isGuestEntityError)
    ) {
      throw error;
    }

    onQueryEnd({ error });
    return { question: params.question, queryResults: [{ error }] };
  }
}

export function shouldRunCardQuery({
  question,
  isGuestEmbed,
}: {
  question: Question;
  isGuestEmbed: boolean | null;
}): boolean {
  // Questions fetched from `/api/embed/*` endpoints have some fields missing, and it forces question.canRun() to return `false`
  // To avoid it we just force-return true
  if (isGuestEmbed) {
    return true;
  }

  return question.canRun();
}
