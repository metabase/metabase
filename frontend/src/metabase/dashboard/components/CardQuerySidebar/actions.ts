import { t } from "ttag";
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
import {
  PROTOTYPE_VERSION,
  getPrototypeSetting,
  isVersionCOrLater,
} from "metabase/prototype";
import { loadMetadataForCard } from "metabase/questions/actions";
import type { Dispatch, GetState } from "metabase/redux/store";
import { fetchTableMetadata } from "metabase/redux/tables";
import { addUndo } from "metabase/redux/undo";
import { isQuestionDashCard } from "metabase/utils/dashboard";
import { checkNotNull } from "metabase/utils/types";
import { getSensibleDisplays } from "metabase/viz-core";
import * as Lib from "metabase-lib";
import type Question from "metabase-lib/v1/Question";
import type {
  Card,
  CardDisplayType,
  CardId,
  DashCardId,
  DashboardCard,
  SeriesSettings,
  TableId,
} from "metabase-types/api";
import { isObject } from "metabase-types/guards";

import {
  addDashCardToDashboard,
  removeCardFromDashboard,
} from "../../actions/cards-typed";
import { setDashCardAttributes } from "../../actions/core";
import { fetchCardData } from "../../actions/data-fetching";
import {
  closeSidebar,
  openAddQuestionSidebar,
  setSidebar,
} from "../../actions/ui";
import { SIDEBAR_NAME } from "../../constants";
import {
  getDashCardById,
  getDashboardId,
  getDashcardData,
  getSelectedTabId,
} from "../../selectors";

import {
  type EditedCard,
  type SourceId,
  generateAdhocCardId,
  getQuestionIdFromVirtualTableId,
  getQuestionVirtualTableId,
  getSourceTableOrCardId,
  isAdhocCard,
  toLegacyTableId,
} from "./adhoc-card";
import {
  type BuiltSeries,
  type CardDraft,
  EMPTY_DRAFT,
  type OriginQuestion,
  type SeriesDraft,
  addMetricSeries,
  addQuestionSeries,
  addSeries,
  createDraftId,
  findMeasureValue,
  findMetricValue,
  getCountValue,
  getSeriesLabel,
  getSeriesQuestion,
  getSeriesSplits,
  isBuiltSeries,
} from "./card-draft";
import { getRememberedCardDraft, rememberCardDraft } from "./card-drafts";
import { getMetricDefaultGrouping } from "./metric-default-grouping";
import {
  type QuestionPart,
  addQuestionPart,
  readQuestionParts,
} from "./question-parts";
import { readQuestionSeries, restoreCardDraft } from "./restore-session";
import { getDefaultSqlDisplay } from "./sql-default-display";
import {
  createEmptyStandaloneCard,
  getStandaloneDashCard,
  isStandaloneCard,
  loadStandaloneCardData,
  updateStandaloneDashCard,
} from "./standalone-cards";
import { isNativeDatasetQuery } from "./summarized-query";
import { getSummaryBase } from "./summary/utils";

/** A card the panel edits: one on the dashboard, or a standalone one, e.g. in a document. */
const readDashCard = (getState: GetState, dashcardId: DashCardId) =>
  getStandaloneDashCard(dashcardId) ?? getDashCardById(getState(), dashcardId);

const writeDashCard = (
  dispatch: Dispatch,
  id: DashCardId,
  attributes: Partial<DashboardCard>,
) => {
  if (isStandaloneCard(id)) {
    updateStandaloneDashCard(id, attributes);
  } else {
    dispatch(setDashCardAttributes({ id, attributes }));
  }
};

type EditCardQueryOptions = {
  /** Open the panel on a new query in the notebook, not on the card's data */
  isNewQuery?: boolean;
  /** Open the panel on a new SQL query */
  isNewSql?: boolean;
  /** "Filters tab": open the panel on its "Filters" tab */
  isOnFilters?: boolean;
};

