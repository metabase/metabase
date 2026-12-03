import { useMemo, useState } from "react";
import { t } from "ttag";

import { useQuestionFromCardBuilder } from "metabase/metadata-store";
import { useSelector } from "metabase/redux";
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
import type { QuestionDashboardCard } from "metabase-types/api";

import { useDashboardContext } from "../../context";
import { getDashCardById } from "../../selectors";

import S from "./CardQuerySidebar.module.css";
import { CardSeriesEditor } from "./CardSeriesEditor";
import { DisplayTab } from "./DisplayTab";
import { LINKED_CARD_IDS_SETTING } from "./actions";
import { EMPTY_DRAFT } from "./card-draft";
import { useRememberedCardDraft } from "./card-drafts";
import { restoreCardDraft } from "./restore-session";

/**
 * PROTOTYPE: builds a dashboard card without leaving the dashboard. An empty card asks for its
 * first series; from then on the panel shows the card's series and groupings, and its display.
 */
export function CardQuerySidebar() {
  const { sidebar, closeSidebar } = useDashboardContext();
  const { dashcardId } = sidebar.props;
  const dashcard = useSelector((state) =>
    dashcardId == null ? undefined : getDashCardById(state, dashcardId),
  );

  if (dashcard == null) {
    return null;
  }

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
        <CardSeriesEditor
          key={dashcard.id}
          dashcardId={dashcard.id}
          draft={EMPTY_DRAFT}
        />
      )}
    </Box>
  );
}

function CardQueryTabs({ dashcard }: { dashcard: QuestionDashboardCard }) {
  const buildQuestion = useQuestionFromCardBuilder();
  const rememberedDraft = useRememberedCardDraft(dashcard.id);
  // a card whose series aren't remembered, e.g. after a reload, gets them read back from the
  // questions on it; again once their tables' fields have loaded
  const restoredDraft = useMemo(() => {
    const linkedCardIds =
      dashcard.visualization_settings?.[LINKED_CARD_IDS_SETTING];
    return restoreCardDraft(
      [dashcard.card, ...(dashcard.series ?? [])],
      Array.isArray(linkedCardIds) ? linkedCardIds : [],
      buildQuestion,
    );
  }, [
    buildQuestion,
    dashcard.card,
    dashcard.series,
    dashcard.visualization_settings,
  ]);
  const draft = rememberedDraft ?? restoredDraft;
  const [tab, setTab] = useState<"data" | "display">("data");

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
          <CardSeriesEditor dashcardId={dashcard.id} draft={draft} />
        ) : (
          <DisplayTab dashcard={dashcard} />
        )}
      </ScrollArea>
    </>
  );
}
