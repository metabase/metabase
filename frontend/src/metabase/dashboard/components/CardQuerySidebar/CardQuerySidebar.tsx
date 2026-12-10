import cx from "classnames";
import { type ReactNode, useEffect, useState } from "react";
import { t } from "ttag";

import { PROTOTYPE_VERSION, usePrototypeSetting } from "metabase/prototype";
import { useDispatch, useSelector } from "metabase/redux";
import {
  ActionIcon,
  Box,
  Button,
  Flex,
  Icon,
  ScrollArea,
  SegmentedControl,
  Text,
} from "metabase/ui";
import { isQuestionDashCard } from "metabase/utils/dashboard";
import { isCartesianChart } from "metabase/viz-core";
import type { DashboardCard, QuestionDashboardCard } from "metabase-types/api";

import {
  closeSidebar as closeSidebarAction,
  openAddQuestionSidebar,
} from "../../actions/ui";
import { useDashboardContext } from "../../context";
import { getDashCardById } from "../../selectors";
import { useDashboardMode } from "../DashboardMode";

import { CardDataEditor } from "./CardDataEditor";
import S from "./CardQuerySidebar.module.css";
import { AxesSettings } from "./DisplayAxes";
import { SeriesDetail, getSeriesItems } from "./DisplaySeries";
import { ChartSettings, DisplaySettings, type StyleTab } from "./DisplayTab";
import DisplayS from "./DisplayTab.module.css";
import { SeriesQueryEditor } from "./SeriesQueryEditor";
import { SqlQueryEditor } from "./SqlQueryEditor";
import { applyCardDraft } from "./actions";
import type { CardDraft } from "./card-draft";
import { isNativeDatasetQuery } from "./summarized-query";
import { useCardDisplay } from "./use-card-display";
import { useCardDraft } from "./use-card-draft";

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

  // A card that was removed has nothing to show. In "Build", "Add" takes the panel's place; in
  // "Style" the panel closes, as there is nothing to add there.
  const dispatch = useDispatch();
  const isStyling = useDashboardMode() === "style";
  const isGone = dashcard == null || dashcard.isRemoved === true;
  useEffect(() => {
    if (isGone) {
      dispatch(isStyling ? closeSidebarAction() : openAddQuestionSidebar());
    }
  }, [isGone, isStyling, dispatch]);

  if (dashcard == null || isGone) {
    return null;
  }

  return (
    <CardPanel
      key={dashcard.id}
      dashcard={dashcard}
      startsWithNewQuery={
        "isNewQuery" in sidebar.props && sidebar.props.isNewQuery === true
      }
      startsWithNewSql={
        "isNewSql" in sidebar.props && sidebar.props.isNewSql === true
      }
      onClose={closeSidebar}
    />
  );
}