/** Opens the side panel on a dashboard card's query. */
export const editCardQuery =
  (
    dashcardId: DashCardId,
    {
      isNewQuery = false,
      isNewSql = false,
      isOnFilters = false,
    }: EditCardQueryOptions = {},
  ) =>
  (dispatch: Dispatch) =>
    dispatch(
      setSidebar({
        name: SIDEBAR_NAME.cardQuery,
        props: { dashcardId, isNewQuery, isNewSql, isOnFilters },
      }),
    );

/** Where a card dropped on the grid goes, and how large it is */
type DroppedCardPosition = Pick<
  DashboardCard,
  "col" | "row" | "size_x" | "size_y"
>;

/** Adds an empty card, at the first free place unless `position` says where. */
const addPlaceholderCard =
  (position?: DroppedCardPosition) =>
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
          ...position,
        },
      }),
    );
    return dashcardId;
  };

/**
 * Adds an empty card and opens the side panel on it: on the notebook to write its query, or
 * ready to pick its data.
 */
export const addEmptyCard =
  (options: EditCardQueryOptions = {}) =>
  (dispatch: Dispatch, getState: GetState) => {
    // run directly, to get the new card's id back
    const dashcardId = addPlaceholderCard()(dispatch, getState);
    if (dashcardId != null) {
      // Version D: a card that starts in the notebook stays in it
      if (
        options.isNewQuery &&
        getPrototypeSetting(PROTOTYPE_VERSION) === "vd"
      ) {
        dispatch(switchToNotebookMode(dashcardId));
      }
      dispatch(editCardQuery(dashcardId, options));
    }
    return dashcardId;
  };

/**
 * Adds a card that shows a measure as a number, and opens the side panel on it. `position` is
 * where the measure was dropped on the grid.
 */
export const addMeasureCard =
  ({
    measureId,
    tableId,
    position,
  }: {
    measureId: number;
    tableId: TableId;
    position?: DroppedCardPosition;
  }) =>
  async (dispatch: Dispatch, getState: GetState) => {
    // run directly, to get the new card's id back
    const dashcardId = addPlaceholderCard(position)(dispatch, getState);
    if (dashcardId != null) {
      await dispatch(
        addCardSeries({
          dashcardId,
          draft: EMPTY_DRAFT,
          sourceId: tableId,
          measureId,
        }),
      );
      // only now: the panel offers data to pick when it opens on a card with none
      dispatch(editCardQuery(dashcardId));
    }
  };

/**
 * A new standalone card, e.g. for a document, that shows a measure as a number. `null` when the
 * measure can't be shown.
 */
export const createStandaloneMeasureCard =
  ({ measureId, tableId }: { measureId: number; tableId: TableId }) =>
  async (dispatch: Dispatch) => {
    const id = createEmptyStandaloneCard();
    await dispatch(
      addCardSeries({
        dashcardId: id,
        draft: EMPTY_DRAFT,
        sourceId: tableId,
        measureId,
      }),
    );
    return getStandaloneQuestionDashCard(id);
  };

/**
 * A new standalone card, e.g. for a document, that shows a saved metric by its default dimension.
 * On a dashboard, the server adds that grouping when it runs the metric; elsewhere the metric
 * alone is one number. `null` when the panel can't build the metric's query.
 */
export const createStandaloneMetricCard =
  (metricId: CardId) => async (dispatch: Dispatch, getState: GetState) => {
    const source = await resolveSource(
      getQuestionVirtualTableId(metricId),
      dispatch,
      getState,
    );
    if (source?.kind !== "metric") {
      return null;
    }
    const id = createEmptyStandaloneCard();
    await dispatch(
      addCardSeries({
        dashcardId: id,
        draft: EMPTY_DRAFT,
        sourceId: getQuestionVirtualTableId(metricId),
      }),
    );
    const dashcard = getStandaloneQuestionDashCard(id);
    const draft = getRememberedCardDraft(id);
    const series = draft?.series[0];
    if (dashcard == null || series?.kind !== "built" || series.value == null) {
      return null;
    }
    // the chart type saved with the metric, unless that is made for the number alone
    const { display } = source.card;
    if (
      draft != null &&
      draft.breakouts.length > 0 &&
      !SINGLE_VALUE_DISPLAYS.has(display)
    ) {
      updateStandaloneDashCard(id, { card: { ...dashcard.card, display } });
    }
    return getStandaloneQuestionDashCard(id);
  };

