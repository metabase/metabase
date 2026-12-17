import { useMemo } from "react";

import { useQuestionFromCardBuilder } from "metabase/metadata-store";
import { isQuestionDashCard } from "metabase/utils/dashboard";
import type { DashboardCard } from "metabase-types/api";

import {
  LINKED_CARD_IDS_SETTING,
  getOriginQuestions,
  getSplitCounts,
} from "./actions";
import { type CardDraft, EMPTY_DRAFT } from "./card-draft";
import { useRememberedCardDraft } from "./card-drafts";
import { restoreCardDraft } from "./restore-session";
import { isNativeDatasetQuery } from "./summarized-query";

/**
 * The card's series and groupings: the ones edited in this session or, e.g. after a reload, read
 * back from the questions on the card; again once their tables' fields have loaded.
 */
export function useCardDraft(dashcard: DashboardCard): CardDraft {
  const buildQuestion = useQuestionFromCardBuilder();
  const rememberedDraft = useRememberedCardDraft(dashcard.id);
  const restoredDraft = useMemo(() => {
    // a SQL card has no series or groupings: the panel edits its SQL instead
    if (
      !isQuestionDashCard(dashcard) ||
      isNativeDatasetQuery(dashcard.card.dataset_query)
    ) {
      return EMPTY_DRAFT;
    }
    const linkedCardIds =
      dashcard.visualization_settings?.[LINKED_CARD_IDS_SETTING];
    return restoreCardDraft(
      [dashcard.card, ...(dashcard.series ?? [])],
      Array.isArray(linkedCardIds) ? linkedCardIds : [],
      buildQuestion,
      getSplitCounts(dashcard.visualization_settings),
      getOriginQuestions(dashcard.visualization_settings),
    );
  }, [buildQuestion, dashcard]);
  return rememberedDraft ?? restoredDraft;
}
