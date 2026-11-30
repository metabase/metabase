import { useMemo, useState } from "react";
import { useUnmount } from "react-use";
import { t } from "ttag";

import { useDispatch } from "metabase/redux";
import {
  Box,
  Button,
  Flex,
  Icon,
  Text,
  TextInput,
  TextInputBlurChange,
} from "metabase/ui";
import { ColumnItem } from "metabase/visualizations/components/settings/ColumnItem";
import { removeDataSource } from "metabase/visualizer/visualizer.slice";
import type {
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
import { SeriesSettings, useUpdateSeriesSettings } from "./settings";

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
  view,
  onChangeView,
}: {
  dashboardId: DashboardId | undefined;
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
  const { selectCategory, changeUnit, changeColumn } = useAxisActions({
    axis,
    sources: orderedSources,
    optionsByCard,
    sourceColumns,
  });
  const [search, setSearch] = useState("");
  // The options of the selected dimension start collapsed.
  const [isDimensionExpanded, setDimensionExpanded] = useState(false);

  const canChangeAxis = axis != null && unsupportedSources.length === 0;

  const sharedCategories = useMemo(() => {
    const matching = filterCategories(categories, search);
    const visible = matching.slice(0, MAX_SHARED_DIMENSIONS);
    // The selected dimension is always in the list, in place of the last one.
    const selected = matching.find((category) => category.key === axis?.key);
    return selected && !visible.includes(selected)
      ? [...visible.slice(0, MAX_SHARED_DIMENSIONS - 1), selected]
      : visible;
  }, [categories, search, axis?.key]);

  const handleSelectCategory = (category: AxisCategory) => {
    if (category.key === axis?.key) {
      setDimensionExpanded((value) => !value);
    } else {
      selectCategory(category);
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
      <InspectorSection withBorder={false}>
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
          {filterCategories(categories, search).map((category) => (
            <DimensionRow
              key={category.key}
              category={category}
              isSelected={category.key === axis.key}
              onClick={() => {
                if (category.key !== axis.key) {
                  selectCategory(category);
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
      <InspectorSection>
        <Flex className={S.SectionHeader}>
          <Text className={S.SectionTitle}>{t`Group by`}</Text>
          {canChangeAxis && categories.length > MAX_SHARED_DIMENSIONS && (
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
              <Text className={S.ListLabel}>{t`Shared dimensions`}</Text>
              <Box>
                {sharedCategories.map((category) => {
                  const isSelected = category.key === axis.key;
                  const canExpand =
                    isSelected && hasOptions(category, orderedSources);
                  return (
                    <Box key={category.key}>
                      <DimensionRow
                        category={category}
                        isSelected={isSelected}
                        isExpanded={canExpand ? isDimensionExpanded : undefined}
                        onClick={() => handleSelectCategory(category)}
                      />
                      {canExpand && isDimensionExpanded && (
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

      <InspectorSection>
        <Flex className={S.SectionHeader}>
          <Text className={S.SectionTitle}>{t`Series`}</Text>
          {axis && (
            <Button
              variant="subtle"
              size="compact-md"
              leftSection={<Icon name="add" />}
              onClick={() => changeView("add-series")}
            >{t`Add`}</Button>
          )}
        </Flex>
        <Box className={S.SeriesList}>
          {orderedSources.flatMap((source) => {
            const options = optionsByCard[source.sourceId];
            const isMain = source.id === mainSourceId;
            const regroupNote =
              dimensionOverrides[source.id] && options?.supported
                ? options.current
                  ? t`Regrouped for this chart. The question is grouped by ${options.current.displayName}.`
                  : t`Grouped for this chart. It has no grouping of its own.`
                : undefined;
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
    </>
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

/**
 * One series, in the row the question's chart settings use. "…" opens its
 * settings under the row; they start closed.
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
  const [isExpanded, setExpanded] = useState(false);

  return (
    <Box>
      <ColumnItem
        title={item.name}
        color={item.color}
        onColorChange={(color) => updateSeriesSettings(item.key, { color })}
        onEdit={() => setExpanded((value) => !value)}
        removeIcon="close"
        // the chart keeps the question it started from
        onRemove={
          isMain ? undefined : () => dispatch(removeDataSource({ source }))
        }
      />
      {isExpanded && (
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
      )}
    </Box>
  );
}
