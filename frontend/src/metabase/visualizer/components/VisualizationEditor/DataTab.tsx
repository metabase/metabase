import { useDroppable } from "@dnd-kit/core";
import cx from "classnames";
import { type ReactNode, useEffect, useMemo, useRef, useState } from "react";
import { useUnmount } from "react-use";
import { t } from "ttag";

import { ColorSelector } from "metabase/common/components/ColorSelector";
import { useDispatch, useSelector } from "metabase/redux";
import {
  ActionIcon,
  Box,
  Button,
  Flex,
  Icon,
  Popover,
  Text,
  TextInput,
  TextInputBlurChange,
} from "metabase/ui";
import { getNamedAccentColors } from "metabase/ui/colors/groups";
import { getVisualizationType } from "metabase/visualizer/selectors";
import {
  groupSingleQuestion,
  removeDataSource,
} from "metabase/visualizer/visualizer.slice";
import type {
  CardId,
  DashboardId,
  IconName,
  VisualizerDataSource,
  VisualizerDimensionKind,
} from "metabase-types/api";

import S from "./DataTab.module.css";
import { InspectorSection } from "./InspectorControls";
import {
  type AxisCategory,
  AxisCategoryOptions,
  KIND_ICONS,
  QuestionPicker,
  type SeriesItem,
  useAxisActions,
  useSeriesData,
} from "./SeriesManager";
import { isNumberChart } from "./card-axis";
import {
  EDITOR_SERIES_DROP_ID,
  getDraggedCardId,
  setEditorSeriesDropHandler,
} from "./editor-series-drop";
import { SeriesSettings, useUpdateSeriesSettings } from "./settings";
import { useOpenEditorSeries } from "./use-open-editor-series";

/*
 * PROTOTYPE: the "Data" tab of the settings panel in the new design
 * (Figma: "Replace the visualizer", nodes 42:4172, 42:4651, 42:4833).
 * It does what the old tab does, in three views:
 * - "default": the dimension the chart is grouped by, and its series;
 * - "dimensions": every dimension the chart can be grouped by ("See all");
 * - "add-series": the questions and metrics that can be added ("Add").
 * The panel's top bar shows a back button in the last two.
 */
export type DataTabView = "default" | "dimensions" | "add-series";

// How many dimensions the default view lists before "See all".
const MAX_SHARED_DIMENSIONS = 5;

// The design uses the "label" icon for categories.
const DIMENSION_ICONS: Record<VisualizerDimensionKind, IconName> = {
  ...KIND_ICONS,
  category: "label",
};

const hasOptions = (category: AxisCategory, sources: VisualizerDataSource[]) =>
  category.kind === "time" ||
  sources.some(
    (source) => (category.optionsBySource[source.id]?.length ?? 0) > 1,
  );

const filterCategories = (categories: AxisCategory[], search: string) => {
  const query = search.trim().toLowerCase();
  return query
    ? categories.filter((category) =>
        category.name.toLowerCase().includes(query),
      )
    : categories;
};

