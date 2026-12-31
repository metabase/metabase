import type { DraftQuestionBuilder } from "metabase/metadata-store";
import * as Urls from "metabase/urls";
import * as Lib from "metabase-lib";
import type { DatasetQuery } from "metabase-types/api";

export function getDatasetQueryPreviewUrl(
  definition: DatasetQuery | null | undefined,
  buildQuestion: DraftQuestionBuilder,
): string | undefined {
  if (!definition) {
    return undefined;
  }
  const question = buildQuestion({ dataset_query: definition });
  const query = question.query();
  const { query: defaulted } = Lib.applyRequiredFilterDefault(query);
  return Urls.newQuestion(
    defaulted === query ? question : question.setQuery(defaulted),
  );
}