const SINGLE_VALUE_DISPLAYS: ReadonlySet<Card["display"]> = new Set([
  "scalar",
  "gauge",
  "progress",
]);

function getStandaloneQuestionDashCard(id: DashCardId) {
  const dashcard = getStandaloneDashCard(id);
  return dashcard != null && isQuestionDashCard(dashcard) ? dashcard : null;
}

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

/**
 * The setting, on the dashboard card, that says for each of its questions, by position, how many
 * of the last columns it groups by are what its series is broken out by ("Break out by").
 */
export const SPLIT_COUNTS_SETTING = "prototype.split_counts";

/** The setting's value on a dashboard card, when it is a list of numbers. */
export function getSplitCounts(
  settings: DashboardCard["visualization_settings"],
): number[] {
  const counts: unknown = settings?.[SPLIT_COUNTS_SETTING];
  return Array.isArray(counts)
    ? counts.filter((count): count is number => typeof count === "number")
    : [];
}

/**
 * The setting, on the dashboard card, that says for each of its questions, by position, which
 * saved question it was copied from. `null` for one that wasn't.
 */
export const ORIGIN_QUESTIONS_SETTING = "prototype.origin_questions";

/** The setting's value on a dashboard card, by the position of its questions. */
export function getOriginQuestions(
  settings: DashboardCard["visualization_settings"],
): (OriginQuestion | null)[] {
  const origins: unknown = settings?.[ORIGIN_QUESTIONS_SETTING];
  return Array.isArray(origins)
    ? origins.map((origin: unknown) =>
        isObject(origin) &&
        typeof origin.id === "number" &&
        typeof origin.name === "string"
          ? { id: origin.id, name: origin.name }
          : null,
      )
    : [];
}

/**
 * PROTOTYPE (Version D): the setting, on the dashboard card, that says its panel is in "advanced
 * mode": the notebook. Without it the panel is in "simple mode".
 */
export const CARD_MODE_SETTING = "prototype.card_mode";
const NOTEBOOK_MODE = "notebook";

export const isInNotebookMode = (dashcard: DashboardCard) =>
  dashcard.visualization_settings?.[CARD_MODE_SETTING] === NOTEBOOK_MODE;

/** Switches a card's panel to the notebook. There is no way back to the "simple mode". */
export const switchToNotebookMode =
  (dashcardId: DashCardId) => (dispatch: Dispatch, getState: GetState) => {
    const dashcard = readDashCard(getState, dashcardId);
    if (dashcard != null) {
      writeDashCard(dispatch, dashcardId, {
        visualization_settings: {
          ...dashcard.visualization_settings,
          [CARD_MODE_SETTING]: NOTEBOOK_MODE,
        },
      });
    }
  };

/**
 * PROTOTYPE (Version D): opens the side panel on a blank card, to pick its data. A card that was
 * started in the notebook and left blank starts over, like any other blank card.
 */
export const editBlankCardData =
  (dashcardId: DashCardId) => (dispatch: Dispatch, getState: GetState) => {
    const dashcard = readDashCard(getState, dashcardId);
    if (dashcard != null && isInNotebookMode(dashcard)) {
      writeDashCard(dispatch, dashcardId, {
        visualization_settings: _.omit(
          dashcard.visualization_settings,
          CARD_MODE_SETTING,
        ),
      });
    }
    dispatch(editCardQuery(dashcardId));
  };

type DraftCard = {
  card: Card;
  splitCount: number;
  originQuestion?: OriginQuestion;
};

/**
 * The x-axis and the split of a series' chart, in the order of its query's groupings: the card's
 * groupings first, then what the series is broken out by. Without them, a chart picks the
 * grouping with more values as the x-axis, which can put a breakout there.
 */
