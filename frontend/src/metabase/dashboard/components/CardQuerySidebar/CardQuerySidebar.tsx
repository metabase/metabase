import cx from "classnames";
import { type ReactNode, useEffect, useState } from "react";
import { t } from "ttag";

import {
  PROTOTYPE_VERSION,
  PrototypeIcon,
  isVersionCOrLater,
  usePrototypeSetting,
} from "metabase/prototype";
import { useDispatch, useSelector } from "metabase/redux";
import {
  ActionIcon,
  Box,
  Button,
  Flex,
  Icon,
  ScrollArea,
  SegmentedControl,
  Tabs,
  Text,
} from "metabase/ui";
import { isQuestionDashCard } from "metabase/utils/dashboard";
import { isCartesianChart } from "metabase/viz-core";
import type {
  DashCardId,
  DashboardCard,
  QuestionDashboardCard,
} from "metabase-types/api";

import {
  closeSidebar as closeSidebarAction,
  openAddQuestionSidebar,
} from "../../actions/ui";
import { SIDEBAR_NAME } from "../../constants";
import { useDashboardContext } from "../../context";
import {
  getDashCardById,
  getEditingParameterInlineDashcard,
} from "../../selectors";
import { type DashboardMode, useDashboardMode } from "../DashboardMode";

import { CardDataEditor } from "./CardDataEditor";
import { CardFilterSettings, CardFiltersTab } from "./CardFilters";
import { CardNotebookPanel } from "./CardNotebookPanel";
import { CardActionsMenu, CardPanelMenu } from "./CardPanelMenu";
import S from "./CardQuerySidebar.module.css";
import { AxesSettings } from "./DisplayAxes";
import { SeriesDetail, getSeriesItems } from "./DisplaySeries";
import { ChartSettings, DisplaySettings, type StyleTab } from "./DisplayTab";
import DisplayS from "./DisplayTab.module.css";
import { NotebookPanel } from "./NotebookPanel";
import { SeriesQueryEditor } from "./SeriesQueryEditor";
import { SqlPanel } from "./SqlPanel";
import { SqlQueryEditor } from "./SqlQueryEditor";
import {
  applyCardDraft,
  editCardQuery,
  isInNotebookMode,
  switchToNotebookMode,
} from "./actions";
import type { CardDraft } from "./card-draft";
import { useStandaloneCard } from "./standalone-cards";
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
  // PROTOTYPE ("Filters tab"): while the settings of one of a card's filters are open, the panel
  // is that card's, on the page of those settings
  const isEditingFilter = sidebar.name === SIDEBAR_NAME.editParameter;
  const filterDashcard = useSelector(getEditingParameterInlineDashcard);
  const dashcardId = isEditingFilter
    ? filterDashcard?.id
    : sidebar.props.dashcardId;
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
      isEditingFilter={isEditingFilter}
      startsOnFilters={
        "isOnFilters" in sidebar.props && sidebar.props.isOnFilters === true
      }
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

/** The tabs of the card panel in "Build", in the "Filters tab" version */
type BuildTab = "chart" | "filters";

