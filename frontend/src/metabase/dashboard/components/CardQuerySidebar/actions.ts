import _ from "underscore";

import { cardApi, selectTableQueryMetadata } from "metabase/api";
import { runRtkEndpoint } from "metabase/api/utils/run-rtk-endpoint";
import {
  createVirtualCard,
  generateTemporaryDashcardId,
} from "metabase/common/utils/dashboard";
import {
  selectMetadataProvider,
  selectQuestionFromCardBuilder,
} from "metabase/metadata-store";
import { loadMetadataForCard } from "metabase/questions/actions";
import type { Dispatch, GetState } from "metabase/redux/store";
import { fetchTableMetadata } from "metabase/redux/tables";
import { isQuestionDashCard } from "metabase/utils/dashboard";
import { checkNotNull } from "metabase/utils/types";
import * as Lib from "metabase-lib";
import type Question from "metabase-lib/v1/Question";
import type {
  Card,
  CardDisplayType,
  CardId,
  DashCardId,
  SeriesSettings,
  TableId,
} from "metabase-types/api";

import { addDashCardToDashboard } from "../../actions/cards-typed";
import { setDashCardAttributes } from "../../actions/core";
import { fetchCardData } from "../../actions/data-fetching";
import { setSidebar } from "../../actions/ui";
import { SIDEBAR_NAME } from "../../constants";
import {
  getDashCardById,
  getDashboardId,
  getSelectedTabId,
} from "../../selectors";

import {
  type EditedCard,
  type SourceId,
  generateAdhocCardId,
  getQuestionIdFromVirtualTableId,
  getQuestionVirtualTableId,
  getSourceTableOrCardId,
  toLegacyTableId,
} from "./adhoc-card";
import {
  type BuiltSeries,
  type CardDraft,
  EMPTY_DRAFT,
  type SeriesDraft,
  addSeries,
  createDraftId,
  findMeasureValue,
  findMetricValue,
  getCountValue,
  getSeriesLabel,
  getSeriesQuestion,
  isBuiltSeries,
} from "./card-draft";
import { getRememberedCardDraft, rememberCardDraft } from "./card-drafts";
import { restoreCardDraft } from "./restore-session";
import { getSummaryBase } from "./summary/utils";

type EditCardQueryOptions = {
  /** Open the panel on a new query in the notebook, not on the series picker */
  isNewQuery?: boolean;
};

/** Opens the side panel on a dashboard card's query. */
export const editCardQuery =
  (dashcardId: DashCardId, { isNewQuery = false }: EditCardQueryOptions = {}) =>
  (dispatch: Dispatch) =>
    dispatch(
      setSidebar({
        name: SIDEBAR_NAME.cardQuery,
        props: { dashcardId, isNewQuery },
      }),
    );

/** Adds an empty card and opens the side panel on it, ready to pick its data. */
export const addEmptyCard =
  (options: EditCardQueryOptions = {}) =>
  (dispatch: Dispatch, getState: GetState) => {
    const dashId = getDashboardId(getState());
    const tabId = getSelectedTabId(getState());
    if (dashId == null) {
      return;
    }
    const card = createVirtualCard("placeholder");
    const dashcardId = generateTemporaryDashcardId();
    dispatch(
      addDashCardToDashboard({
        dashId,
        tabId,
        dashcardOverrides: {
          id: dashcardId,
          card,
          visualization_settings: { virtual_card: card },
        },
      }),
    );
    dispatch(editCardQuery(dashcardId, options));
    return dashcardId;
  };

/** Adds a card that measures a measure, and opens the side panel on it. */
export const addMeasureCard =
  ({ measureId, tableId }: { measureId: number; tableId: TableId }) =>
  async (dispatch: Dispatch, getState: GetState) => {
    // run directly, to get the new card's id back
    const dashcardId = addEmptyCard()(dispatch, getState);
    if (dashcardId != null) {
      await dispatch(
        addCardSeries({
          dashcardId,
          draft: EMPTY_DRAFT,
          sourceId: tableId,
          measureId,
        }),
      );
    }
  };

