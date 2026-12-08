import cx from "classnames";
import { useMemo, useState } from "react";
import { t } from "ttag";

import { useQuestionFromCardBuilder } from "metabase/metadata-store";
import { useDispatch, useSelector } from "metabase/redux";
import {
  ActionIcon,
  Box,
  Button,
  Flex,
  Icon,
  ScrollArea,
  Tabs,
  Text,
} from "metabase/ui";
import { isQuestionDashCard } from "metabase/utils/dashboard";
import { isCartesianChart } from "metabase/viz-core";
import type { DashboardCard, QuestionDashboardCard } from "metabase-types/api";

import { useDashboardContext } from "../../context";
import { getDashCardById } from "../../selectors";
import { useDashboardMode } from "../DashboardMode";

import { CardDataEditor } from "./CardDataEditor";
import S from "./CardQuerySidebar.module.css";
import { DisplayTab, type StyleSection, isStyleSection } from "./DisplayTab";
import { SeriesQueryEditor } from "./SeriesQueryEditor";
import { LINKED_CARD_IDS_SETTING, applyCardDraft } from "./actions";
import { type CardDraft, EMPTY_DRAFT } from "./card-draft";
import { useRememberedCardDraft } from "./card-drafts";
import { restoreCardDraft } from "./restore-session";

/**
 * PROTOTYPE: builds a dashboard card without leaving the dashboard. What the panel shows follows
 * the dashboard's mode: in "Build" what the card measures and what it's grouped by; in "Style"
 * the card's display settings. "New" in the "Add" panel opens it on the notebook editor, to
 * write a new query for the card.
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
    <CardPanel
      key={dashcard.id}
      dashcard={dashcard}
      startsWithNewQuery={
        "isNewQuery" in sidebar.props && sidebar.props.isNewQuery === true
      }
      onClose={closeSidebar}
    />
  );
}

/**
 * The card's series and groupings: the ones edited in this session or, e.g. after a reload, read
 * back from the questions on the card; again once their tables' fields have loaded.
 */
function useCardDraft(dashcard: DashboardCard): CardDraft {
  const buildQuestion = useQuestionFromCardBuilder();
  const rememberedDraft = useRememberedCardDraft(dashcard.id);
  const restoredDraft = useMemo(() => {
    if (!isQuestionDashCard(dashcard)) {
      return EMPTY_DRAFT;
    }
    const linkedCardIds =
      dashcard.visualization_settings?.[LINKED_CARD_IDS_SETTING];
    return restoreCardDraft(
      [dashcard.card, ...(dashcard.series ?? [])],
      Array.isArray(linkedCardIds) ? linkedCardIds : [],
      buildQuestion,
    );
  }, [buildQuestion, dashcard]);
  return rememberedDraft ?? restoredDraft;
}

function CardPanel({
  dashcard,
  startsWithNewQuery,
  onClose,
}: {
  dashcard: DashboardCard;
  /** Open on a new query in the notebook, as "New" in the "Add" panel does */
  startsWithNewQuery: boolean;
  onClose: () => void;
}) {
  const dispatch = useDispatch();
  const draft = useCardDraft(dashcard);
  const isStyling = useDashboardMode() === "style";
  const [isWritingQuery, setIsWritingQuery] = useState(startsWithNewQuery);
  const isEditingQuery = isWritingQuery && !isStyling;
  const isQuestionCard = isQuestionDashCard(dashcard);

  const handleChange = (nextDraft: CardDraft) =>
    dispatch(applyCardDraft({ dashcardId: dashcard.id, draft: nextDraft }));

  return (
    <Box
      component="aside"
      className={cx(S.Sidebar, { [S.isWide]: isEditingQuery })}
      data-testid="card-query-sidebar"
    >
      <Flex className={S.Header}>
        <Text className={S.Title}>
          {isEditingQuery ? t`New query` : t`Card`}
        </Text>
        <Flex align="center" gap="md">
          {isEditingQuery && (
            <Button
              variant="subtle"
              size="compact-md"
              onClick={() => setIsWritingQuery(false)}
            >{t`Done`}</Button>
          )}
          {/* PROTOTYPE: the card's overflow menu comes later; the button does nothing yet */}
          <ActionIcon
            className={S.HeaderButton}
            variant="subtle"
            aria-label={t`More`}
          >
            <Icon name="ellipsis" />
          </ActionIcon>
          <ActionIcon
            className={S.HeaderButton}
            variant="subtle"
            aria-label={t`Close`}
            onClick={onClose}
          >
            <Icon name="close" />
          </ActionIcon>
        </Flex>
      </Flex>
      {isStyling && isQuestionCard && <StylePanel dashcard={dashcard} />}
      {isStyling && !isQuestionCard && (
        <Text c="text-secondary" px="lg">
          {t`Add data to this card in "Build" before styling it.`}
        </Text>
      )}
      {isEditingQuery && (
        <ScrollArea className={S.TabPanel}>
          <SeriesQueryEditor
            dashcardId={dashcard.id}
            draft={draft}
            seriesId={null}
          />
        </ScrollArea>
      )}
      {!isStyling && !isEditingQuery && (
        <ScrollArea className={S.TabPanel}>
          <CardDataEditor
            dashcardId={dashcard.id}
            draft={draft}
            onChange={handleChange}
          />
        </ScrollArea>
      )}
    </Box>
  );
}

/** The card panel in "Style": the display settings in three tabs. Only a chart with axes has the axis tabs. */
function StylePanel({ dashcard }: { dashcard: QuestionDashboardCard }) {
  const [pickedSection, setSection] = useState<StyleSection>("display");
  const hasAxes = isCartesianChart(dashcard.card.display);
  const section = hasAxes ? pickedSection : "display";

  return (
    <>
      <Tabs
        className={S.TabBar}
        value={section}
        onChange={(value) => {
          if (isStyleSection(value)) {
            setSection(value);
          }
        }}
      >
        <Tabs.List>
          <Tabs.Tab value="display">{t`Display`}</Tabs.Tab>
          {hasAxes && <Tabs.Tab value="x-axis">{t`X-axis`}</Tabs.Tab>}
          {hasAxes && <Tabs.Tab value="y-axis">{t`Y-axis`}</Tabs.Tab>}
        </Tabs.List>
      </Tabs>
      <ScrollArea className={S.TabPanel}>
        <DisplayTab dashcard={dashcard} section={section} />
      </ScrollArea>
    </>
  );
}