function getChartColumns(question: Question) {
  const query = question.query();
  const stageIndex = -1;
  const breakoutCount = Lib.breakouts(query, stageIndex).length;
  if (breakoutCount < 2) {
    return {};
  }
  const names = Lib.returnedColumns(query, stageIndex).map(
    (column) => Lib.displayInfo(query, stageIndex, column).name,
  );
  return {
    "graph.dimensions": names.slice(0, breakoutCount),
    "graph.metrics": names.slice(breakoutCount),
  };
}

function toCard(series: BuiltSeries, question: Question): EditedCard {
  const card = question.card();
  return {
    ...card,
    id: series.cardId,
    // Version C: a query that measures nothing yet is titled as its panel is
    name:
      series.value == null &&
      isVersionCOrLater(getPrototypeSetting(PROTOTYPE_VERSION))
        ? t`New question`
        : getSeriesLabel(series),
    visualization_settings: {
      ...card.visualization_settings,
      ...getChartColumns(question),
    },
    hasEditedQuery: true,
  };
}

/**
 * The questions a draft puts on its dashboard card, the first one being the card's main question.
 * A series that can't be on the chart yet is left out. While no series can, the card shows the
 * rows of its first series' table.
 */
function getDraftCards(
  draft: CardDraft,
  previousCard: Card | undefined,
): DraftCard[] {
  const cards = draft.series.flatMap((series): DraftCard[] => {
    if (series.kind === "linked") {
      return [{ card: series.card, splitCount: 0 }];
    }
    const question = getSeriesQuestion(
      series,
      draft.breakouts,
      draft.view,
      draft.splits,
    );
    return question == null
      ? []
      : [
          {
            card: toCard(series, withPickedDisplay(question, previousCard)),
            splitCount: getSeriesSplits(draft.splits, series.id).length,
            originQuestion: series.originQuestion,
          },
        ];
  });
  if (cards.length > 0) {
    return cards;
  }
  const firstBuiltSeries = draft.series.find(isBuiltSeries);
  return firstBuiltSeries == null
    ? []
    : [
        {
          card: toCard(firstBuiltSeries, firstBuiltSeries.sourceQuestion),
          splitCount: 0,
        },
      ];
}

/**
 * PROTOTYPE (Version D): the setting, on the dashboard card, with the title it keeps from the
 * question it started as. It tells that title from one typed by hand.
 */
export const ORIGINAL_TITLE_SETTING = "prototype.original_title";

/**
 * The title settings of a card after its data changes. It keeps the title of the saved question it
 * starts with, for as long as that is its first series: otherwise it would be named after the first
 * thing the question calculates. A title typed by hand always stays.
 */
export function getTitleSettings(
  previous: DashboardCard,
  firstSeries: SeriesDraft | undefined,
): DashboardCard["visualization_settings"] {
  const settings = previous.visualization_settings ?? {};
  const title: unknown = settings["card.title"];
  const originalTitle: unknown = settings[ORIGINAL_TITLE_SETTING];
  if (typeof title === "string" && title !== originalTitle) {
    return { "card.title": title };
  }
  if (firstSeries?.kind !== "built") {
    return {};
  }
  const previousCard = isQuestionDashCard(previous) ? previous.card : null;
  const isSameSeries =
    previousCard != null &&
    (firstSeries.cardId === previousCard.id ||
      firstSeries.restoredFromCardId === previousCard.id);
  // the panel hasn't changed the card yet: it is still the question as it was saved
  const isSavedQuestion =
    previousCard?.type === "question" && settings[SPLIT_COUNTS_SETTING] == null;
  const keptTitle = isSavedQuestion ? previousCard.name : originalTitle;
  const nextTitle =
    firstSeries.originQuestion?.name ?? (isSameSeries ? keptTitle : null);
  return typeof nextTitle === "string"
    ? { "card.title": nextTitle, [ORIGINAL_TITLE_SETTING]: nextTitle }
    : {};
}