export function DataTab({
  dashboardId,
  onAddSeries,
  view,
  onChangeView,
}: {
  dashboardId: DashboardId | undefined;
  /** Opens the questions to add; without it, the tab shows its own picker */
  onAddSeries?: () => void;
  view: DataTabView;
  onChangeView: (view: DataTabView) => void;
}) {
  const {
    isLoading,
    dataSources,
    dimensionOverrides,
    mainSourceId,
    axisColumn,
    seriesBySource,
    optionsByCard,
    sourceColumns,
    orderedSources,
    categories,
    axis,
    unsupportedSources,
  } = useSeriesData();
  const dispatch = useDispatch();
  const { selectCategory, changeUnit, changeColumn } = useAxisActions({
    axis,
    sources: orderedSources,
    optionsByCard,
    sourceColumns,
  });
  const [search, setSearch] = useState("");
  // The options of the selected dimension start collapsed.
  const [isDimensionExpanded, setDimensionExpanded] = useState(false);

  // PROTOTYPE: a number chart (a big number, a gauge) of one question has no
  // x-axis. A pick in "Group by" groups the question by that dimension, and
  // the chart becomes a line or bar chart.
  const display = useSelector(getVisualizationType);
  const isUngroupedNumber =
    isNumberChart(display) && orderedSources.length === 1;
  const canChangeAxis =
    (axis != null && unsupportedSources.length === 0) || isUngroupedNumber;
  const listedCategories = useMemo(
    () =>
      isUngroupedNumber
        ? categories.filter((category) => category.kind !== "numeric")
        : categories,
    [categories, isUngroupedNumber],
  );
  const groupNumberBy = (category: AxisCategory) => {
    const [mainSource] = orderedSources;
    const columns = category.optionsBySource[mainSource.id] ?? [];
    const column =
      columns.find((option) => option.sourceFieldId === null) ?? columns[0];
    if (column) {
      dispatch(groupSingleQuestion({ cardId: mainSource.sourceId, column }));
    }
  };
  const pickCategory = (category: AxisCategory) =>
    isUngroupedNumber ? groupNumberBy(category) : selectCategory(category);

  const sharedCategories = useMemo(() => {
    const matching = filterCategories(listedCategories, search);
    const visible = matching.slice(0, MAX_SHARED_DIMENSIONS);
    // The selected dimension is always in the list, in place of the last one.
    const selected = matching.find((category) => category.key === axis?.key);
    return selected && !visible.includes(selected)
      ? [...visible.slice(0, MAX_SHARED_DIMENSIONS - 1), selected]
      : visible;
  }, [listedCategories, search, axis?.key]);

  const handleSelectCategory = (category: AxisCategory) => {
    if (category.key === axis?.key) {
      setDimensionExpanded((value) => !value);
    } else {
      pickCategory(category);
      setDimensionExpanded(false);
    }
  };

  // Another tab, or a chart type without this tab, starts from the default view.
  useUnmount(() => onChangeView("default"));

  const changeView = (nextView: DataTabView) => {
    setSearch("");
    onChangeView(nextView);
  };

  if (view === "add-series" && axis) {
    return (
      <InspectorSection withBorder={false} fill>
        <QuestionPicker
          isEmbedded
          axis={axis}
          usedSourceIds={dataSources.map((source) => source.id)}
          dashboardId={dashboardId}
          onClose={() => changeView("default")}
        />
      </InspectorSection>
    );
  }

  if (view === "dimensions" && canChangeAxis) {
    return (
      <InspectorSection withBorder={false}>
        <TextInput
          autoFocus
          aria-label={t`Search fields`}
          placeholder={t`Search fields`}
          value={search}
          onChange={(event) => setSearch(event.currentTarget.value)}
        />
        <Box>
          {filterCategories(listedCategories, search).map((category) => (
            <DimensionRow
              key={category.key}
              category={category}
              isSelected={category.key === axis?.key}
              onClick={() => {
                if (category.key !== axis?.key) {
                  pickCategory(category);
                }
                changeView("default");
              }}
            />
          ))}
        </Box>
      </InspectorSection>
    );
  }

  return (
    <>
      <SeriesDropZone>
        <InspectorSection>
          <Flex className={S.SectionHeader}>
            <Text className={S.SectionTitle}>{t`Series`}</Text>
            {/* a number card takes a question that shares a dimension with
                it, through the "Add questions" sidebar only */}
            {(axis || (isUngroupedNumber && onAddSeries)) && (
              <Button
                variant="subtle"
                size="compact-md"
                leftSection={<Icon name="add" />}
                onClick={onAddSeries ?? (() => changeView("add-series"))}
              >{t`Add`}</Button>
            )}
          </Flex>
          <Box className={S.Well}>
            {orderedSources.flatMap((source) => {
              const options = optionsByCard[source.sourceId];
              const isMain = source.id === mainSourceId;
              const regroupNote =
                dimensionOverrides[source.id] && options?.supported
                  ? options.current
                    ? t`Regrouped for this chart. The question is grouped by ${options.current.displayName}.`
                    : t`Grouped for this chart. It has no grouping of its own.`
                  : undefined;
              // A number chart has no series of its own: it shows the number
              // of its question, so the question stands for the series.
              if (isUngroupedNumber) {
                return [
                  <Box key={source.id} className={S.Pill}>
                    <Icon name="number" c="text-secondary" />
                    <PillText title={source.name} subtitle={t`Number`} />
                  </Box>,
                ];
              }
              return (seriesBySource[source.id] ?? []).map((item) => (
                <SeriesRow
                  key={item.key}
                  item={item}
                  source={source}
                  isMain={isMain}
                  regroupNote={regroupNote}
                />
              ));
            })}
          </Box>
        </InspectorSection>
      </SeriesDropZone>

      <InspectorSection>
        <Flex className={S.SectionHeader}>
          <Text className={S.SectionTitle}>{t`Group by`}</Text>
          {canChangeAxis && (
            <Button
              variant="subtle"
              size="compact-md"
              onClick={() => changeView("dimensions")}
            >{t`See all`}</Button>
          )}
        </Flex>
        {canChangeAxis ? (
          <>
            <TextInput
              aria-label={t`Search fields`}
              placeholder={t`Search fields`}
              value={search}
              onChange={(event) => setSearch(event.currentTarget.value)}
            />
            <Box className={S.Dimensions}>
              <Text className={S.ListLabel}>
                {isUngroupedNumber
                  ? t`Pick a dimension to turn this number into a chart`
                  : t`Shared dimensions`}
              </Text>
              <Box>
                {sharedCategories.map((category) => {
                  const isSelected = category.key === axis?.key;
                  const canExpand =
                    axis != null &&
                    isSelected &&
                    hasOptions(category, orderedSources);
                  return (
                    <Box key={category.key}>
                      <DimensionRow
                        category={category}
                        isSelected={isSelected}
                        isExpanded={canExpand ? isDimensionExpanded : undefined}
                        onClick={() => handleSelectCategory(category)}
                      />
                      {axis && canExpand && isDimensionExpanded && (
                        <Box className={S.DimensionOptions}>
                          <AxisCategoryOptions
                            category={category}
                            axis={axis}
                            sources={orderedSources}
                            sourceColumns={sourceColumns}
                            isLoading={isLoading}
                            onChangeUnit={changeUnit}
                            onChangeColumn={changeColumn}
                          />
                        </Box>
                      )}
                    </Box>
                  );
                })}
              </Box>
            </Box>
          </>
        ) : (
          <Box>
            <Text fw="bold">{axisColumn?.display_name ?? t`None`}</Text>
            <Text size="sm" c="text-secondary">
              {unsupportedSources.length > 0
                ? t`The x-axis can't change, because ${unsupportedSources
                    .map((source) => source.name)
                    .join(", ")} can't be regrouped.`
                : t`This chart has no x-axis that can change.`}
            </Text>
          </Box>
        )}
      </InspectorSection>
    </>
  );
}

