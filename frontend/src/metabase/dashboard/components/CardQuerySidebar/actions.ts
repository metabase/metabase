/* oxlint-disable boundaries/element-types, metabase/enforce-module-public-api --
   PROTOTYPE: the summarize wells live inside the query builder for now. To ship this, they'd move
   somewhere both the query builder and the dashboard can import from. */
import { t } from "ttag";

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
  type SummarySession,
  getSummaryQuestion,
  getSummarySession,
} from "metabase/query_builder/components/view/SummarySidebar/summary-session";
import {
  addMetricValue,
  getAvailableMetrics,
} from "metabase/query_builder/components/view/SummarySidebar/utils";
import { loadMetadataForCard } from "metabase/questions/actions";
import type { Dispatch, GetState } from "metabase/redux/store";
import { fetchTableMetadata } from "metabase/redux/tables";
import { isQuestionDashCard } from "metabase/utils/dashboard";
import { checkNotNull } from "metabase/utils/types";
import * as Lib from "metabase-lib";
import type Question from "metabase-lib/v1/Question";
import { getQuestionIdFromVirtualTableId } from "metabase-lib/v1/metadata/utils/saved-questions";
import type {
  Card,
  CardDisplayType,
  CardId,
  DashCardId,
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

import { type EditedCard, generateAdhocCardId } from "./adhoc-card";
import { rememberCardSummarySession } from "./summary-sessions";

/** Opens the side panel on a dashboard card's query. */
export const editCardQuery = (dashcardId: DashCardId) => (dispatch: Dispatch) =>
  dispatch(setSidebar({ name: SIDEBAR_NAME.cardQuery, props: { dashcardId } }));

/** Adds an empty card and opens the side panel on it, ready to pick its data. */
export const addEmptyCard = () => (dispatch: Dispatch, getState: GetState) => {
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
  dispatch(editCardQuery(dashcardId));
};

function getCardName(question: Question) {
  return question.generateQueryDescription() || t`New card`;
}

/**
 * A chart type picked by hand stays while the card's data changes; otherwise the chart type follows
 * the data. A pivot table is never carried over, and never replaced: only the wells make one.
 */
function withPickedDisplay(
  question: Question,
  previousCard: Pick<Card, "display" | "displayIsLocked">,
) {
  const hasPickedDisplay =
    previousCard.displayIsLocked === true && previousCard.display !== "pivot";
  return hasPickedDisplay && question.display() !== "pivot"
    ? question.setDisplay(previousCard.display).lockDisplay()
    : question;
}

/** Puts `question` on the dashboard card as its unsaved card `cardId`, and runs it. */
const showQuestionOnCard =
  ({
    dashcardId,
    cardId,
    question,
    isNewCard = false,
  }: {
    dashcardId: DashCardId;
    cardId: CardId;
    question: Question;
    isNewCard?: boolean;
  }) =>
  (dispatch: Dispatch, getState: GetState) => {
    const previousCard = getDashCardById(getState(), dashcardId)?.card;
    const shownQuestion =
      isNewCard || previousCard == null
        ? question
        : withPickedDisplay(question, previousCard);
    const card: EditedCard = {
      ...shownQuestion.card(),
      id: cardId,
      name: getCardName(question),
      hasEditedQuery: true,
    };
    dispatch(
      setDashCardAttributes({
        id: dashcardId,
        attributes: isNewCard
          ? {
              card,
              card_id: cardId,
              series: [],
              parameter_mappings: [],
              visualization_settings: {},
            }
          : { card },
      }),
    );
    const dashcard = getDashCardById(getState(), dashcardId);
    dispatch(fetchCardData(card, dashcard, { reload: true, clearCache: true }));
  };

/**
 * When the picked data is a metric: the table it's calculated on, and its name to find it by
 * there. `null` for a table, a model or a question.
 */
async function getMetricSource(
  sourceId: TableId,
  dispatch: Dispatch,
  getState: GetState,
) {
  const cardId = getQuestionIdFromVirtualTableId(sourceId);
  if (cardId == null) {
    return null;
  }
  const card = await runRtkEndpoint(
    { id: cardId },
    dispatch,
    cardApi.endpoints.getCard,
  );
  if (card.type !== "metric") {
    return null;
  }
  await dispatch(loadMetadataForCard(card));
  const metricQuestion = selectQuestionFromCardBuilder(getState())(card);
  return {
    tableId: Lib.sourceTableOrCardId(metricQuestion.query()),
    metricName: card.name,
  };
}

/** A summary that already holds the metric named `metricName`, when the session's table has it. */
function withMetric(session: SummarySession, metricName: string) {
  const { base, definition } = session;
  const metric = getAvailableMetrics(base, "").find(
    (metric) =>
      Lib.displayInfo(base.query, base.stageIndex, metric).displayName ===
      metricName,
  );
  return metric == null
    ? session
    : { ...session, definition: addMetricValue(base, definition, metric) };
}

/**
 * Builds an empty card's first query from the data picked for it: every row of a table, model or
 * question, or a metric on its own. `sourceId` is a table's id, or a `card__` id for the rest.
 */
export const setCardDataSource =
  ({ dashcardId, sourceId }: { dashcardId: DashCardId; sourceId: TableId }) =>
  async (dispatch: Dispatch, getState: GetState) => {
    const metricSource = await getMetricSource(sourceId, dispatch, getState);
    const tableId = metricSource == null ? sourceId : metricSource.tableId;
    if (tableId == null) {
      return;
    }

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
      return;
    }

    const tableQuestion = selectQuestionFromCardBuilder(state)({
      display: "table",
      visualization_settings: {},
      dataset_query: Lib.toJsQuery(
        Lib.queryFromTableOrCardMetadata(metadataProvider, table),
      ),
    });
    const emptySession = getSummarySession(tableQuestion, null);
    const session =
      metricSource == null
        ? emptySession
        : withMetric(emptySession, metricSource.metricName);
    rememberCardSummarySession(dashcardId, session);

    dispatch(
      showQuestionOnCard({
        dashcardId,
        cardId: generateAdhocCardId(),
        question: getSummaryQuestion(session) ?? tableQuestion,
        isNewCard: true,
      }),
    );
  };

/** Shows the summary built in the wells on its dashboard card. */
export const setCardSummary =
  ({
    dashcardId,
    session,
  }: {
    dashcardId: DashCardId;
    session: SummarySession;
  }) =>
  (dispatch: Dispatch, getState: GetState) => {
    rememberCardSummarySession(dashcardId, session);
    const dashcard = getDashCardById(getState(), dashcardId);
    const question = getSummaryQuestion(session);
    if (question == null || dashcard?.card_id == null) {
      return;
    }
    dispatch(
      showQuestionOnCard({ dashcardId, cardId: dashcard.card_id, question }),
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
    const card: EditedCard = {
      ...dashcard.card,
      display,
      displayIsLocked: true,
      hasEditedQuery: true,
    };
    dispatch(setDashCardAttributes({ id: dashcardId, attributes: { card } }));
  };
