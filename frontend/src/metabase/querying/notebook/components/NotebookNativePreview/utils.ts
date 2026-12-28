import { getCompiledNativeQuery } from "metabase/querying/native";
import type * as Lib from "metabase-lib";
import type Question from "metabase-lib/v1/Question";
import type { NativeDatasetResponse } from "metabase-types/api";

export function createNativeQuestion(
  question: Question,
  response: NativeDatasetResponse | undefined,
  metadataProvider: Lib.MetadataProvider,
): Question | undefined {
  if (response == null) {
    return;
  }
  const newQuery = getCompiledNativeQuery(
    question.query(),
    response,
    metadataProvider,
  );
  return newQuery != null ? question.setQuery(newQuery) : undefined;
}
