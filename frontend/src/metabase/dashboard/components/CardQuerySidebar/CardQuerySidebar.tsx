import { type ReactNode, useMemo, useState } from "react";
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
import { useDashboardMode, useIsNotebookCardBuilder } from "../DashboardMode";

import { AddSeriesView } from "./AddSeriesView";
import S from "./CardQuerySidebar.module.css";
import {
  CardSeriesEditor,
  type SeriesColors,
  ViewBar,
} from "./CardSeriesEditor";
import { DisplayTab, type StyleSection, isStyleSection } from "./DisplayTab";
import { NotebookSeriesEditor } from "./NotebookSeriesEditor";
import { LINKED_CARD_IDS_SETTING, applyCardDraft } from "./actions";
import { type CardDraft, EMPTY_DRAFT, hasTimeBreakout } from "./card-draft";
import { useRememberedCardDraft } from "./card-drafts";
import { restoreCardDraft } from "./restore-session";
import { getSeriesColors, useCardDisplay } from "./use-card-display";

const NO_COLORS: SeriesColors = new Map();

/**
 * PROTOTYPE: builds a dashboard card without leaving the dashboard. What the panel shows follows
 * the dashboard's mode: in "Build" the card's series and groupings, where "Add series" is a state
 * of its own and where an empty card starts; in "Style" the card's display settings.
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
    <CardPanel key={dashcard.id} dashcard={dashcard} onClose={closeSidebar} />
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
  onClose,
}: {
  dashcard: DashboardCard;
  onClose: () => void;
}) {
  const dispatch = useDispatch();
  const draft = useCardDraft(dashcard);
  const [isAddingSeries, setIsAdding] = useState(draft.series.length === 0);
  const isStyling = useDashboardMode() === "style";
  const isAdding = isAddingSeries && !isStyling;
  const isQuestionCard = isQuestionDashCard(dashcard);
  const isNotebook = useIsNotebookCardBuilder();
  const SeriesEditor = isNotebook ? NotebookSeriesEditor : CardSeriesEditor;

  const handleChange = (nextDraft: CardDraft) =>
    dispatch(applyCardDraft({ dashcardId: dashcard.id, draft: nextDraft }));

  const renderData = (colors: SeriesColors) =>
    isAdding ? (
      <AddSeriesView
        dashcardId={dashcard.id}
        draft={draft}
        colors={colors}
        onChange={handleChange}
      />
    ) : (
      <SeriesEditor
        draft={draft}
        colors={colors}
        onChange={handleChange}
        onAddSeries={() => setIsAdding(true)}
      />
    );

  return (
    <Box
      component="aside"
      className={S.Sidebar}
      data-testid="card-query-sidebar"
    >
      <Flex className={S.Header}>
        <Text className={S.Title}>{isAdding ? t`Add series` : t`Card`}</Text>
        {isAdding ? (
          <Button
            variant="subtle"
            size="compact-md"
            onClick={() => setIsAdding(false)}
          >{t`Done`}</Button>
        ) : (
          <ActionIcon variant="subtle" aria-label={t`Close`} onClick={onClose}>
            <Icon name="close" />
          </ActionIcon>
        )}
      </Flex>
      {isStyling && isQuestionCard && <StylePanel dashcard={dashcard} />}
      {isStyling && !isQuestionCard && (
        <Text c="text-secondary" px="lg">
          {t`Add a series to this card in "Build" before styling it.`}
        </Text>
      )}
      {!isStyling && (
        <ScrollArea className={S.TabPanel}>
          {isQuestionCard ? (
            <WithSeriesColors dashcard={dashcard}>
              {renderData}
            </WithSeriesColors>
          ) : (
            renderData(NO_COLORS)
          )}
        </ScrollArea>
      )}
      {/* the Notebook variant has these under its time grouping */}
      {!isStyling && !isAdding && !isNotebook && hasTimeBreakout(draft) && (
        <ViewBar draft={draft} onChange={handleChange} />
      )}
    </Box>
  );
}

/** Gives its content the color each series has on the card's chart. */
function WithSeriesColors({
  dashcard,
  children,
}: {
  dashcard: QuestionDashboardCard;
  children: (colors: SeriesColors) => ReactNode;
}) {
  const cardDisplay = useCardDisplay(dashcard);
  const colors = useMemo(() => getSeriesColors(cardDisplay), [cardDisplay]);
  return <>{children(colors)}</>;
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