/** Shows a card's series and groupings on its dashboard card, and runs their queries. */
export const applyCardDraft =
  ({ dashcardId, draft }: { dashcardId: DashCardId; draft: CardDraft }) =>
  (dispatch: Dispatch, getState: GetState) => {
    rememberCardDraft(dashcardId, draft);
    const previous = readDashCard(getState, dashcardId);
    if (previous == null) {
      return;
    }
    const wasQuestionCard = isQuestionDashCard(previous);
    const draftCards = getDraftCards(
      draft,
      wasQuestionCard ? previous.card : undefined,
    );
    const [card, ...series] = draftCards.map((draftCard) => draftCard.card);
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
    const keepsTitle =
      getPrototypeSetting(PROTOTYPE_VERSION) === "vd" &&
      !isStandaloneCard(dashcardId);
    const firstSeries = draft.series.find(
      (draftSeries) => draftSeries.cardId === card.id,
    );
    writeDashCard(dispatch, dashcardId, {
      card,
      card_id: card.id,
      series,
      visualization_settings: {
        // A card that the visualizer combined becomes a card of this
        // panel: without its visualizer settings, it shows these series
        ...(wasQuestionCard
          ? _.omit(
              previous.visualization_settings,
              "visualization",
              ...(keepsTitle ? ["card.title", ORIGINAL_TITLE_SETTING] : []),
            )
          : _.pick(previous.visualization_settings ?? {}, CARD_MODE_SETTING)),
        ...(keepsTitle ? getTitleSettings(previous, firstSeries) : {}),
        [LINKED_CARD_IDS_SETTING]: linkedCardIds,
        [SPLIT_COUNTS_SETTING]: draftCards.map(
          (draftCard) => draftCard.splitCount,
        ),
        [ORIGIN_QUESTIONS_SETTING]: draftCards.map(
          (draftCard) => draftCard.originQuestion ?? null,
        ),
      },
      parameter_mappings: parameterMappings,
    });
    if (isStandaloneCard(dashcardId)) {
      [card, ...series].forEach((seriesCard) =>
        loadStandaloneCardData(dispatch, dashcardId, seriesCard),
      );
      return;
    }
    const dashcard = getDashCardById(getState(), dashcardId);
    [card, ...series].forEach((seriesCard) =>
      dispatch(
        fetchCardData(seriesCard, dashcard, { reload: true, clearCache: true }),
      ),
    );
  };

type PickedSource =
  | { kind: "table"; tableId: SourceId }
  | { kind: "metric"; tableId: SourceId; card: Card }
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
  return tableId == null ? null : { kind: "metric", tableId, card };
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
 * The draft with a saved question added. What the question measures becomes series of the card's
 * own, and what it groups by is merged into the card's groupings: the saved question itself
 * doesn't change. A question that measures nothing, or is written in SQL, has nothing to merge,
 * so it is linked and shown as it is.
 */
function addQuestion(draft: CardDraft, card: Card, getState: GetState) {
  const question = selectQuestionFromCardBuilder(getState())(card);
  const { isNative } = Lib.queryDisplayInfo(question.query());
  const read = isNative
    ? null
    : readQuestionSeries(question, {
        fallbackName: card.name,
        getSeriesId: () => createDraftId("series"),
        getCardId: () => generateAdhocCardId(),
        originQuestion: { id: card.id, name: card.name },
      });
  if (read == null || read.series.some((series) => series.value == null)) {
    const linked: SeriesDraft = {
      kind: "linked",
      id: createDraftId("series"),
      cardId: card.id,
      card,
    };
    return addSeries(draft, linked);
  }
  const merged = addQuestionSeries(
    draft,
    read.series,
    read.columns.filter((column) => column != null),
  );
  // the first thing on a card brings its time unit and the dates it shows
  return draft.series.length > 0
    ? merged
    : {
        ...merged,
        view: {
          unit: read.unit ?? draft.view.unit,
          range: read.range ?? draft.view.range,
        },
      };
}

type AddedSeries = {
  dashcardId: DashCardId;
  draft: CardDraft;
  sourceId: SourceId;
  measureId?: number;
};