const NO_CARD_IDS: CardId[] = [];

/**
 * PROTOTYPE: the Series section as a drop target for questions dragged from
 * the dashboard's "Add questions" sidebar. A question that fits the chart is
 * added as a series, as with a click on it in the sidebar.
 */
function SeriesDropZone({ children }: { children: ReactNode }) {
  const { setNodeRef, isOver, active } = useDroppable({
    id: EDITOR_SERIES_DROP_ID,
  });
  // Any question dragged now, over this section or not: a question that can
  // be added shows the drop target during the whole drag
  const draggedCardId = getDraggedCardId(active?.data.current);
  const draggedCardIds = useMemo(
    () => (draggedCardId != null ? [draggedCardId] : NO_CARD_IDS),
    [draggedCardId],
  );
  const target = useOpenEditorSeries(draggedCardIds);
  const status = draggedCardId != null ? target.getStatus(draggedCardId) : null;
  const canAdd = status?.state === "can-add";
  // A question that can't be added shows why only when it is over the section
  const isShown = status != null && (canAdd || isOver);

  const targetRef = useRef(target);
  targetRef.current = target;
  useEffect(() => {
    setEditorSeriesDropHandler((cardId) => {
      if (targetRef.current.getStatus(cardId).state === "can-add") {
        targetRef.current.addSeries(cardId);
      }
    });
    return () => setEditorSeriesDropHandler(null);
  }, []);

  return (
    <Box ref={setNodeRef} pos="relative">
      {children}
      {status && isShown && (
        <Flex
          className={cx(S.SeriesDropOverlay, {
            [S.isBlocked]: status.state === "blocked",
            [S.isOver]: isOver,
          })}
        >
          <Icon name={status.state === "blocked" ? "warning" : "add"} />
          <Text c="inherit" fw="bold" ta="center">
            {status.state === "blocked"
              ? status.reason
              : status.state === "checking"
                ? t`Checking…`
                : isOver
                  ? t`Drop to add as a series`
                  : t`Drop here to add as a series`}
          </Text>
        </Flex>
      )}
    </Box>
  );
}

