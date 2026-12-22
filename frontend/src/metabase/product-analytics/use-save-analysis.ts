import { useMemo, useRef, useState } from "react";
import { t } from "ttag";

import { useCreateCardMutation, useUpdateCardMutation } from "metabase/api";
import { getErrorMessage } from "metabase/api/utils";
import { useToast } from "metabase/common/hooks";
import { getUserCanWriteToCollections } from "metabase/current-user";
import {
  type CardQuestionBuilder,
  useQuestionFromCardBuilder,
} from "metabase/metadata-store";
import { useNavigateToDashboardQuestion } from "metabase/questions/hooks/use-navigate-to-dashboard-question";
import { useSelector } from "metabase/redux";
import { useNavigate } from "metabase/router";
import * as Urls from "metabase/urls";
import { getRegisteredDefaultSize } from "metabase/viz-core";
import * as LibAnalysis from "metabase-lib/analysis";
import type Question from "metabase-lib/v1/Question";
import type {
  Card,
  CardDisplayType,
  CreateProductAnalysisCardRequest,
  DashboardCardSize,
  DashboardTabId,
  DatasetQuery,
  VisualizationSettings,
} from "metabase-types/api";

import type { JUST_CREATED_STATE } from "./use-add-to-dashboard-toast";

type UseSaveAnalysisOptions = {
  savedCard: Card | undefined;
  /** What a new card is named by default. */
  name: string;
  /** The analysis can be saved once this and its query and chart are known. */
  analysis: LibAnalysis.Analysis | undefined;
  /** Whether it still has setup to do, so it can't be saved yet. */
  isIncomplete: boolean;
  /** The analysis's query, for the save modal's question. */
  datasetQuery: DatasetQuery | undefined;
  display: CardDisplayType | undefined;
  vizSettings: VisualizationSettings | undefined;
  hasUnsavedChanges: boolean;
  /** The router state for the navigation to a new card's page. */
  createdState: typeof JUST_CREATED_STATE;
};

/**
 * Saving opens the query builder's save modal. For a new analysis it names
 * the card and picks where it goes. For a saved one it offers to replace the
 * original or save a copy; users who can't edit the original can only save a
 * copy. A saved analysis can only be saved with unsaved changes. A new card,
 * or a copy, opens at its saved URL, or in the dashboard it was saved into.
 *
 * `handleRename` renames a saved analysis right away, like the query
 * builder's title, and resolves to whether the name was saved.
 * `isLocationAllowed` lets the navigation after a save
 * through the unsaved-changes prompt.
 */