/**
 * Adds a series to a card from a pick in the series picker. `sourceId` is a table's id, or a
 * `card__` id for a metric, a model or a question. A measure is the id of its table and
 * `measureId`.
 */
export const addCardSeries =
  (added: AddedSeries) => async (dispatch: Dispatch, getState: GetState) => {
    const draft = await buildDraftWithSeries(added, dispatch, getState);
    if (draft != null) {
      dispatch(applyCardDraft({ dashcardId: added.dashcardId, draft }));
    }
  };

/** The card's draft with the picked series added; `null` when there is nothing to add. */
async function buildDraftWithSeries(
  { dashcardId, draft, sourceId, measureId }: AddedSeries,
  dispatch: Dispatch,
  getState: GetState,
): Promise<CardDraft | null> {
  const source: PickedSource | null =
    measureId != null
      ? { kind: "measure", tableId: sourceId, measureId }
      : await resolveSource(sourceId, dispatch, getState);
  if (source == null) {
    return null;
  }
  // several series can be added in a row: each goes on top of the ones added while it loaded
  const getDraft = () => getRememberedCardDraft(dashcardId) ?? draft;
  if (source.kind === "question") {
    return addQuestion(getDraft(), source.card, getState);
  }
  const tableSeries = await buildTableSeries(
    source.tableId,
    dispatch,
    getState,
  );
  if (tableSeries == null) {
    return null;
  }
  const series =
    source.kind === "metric"
      ? {
          ...tableSeries,
          value: findMetricValue(tableSeries.base, source.card.id),
        }
      : source.kind === "measure"
        ? {
            ...tableSeries,
            value: findMeasureValue(tableSeries.base, source.measureId),
          }
        : tableSeries;
  return source.kind === "metric"
    ? addMetricSeries(
        getDraft(),
        series,
        getMetricDefaultGrouping(source.card, series),
      )
    : addSeries(getDraft(), series);
}

/** The draft of a card on the dashboard: the one being edited, or read back from the card. */
function getDashCardDraft(dashcardId: DashCardId, getState: GetState) {
  const dashcard = readDashCard(getState, dashcardId);
  if (dashcard == null || !isQuestionDashCard(dashcard)) {
    return null;
  }
  const linkedCardIds =
    dashcard.visualization_settings?.[LINKED_CARD_IDS_SETTING];
  return (
    getRememberedCardDraft(dashcardId) ??
    restoreCardDraft(
      [dashcard.card, ...(dashcard.series ?? [])],
      Array.isArray(linkedCardIds) ? linkedCardIds : [],
      selectQuestionFromCardBuilder(getState()),
      getSplitCounts(dashcard.visualization_settings),
      getOriginQuestions(dashcard.visualization_settings),
    )
  );
}

/**
 * `draft` with one part of a saved question added. `null`, with a message when it is the card
 * that can't take the part, when there is nothing to add.
 */
async function buildDraftWithQuestionPart(
  {
    cardId,
    part,
    draft,
  }: { cardId: CardId; part: QuestionPart; draft: CardDraft | null },
  dispatch: Dispatch,
  getState: GetState,
): Promise<CardDraft | null> {
  const source = await resolveSource(
    getQuestionVirtualTableId(cardId),
    dispatch,
    getState,
  );
  if (source?.kind !== "question") {
    return null;
  }
  const question = selectQuestionFromCardBuilder(getState())(source.card);
  const parts = readQuestionParts(question, source.card.name, {
    id: source.card.id,
    name: source.card.name,
  });
  if (parts == null || draft == null) {
    return null;
  }
  const nextDraft = addQuestionPart(draft, parts, part);
  if (nextDraft == null) {
    dispatch(
      addUndo({
        message: t`This card can’t be grouped by that column, or is already.`,
        icon: "warning",
      }),
    );
  }
  return nextDraft;
}

/**
 * A new standalone card, e.g. for a document, with one part of a saved question. `null` when the
 * part can't be shown.
 */