/**
 * A chart type picked by hand stays while the card's data changes; otherwise the chart type follows
 * the data. A pivot table is never carried over.
 */
function withPickedDisplay(
  question: Question,
  previousCard: Pick<Card, "display" | "displayIsLocked"> | undefined,
) {
  const hasPickedDisplay =
    previousCard?.displayIsLocked === true && previousCard.display !== "pivot";
  return hasPickedDisplay && question.display() !== "pivot"
    ? question.setDisplay(previousCard.display).lockDisplay()
    : question;
}

/** The setting, on the dashboard card, that lists which of its questions are linked ones. */
export const LINKED_CARD_IDS_SETTING = "prototype.linked_card_ids";

function toCard(series: BuiltSeries, question: Question): EditedCard {
  return {
    ...question.card(),
    id: series.cardId,
    name: getSeriesLabel(series),
    hasEditedQuery: true,
  };
}

/**
 * The questions a draft puts on its dashboard card, the first one being the card's main question.
 * A series that can't be on the chart yet is left out. While no series can, the card shows the
 * rows of its first series' table.
 */
function getDraftCards(draft: CardDraft, previousCard: Card | undefined) {
  const cards = draft.series.flatMap((series): Card[] => {
    if (series.kind === "linked") {
      return [series.card];
    }
    const question = getSeriesQuestion(series, draft.breakouts, draft.view);
    return question == null
      ? []
      : [toCard(series, withPickedDisplay(question, previousCard))];
  });
  if (cards.length > 0) {
    return cards;
  }
  const firstBuiltSeries = draft.series.find(isBuiltSeries);
  return firstBuiltSeries == null
    ? []
    : [toCard(firstBuiltSeries, firstBuiltSeries.sourceQuestion)];
}

/** Shows a card's series and groupings on its dashboard card, and runs their queries. */
export const applyCardDraft =
  ({ dashcardId, draft }: { dashcardId: DashCardId; draft: CardDraft }) =>
  (dispatch: Dispatch, getState: GetState) => {
    rememberCardDraft(dashcardId, draft);
    const previous = getDashCardById(getState(), dashcardId);
    if (previous == null) {
      return;
    }
    const wasQuestionCard = isQuestionDashCard(previous);
    const [card, ...series] = getDraftCards(
      draft,
      wasQuestionCard ? previous.card : undefined,
    );
    if (card == null) {
      return;
    }
    const linkedCardIds = draft.series
      .filter((series) => series.kind === "linked")
      .map((series) => series.cardId);
    // A series read back with a new card id (a saved metric) keeps the
    // dashboard filters that were mapped to its old card
    const newCardIds = new Map(
      draft.series
        .filter(isBuiltSeries)
        .flatMap((series) =>
          series.restoredFromCardId != null
            ? [[series.restoredFromCardId, series.cardId] as const]
            : [],
        ),
    );
    const parameterMappings = wasQuestionCard
      ? (previous.parameter_mappings ?? []).map((mapping) => {
          const newCardId =
            typeof mapping.card_id === "number"
              ? newCardIds.get(mapping.card_id)
              : undefined;
          return newCardId == null
            ? mapping
            : { ...mapping, card_id: newCardId };
        })
      : [];
    dispatch(
      setDashCardAttributes({
        id: dashcardId,
        attributes: {
          card,
          card_id: card.id,
          series,
          visualization_settings: {
            // A card that the visualizer combined becomes a card of this
            // panel: without its visualizer settings, it shows these series
            ...(wasQuestionCard
              ? _.omit(previous.visualization_settings, "visualization")
              : {}),
            [LINKED_CARD_IDS_SETTING]: linkedCardIds,
          },
          parameter_mappings: parameterMappings,
        },
      }),
    );
    const dashcard = getDashCardById(getState(), dashcardId);
    [card, ...series].forEach((seriesCard) =>
      dispatch(
        fetchCardData(seriesCard, dashcard, { reload: true, clearCache: true }),
      ),
    );
  };

