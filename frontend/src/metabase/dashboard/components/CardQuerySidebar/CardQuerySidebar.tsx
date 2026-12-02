/* oxlint-disable boundaries/element-types, metabase/enforce-module-public-api --
   PROTOTYPE: the summarize wells live inside the query builder for now. To ship this, they'd move
   somewhere both the query builder and the dashboard can import from. */
import { useState } from "react";
import { t } from "ttag";

import { useQuestionFromCardBuilder } from "metabase/metadata-store";
import { getSummarySession } from "metabase/query_builder/components/view/SummarySidebar/summary-session";
import type { SummarySession } from "metabase/query_builder/components/view/SummarySidebar/summary-session";
import { useDispatch, useSelector } from "metabase/redux";
import {
  ActionIcon,
  Box,
  Flex,
  Icon,
  ScrollArea,
  Tabs,
  Text,
} from "metabase/ui";
import { isQuestionDashCard } from "metabase/utils/dashboard";
import type { QuestionDashboardCard, TableId } from "metabase-types/api";

import { useDashboardContext } from "../../context";
import { getDashCardById } from "../../selectors";

import S from "./CardQuerySidebar.module.css";
import { CardSummaryEditor } from "./CardSummaryEditor";
import { DataSourcePicker } from "./DataSourcePicker";
import { setCardDataSource, setCardSummary } from "./actions";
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
        <Text className={S.Title}>{t`New card`}</Text>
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
  // a card whose wells aren't remembered, e.g. after a reload, is summarized from what it shows
  const [session, setSession] = useState<SummarySession>(
    () =>
      getCardSummarySession(dashcard.id) ??
      getSummarySession(buildQuestion(dashcard.card), null),
  );

  const handleChange = (nextSession: SummarySession) => {
    setSession(nextSession);
    dispatch(setCardSummary({ dashcardId: dashcard.id, session: nextSession }));
  };

  return (
    <Tabs defaultValue="data" className={S.Tabs}>
      <Tabs.List className={S.TabList}>
        <Tabs.Tab value="data">{t`Data`}</Tabs.Tab>
        <Tabs.Tab value="display">{t`Display`}</Tabs.Tab>
      </Tabs.List>
      <Tabs.Panel value="data" className={S.TabPanel}>
        <ScrollArea h="100%">
          <CardSummaryEditor session={session} onChange={handleChange} />
        </ScrollArea>
      </Tabs.Panel>
      <Tabs.Panel value="display" className={S.TabPanel}>
        <ScrollArea h="100%">
          <Text className={S.Note}>
            {t`The chart type follows the data for now. Display settings come later.`}
          </Text>
        </ScrollArea>
      </Tabs.Panel>
    </Tabs>
  );
}