export const createStandaloneQuestionPartCard =
  ({ cardId, part }: { cardId: CardId; part: QuestionPart }) =>
  async (dispatch: Dispatch, getState: GetState) => {
    const draft = await buildDraftWithQuestionPart(
      { cardId, part, draft: EMPTY_DRAFT },
      dispatch,
      getState,
    );
    if (draft == null) {
      return null;
    }
    const id = createEmptyStandaloneCard();
    dispatch(applyCardDraft({ dashcardId: id, draft }));
    return getStandaloneQuestionDashCard(id);
  };

/**
 * Adds one part of a saved question, picked in the "Add" side panel: to the card it was dropped
 * on, or else to a new card, at `position` when it was dropped on the grid. The saved question
 * doesn't change, and the "Add" panel stays open so that more can be added.
 */
export const addQuestionPartToDashboard =
  ({
    cardId,
    part,
    dashcardId,
    position,
  }: {
    cardId: CardId;
    part: QuestionPart;
    dashcardId?: DashCardId;
    position?: DroppedCardPosition;
  }) =>
  async (dispatch: Dispatch, getState: GetState) => {
    const nextDraft = await buildDraftWithQuestionPart(
      {
        cardId,
        part,
        draft:
          dashcardId == null
            ? EMPTY_DRAFT
            : getDashCardDraft(dashcardId, getState),
      },
      dispatch,
      getState,
    );
    if (nextDraft == null) {
      return;
    }
    const targetId =
      // run directly, to get the new card's id back
      dashcardId ?? addPlaceholderCard(position)(dispatch, getState);
    if (targetId != null) {
      dispatch(applyCardDraft({ dashcardId: targetId, draft: nextDraft }));
    }
  };

/**
 * Adds a question, a metric or a measure, dragged from the side panel onto a card, to that card
 * as a series. The "Add" panel stays open and the card isn't selected, so more can be dragged.
 */
export const addDroppedCardSeries =
  (dropped: DroppedSeries) =>
  async (dispatch: Dispatch, getState: GetState) => {
    // run directly, to get the draft back
    const draft = await getDroppedCardSeriesDraft(dropped)(dispatch, getState);
    if (draft != null) {
      dispatch(applyCardDraft({ dashcardId: dropped.dashcardId, draft }));
    }
  };

type DroppedSeries = {
  dashcardId: DashCardId;
  item:
    | { kind: "question"; cardId: CardId }
    | { kind: "measure"; measureId: number; tableId: TableId };
};

/**
 * PROTOTYPE ("Drop confirmation"): what a card would become with the dropped question, metric or
 * measure as a series, without changing the card yet. `null` when there is nothing to add.
 */
