import { P, match } from "ts-pattern";
import { t } from "ttag";

import {
  canonicalCollectionId,
  canonicalCollectionIdOrEntityId,
} from "metabase/common/collections/utils";
import { trackMetricCreated } from "metabase/common/data-studio/analytics";
import { isNullOrUndefined } from "metabase/utils/types";
import type Question from "metabase-lib/v1/Question";
import type { CardType, CollectionId, User } from "metabase-types/api";

import type {
  CreateQuestionOptions,
  FormValues,
  SubmitQuestionOptions,
  UpdateQuestionOptions,
} from "./types";

/**
 * Resolves the `"personal"` and `"tenant"` collection sentinels — accepted by
 * the SDK's `targetCollection` / `initialCollection` props — to the current
 * user's real collection id.
 *
 * `"tenant"` throws when the user is not a tenant member, so a mis-targeted save
 * fails loudly instead of silently landing in the root collection (EMB-2107).
 * This mirrors the resolvers already wired into the dashboard and
 * collection-browser paths (`embedding-sdk-bundle/store/collections.ts`).
 *
 * Real ids, `"root"`, and every other value pass through unchanged, as does any
 * value while the current user is still loading.
 */
export const resolveCollectionReference = <
  T extends CollectionId | null | undefined,
>(
  collectionId: T,
  currentUser: User | null | undefined,
): T | CollectionId => {
  if (!currentUser) {
    return collectionId;
  }

  if (collectionId === "personal") {
    // An API-key user has no personal collection
    return currentUser.personal_collection_id ?? collectionId;
  }

  if (collectionId === "tenant") {
    if (!currentUser.tenant_collection_id) {
      throw new Error(
        "You must be a tenant member to access the tenant collection.",
      );
    }

    return currentUser.tenant_collection_id;
  }

  return collectionId;
};

const updateQuestion = async (options: UpdateQuestionOptions) => {
  const { originalQuestion, newQuestion, onSave } = options;

  const collectionId = canonicalCollectionId(originalQuestion.collectionId());
  const displayName = originalQuestion.displayName();
  const description = originalQuestion.description();

  const updatedQuestion = newQuestion
    .setDisplayName(displayName)
    .setDescription(description)
    .setCollectionId(collectionId);

  await onSave(updatedQuestion.setId(originalQuestion.id()));
};

export const createQuestion = async (options: CreateQuestionOptions) => {
  const {
    details,
    question,
    sourceCardId,
    sourceQuestion,
    onCreate,
    targetCollection,
  } = options;

  if (details.saveType !== "create") {
    return;
  }

  // `targetCollection` is used to override the target collection of the question,
  // this is mainly used for the embedding SDK.
  const collectionId = canonicalCollectionIdOrEntityId(
    isNullOrUndefined(targetCollection)
      ? details.collection_id
      : targetCollection,
  );
  const dashboardId = details.dashboard_id;
  const dashboardTabId = details.dashboard_tab_id
    ? parseInt(details.dashboard_tab_id, 10)
    : undefined;

  const displayName = details.name.trim();
  const description = details.description?.trim() || null;

  const newQuestion = question
    .setDisplayName(displayName)
    .setDescription(description)
    .setCollectionId(collectionId)
    .setDashboardId(dashboardId);

  const isMetric = question.type() === "metric";

  try {
    const result = await onCreate(newQuestion, {
      dashboardTabId,
      sourceCardId,
      sourceQuestion,
    });

    if (isMetric) {
      trackMetricCreated("success", "main_app", result.id());
    }

    return result;
  } catch (error) {
    if (isMetric) {
      trackMetricCreated("failure", "main_app", null);
    }
    throw error;
  }
};

export async function submitQuestion(options: SubmitQuestionOptions) {
  const {
    originalQuestion,
    details,
    question,
    onSave,
    onCreate,
    targetCollection,
  } = options;

  if (details.saveType === "overwrite" && originalQuestion) {
    await updateQuestion({
      originalQuestion,
      newQuestion: question,
      onSave,
    });
  } else {
    // A question saved as a new one keeps the original's timeline selection, so the
    // backend treats it as a copy rather than re-checking every selected timeline.
    await createQuestion({
      question,
      details,
      sourceCardId: originalQuestion?.id(),
      sourceQuestion: originalQuestion ?? undefined,
      onCreate,
      targetCollection,
    });
  }
}

const getName = (question: Question, originalQuestion: Question | null) => {
  if (originalQuestion) {
    // Saved question
    return t`${originalQuestion.displayName()} - Modified`;
  }

  // Ad-hoc query
  return question.displayName() || question.generateQueryDescription() || "";
};

export const getInitialValues = (
  originalQuestion: Question | null,
  question: Question,
  initialCollectionId: FormValues["collection_id"],
  initialDashboardId: FormValues["dashboard_id"],
): FormValues => {
  const isReadonly = originalQuestion != null && !originalQuestion.canWrite();
  const ownCollectionId = isReadonly ? undefined : question.collectionId();
  const ownDashboardId = isReadonly ? undefined : question.dashboardId();

  const collectionId =
    ownCollectionId === undefined ? initialCollectionId : ownCollectionId;

  // A recently selected dashboard must not replace the collection a question
  // was started in. A null collection id does not express that intent.
  const hasOwnLocation =
    ownCollectionId != null || ownDashboardId !== undefined;
  const dashboardId = hasOwnLocation ? ownDashboardId : initialDashboardId;

  return {
    name: getName(question, originalQuestion),
    description:
      originalQuestion?.description() || question.description() || "",
    collection_id: collectionId,
    dashboard_id: dashboardId,
    dashboard_tab_id: undefined,
    saveType:
      originalQuestion &&
      isQuestionOrAnalysis(originalQuestion.type()) &&
      originalQuestion.canWrite()
        ? "overwrite"
        : "create",
  };
};

/**
 * Product analyses save like questions: into a collection or a dashboard,
 * replacing the original by default.
 */
export const isQuestionOrAnalysis = (cardType: CardType): boolean =>
  cardType === "question" || cardType === "product-analysis";

export const getTitle = (
  cardType: CardType,
  showSaveType: boolean = false,
  multiStep: boolean = false,
): string => {
  const stepType = multiStep ? "multiStep" : "singleStep";

  return match<[CardType, typeof stepType, boolean]>([
    cardType,
    stepType,
    showSaveType,
  ])
    .returnType<string>()
    .with(["question", "singleStep", true], () => t`Save question`)
    .with(["question", "singleStep", false], () => t`Save new question`)
    .with(["question", "multiStep", P._], () => t`First, save your question`)
    .with(["model", "singleStep", P._], () => t`Save model`)
    .with(["model", "multiStep", P._], () => t`First, save your model`)
    .with(["metric", "singleStep", P._], () => t`Save metric`)
    .with(["metric", "multiStep", P._], () => t`First, save your metric`)
    .with(["product-analysis", "singleStep", true], () => t`Save analysis`)
    .with(["product-analysis", "singleStep", false], () => t`Save new analysis`)
    .with(
      ["product-analysis", "multiStep", P._],
      () => t`First, save your analysis`,
    )
    .exhaustive();
};

export const getPlaceholder = (cardType: CardType): string =>
  match<CardType, string>(cardType)
    .with("question", () => t`What is the name of your question?`)
    .with("model", () => t`What is the name of your model?`)
    .with("metric", () => t`What is the name of your metric?`)
    .with("product-analysis", () => t`What is the name of your analysis?`)
    .exhaustive();