type PickedSource =
  | { kind: "table"; tableId: SourceId }
  | { kind: "metric"; tableId: SourceId; metricId: number }
  | { kind: "measure"; tableId: SourceId; measureId: number }
  | { kind: "question"; card: Card };

/**
 * What a pick in the series picker is: a table or model to measure something on, a metric with
 * the table it's calculated on, or a saved question to link.
 */
async function resolveSource(
  sourceId: SourceId,
  dispatch: Dispatch,
  getState: GetState,
): Promise<PickedSource | null> {
  const cardId = getQuestionIdFromVirtualTableId(sourceId);
  if (cardId == null) {
    return { kind: "table", tableId: sourceId };
  }
  const card =
    // runRtkEndpoint gives the endpoint's result with no type
    (await runRtkEndpoint(
      { id: cardId },
      dispatch,
      cardApi.endpoints.getCard,
    )) as Card;
  if (card.type === "model") {
    return { kind: "table", tableId: sourceId };
  }
  await dispatch(loadMetadataForCard(card));
  if (card.type === "question") {
    return { kind: "question", card };
  }
  const metricQuestion = selectQuestionFromCardBuilder(getState())(card);
  const tableId = getSourceTableOrCardId(metricQuestion.query());
  return tableId == null
    ? null
    : { kind: "metric", tableId, metricId: card.id };
}

/** A new series on a table. It counts the table's rows until something else is picked. */
async function buildTableSeries(
  sourceId: SourceId,
  dispatch: Dispatch,
  getState: GetState,
): Promise<BuiltSeries | null> {
  const tableId = toLegacyTableId(sourceId);
  await dispatch(fetchTableMetadata({ id: tableId }));
  const state = getState();
  const { data: tableMetadata } = selectTableQueryMetadata({ id: tableId })(
    state,
  );
  const metadataProvider = selectMetadataProvider(
    state,
    checkNotNull(tableMetadata).db_id,
  );
  const table = Lib.tableOrCardMetadata(metadataProvider, tableId);
  if (table == null) {
    return null;
  }
  const sourceQuestion = selectQuestionFromCardBuilder(state)({
    display: "table",
    visualization_settings: {},
    dataset_query: Lib.toJsQuery(
      Lib.queryFromTableOrCardMetadata(metadataProvider, table),
    ),
  });
  return {
    kind: "built",
    id: createDraftId("series"),
    cardId: generateAdhocCardId(),
    sourceQuestion,
    base: getSummaryBase(sourceQuestion.query()),
    sourceName: checkNotNull(tableMetadata).display_name,
    value: getCountValue(),
  };
}

/**
 * Adds a series to a card from a pick in the series picker. `sourceId` is a table's id, or a
 * `card__` id for a metric, a model or a question. A measure is the id of its table and
 * `measureId`.
 */
export const addCardSeries =
  ({
    dashcardId,
    draft,
    sourceId,
    measureId,
  }: {
    dashcardId: DashCardId;
    draft: CardDraft;
    sourceId: SourceId;
    measureId?: number;
  }) =>
  async (dispatch: Dispatch, getState: GetState) => {
    const source: PickedSource | null =
      measureId != null
        ? { kind: "measure", tableId: sourceId, measureId }
        : await resolveSource(sourceId, dispatch, getState);
    if (source == null) {
      return;
    }
    // several series can be added in a row: each goes on top of the ones added while it loaded
    const getDraft = () => getRememberedCardDraft(dashcardId) ?? draft;
    if (source.kind === "question") {
      const series: SeriesDraft = {
        kind: "linked",
        id: createDraftId("series"),
        cardId: source.card.id,
        card: source.card,
      };
      dispatch(
        applyCardDraft({ dashcardId, draft: addSeries(getDraft(), series) }),
      );
      return;
    }
    const tableSeries = await buildTableSeries(
      source.tableId,
      dispatch,
      getState,
    );
    if (tableSeries == null) {
      return;
    }
    const series =
      source.kind === "metric"
        ? {
            ...tableSeries,
            value: findMetricValue(tableSeries.base, source.metricId),
          }
        : source.kind === "measure"
          ? {
              ...tableSeries,
              value: findMeasureValue(tableSeries.base, source.measureId),
            }
          : tableSeries;
    dispatch(
      applyCardDraft({ dashcardId, draft: addSeries(getDraft(), series) }),
    );
  };