export const getDroppedCardSeriesDraft =
  ({ dashcardId, item }: DroppedSeries) =>
  async (dispatch: Dispatch, getState: GetState) => {
    const draft = getDashCardDraft(dashcardId, getState);
    if (draft == null) {
      return null;
    }
    return buildDraftWithSeries(
      {
        dashcardId,
        draft,
        ...(item.kind === "measure"
          ? { sourceId: item.tableId, measureId: item.measureId }
          : { sourceId: getQuestionVirtualTableId(item.cardId) }),
      },
      dispatch,
      getState,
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
    const dashcard = readDashCard(getState, dashcardId);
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
    writeDashCard(dispatch, dashcardId, {
      card: withDisplay(dashcard.card, true),
      series: (dashcard.series ?? []).map((card) => withDisplay(card, false)),
      visualization_settings: {
        ...settings,
        series_settings: seriesSettings,
      },
    });
  };

/**
 * PROTOTYPE: puts a SQL query on a dashboard card, and runs it. A SQL card that the dashboard
 * owns (not saved yet, or saved as a dashboard question) changes in place; any other one becomes
 * a copy that the dashboard owns, so a shared question never changes. A SQL card has one query:
 * no other series, and no card filters connected to the old one.
 */
export const applySqlCard =
  ({
    dashcardId,
    datasetQuery,
    name = t`SQL query`,
    picksDisplay = false,
  }: {
    dashcardId: DashCardId;
    datasetQuery: Card["dataset_query"];
    /** What a new card is called */
    name?: string;
    /**
     * Version C: when the result is in, the card takes the chart that suits it, unless it shows
     * a chart already that still suits the result
     */
    picksDisplay?: boolean;
  }) =>
  async (dispatch: Dispatch, getState: GetState) => {
    const previous = getDashCardById(getState(), dashcardId);
    if (previous == null) {
      return;
    }
    const previousCard = isQuestionDashCard(previous)
      ? previous.card
      : undefined;
    const keepsCard =
      previousCard != null &&
      isNativeDatasetQuery(previousCard.dataset_query) &&
      (isAdhocCard(previousCard) || previousCard.dashboard_id != null);
    const question = selectQuestionFromCardBuilder(getState())({
      ...(keepsCard ? previousCard : {}),
      display: keepsCard ? previousCard.display : "table",
      visualization_settings: keepsCard
        ? previousCard.visualization_settings
        : {},
      dataset_query: datasetQuery,
    });
    const card: EditedCard = {
      ...question.card(),
      id: keepsCard ? previousCard.id : generateAdhocCardId(),
      name: keepsCard ? previousCard.name : name,
      hasEditedQuery: true,
    };
    dispatch(
      setDashCardAttributes({
        id: dashcardId,
        attributes: {
          card,
          card_id: card.id,
          series: [],
          // a new card is a placeholder until then: it becomes a question card
          ...(keepsCard
            ? {}
            : { parameter_mappings: [], visualization_settings: {} }),
        },
      }),
    );
    const dashcard = getDashCardById(getState(), dashcardId);
    await dispatch(
      fetchCardData(card, dashcard, { reload: true, clearCache: true }),
    );
    if (!picksDisplay) {
      return;
    }
    const current = getDashCardById(getState(), dashcardId);
    const result = getDashcardData(getState(), dashcardId)?.[card.id];
    // another run, or another card, may have taken its place while this one ran
    const isSameCard =
      current != null &&
      isQuestionDashCard(current) &&
      current.card.id === card.id;
    if (!isSameCard || result == null || result.data == null) {
      return;
    }
    const display = getDefaultSqlDisplay(current.card, result);
    const keepsDisplay =
      current.card.display !== "table" &&
      getSensibleDisplays([{ card: current.card, data: result.data }]).includes(
        current.card.display,
      );
    if (!keepsDisplay && display !== current.card.display) {
      dispatch(
        setDashCardAttributes({
          id: dashcardId,
          attributes: { card: { ...current.card, display } },
        }),
      );
    }
  };

/**
 * PROTOTYPE: "Dismiss" in the SQL panel. A card that was made for the query goes away, and the
 * "Add" panel comes back. Any other card goes back to what it showed when the panel opened.
 */
export const dismissSqlCard =
  ({
    original,
    removesCard,
  }: {
    /** The card as it was when the panel opened */
    original: DashboardCard;
    removesCard: boolean;
  }) =>
  (dispatch: Dispatch, getState: GetState) => {
    if (removesCard) {
      dispatch(
        removeCardFromDashboard({
          dashcardId: original.id,
          cardId: original.card_id,
        }),
      );
      dispatch(openAddQuestionSidebar());
      return;
    }
    const current = getDashCardById(getState(), original.id);
    const hasChanged =
      current != null &&
      isQuestionDashCard(current) &&
      current.card !== original.card;
    if (hasChanged && isQuestionDashCard(original)) {
      dispatch(
        setDashCardAttributes({
          id: original.id,
          attributes: {
            card: original.card,
            card_id: original.card_id,
            series: original.series,
            parameter_mappings: original.parameter_mappings,
            visualization_settings: original.visualization_settings,
          },
        }),
      );
      dispatch(
        fetchCardData(original.card, original, {
          reload: true,
          clearCache: true,
        }),
      );
    }
    dispatch(closeSidebar());
  };
