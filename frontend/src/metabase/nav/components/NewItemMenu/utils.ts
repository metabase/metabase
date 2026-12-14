import type { DraftQuestionBuilder } from "metabase/metadata-store";
import * as Urls from "metabase/urls";
import type { CollectionId, DatabaseId } from "metabase-types/api";

type GetQuestionUrlOpts = {
  buildQuestion: DraftQuestionBuilder;
  collectionId: CollectionId | undefined;
};

export function getQuestionUrl({
  buildQuestion,
  collectionId,
}: GetQuestionUrlOpts) {
  return Urls.newQuestion(
    buildQuestion({ collectionId, cardType: "question" }),
    { mode: "notebook", creationType: "custom_question" },
  );
}

type GetNativeQuestionUrlOpts = {
  buildQuestion: DraftQuestionBuilder;
  collectionId: CollectionId | undefined;
  lastUsedDatabaseId: DatabaseId | null | undefined;
};

export function getNativeQuestionUrl({
  buildQuestion,
  collectionId,
  lastUsedDatabaseId,
}: GetNativeQuestionUrlOpts) {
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