export const useSaveAnalysis = ({
  savedCard,
  name,
  analysis,
  isIncomplete,
  datasetQuery,
  display,
  vizSettings,
  hasUnsavedChanges,
  createdState,
}: UseSaveAnalysisOptions) => {
  const [createCard] = useCreateCardMutation();
  const [updateCard] = useUpdateCardMutation();
  const navigateToDashboardQuestion = useNavigateToDashboardQuestion();
  const canWriteToCollections = useSelector(getUserCanWriteToCollections);
  const navigate = useNavigate();
  const [sendToast] = useToast();
  // What Save was clicked on. The modal is open while it's set.
  const [saveRequest, setSaveRequest] = useState<SaveRequest>();
  // A ref, not state: the route blocker reads it during the navigation, in
  // the same tick as the save finishing.
  const isLeavingAfterSaveRef = useRef(false);

  const buildQuestion = useQuestionFromCardBuilder();
  const saveModal = useMemo(
    () =>
      saveRequest !== undefined
        ? getSaveModalProps(saveRequest, buildQuestion)
        : undefined,
    [saveRequest, buildQuestion],
  );

  const canRename =
    savedCard !== undefined && savedCard.can_write && !savedCard.archived;
  const canSave =
    savedCard !== undefined
      ? hasUnsavedChanges &&
        !savedCard.archived &&
        (savedCard.can_write || canWriteToCollections === true)
      : canWriteToCollections === true;
  const isSaveDisabled =
    isIncomplete ||
    analysis === undefined ||
    datasetQuery === undefined ||
    display === undefined ||
    vizSettings === undefined;

  const handleSave = () => {
    if (canSave && !isSaveDisabled) {
      const card: AnalysisCard = {
        name: savedCard?.name ?? name,
        type: "product-analysis",
        display,
        visualization_settings: vizSettings,
        product_analysis: LibAnalysis.toJsAnalysis(analysis),
      };
      setSaveRequest({ card, datasetQuery, savedCard });
    }
  };

  // Errors show in the save modal, which stays open. The modal only closes
  // itself after a create, so a replace closes it here.
  const handleReplace = async () => {
    if (saveRequest?.savedCard === undefined) {
      return;
    }
    const { display, visualization_settings, product_analysis } =
      saveRequest.card;
    await updateCard({
      id: saveRequest.savedCard.id,
      display,
      visualization_settings,
      product_analysis,
    }).unwrap();
    setSaveRequest(undefined);
    sendToast({ message: t`Saved` });
  };

  const handleRename = async (name: string): Promise<boolean> => {
    if (savedCard === undefined || name === savedCard.name) {
      return true;
    }
    try {
      await updateCard({ id: savedCard.id, name }).unwrap();
      return true;
    } catch (error) {
      sendToast({
        message: getErrorMessage(error, t`Couldn't rename this analysis`),
        icon: "warning",
      });
      return false;
    }
  };

  const handleCreate = async (
    question: Question,
    options?: { dashboardTabId?: DashboardTabId },
  ) => {
    if (saveRequest === undefined) {
      return question;
    }
    const { name, description, collection_id, dashboard_id } = question.card();
    const destination =
      dashboard_id != null
        ? { dashboard_id, dashboard_tab_id: options?.dashboardTabId }
        : { collection_id };
    const created = await createCard({
      ...saveRequest.card,
      name,
      description,
      size: getDashcardSize(saveRequest.card.display),
      ...destination,
    }).unwrap();

    isLeavingAfterSaveRef.current = true;
    try {
      if (dashboard_id != null) {
        await navigateToDashboardQuestion({
          dashboardId: dashboard_id,
          cardId: created.id,
          tabId: options?.dashboardTabId,
        });
      } else {
        navigate(Urls.productAnalysis(created.id), {
          replace: true,
          state: createdState,
        });
      }
    } finally {
      isLeavingAfterSaveRef.current = false;
    }
    return question.setId(created.id);
  };

  return {
    canSave,
    isSaveDisabled,
    canRename,
    saveModal,
    handleSave,
    handleCreate,
    handleReplace,
    handleRename,
    handleCloseSaveModal: () => setSaveRequest(undefined),
    isLocationAllowed: () => isLeavingAfterSaveRef.current,
  };
};

/** What's saved: the card, without where it goes. */
type AnalysisCard = Pick<
  CreateProductAnalysisCardRequest,
  "name" | "type" | "visualization_settings" | "product_analysis"
> & { display: CardDisplayType };

type SaveRequest = {
  card: AnalysisCard;
  datasetQuery: DatasetQuery;
  savedCard: Card | undefined;
};

const getSaveModalProps = (
  { card, datasetQuery, savedCard }: SaveRequest,
  buildQuestion: CardQuestionBuilder,
) => {
  const unsavedCard = { ...card, dataset_query: datasetQuery };
  return savedCard !== undefined
    ? {
        question: buildQuestion({ ...savedCard, ...unsavedCard }),
        originalQuestion: buildQuestion(savedCard),
      }
    : { question: buildQuestion(unsavedCard), originalQuestion: null };
};

const getDashcardSize = (
  display: CardDisplayType,
): DashboardCardSize | undefined => {
  const size = getRegisteredDefaultSize(display);
  return size !== undefined
    ? { size_x: size.width, size_y: size.height }
    : undefined;
};
