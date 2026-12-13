import type { DraftQuestionBuilder } from "metabase/metadata-store";
import * as Urls from "metabase/urls";
import type { CollectionId, DatabaseId } from "metabase-types/api";

export function getQuestionUrl(
  buildQuestion: DraftQuestionBuilder,
  collectionId: CollectionId | undefined,
) {
  return Urls.newQuestion(
    buildQuestion({ collectionId, cardType: "question" }),
    { mode: "notebook", creationType: "custom_question" },
  );
}

export function getNativeQuestionUrl(
  buildQuestion: DraftQuestionBuilder,
  collectionId: CollectionId | undefined,
  lastUsedDatabaseId: DatabaseId | null | undefined,
) {
  return Urls.newQuestion(
    buildQuestion({
      DEPRECATED_RAW_MBQL_type: "native",
      collectionId,
      cardType: "question",
      DEPRECATED_RAW_MBQL_databaseId: lastUsedDatabaseId || undefined,
    }),
    { creationType: "native_question" },
  );
}
