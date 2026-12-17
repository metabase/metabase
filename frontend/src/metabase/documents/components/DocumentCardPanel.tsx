import type { Editor } from "@tiptap/react";
import { useEffect, useRef } from "react";
import _ from "underscore";

import {
  CARD_MODE_SETTING,
  LINKED_CARD_IDS_SETTING,
  SPLIT_COUNTS_SETTING,
  StandaloneCardPanel,
  createStandaloneCard,
  getStandaloneCardId,
  linkStandaloneCard,
  loadStandaloneCardData,
  unlinkStandaloneCard,
  useStandaloneCardOfQuestion,
  // eslint-disable-next-line boundaries/element-types -- PROTOTYPE: the card panel lives with the dashboard; to ship this it moves to a module that documents may use
} from "metabase/dashboard/components/CardQuerySidebar";
import { useDispatch } from "metabase/redux";
import type { Dispatch } from "metabase/redux/store";
import { isQuestionDashCard } from "metabase/utils/dashboard";
import { extendCardWithDashcardSettings } from "metabase/viz-core";
import type { Card, CardId, DashboardCard } from "metabase-types/api";
import { isObject } from "metabase-types/guards";

import {
  closeSidebar,
  createDraftCard,
  generateDraftCardId,
  loadMetadataForDocumentCard,
} from "../documents.slice";
import { useCardData } from "../hooks/use-card-data";
import {
  deleteCardEmbed,
  duplicateCardEmbed,
  updateCardEmbedNodeId,
} from "../utils/editorNodeUtils";

/**
 * PROTOTYPE: a chart in a document is one question, so there is nowhere to keep the other series
 * that the card panel puts on it. They are kept in the question's own display settings, under this
 * key, which is saved with the document. To ship this, a chart block needs storage of its own.
 */
const SERIES_SETTING = "prototype.series";

/**
 * PROTOTYPE: the name of the chart's first series in the card panel, e.g. "Sum of Tax". The
 * question keeps its own name, which is the chart's title in the document.
 */
const SERIES_NAME_SETTING = "prototype.series_name";

const isCard = (value: unknown): value is Card =>
  isObject(value) &&
  typeof value.id === "number" &&
  isObject(value.dataset_query);

/** The other series that the card panel put on the chart of `card`. */
export function getStoredSeries(card: Card): Card[] {
  const stored: unknown = card.visualization_settings?.[SERIES_SETTING];
  if (typeof stored !== "string") {
    return [];
  }
  try {
    const series: unknown = JSON.parse(stored);
    return Array.isArray(series) ? series.filter(isCard) : [];
  } catch {
    return [];
  }
}

/**
 * The id of the standalone card that the card panel edits for the document chart of `card`. The
 * first time, the standalone card is made from the question and the series stored with it, and
 * their queries are run.
 */
export function ensureStandaloneCard(card: Card, dispatch: Dispatch) {
  const existingId = getStandaloneCardId(card.id);
  if (existingId != null) {
    return existingId;
  }
  const series = getStoredSeries(card);
  const settings = card.visualization_settings ?? {};
  const seriesName: unknown = settings[SERIES_NAME_SETTING];
  const id = createStandaloneCard({
    card: {
      ...card,
      name: typeof seriesName === "string" ? seriesName : card.name,
      visualization_settings: _.omit(
        settings,
        SERIES_SETTING,
        SERIES_NAME_SETTING,
      ),
    },
    series,
    // what the panel needs to read the card's data back, e.g. after a reload
    settings: _.pick(
      settings,
      CARD_MODE_SETTING,
      LINKED_CARD_IDS_SETTING,
      SPLIT_COUNTS_SETTING,
    ),
  });
  [card, ...series].forEach((seriesCard) => {
    loadStandaloneCardData(dispatch, id, seriesCard);
  });
  series.forEach((seriesCard) => {
    dispatch(loadMetadataForDocumentCard(seriesCard));
  });
  return id;
}

function getDatabaseId(card: Card) {
  const query: unknown = card.dataset_query;
  return isObject(query) && typeof query.database === "number"
    ? query.database
    : card.database_id;
}