function DimensionRow({
  category,
  isSelected,
  isExpanded,
  onClick,
}: {
  category: AxisCategory;
  isSelected: boolean;
  /** Leave out when the dimension has no options to show. */
  isExpanded?: boolean;
  onClick: () => void;
}) {
  return (
    <button
      type="button"
      className={S.DimensionRow}
      aria-pressed={isSelected}
      aria-expanded={isExpanded}
      onClick={onClick}
    >
      <Icon name={DIMENSION_ICONS[category.kind]} />
      <span className={S.DimensionName}>{category.name}</span>
      {isExpanded != null && (
        <Icon name={isExpanded ? "chevronup" : "chevrondown"} size={12} />
      )}
    </button>
  );
}

function PillText({ title, subtitle }: { title: string; subtitle: string }) {
  return (
    <Box className={S.PillText}>
      <Text fw="bold" truncate>
        {title}
      </Text>
      <Text size="sm" c="text-secondary" truncate>
        {subtitle}
      </Text>
    </Box>
  );
}

/**
 * One series, as a pill like the card builder's: its color, its name and
 * where it comes from. On hover, its settings (name and display) open in a
 * popover, and a series of another question can be removed.
 */
function SeriesRow({
  item,
  source,
  isMain,
  regroupNote,
}: {
  item: SeriesItem;
  source: VisualizerDataSource;
  isMain: boolean;
  regroupNote: string | undefined;
}) {
  const dispatch = useDispatch();
  const updateSeriesSettings = useUpdateSeriesSettings();
  const [isSettingsOpen, setSettingsOpen] = useState(false);

  return (
    <Box
      className={S.Pill}
      data-active={isSettingsOpen || undefined}
      data-testid="series-pill"
    >
      <ColorSelector
        value={item.color ?? ""}
        colors={getNamedAccentColors()}
        pillSize="small"
        onChange={(color) => updateSeriesSettings(item.key, { color })}
      />
      <PillText
        title={item.name}
        // the question, when the series is named after something else
        subtitle={item.name === source.name ? t`Question` : source.name}
      />
      <Box className={S.PillActions}>
        <Popover
          opened={isSettingsOpen}
          position="bottom-end"
          width={300}
          onChange={setSettingsOpen}
        >
          <Popover.Target>
            <ActionIcon
              variant="subtle"
              aria-label={t`Settings of ${item.name}`}
              onClick={() => setSettingsOpen((isOpen) => !isOpen)}
            >
              <Icon name="sliders" />
            </ActionIcon>
          </Popover.Target>
          <Popover.Dropdown p="md">
            <Box className={S.SeriesSettings}>
              <TextInputBlurChange
                label={t`Name`}
                placeholder={item.defaultName}
                value={item.name}
                onBlurChange={(event) =>
                  updateSeriesSettings(item.key, {
                    title: event.target.value.trim() || undefined,
                  })
                }
              />
              <Text size="sm" c="text-secondary">
                {isMain
                  ? t`From ${source.name}, the question this card started from.`
                  : t`From ${source.name}.`}
                {regroupNote && ` ${regroupNote}`}
              </Text>
              <SeriesSettings seriesKey={item.key} />
            </Box>
          </Popover.Dropdown>
        </Popover>
        {/* the chart keeps the question it started from */}
        {!isMain && (
          <ActionIcon
            variant="subtle"
            aria-label={t`Remove ${item.name}`}
            onClick={() => dispatch(removeDataSource({ source }))}
          >
            <Icon name="close" />
          </ActionIcon>
        )}
      </Box>
    </Box>
  );
}
