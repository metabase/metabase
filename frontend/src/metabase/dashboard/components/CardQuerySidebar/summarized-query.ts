const isRecord = (value: unknown): value is Record<string, unknown> =>
  typeof value === "object" && value !== null && !Array.isArray(value);

const hasItems = (value: unknown) => Array.isArray(value) && value.length > 0;

const NATIVE_STAGE_TYPE = "mbql.stage/native";

/**
 * PROTOTYPE: whether a saved question's query, as the API returns it, is built in the notebook
 * and measures something: only such a question can be merged into a card. It is read from the
 * JSON, so that a list of questions can be filtered before their tables' metadata is loaded. The
 * summary is the query's last step, or the one before a last step that only filters it.
 */
export function isSummarizedNotebookQuery(datasetQuery: unknown): boolean {
  if (!isRecord(datasetQuery)) {
    return false;
  }
  const { stages, type, query } = datasetQuery;
  if (Array.isArray(stages)) {
    const stageList: unknown[] = stages;
    const firstStage = stageList[0];
    const isNative =
      isRecord(firstStage) && firstStage["lib/type"] === NATIVE_STAGE_TYPE;
    return (
      !isNative &&
      stageList
        .slice(-2)
        .some((stage) => isRecord(stage) && hasItems(stage.aggregation))
    );
  }
  // the legacy format
  return type === "query" && isRecord(query) && hasItems(query.aggregation);
}

/** PROTOTYPE: whether a query, as the API returns it, is written in SQL (or another native language) */
export function isNativeDatasetQuery(datasetQuery: unknown): boolean {
  if (!isRecord(datasetQuery)) {
    return false;
  }
  const { stages, type } = datasetQuery;
  if (Array.isArray(stages)) {
    const stageList: unknown[] = stages;
    const firstStage = stageList[0];
    return isRecord(firstStage) && firstStage["lib/type"] === NATIVE_STAGE_TYPE;
  }
  // the legacy format
  return type === "native";
}