/** What the document keeps of a standalone card: its first question, with the rest in its settings. */
export function getDraftChanges(dashcard: DashboardCard): Partial<Card> | null {
  if (!isQuestionDashCard(dashcard)) {
    return null;
  }
  const { card } = dashcard;
  const series = dashcard.series ?? [];
  return {
    dataset_query: card.dataset_query,
    display: card.display,
    database_id: getDatabaseId(card),
    // the previous query's columns don't describe this one
    result_metadata: card.result_metadata ?? [],
    visualization_settings: {
      ...extendCardWithDashcardSettings(card, dashcard.visualization_settings)
        .visualization_settings,
      // as text: the server checks the queries it finds in a question's settings when it runs
      // the question, and fails on these
      [SERIES_SETTING]: JSON.stringify(series),
      [SERIES_NAME_SETTING]: card.name,
    },
  };
}

interface DocumentCardPanelProps {
  cardId: CardId;
  embedIndex: number;
  editorInstance: Editor;
}

/**
 * PROTOTYPE: the dashboard's card panel, on a chart of the document ("Edit" in the chart's
 * menu). The panel edits a standalone copy of the chart; each change is written back to the
 * document as an unsaved question, which saving the document saves.
 */
export function DocumentCardPanel({
  cardId,
  embedIndex,
  editorInstance,
}: DocumentCardPanelProps) {
  const dispatch = useDispatch();
  const { card } = useCardData({ id: cardId });
  const standaloneCard = useStandaloneCardOfQuestion(cardId);
  const standaloneId = standaloneCard?.id;
  const dashcard = standaloneCard?.dashcard;

  useEffect(() => {
    if (card != null && standaloneId == null) {
      ensureStandaloneCard(card, dispatch);
    }
  }, [card, standaloneId, dispatch]);

  // what the document already has: the card as it was when the panel opened, then each change
  const replacedCardIdRef = useRef<CardId>(undefined);
  const writtenRef = useRef<{ id: number; dashcard: DashboardCard }>(undefined);
  useEffect(() => {
    if (card == null || dashcard == null || standaloneId == null) {
      return;
    }
    const written = writtenRef.current;
    if (written?.id !== standaloneId) {
      writtenRef.current = { id: standaloneId, dashcard };
      return;
    }
    if (written.dashcard === dashcard) {
      return;
    }
    writtenRef.current = { id: standaloneId, dashcard };
    const changes = getDraftChanges(dashcard);
    if (changes == null) {
      return;
    }
    const isDraft = cardId < 0;
    const draftId = isDraft ? cardId : generateDraftCardId();
    dispatch(
      createDraftCard({ originalCard: card, modifiedData: changes, draftId }),
    );
    if (!isDraft) {
      linkStandaloneCard(draftId, standaloneId);
      updateCardEmbedNodeId(editorInstance, embedIndex, draftId);
      replacedCardIdRef.current = cardId;
    }
  }, [
    card,
    cardId,
    dashcard,
    standaloneId,
    dispatch,
    editorInstance,
    embedIndex,
  ]);

  // The chart shows its draft now. Another chart in the document may still show the saved
  // question, and must not follow the changes.
  useEffect(() => {
    const replacedCardId = replacedCardIdRef.current;
    if (replacedCardId != null && replacedCardId !== cardId) {
      replacedCardIdRef.current = undefined;
      unlinkStandaloneCard(replacedCardId);
    }
  }, [cardId]);

  if (standaloneId == null) {
    return null;
  }

  // the copy is a question of its own, so that a change to one chart leaves the other alone
  const handleDuplicate = () => {
    const changes = dashcard && getDraftChanges(dashcard);
    if (card == null || changes == null) {
      return;
    }
    const draftId = generateDraftCardId();
    dispatch(
      createDraftCard({ originalCard: card, modifiedData: changes, draftId }),
    );
    duplicateCardEmbed(editorInstance, embedIndex, draftId);
  };

  const handleDelete = () => {
    dispatch(closeSidebar());
    deleteCardEmbed(editorInstance, embedIndex);
  };

  return (
    <StandaloneCardPanel
      key={standaloneId}
      cardId={standaloneId}
      onDuplicate={handleDuplicate}
      onDelete={handleDelete}
      onClose={() => dispatch(closeSidebar())}
    />
  );
}
