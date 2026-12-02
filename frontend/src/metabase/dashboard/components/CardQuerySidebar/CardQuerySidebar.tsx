/* oxlint-disable boundaries/element-types, metabase/enforce-module-public-api --
   PROTOTYPE: the summarize wells live inside the query builder for now. To ship this, they'd move
   somewhere both the query builder and the dashboard can import from. */
import { useMemo, useState } from "react";
import { t } from "ttag";

import { useQuestionFromCardBuilder } from "metabase/metadata-store";
import type { SummarySession } from "metabase/query_builder/components/view/SummarySidebar/summary-session";
import { useDispatch, useSelector } from "metabase/redux";
import {
  ActionIcon,
  Box,
  Flex,
  Icon,
  ScrollArea,
  SegmentedControl,
  Text,
} from "metabase/ui";
import { isQuestionDashCard } from "metabase/utils/dashboard";
import type { QuestionDashboardCard, TableId } from "metabase-types/api";

import { useDashboardContext } from "../../context";
import { getDashCardById } from "../../selectors";

import S from "./CardQuerySidebar.module.css";
import { CardSummaryEditor } from "./CardSummaryEditor";
import { DataSourcePicker } from "./DataSourcePicker";
import { DisplayTab } from "./DisplayTab";
import { setCardDataSource, setCardSummary } from "./actions";
import { restoreSummarySession } from "./restore-session";
import { getCardSummarySession } from "./summary-sessions";

/**
 * PROTOTYPE: builds a dashboard card's query without leaving the dashboard. An empty card asks
 * for its data first; from then on the panel shows the summarize wells.
 */
export function CardQuerySidebar() {
  const dispatch = useDispatch();
  const { sidebar, closeSidebar } = useDashboardContext();
  const { dashcardId } = sidebar.props;
  const dashcard = useSelector((state) =>
    dashcardId == null ? undefined : getDashCardById(state, dashcardId),
  );

  if (dashcard == null) {
    return null;
  }

  const handlePickData = (sourceId: TableId) =>
    dispatch(setCardDataSource({ dashcardId: dashcard.id, sourceId }));

  return (
    <Box
      component="aside"
      className={S.Sidebar}
      data-testid="card-query-sidebar"
    >
      <Flex className={S.Header}>
        <Text className={S.Title}>
          {isQuestionDashCard(dashcard) ? t`Edit card` : t`New card`}
        </Text>
        <ActionIcon
          variant="subtle"
          aria-label={t`Close`}
          onClick={closeSidebar}
        >
          <Icon name="close" />
        </ActionIcon>
      </Flex>
      {isQuestionDashCard(dashcard) ? (
        <CardQueryTabs key={dashcard.id} dashcard={dashcard} />
      ) : (
        <DataSourcePicker key={dashcard.id} onChange={handlePickData} />
      )}
    </Box>
  );
}

function CardQueryTabs({ dashcard }: { dashcard: QuestionDashboardCard }) {
  const dispatch = useDispatch();
  const buildQuestion = useQuestionFromCardBuilder();
  const [editedSession, setEditedSession] = useState(
    () => getCardSummarySession(dashcard.id) ?? null,
  );
  // a card whose wells aren't remembered, e.g. an existing question or after a reload, gets them
  // read back from its query; again once its table's fields have loaded
  const restoredSession = useMemo(
    () => restoreSummarySession(buildQuestion(dashcard.card)),
    [buildQuestion, dashcard.card],
  );
  const session = editedSession ?? restoredSession;
  const [tab, setTab] = useState<"data" | "display">("data");

  const handleChange = (nextSession: SummarySession) => {
    setEditedSession(nextSession);
    dispatch(setCardSummary({ dashcardId: dashcard.id, session: nextSession }));
  };

  return (
    <>
      <Box className={S.TabBar}>
        <SegmentedControl
          fullWidth
          aria-label={t`Card settings`}
          value={tab}
          data={[
            { value: "data", label: t`Data` },
            { value: "display", label: t`Display` },
          ]}
          onChange={setTab}
        />
      </Box>
      <ScrollArea className={S.TabPanel}>
        {tab === "data" ? (
          <CardSummaryEditor session={session} onChange={handleChange} />
        ) : (
          <DisplayTab dashcard={dashcard} />
        )}
      </ScrollArea>
    </>
  );
}