function CardPanel({
  dashcard,
  isEditingFilter,
  startsOnFilters,
  startsWithNewQuery,
  startsWithNewSql,
  onClose,
}: {
  dashcard: DashboardCard;
  /** The settings of one of the card's filters are open, in place of the panel's tabs */
  isEditingFilter: boolean;
  /** "Filters tab": open on the "Filters" tab, as the panel does after a filter is removed */
  startsOnFilters: boolean;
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
  // "Filters tab": going back from a filter's settings lands on the "Filters" tab
  const [tab, setTab] = useState<BuildTab>(
    isEditingFilter || startsOnFilters ? "filters" : "chart",
  );

  const handleChange = (nextDraft: CardDraft) =>
    dispatch(applyCardDraft({ dashcardId: dashcard.id, draft: nextDraft }));

  if (isEditingFilter) {
    return (
      <Box
        component="aside"
        className={S.Sidebar}
        data-testid="card-query-sidebar"
      >
        <CardFilterSettings
          onClose={() => {
            setTab("filters");
            dispatch(editCardQuery(dashcard.id, { isOnFilters: true }));
          }}
        />
      </Box>
    );
  }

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
  // Version C: the SQL editor as the app has it, laid out for the panel
  if (isSqlCard && isVersionCOrLater(version)) {
    return <SqlPanel dashcard={dashcard} isNew={startsWithNewSql} />;
  }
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

  // Version C: the notebook with the top bar and the buttons of the SQL panel
  if (isEditingQuery && isVersionCOrLater(version)) {
    return (
      <NotebookPanel
        key={queryEditor.seriesId ?? "new"}
        dashcard={dashcard}
        draft={draft}
        seriesId={queryEditor.seriesId}
        onExit={() => setQueryEditor(null)}
      />
    );
  }

  // Version D: a card that was switched to its "advanced mode" has the notebook as its panel
  if (version === "vd" && isInNotebookMode(dashcard)) {
    return (
      <CardNotebookPanel dashcard={dashcard} draft={draft} onClose={onClose} />
    );
  }

  // "Filters tab": the card's filters have a tab of their own, next to what the card shows
  const filtersDashcard =
    version === "d" && !isEditingQuery && isQuestionDashCard(dashcard)
      ? dashcard
      : null;
  const isFiltersTab = filtersDashcard != null && tab === "filters";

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
        {/* PROTOTYPE: Version C has the card's actions here. In the versions before it the
            button does nothing. The "Filters tab" design has no such button */}
        {isVersionCOrLater(version) && (
          <CardPanelMenu
            dashcard={dashcard}
            onEditInNotebook={
              version === "vd"
                ? () => dispatch(switchToNotebookMode(dashcard.id))
                : undefined
            }
          />
        )}
        {version !== "d" && !isVersionCOrLater(version) && (
          <ActionIcon
            className={S.HeaderButton}
            variant="subtle"
            aria-label={t`More`}
          >
            <Icon name="ellipsis" />
          </ActionIcon>
        )}
      </PanelHeader>
      {filtersDashcard != null && (
        <Box className={S.TabBar}>
          <SegmentedControl
            className={DisplayS.Tabs}
            fullWidth
            aria-label={t`Card settings`}
            value={tab}
            data={[
              { value: "chart" as const, label: t`Chart` },
              { value: "filters" as const, label: t`Filters` },
            ]}
            onChange={setTab}
          />
        </Box>
      )}
      <ScrollArea className={S.TabPanel}>
        {isFiltersTab && <CardFiltersTab dashcard={filtersDashcard} />}
        {isFiltersTab ? null : isEditingQuery ? (
          <SeriesQueryEditor
            key={queryEditor.seriesId ?? "new"}
            dashcardId={dashcard.id}
            draft={draft}
            seriesIds={
              queryEditor.seriesId == null ? [] : [queryEditor.seriesId]
            }
          />
        ) : (
          <CardDataEditor
            dashcardId={dashcard.id}
            draft={draft}
            onChange={handleChange}
            // Version D: "Edit in Notebook" in the "…" menu takes its place
            onEditQuery={
              version !== "a" && version !== "vd"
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
 * PROTOTYPE: the card panel outside a dashboard, on a standalone card, e.g. a chart in a
 * document. There is no dashboard mode to follow, so the panel has its own Build / Style switch
 * in its top bar, and a "Done" button at the bottom.
 * Figma: "Replace the visualizer", nodes 190:19689 (Build) and 190:19908 (Style).
 */
export function StandaloneCardPanel({
  cardId,
  onDuplicate,
  onDelete,
  onClose,
}: {
  /** The id of the standalone card, as `createStandaloneCard` gave it */
  cardId: DashCardId;
  /** Version D: these two are in the "…" menu, which takes both */
  onDuplicate: () => void;
  onDelete: () => void;
  onClose: () => void;
}) {
  const dispatch = useDispatch();
  const dashcard = useStandaloneCard(cardId)?.dashcard;
  const [mode, setMode] = useState<DashboardMode>("build");
  const [version] = usePrototypeSetting(PROTOTYPE_VERSION);

  if (dashcard == null) {
    return null;
  }

  const modeSwitch = (
    <SegmentedControl
      aria-label={t`Editing mode`}
      value={mode}
      itemPaddingX="lg"
      data={[
        {
          value: "build",
          ariaLabel: t`Build`,
          icon: <PrototypeIcon name="pen" />,
          withTooltip: true,
        },
        {
          value: "style",
          ariaLabel: t`Style`,
          icon: <PrototypeIcon name="paintbrush" />,
          withTooltip: true,
        },
      ]}
      onChange={setMode}
    />
  );
  const isNotebook = version === "vd" && isInNotebookMode(dashcard);
  const hasQuery = isQuestionDashCard(dashcard);
  const menu = version === "vd" && (
    <CardActionsMenu
      hasQuery={hasQuery}
      // SQL has no notebook
      canEditInNotebook={
        hasQuery && !isNativeDatasetQuery(dashcard.card.dataset_query)
      }
      onEditInNotebook={
        isNotebook
          ? undefined
          : () => {
              setMode("build");
              dispatch(switchToNotebookMode(cardId));
            }
      }
      onDuplicate={onDuplicate}
      onDelete={onDelete}
    />
  );

  if (isNotebook && mode === "build") {
    return (
      <StandaloneNotebookPanel
        dashcard={dashcard}
        title={modeSwitch}
        menu={menu}
        onClose={onClose}
      />
    );
  }

  return (
    <Box
      component="aside"
      className={cx(S.Sidebar, S.isStandalone)}
      data-testid="card-query-sidebar"
    >
      <Flex className={S.Header}>
        {modeSwitch}
        <Flex align="center" gap="md">
          {menu}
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
      {mode === "build" && (
        <ScrollArea className={S.TabPanel}>
          <StandaloneDataEditor
            dashcard={dashcard}
            onChange={(draft) =>
              dispatch(applyCardDraft({ dashcardId: cardId, draft }))
            }
          />
        </ScrollArea>
      )}
      {mode === "style" &&
        (isQuestionDashCard(dashcard) ? (
          <StylePanel dashcard={dashcard} hasTabs />
        ) : (
          <Text c="text-secondary" px="lg">
            {t`Add data to this card in "Build" before styling it.`}
          </Text>
        ))}
      <Box className={S.Footer}>
        <Button fullWidth variant="filled" onClick={onClose}>{t`Done`}</Button>
      </Box>
    </Box>
  );
}

function StandaloneNotebookPanel({
  dashcard,
  title,
  menu,
  onClose,
}: {
  dashcard: DashboardCard;
  title: ReactNode;
  menu: ReactNode;
  onClose: () => void;
}) {
  const draft = useCardDraft(dashcard);
  return (
    <CardNotebookPanel
      dashcard={dashcard}
      draft={draft}
      title={title}
      menu={menu}
      onClose={onClose}
      onFinish={onClose}
    />
  );
}

function StandaloneDataEditor({
  dashcard,
  onChange,
}: {
  dashcard: DashboardCard;
  onChange: (draft: CardDraft) => void;
}) {
  const draft = useCardDraft(dashcard);
  return (
    <CardDataEditor
      dashcardId={dashcard.id}
      draft={draft}
      onChange={onChange}
    />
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
  /** Without it the bar has no close button: the standalone panel has its own above */
  onClose?: () => void;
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
        {onClose != null && (
          <ActionIcon
            className={S.HeaderButton}
            variant="subtle"
            aria-label={t`Close`}
            onClick={onClose}
          >
            <Icon name="close" />
          </ActionIcon>
        )}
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
  hasTabs = false,
  onClose,
}: {
  dashcard: QuestionDashboardCard;
  /**
   * The standalone panel: tabs in place of the switch, as its top bar already has a switch, and
   * no "Card" title or close button, which are in that top bar
   */
  hasTabs?: boolean;
  onClose?: () => void;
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

  const tabs = [
    { value: "chart" as const, label: t`Chart` },
    { value: "display" as const, label: t`Display` },
    ...(hasAxes ? [{ value: "axes" as const, label: t`Axes` }] : []),
  ];

  return (
    <>
      {!hasTabs && <PanelHeader title={t`Card`} onClose={onClose} />}
      {hasTabs ? (
        <Tabs
          className={S.Tabs}
          value={tab}
          onChange={(value) => {
            const picked = tabs.find((item) => item.value === value);
            if (picked != null) {
              setTab(picked.value);
            }
          }}
        >
          <Tabs.List grow aria-label={t`Style settings`}>
            {tabs.map((item) => (
              <Tabs.Tab key={item.value} value={item.value}>
                {item.label}
              </Tabs.Tab>
            ))}
          </Tabs.List>
        </Tabs>
      ) : (
        <Box className={S.TabBar}>
          <SegmentedControl
            className={DisplayS.Tabs}
            fullWidth
            aria-label={t`Style settings`}
            value={tab}
            data={tabs}
            onChange={setTab}
          />
        </Box>
      )}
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