/**
 * Adds a question or a metric, dragged from the side panel onto a card, to that card as a series,
 * and opens the panel on the card.
 */
export const addDroppedCardSeries =
  ({ dashcardId, cardId }: { dashcardId: DashCardId; cardId: CardId }) =>
  async (dispatch: Dispatch, getState: GetState) => {
    const dashcard = getDashCardById(getState(), dashcardId);
    if (dashcard == null || !isQuestionDashCard(dashcard)) {
      return;
    }
    dispatch(editCardQuery(dashcardId));
    const linkedCardIds =
      dashcard.visualization_settings?.[LINKED_CARD_IDS_SETTING];
    const draft =
      getRememberedCardDraft(dashcardId) ??
      restoreCardDraft(
        [dashcard.card, ...(dashcard.series ?? [])],
        Array.isArray(linkedCardIds) ? linkedCardIds : [],
        selectQuestionFromCardBuilder(getState()),
      );
    await dispatch(
      addCardSeries({
        dashcardId,
        draft,
        sourceId: getQuestionVirtualTableId(cardId),
      }),
    );
  };

/**
 * Changes the card's chart type from the Display tab. The results stay as they are, so nothing is
 * loaded again.
 */
export const setCardDisplayType =
  ({
    dashcardId,
    display,
  }: {
    dashcardId: DashCardId;
    display: CardDisplayType;
  }) =>
  (dispatch: Dispatch, getState: GetState) => {
    const dashcard = getDashCardById(getState(), dashcardId);
    if (dashcard == null || !isQuestionDashCard(dashcard)) {
      return;
    }
    // Every series of the card gets the chart type: a series draws as its own card's type
    // unless the card's settings say otherwise. A linked saved question keeps its own type, so
    // the card's settings say it for that series; the question itself doesn't change.
    const settings = dashcard.visualization_settings ?? {};
    const linkedCardIds = settings[LINKED_CARD_IDS_SETTING];
    const isLinked = (card: Card) =>
      Array.isArray(linkedCardIds) && linkedCardIds.includes(card.id);
    const withDisplay = (card: Card, isMain: boolean): Card => {
      if (isLinked(card)) {
        return card;
      }
      const edited: EditedCard = {
        ...card,
        display,
        ...(isMain ? { displayIsLocked: true } : {}),
        hasEditedQuery: true,
      };
      return edited;
    };
    const seriesSettings: Record<string, SeriesSettings> = _.mapObject(
      settings.series_settings ?? {},
      (value: SeriesSettings) => _.omit(value, "display"),
    );
    [dashcard.card, ...(dashcard.series ?? [])]
      .filter(isLinked)
      .forEach((card) => {
        seriesSettings[card.name] = { ...seriesSettings[card.name], display };
      });
    dispatch(
      setDashCardAttributes({
        id: dashcardId,
        attributes: {
          card: withDisplay(dashcard.card, true),
          series: (dashcard.series ?? []).map((card) =>
            withDisplay(card, false),
          ),
          visualization_settings: {
            ...settings,
            series_settings: seriesSettings,
          },
        },
      }),
    );
  };
