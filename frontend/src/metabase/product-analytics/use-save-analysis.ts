import { useMemo, useRef, useState } from "react";
import { t } from "ttag";

import {
  useCreateCardMutation,
  useLazyGetDashboardQuery,
  useUpdateCardMutation,
} from "metabase/api";
import { getErrorMessage } from "metabase/api/utils";
import { useToast } from "metabase/common/hooks";
import { getUserCanWriteToCollections } from "metabase/current-user";
import {
  type CardQuestionBuilder,
  useQuestionFromCardBuilder,
} from "metabase/metadata-store";
import { useSelector } from "metabase/redux";
import { useNavigate } from "metabase/router";
import * as Urls from "metabase/urls";
import { getRegisteredDefaultSize } from "metabase/viz-core";
import type Question from "metabase-lib/v1/Question";
import type {
  Card,
  CardDisplayType,
  DashboardCardSize,
  DashboardId,
  DashboardTabId,
  DatasetQuery,
} from "metabase-types/api";

import type { AnalysisCard } from "./analysis-card";
import { JUST_CREATED_STATE } from "./use-add-to-dashboard-toast";

type UseSaveAnalysisOptions = {
  savedCard: Card | undefined;
  /** Undefined until the analysis's query is built. */
  card: AnalysisCard | undefined;
  /** The analysis's query, for the save modal's question. */
  datasetQuery: DatasetQuery | undefined;
  hasUnsavedChanges: boolean;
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
  card,
  datasetQuery,
  hasUnsavedChanges,
}: UseSaveAnalysisOptions) => {
  const [createCard] = useCreateCardMutation();
  const [updateCard] = useUpdateCardMutation();
  const [getDashboard] = useLazyGetDashboardQuery();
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
      ? !savedCard.archived &&
        (savedCard.can_write || canWriteToCollections === true)
      : canWriteToCollections === true;
  const isSaveDisabled =
    card === undefined ||
    datasetQuery === undefined ||
    (savedCard !== undefined && !hasUnsavedChanges);

  const handleSave = () => {
    if (card !== undefined && datasetQuery !== undefined && !isSaveDisabled) {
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

  const navigateToDashboard = async (
    dashboardId: DashboardId,
    cardId: Card["id"],
    tabId: DashboardTabId | undefined,
  ) => {
    // Without the dashboard we can still go there, just without scrolling.
    const dashboard = await getDashboard({ id: dashboardId })
      .unwrap()
      .catch(() => undefined);
    const dashcard = dashboard?.dashcards.find(
      (dashcard) => dashcard.card_id === cardId,
    );
    navigate(
      Urls.dashboard(dashboard ?? { id: dashboardId }, {
        editMode: true,
        scrollToDashcard: dashcard?.id,
        tabId,
      }),
    );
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
        await navigateToDashboard(
          dashboard_id,
          created.id,
          options?.dashboardTabId,
        );
      } else {
        navigate(Urls.productAnalysis(created.id), {
          replace: true,
          state: JUST_CREATED_STATE,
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