function CardPanel({
  dashcard,
  startsWithNewQuery,
  startsWithNewSql,
  onClose,
}: {
  dashcard: DashboardCard;
  /** Open on a new query in the notebook, as "New" in the "Add" panel does */
  startsWithNewQuery: boolean;
  /** Open on a new SQL query, as "New > SQL query" in the "Add" panel does */
  startsWithNewSql: boolean;
  onClose: () => void;
}) {
  const dispatch = useDispatch();
  const draft = useCardDraft(dashcard);
  const isStyling = useDashboardMode() === "style";
  const [version] = usePrototypeSetting(PROTOTYPE_VERSION);
  // The query open in the notebook: a new one (`seriesId: null`), or in Version B a series',
  // from "Edit in the notebook" on its data pill
  const [queryEditor, setQueryEditor] = useState<{
    seriesId: string | null;
  } | null>(startsWithNewQuery ? { seriesId: null } : null);
  const isEditingQuery = queryEditor != null && !isStyling;

  const handleChange = (nextDraft: CardDraft) =>
    dispatch(applyCardDraft({ dashcardId: dashcard.id, draft: nextDraft }));

  if (isStyling) {
    return (
      <Box
        component="aside"
        className={S.Sidebar}
        data-testid="card-query-sidebar"
      >
        {isQuestionDashCard(dashcard) ? (
          <StylePanel dashcard={dashcard} onClose={onClose} />
        ) : (
          <>
            <PanelHeader title={t`Card`} onClose={onClose} />
            <Text c="text-secondary" px="lg">
              {t`Add data to this card in "Build" before styling it.`}
            </Text>
          </>
        )}
      </Box>
    );
  }

  // Version B and later: a SQL card is edited as SQL, not as series and groupings
  const isSqlCard =
    version !== "a" &&
    (startsWithNewSql ||
      (isQuestionDashCard(dashcard) &&
        isNativeDatasetQuery(dashcard.card.dataset_query)));
  if (isSqlCard) {
    return (
      <Box
        component="aside"
        className={cx(S.Sidebar, S.isWide)}
        data-testid="card-query-sidebar"
      >
        <PanelHeader title={t`SQL query`} onClose={onClose} />
        <SqlQueryEditor
          dashcardId={dashcard.id}
          card={isQuestionDashCard(dashcard) ? dashcard.card : undefined}
        />
      </Box>
    );
  }

  return (
    <Box
      component="aside"
      className={cx(S.Sidebar, { [S.isWide]: isEditingQuery })}
      data-testid="card-query-sidebar"
    >
      <PanelHeader
        title={
          !isEditingQuery
            ? t`Card`
            : queryEditor.seriesId == null
              ? t`New query`
              : t`Edit query`
        }
        onClose={onClose}
      >
        {isEditingQuery && (
          <Button
            variant="subtle"
            size="compact-md"
            onClick={() => setQueryEditor(null)}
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
      </PanelHeader>
      <ScrollArea className={S.TabPanel}>
        {isEditingQuery ? (
          <SeriesQueryEditor
            key={queryEditor.seriesId ?? "new"}
            dashcardId={dashcard.id}
            draft={draft}
            seriesId={queryEditor.seriesId}
          />
        ) : (
          <CardDataEditor
            dashcardId={dashcard.id}
            draft={draft}
            onChange={handleChange}
            onEditQuery={
              version !== "a"
                ? (seriesId) => setQueryEditor({ seriesId })
                : undefined
            }
          />
        )}
      </ScrollArea>
    </Box>
  );
}

/**
 * The panel's top bar: its title, with a back arrow before it on a page that has one to go back
 * from, then the panel's buttons, the last of which closes it.
 */
function PanelHeader({
  title,
  children,
  onBack,
  onClose,
}: {
  title: string;
  children?: ReactNode;
  onBack?: () => void;
  onClose: () => void;
}) {
  return (
    <Flex className={S.Header}>
      <Flex align="center" gap="sm">
        {onBack != null && (
          <ActionIcon
            className={S.HeaderButton}
            variant="subtle"
            aria-label={t`Back`}
            onClick={onBack}
          >
            <Icon name="chevronleft" />
          </ActionIcon>
        )}
        <Text className={S.Title}>{title}</Text>
      </Flex>
      <Flex align="center" gap="md">
        {children}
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
  );
}

/**
 * The card panel in "Style": the card's display settings in the "Chart", "Display" and "Axes"
 * tabs, and a page for each series, opened from "Display". The top bar and the tabs stay in
 * place while the settings scroll. Only a chart with axes has the "Axes" tab.
 * Figma: "Replace the visualizer", nodes 156:25362, 162:6689, 162:13780 and 162:14347.
 */
function StylePanel({
  dashcard,
  onClose,
}: {
  dashcard: QuestionDashboardCard;
  onClose: () => void;
}) {
  const cardDisplay = useCardDisplay(dashcard);
  const [pickedTab, setTab] = useState<StyleTab>("chart");
  const [openSeriesKey, setOpenSeriesKey] = useState<string | null>(null);
  const { display } = dashcard.card;
  const hasAxes = isCartesianChart(display);
  const tab = hasAxes || pickedTab !== "axes" ? pickedTab : "chart";
  const seriesItems = getSeriesItems(cardDisplay, display);
  const openSeries = seriesItems.find((item) => item.key === openSeriesKey);

  if (openSeries != null) {
    return (
      <>
        <PanelHeader
          title={t`Series`}
          onBack={() => setOpenSeriesKey(null)}
          onClose={onClose}
        />
        <ScrollArea className={S.TabPanel}>
          <SeriesDetail
            item={openSeries}
            cardDisplay={cardDisplay}
            chartDisplay={display}
          />
        </ScrollArea>
      </>
    );
  }

  return (
    <>
      <PanelHeader title={t`Card`} onClose={onClose} />
      <Box className={S.TabBar}>
        <SegmentedControl
          className={DisplayS.Tabs}
          fullWidth
          aria-label={t`Style settings`}
          value={tab}
          data={[
            { value: "chart", label: t`Chart` },
            { value: "display", label: t`Display` },
            ...(hasAxes ? [{ value: "axes" as const, label: t`Axes` }] : []),
          ]}
          onChange={setTab}
        />
      </Box>
      <ScrollArea className={S.TabPanel}>
        {tab === "chart" && (
          <ChartSettings dashcard={dashcard} cardDisplay={cardDisplay} />
        )}
        {tab === "display" && (
          <DisplaySettings
            cardDisplay={cardDisplay}
            cardName={dashcard.card.name}
            seriesItems={seriesItems}
            onOpenSeries={setOpenSeriesKey}
          />
        )}
        {tab === "axes" && <AxesSettings cardDisplay={cardDisplay} />}
      </ScrollArea>
    </>
  );
}
