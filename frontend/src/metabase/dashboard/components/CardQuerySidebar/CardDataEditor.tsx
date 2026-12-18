import { type ReactNode, useContext, useMemo, useState } from "react";
import { t } from "ttag";

import { useListCardsQuery, useListMeasuresQuery } from "metabase/api";
import { useQuestionFromCardBuilder } from "metabase/metadata-store";
import { hasMapping } from "metabase/parameters/utils/dashboards";
import { getParameterMappingOptions } from "metabase/parameters/utils/mapping-options";
import { getParameterIconName } from "metabase/parameters/utils/ui";
import {
  PROTOTYPE_VERSION,
  PrototypeIcon,
  type PrototypeIconName,
  getPrototypeIconName,
  isVersionCOrLater,
  usePrototypeSetting,
  useUsesAppIcons,
} from "metabase/prototype";
import warningSmallIcon from "metabase/prototype_img/icons/Icon=warning-small.svg?source";
import { useDispatch, useSelector } from "metabase/redux";
import {
  Box,
  Button,
  Flex,
  Icon,
  Popover,
  Text,
  Tooltip,
  UnstyledButton,
} from "metabase/ui";
import { isQuestionDashCard } from "metabase/utils/dashboard";
import { slugify } from "metabase/utils/formatting";
import { getIconForVisualizationType } from "metabase/viz-core";
import type * as Lib from "metabase-lib";
import type { UiParameter } from "metabase-lib/v1/parameters/types";
import type {
  Card,
  CardId,
  DashCardId,
  QuestionDashboardCard,
  VisualizationDisplay,
} from "metabase-types/api";

import {
  addParameter,
  removeParameter,
  setParameterMapping,
} from "../../actions";
import { DashboardContext, useDashboardContext } from "../../context";
import {
  getDashCardById,
  getDashcards,
  getEmbeddedParameterVisibility,
  getParameters,
} from "../../selectors";
import { findDashCardForInlineParameter } from "../../utils";
import { AddFilterParameterMenu } from "../AddFilterParameterMenu";
import { ParameterSettings } from "../ParameterSettings";

import S from "./CardDataEditor.module.css";
import {
  PickerDetails,
  type PickerItem,
  PickerPopover,
  type PickerSection,
} from "./PickerMenu";
import {
  addCardSeries,
  addQuestionPartToDashboard,
  editCardQuery,
} from "./actions";
import { type SourceId, getQuestionVirtualTableId } from "./adhoc-card";
import {
  type BreakoutDraft,
  type BuiltSeries,
  type CardDraft,
  type DimensionType,
  type SeriesDraft,
  type SplitDraft,
  addBreakout,
  addSeriesSegment,
  addSplit,
  getBreakoutLabel,
  getBreakoutType,
  getColumnKindLabel,
  getColumnName,
  getColumnsOfType,
  getDimensionType,
  getGroupingChoices,
  getSeriesLabel,
  getSeriesSegments,
  getSplitColumns,
  getSplittableSeries,
  isBuiltSeries,
  removeBreakout,
  removeSeries,
  removeSeriesSegment,
  removeSplit,
  setBreakoutColumn,
  setSplitColumn,
} from "./card-draft";
import type { QuestionPart } from "./question-parts";
import { isSummarizedNotebookQuery } from "./summarized-query";
import { getItemKey } from "./summary/utils";
import { useQuestionParts } from "./use-question-parts";

const SMALL_ICON_SIZE = 12;
// The menu of an "Add" button opens over the button, a little above it
const ADD_MENU_OFFSET = -40;
const SELECT_MENU_OFFSET = 4;
// The menu of "Filter" opens under the row of the "Data" label
const FILTER_MENU_OFFSET = 12;
// Version C: the menu of a small "+" button, which is too narrow to give the menu its width
const CHIP_MENU_WIDTH = 300;

// The icon is a mask, not an image, so that it takes a color of the theme. The file is inlined:
// see PrototypeIcon for why it isn't emitted.
const WARNING_ICON_MASK = `url("data:image/svg+xml;utf8,${encodeURIComponent(warningSmallIcon)}")`;

export const DIMENSION_TYPES: readonly DimensionType[] = [
  "time",
  "country",
  "state",
  "category",
  "boolean",
  "number",
  "other",
];

type DimensionIcons = { small: PrototypeIconName; menu: PrototypeIconName };

const CATEGORY_ICONS: DimensionIcons = {
  small: "category_small",
  menu: "category",
};
const PIN_ICONS: DimensionIcons = { small: "pin_small", menu: "pin" };

export const DIMENSION_ICONS: Record<DimensionType, DimensionIcons> = {
  time: { small: "calendar_small", menu: "calendar" },
  country: PIN_ICONS,
  state: PIN_ICONS,
  category: CATEGORY_ICONS,
  boolean: CATEGORY_ICONS,
  number: { small: "number_small", menu: "number" },
  other: CATEGORY_ICONS,
};

type EditorProps = {
  draft: CardDraft;
  onChange: (draft: CardDraft) => void;
};

/**
 * PROTOTYPE: the card panel in "Build". "Data" lists what the card measures: metrics, measures
 * and the aggregations of questions. "Group by" has one container per grouping, with the column
 * each of them uses for it, because they can come from different tables.
 * Figma: "Replace the visualizer", nodes 151:18466 to 151:24022.
 */
export function CardDataEditor({
  dashcardId,
  onEditQuery,
  ...props
}: EditorProps & {
  dashcardId: DashCardId;
  /** Version B: opens a series' query in the notebook */
  onEditQuery?: (seriesId: string) => void;
}) {
  const { draft } = props;
  const [version] = usePrototypeSetting(PROTOTYPE_VERSION);
  // Version C has all of Version B
  const isVersionB = version !== "a";
  const isCompact = version === "c";
  // Version C (the final one): a card's series take no filters here, and aren't broken out
  const isFinal = isVersionCOrLater(version);
  // Version D: a card has one grouping, so another can be added only when it has none
  const canAddGrouping = version !== "vd" || draft.breakouts.length === 0;
  const filterCount = useSelector((state) => {
    const dashcard = getDashCardById(state, dashcardId);
    return dashcard != null && isQuestionDashCard(dashcard)
      ? (dashcard.inline_parameters?.length ?? 0)
      : 0;
  });
  return (
    <>
      {/* Version C shows Data, like the other sections, once the card has something in it */}
      {(!isCompact || draft.series.length > 0) && (
        <Box className={S.Section} data-testid="card-data-section">
          {isFinal ? (
            <Text className={S.SectionLabel}>{t`Data`}</Text>
          ) : (
            <DataHeader {...props} />
          )}
          {draft.series.length > 0 && (
            <Box className={S.Well}>
              {draft.series.map((series) => (
                <DataPill
                  key={series.id}
                  series={series}
                  onEditQuery={onEditQuery}
                  {...props}
                />
              ))}
            </Box>
          )}
          {/* Version C: the "+" button of a section is in it once it has something */}
          {isCompact ? (
            <AddData
              dashcardId={dashcardId}
              draft={draft}
              label={t`Series`}
              tone="data"
            />
          ) : (
            <AddData
              dashcardId={dashcardId}
              draft={draft}
              label={isVersionB ? t`Add data` : undefined}
            />
          )}
        </Box>
      )}
      {isCompact ? (
        <>
          {filterCount > 0 && (
            <Box className={S.Section} data-testid="card-filter-section">
              <Text className={S.SectionLabel}>{t`Filters`}</Text>
              <CardFilters dashcardId={dashcardId} draft={draft} />
              <AddFilter dashcardId={dashcardId} tone="filter" />
            </Box>
          )}
          {draft.breakouts.length > 0 && (
            <Box className={S.Section} data-testid="card-grouping-section">
              <Text className={S.SectionLabel}>{t`Group by`}</Text>
              {draft.breakouts.map((breakout) => (
                <DimensionContainer
                  key={breakout.id}
                  breakout={breakout}
                  {...props}
                />
              ))}
              <AddGrouping {...props} label={t`Group by`} tone="summarize" />
            </Box>
          )}
          {draft.splits.length > 0 && (
            <Box className={S.Section} data-testid="card-breakout-section">
              <Text className={S.SectionLabel}>{t`Break out by`}</Text>
              {draft.splits.map((split) => (
                <SplitContainer key={split.id} split={split} {...props} />
              ))}
              <AddSplit {...props} tone="summarize" />
            </Box>
          )}
          {/* the parts the card has nothing in yet, to add, in the notebook's colors */}
          <Box className={S.AddChips} data-testid="card-add-chips">
            {draft.series.length === 0 && (
              <AddData
                dashcardId={dashcardId}
                draft={draft}
                label={t`Series`}
                tone="data"
              />
            )}
            {/* the rest needs data to work on: none of it shows before the card has some */}
            {draft.series.length > 0 && (
              <>
                {filterCount === 0 && (
                  <AddFilter dashcardId={dashcardId} tone="filter" />
                )}
                {draft.breakouts.length === 0 && (
                  <AddGrouping
                    {...props}
                    label={t`Group by`}
                    tone="summarize"
                  />
                )}
                {draft.splits.length === 0 && (
                  <AddSplit {...props} tone="summarize" />
                )}
              </>
            )}
          </Box>
        </>
      ) : (
        <>
          <Box className={S.Section} data-testid="card-grouping-section">
            <Text className={S.SectionLabel}>{t`Group by`}</Text>
            {draft.breakouts.map((breakout) => (
              <DimensionContainer
                key={breakout.id}
                breakout={breakout}
                {...props}
              />
            ))}
            {canAddGrouping && (
              <AddGrouping
                {...props}
                label={isVersionB ? t`Add dimension` : undefined}
              />
            )}
          </Box>
          {isVersionB && !isFinal && (
            <Box className={S.Section} data-testid="card-breakout-section">
              <Text className={S.SectionLabel}>{t`Break out by`}</Text>
              {draft.splits.map((split) => (
                <SplitContainer key={split.id} split={split} {...props} />
              ))}
              <AddSplit {...props} />
            </Box>
          )}
        </>
      )}
    </>
  );
}

type AddTone = "data" | "filter" | "summarize";

function AddButton({
  isActive,
  label = t`Add`,
  tone,
  ...props
}: {
  isActive: boolean;
  /** Version B names what the button adds */
  label?: string;
  /**
   * Version C: a small "+" button below the sections, in the notebook's color for what it adds:
   * the data color, the filter color, or the summarize color for groupings and breakouts
   */
  tone?: AddTone;
  disabled?: boolean;
  "aria-label": string;
  onClick: () => void;
}) {
  if (tone != null) {
    return (
      <UnstyledButton
        className={S.AddChip}
        data-tone={tone}
        data-active={isActive || undefined}
        {...props}
      >
        <Icon name="add" size={SMALL_ICON_SIZE} />
        {label}
      </UnstyledButton>
    );
  }
  return (
    <UnstyledButton
      className={S.AddButton}
      data-active={isActive || undefined}
      {...props}
    >
      {label}
    </UnstyledButton>
  );
}

function RemoveButton({
  label,
  onClick,
}: {
  label: string;
  onClick: () => void;
}) {
  return (
    <Tooltip label={t`Remove`}>
      <UnstyledButton
        className={S.RemoveButton}
        aria-label={label}
        onClick={onClick}
      >
        <Icon name="close" size={SMALL_ICON_SIZE} />
      </UnstyledButton>
    </Tooltip>
  );
}

/** The icon of a data pill and, on its right, where it comes from; a metric shows no origin. */
function getPillParts(series: SeriesDraft): {
  icon: PrototypeIconName;
  /** The same icon at the size of a menu's */
  menuIcon: PrototypeIconName;
  origin: string | null;
} {
  if (series.kind === "linked") {
    return { icon: "table", menuIcon: "table", origin: t`Question` };
  }
  switch (series.value?.type) {
    case "metric":
      return { icon: "metric_small", menuIcon: "metric", origin: null };
    case "measure":
      return {
        icon: "measure_small",
        menuIcon: "measure",
        origin: series.sourceName,
      };
    default:
      return {
        icon: "aggregation_small",
        menuIcon: "aggregation",
        origin: series.sourceName,
      };
  }
}

/** Why a series can't be filtered by a segment, if so */
function getNoSegmentReason(
  series: SeriesDraft,
  availableCount: number,
  appliedCount: number,
) {
  if (series.kind === "linked") {
    return t`A saved question keeps its own filters`;
  }
  if (availableCount === 0) {
    return appliedCount > 0
      ? t`It's filtered by every segment of its table`
      : t`Its table has no segments`;
  }
  return null;
}

type SegmentChoice = ReturnType<typeof getSeriesSegments>["available"][number];

/** A series, with the segments it can still be filtered by, or why it has none */
type FilterTarget = {
  series: SeriesDraft;
  available: SegmentChoice[];
  noSegmentReason: string | null;
};

function getFilterTargets(draft: CardDraft): FilterTarget[] {
  return draft.series.map((series) => {
    const { applied, available } =
      series.kind === "built"
        ? getSeriesSegments(series)
        : { applied: [], available: [] };
    return {
      series,
      available,
      noSegmentReason: getNoSegmentReason(
        series,
        available.length,
        applied.length,
      ),
    };
  });
}

const toSegmentItems = (segments: SegmentChoice[]): PickerItem[] =>
  segments.map(({ name }, index) => ({
    key: String(index),
    label: name,
    icon: "filter",
    appIcon: "segment",
  }));

/**
 * PROTOTYPE: the "Data" label and, at the other end of its row, "Filter": it filters one of the
 * things the card measures by a segment of its table. With several things, it first asks which.
 * Figma: "Replace the visualizer", nodes 188:19105, 191:22154, 191:20541 and 191:20759.
 */
function DataHeader({ draft, onChange }: EditorProps) {
  const [isOpen, setIsOpen] = useState(false);
  const targets = getFilterTargets(draft);
  const [onlyTarget] = targets;
  const isTwoStep = targets.length > 1;
  const hasSegments = targets.some(({ available }) => available.length > 0);
  const disabledReason = hasSegments
    ? null
    : isTwoStep
      ? t`None of these can be filtered by a segment`
      : (onlyTarget?.noSegmentReason ?? null);
  const pickSegment = ({ series, available }: FilterTarget, key: string) => {
    const picked = available[Number(key)];
    if (picked != null) {
      onChange(addSeriesSegment(draft, series.id, picked.segment));
    }
  };
  const items = isTwoStep
    ? targets.map(({ series }) => ({
        key: series.id,
        label: getSeriesLabel(series),
        icon: getPillParts(series).menuIcon,
        hasDetails: true,
      }))
    : toSegmentItems(onlyTarget?.available ?? []);

  return (
    <PickerPopover
      isOpen={isOpen}
      offset={FILTER_MENU_OFFSET}
      sections={[{ key: "filter", items }]}
      hasSearch={isTwoStep}
      opensDetailsOnClick={isTwoStep}
      onOpenChange={setIsOpen}
      onPick={(key) => {
        if (!isTwoStep && onlyTarget != null) {
          pickSegment(onlyTarget, key);
        }
      }}
      renderDetails={(item, onBack) => {
        const target = targets.find(({ series }) => series.id === item.key);
        return target == null ? null : (
          <PickerDetails
            title={item.label}
            items={toSegmentItems(target.available)}
            isLoading={false}
            emptyMessage={target.noSegmentReason ?? ""}
            onBack={onBack}
            onPick={(key) => {
              setIsOpen(false);
              pickSegment(target, key);
            }}
          />
        );
      }}
    >
      <Box className={S.SectionHeader}>
        <Text className={S.SectionLabel}>{t`Data`}</Text>
        {targets.length > 0 && (
          <Tooltip label={disabledReason} disabled={disabledReason == null}>
            <UnstyledButton
              className={S.FilterButton}
              aria-label={t`Filter by a segment`}
              aria-disabled={disabledReason != null}
              data-disabled={disabledReason != null || undefined}
              data-active={isOpen || undefined}
              onClick={
                disabledReason == null
                  ? () => setIsOpen((isOpen) => !isOpen)
                  : undefined
              }
            >
              {t`Filter`}
            </UnstyledButton>
          </Tooltip>
        )}
      </Box>
    </PickerPopover>
  );
}

/**
 * One thing the card measures. Pointing at it swaps where it comes from for "Remove". Each
 * segment it is filtered by is a row under it, a little to the right: Figma, node 190:19585.
 */
function DataPill({
  series,
  draft,
  onChange,
  onEditQuery,
}: EditorProps & {
  series: SeriesDraft;
  onEditQuery?: (seriesId: string) => void;
}) {
  const label = getSeriesLabel(series);
  const { icon, origin } = getPillParts(series);
  const applied =
    series.kind === "built" ? getSeriesSegments(series).applied : [];

  return (
    <>
      <Box className={S.Pill} data-testid="data-pill">
        <PrototypeIcon name={icon} size={SMALL_ICON_SIZE} />
        <Text className={S.PillLabel}>{label}</Text>
        {origin != null && <Text className={S.PillOrigin}>{origin}</Text>}
        {onEditQuery && (
          <Tooltip
            label={
              series.kind === "linked"
                ? t`Edit in the notebook. The dashboard gets its own copy, and the saved question doesn't change.`
                : t`Edit in the notebook`
            }
          >
            <UnstyledButton
              className={S.PillButton}
              aria-label={t`Edit ${label} in the notebook`}
              onClick={() => onEditQuery(series.id)}
            >
              <Icon name="notebook" size={SMALL_ICON_SIZE} />
            </UnstyledButton>
          </Tooltip>
        )}
        <RemoveButton
          label={t`Remove ${label}`}
          onClick={() => onChange(removeSeries(draft, series.id))}
        />
      </Box>
      {applied.map(({ name, filterIndex }) => (
        <Box
          key={filterIndex}
          className={S.SegmentPill}
          data-testid="segment-pill"
        >
          <PrototypeIcon name="segment_small" size={SMALL_ICON_SIZE} />
          <Text className={S.SegmentLabel}>{name}</Text>
          <RemoveButton
            label={t`Remove the segment ${name} from ${label}`}
            onClick={() =>
              onChange(removeSeriesSegment(draft, series.id, filterIndex))
            }
          />
        </Box>
      ))}
    </>
  );
}

const byLabel = (a: PickerItem, b: PickerItem) =>
  a.label.localeCompare(b.label);

type DataSource = {
  sourceId: SourceId;
  measureId?: number;
  /** A saved question: it can be opened, to add one of its columns or aggregations */
  questionId?: CardId;
};

/**
 * What "Add" under "Data" offers: the metrics, the measures, then the questions that measure
 * something and aren't written in SQL. The questions of other dashboards are left out.
 */
function useDataSources(draft: CardDraft) {
  // PROTOTYPE: the panel also edits a chart in a document, where there is no dashboard
  const dashboardId = useContext(DashboardContext)?.dashboardId;
  const { data: cards, isLoading: isLoadingCards } = useListCardsQuery({
    f: "all",
  });
  const { data: measures, isLoading: isLoadingMeasures } =
    useListMeasuresQuery();

  return useMemo(() => {
    // the questions saved for this card's own data aren't something to add to it
    const ownCardIds = new Set(
      draft.series.flatMap((series) =>
        series.kind === "built" && series.restoredFromCardId != null
          ? [series.cardId, series.restoredFromCardId]
          : [series.cardId],
      ),
    );
    const sources = new Map<string, DataSource>();
    const toSection = (
      key: string,
      icon: PrototypeIconName,
      entries: {
        id: number;
        name: string;
        source: DataSource;
        display?: VisualizationDisplay;
      }[],
    ): PickerSection => ({
      key,
      items: entries
        .map(({ id, name, source, display }) => {
          const itemKey = `${key}-${id}`;
          sources.set(itemKey, source);
          // a question shows the icon of its chart, as in the "Add" side panel
          const chartIcon =
            display == null ? null : getIconForVisualizationType(display).name;
          const newChartIcon =
            chartIcon == null ? null : getPrototypeIconName(chartIcon);
          return {
            key: itemKey,
            label: name,
            icon: newChartIcon ?? icon,
            ...(chartIcon != null && newChartIcon == null
              ? { appIcon: chartIcon }
              : {}),
            hasDetails: source.questionId != null,
          };
        })
        .sort(byLabel),
    });
    const ofType = (type: "metric" | "question") =>
      (cards ?? [])
        .filter(
          (card) =>
            card.type === type &&
            !card.archived &&
            !ownCardIds.has(card.id) &&
            (card.dashboard_id == null || card.dashboard_id === dashboardId),
        )
        .filter(
          (card) =>
            type === "metric" || isSummarizedNotebookQuery(card.dataset_query),
        )
        .map((card) => ({
          id: card.id,
          name: card.name,
          source: {
            sourceId: getQuestionVirtualTableId(card.id),
            ...(type === "question" ? { questionId: card.id } : {}),
          },
          ...(type === "question" ? { display: card.display } : {}),
        }));
    const sections = [
      toSection("metric", "metric", ofType("metric")),
      toSection(
        "measure",
        "measure",
        (measures ?? [])
          .filter((measure) => !measure.archived)
          .map((measure) => ({
            id: measure.id,
            name: measure.name,
            source: { sourceId: measure.table_id, measureId: measure.id },
          })),
      ),
      toSection("question", "table", ofType("question")),
    ];
    return {
      sections,
      sources,
      isLoading: isLoadingCards || isLoadingMeasures,
    };
  }, [
    cards,
    measures,
    dashboardId,
    draft.series,
    isLoadingCards,
    isLoadingMeasures,
  ]);
}

/** "Add" under "Data". On a card with no data yet, its menu is open from the start. */
function AddData({
  dashcardId,
  draft,
  label,
  tone,
}: {
  dashcardId: DashCardId;
  draft: CardDraft;
  label?: string;
  tone?: AddTone;
}) {
  const dispatch = useDispatch();
  const [isOpen, setIsOpen] = useState(draft.series.length === 0);
  const { sections, sources, isLoading } = useDataSources(draft);

  return (
    <PickerPopover
      isOpen={isOpen}
      offset={ADD_MENU_OFFSET}
      width={tone == null ? undefined : CHIP_MENU_WIDTH}
      sections={sections}
      isLoading={isLoading}
      onOpenChange={setIsOpen}
      onPick={(key) => {
        const source = sources.get(key);
        if (source != null) {
          const { sourceId, measureId } = source;
          dispatch(addCardSeries({ dashcardId, draft, sourceId, measureId }));
        }
      }}
      renderDetails={(item, onBack) => {
        const questionId = sources.get(item.key)?.questionId;
        return questionId == null ? null : (
          <QuestionPartPicker
            cardId={questionId}
            title={item.label}
            onBack={onBack}
            onPick={(part) => {
              setIsOpen(false);
              dispatch(
                addQuestionPartToDashboard({
                  cardId: questionId,
                  part,
                  dashcardId,
                }),
              );
            }}
          />
        );
      }}
    >
      <AddButton
        aria-label={t`Add data`}
        label={label}
        tone={tone}
        isActive={isOpen}
        onClick={() => setIsOpen((isOpen) => !isOpen)}
      />
    </PickerPopover>
  );
}

/**
 * The second step of "Add" under "Data": the columns a saved question groups by, then the things
 * it measures. One of them is added to the card without the rest of the question.
 */
function QuestionPartPicker({
  cardId,
  title,
  onBack,
  onPick,
}: {
  cardId: CardId;
  title: string;
  onBack: () => void;
  onPick: (part: QuestionPart) => void;
}) {
  const { parts, isLoading } = useQuestionParts(cardId);
  const toChoice = (
    part: QuestionPart,
    label: string,
    icon: PrototypeIconName,
  ) => ({ key: `${part.kind}:${part.index}`, part, label, icon });
  const choices = [
    ...(parts?.columns ?? []).map(({ label, type }, index) => ({
      ...toChoice({ kind: "column", index }, label, DIMENSION_ICONS[type].menu),
      ...toColumnLabel(label),
    })),
    ...(parts?.aggregations ?? []).map(({ label }, index) =>
      toChoice({ kind: "aggregation", index }, label, "aggregation"),
    ),
  ];

  return (
    <PickerDetails
      title={title}
      items={choices}
      isLoading={isLoading}
      emptyMessage={t`This question has no columns or aggregations to add on their own.`}
      onBack={onBack}
      onPick={(key) => {
        const choice = choices.find((choice) => choice.key === key);
        if (choice != null) {
          onPick(choice.part);
        }
      }}
    />
  );
}

const isSameColumn = (
  series: BuiltSeries,
  a: Lib.ColumnMetadata,
  b: Lib.ColumnMetadata,
) => getItemKey(series.base, a) === getItemKey(series.base, b);

/**
 * "Add" under "Group by": the columns of everything the card measures, by kind, without the ones
 * the card is grouped by already. The column picked is matched for the others.
 */
function AddGrouping({
  draft,
  label,
  tone,
  onChange,
}: EditorProps & { label?: string; tone?: AddTone }) {
  const [isOpen, setIsOpen] = useState(false);
  const choices = getGroupingChoices(draft).filter(
    ({ series, column }) =>
      !draft.breakouts.some((breakout) => {
        const used = breakout.columns[series.id];
        return used != null && isSameColumn(series, used, column);
      }),
  );
  const items = DIMENSION_TYPES.flatMap((type) =>
    choices
      .filter((choice) => choice.type === type)
      .map((choice) => ({
        key: choice.key,
        ...toColumnLabel(choice.label, choice.series.sourceName),
        icon: DIMENSION_ICONS[type].menu,
      })),
  );

  return (
    <PickerPopover
      isOpen={isOpen}
      offset={ADD_MENU_OFFSET}
      width={tone == null ? undefined : CHIP_MENU_WIDTH}
      sections={[{ key: "columns", items }]}
      onOpenChange={setIsOpen}
      onPick={(key) => {
        const choice = choices.find((choice) => choice.key === key);
        if (choice != null) {
          onChange(addBreakout(draft, choice.series, choice.column));
        }
      }}
    >
      <AddButton
        aria-label={t`Add a grouping`}
        label={label}
        tone={tone}
        isActive={isOpen}
        disabled={choices.length === 0}
        onClick={() => setIsOpen((isOpen) => !isOpen)}
      />
    </PickerPopover>
  );
}

/**
 * A grouping: the kind of its columns on top, then the column each thing the card measures uses
 * for it. A linked question keeps its own grouping, so it has no column here.
 */
function DimensionContainer({
  breakout,
  draft,
  onChange,
}: EditorProps & { breakout: BreakoutDraft }) {
  const type = getBreakoutType(draft, breakout);
  const label = getBreakoutLabel(draft, breakout);
  return (
    <Box className={S.Dimension} data-testid="dimension-container">
      <Box className={S.DimensionHeader}>
        <PrototypeIcon
          name={DIMENSION_ICONS[type].small}
          size={SMALL_ICON_SIZE}
        />
        <Text className={S.DimensionTitle}>{label}</Text>
        <RemoveButton
          label={t`Remove the grouping by ${label}`}
          onClick={() => onChange(removeBreakout(draft, breakout.id))}
        />
      </Box>
      <Box className={S.DimensionColumns}>
        {draft.series.map(
          (series) =>
            series.kind === "built" && (
              <ColumnSelect
                key={series.id}
                series={series}
                type={type}
                column={breakout.columns[series.id] ?? null}
                onChange={(column) =>
                  onChange(
                    setBreakoutColumn(draft, breakout.id, series.id, column),
                  )
                }
              />
            ),
        )}
      </Box>
    </Box>
  );
}

const COLUMN_SOURCE_SEPARATOR = " → ";

/**
 * A column's name for a menu: the name alone, and the table it comes from apart, as the group
 * that the menu lists it under. "Product → Category" is "Category" under "Product". A column
 * of the table that is measured is under `sourceName`, before the columns of the other tables.
 */
export function toColumnLabel(columnName: string, sourceName?: string) {
  const index = columnName.lastIndexOf(COLUMN_SOURCE_SEPARATOR);
  return index < 0
    ? { label: columnName, group: sourceName, isInFirstGroup: true }
    : {
        label: columnName.slice(index + COLUMN_SOURCE_SEPARATOR.length),
        group: columnName.slice(0, index),
      };
}

/** The columns of a series as menu items, by kind */
function toColumnItems(series: BuiltSeries, columns: Lib.ColumnMetadata[]) {
  return DIMENSION_TYPES.flatMap((type) =>
    columns
      .filter((column) => getDimensionType(column) === type)
      .map((column) => ({
        key: getItemKey(series.base, column),
        ...toColumnLabel(getColumnName(series.base, column), series.sourceName),
        icon: DIMENSION_ICONS[type].menu,
      })),
  );
}

/**
 * PROTOTYPE (Version B): "Add breakout" under "Break out by". With one thing to break out, it
 * lists that thing's columns. With several, it first asks which one, then lists its columns.
 * Figma: "Replace the visualizer", nodes 180:16963, 180:17174 and 180:17434.
 */
function AddSplit({ draft, tone, onChange }: EditorProps & { tone?: AddTone }) {
  const [isOpen, setIsOpen] = useState(false);
  const candidates = getSplittableSeries(draft);
  const [onlySeries] = candidates;
  // a card that measures several things always asks which one, even when one is left to pick
  const isTwoStep = draft.series.filter(isBuiltSeries).length > 1;
  const pickColumn = (series: BuiltSeries, key: string) => {
    const column = getSplitColumns(draft, series).find(
      (candidate) => getItemKey(series.base, candidate) === key,
    );
    if (column != null) {
      onChange(addSplit(draft, series, column));
    }
  };
  const items = isTwoStep
    ? candidates.map((series) => ({
        key: series.id,
        label: getSeriesLabel(series),
        icon: getPillParts(series).menuIcon,
        hasDetails: true,
      }))
    : onlySeries == null
      ? []
      : toColumnItems(onlySeries, getSplitColumns(draft, onlySeries));

  return (
    <PickerPopover
      isOpen={isOpen}
      offset={ADD_MENU_OFFSET}
      width={tone == null ? undefined : CHIP_MENU_WIDTH}
      sections={[{ key: "breakout", items }]}
      opensDetailsOnClick={isTwoStep}
      onOpenChange={setIsOpen}
      onPick={(key) => {
        if (!isTwoStep && onlySeries != null) {
          pickColumn(onlySeries, key);
        }
      }}
      renderDetails={(item, onBack) => {
        const series = candidates.find((series) => series.id === item.key);
        return series == null ? null : (
          <PickerDetails
            title={item.label}
            items={toColumnItems(series, getSplitColumns(draft, series))}
            isLoading={false}
            emptyMessage={t`It has no columns to break it out by.`}
            onBack={onBack}
            onPick={(key) => {
              setIsOpen(false);
              pickColumn(series, key);
            }}
          />
        );
      }}
    >
      <AddButton
        aria-label={t`Add a breakout`}
        label={tone == null ? t`Add breakout` : t`Breakout`}
        tone={tone}
        isActive={isOpen}
        disabled={candidates.length === 0}
        onClick={() => setIsOpen((isOpen) => !isOpen)}
      />
    </PickerPopover>
  );
}

/**
 * PROTOTYPE (Version B): what one thing the card measures is broken out by: the kind of the
 * column on top, then the column, as a select of that thing's columns. Figma: node 180:17708.
 */
function SplitContainer({
  split,
  draft,
  onChange,
}: EditorProps & { split: SplitDraft }) {
  const series = draft.series
    .filter(isBuiltSeries)
    .find((series) => series.id === split.seriesId);
  if (series == null) {
    return null;
  }
  const type = getDimensionType(split.column);
  const label = getColumnKindLabel(series.base, split.column);
  const seriesLabel = getSeriesLabel(series);
  return (
    <Box className={S.Dimension} data-testid="breakout-container">
      <Box className={S.DimensionHeader}>
        <PrototypeIcon
          name={DIMENSION_ICONS[type].small}
          size={SMALL_ICON_SIZE}
        />
        <Text className={S.DimensionTitle}>{label}</Text>
        <RemoveButton
          label={t`Stop breaking out ${seriesLabel} by ${label}`}
          onClick={() => onChange(removeSplit(draft, split.id))}
        />
      </Box>
      <Box className={S.DimensionColumns}>
        <ColumnSelect
          series={series}
          type={type}
          column={split.column}
          columns={getSplitColumns(draft, series)}
          onChange={(column) =>
            onChange(setSplitColumn(draft, split.id, column))
          }
        />
      </Box>
    </Box>
  );
}

/**
 * The column one thing the card measures uses for a grouping, with what it is on the right. It
 * is a select of that thing's columns of the grouping's kind. With no column, it asks for one,
 * and what it stands for stays off the chart until it has one.
 */
function ColumnSelect({
  series,
  type,
  column,
  columns = getColumnsOfType(series, type),
  onChange,
}: {
  series: BuiltSeries;
  type: DimensionType;
  column: Lib.ColumnMetadata | null;
  /** The columns to pick from, when they aren't the series' columns of the kind `type` */
  columns?: Lib.ColumnMetadata[];
  onChange: (column: Lib.ColumnMetadata) => void;
}) {
  const [isOpen, setIsOpen] = useState(false);
  const items = columns.map((candidate) => ({
    key: getItemKey(series.base, candidate),
    ...toColumnLabel(getColumnName(series.base, candidate), series.sourceName),
    icon: DIMENSION_ICONS[getDimensionType(candidate)].menu,
  }));
  const seriesLabel = getSeriesLabel(series);
  const columnLabel =
    column == null ? null : getColumnName(series.base, column);

  return (
    <PickerPopover
      isOpen={isOpen}
      offset={SELECT_MENU_OFFSET}
      sections={[{ key: "columns", items }]}
      selectedKey={column == null ? null : getItemKey(series.base, column)}
      onOpenChange={setIsOpen}
      onPick={(key) => {
        const picked = columns.find(
          (candidate) => getItemKey(series.base, candidate) === key,
        );
        if (picked != null) {
          onChange(picked);
        }
      }}
    >
      <UnstyledButton
        className={S.Pill}
        data-active={isOpen || undefined}
        data-error={columnLabel == null || undefined}
        data-testid="column-select"
        aria-label={
          columnLabel == null
            ? t`Select a column for ${seriesLabel}`
            : t`${columnLabel}, the column for ${seriesLabel}`
        }
        onClick={() => setIsOpen((isOpen) => !isOpen)}
      >
        {columnLabel == null ? (
          <>
            <WarningIcon />
            <Text className={S.PillPlaceholder}>{t`Select column`}</Text>
          </>
        ) : (
          <Text className={S.PillLabel}>{columnLabel}</Text>
        )}
        <Text className={S.PillOrigin}>{seriesLabel}</Text>
        <Box className={S.ExpandIcon}>
          <PrototypeIcon name="expand_small" size={SMALL_ICON_SIZE} />
        </Box>
      </UnstyledButton>
    </PickerPopover>
  );
}

// ── card filters (Version B) ──

/**
 * PROTOTYPE (Version B): the card's filters, in their own section under "Data". Each is a
 * card-level dashboard filter, the same as the ones added from the card's toolbar: a widget on
 * the card, connected to a column of each of the card's questions. A container per filter shows
 * that column for each series.
 */
function CardFilters({
  dashcardId,
  draft,
}: {
  dashcardId: DashCardId;
  draft: CardDraft;
}) {
  const dashcard = useSelector((state) => getDashCardById(state, dashcardId));
  const parameters = useSelector(getParameters);
  if (dashcard == null || !isQuestionDashCard(dashcard)) {
    return null;
  }
  const filterIds = dashcard.inline_parameters ?? [];
  const filters = parameters.filter((parameter) =>
    filterIds.includes(parameter.id),
  );
  const cards = [dashcard.card, ...(dashcard.series ?? [])];
  return (
    <>
      {filters.map((filter) => (
        <FilterContainer
          key={filter.id}
          filter={filter}
          dashcard={dashcard}
          cards={cards}
          draft={draft}
        />
      ))}
    </>
  );
}

function FilterContainer({
  filter,
  dashcard,
  cards,
  draft,
}: {
  filter: UiParameter;
  dashcard: QuestionDashboardCard;
  cards: Card[];
  draft: CardDraft;
}) {
  const dispatch = useDispatch();
  const [isSettingsOpen, setIsSettingsOpen] = useState(false);
  return (
    <Box
      className={S.Dimension}
      data-active={isSettingsOpen || undefined}
      data-testid="filter-container"
    >
      <Box className={S.DimensionHeader}>
        <Icon name={getParameterIconName(filter)} size={SMALL_ICON_SIZE} />
        <Text className={S.DimensionTitle}>{filter.name}</Text>
        <FilterSettingsPopover
          filter={filter}
          isOpen={isSettingsOpen}
          onOpenChange={setIsSettingsOpen}
        >
          <UnstyledButton
            className={S.FilterSettingsButton}
            aria-label={t`Settings of the filter ${filter.name}`}
            onClick={() => setIsSettingsOpen((isOpen) => !isOpen)}
          >
            <Icon name="gear" size={SMALL_ICON_SIZE} />
          </UnstyledButton>
        </FilterSettingsPopover>
        <RemoveButton
          label={t`Remove the filter ${filter.name}`}
          onClick={async () => {
            await dispatch(removeParameter(filter.id));
            // removing a filter resets the sidebar: the card stays selected
            dispatch(editCardQuery(dashcard.id));
          }}
        />
      </Box>
      <Box className={S.DimensionColumns}>
        {cards.map((card) => (
          <FilterColumnSelect
            key={card.id}
            filter={filter}
            dashcard={dashcard}
            card={card}
            seriesLabel={getCardLabel(draft, card)}
          />
        ))}
      </Box>
    </Box>
  );
}

/**
 * The settings of a filter, in a popover to the left of the panel: the same settings as the
 * dashboard's filter sidebar (name, type, default value, values, required…), without leaving the
 * card's panel. Menus inside the settings open their own popovers, so a click outside doesn't
 * close it; the gear, "Done" or Escape do.
 */
function FilterSettingsPopover({
  filter,
  isOpen,
  onOpenChange,
  children,
}: {
  filter: UiParameter;
  isOpen: boolean;
  onOpenChange: (isOpen: boolean) => void;
  children: ReactNode;
}) {
  const {
    dashboard,
    parameters,
    setParameterName,
    setParameterType,
    setParameterDefaultValue,
    setParameterIsMultiSelect,
    setParameterQueryType,
    setParameterSourceType,
    setParameterSourceConfig,
    setParameterRequired,
    setParameterTemporalUnits,
  } = useDashboardContext();
  const inlineDashcard = useSelector((state) =>
    findDashCardForInlineParameter(
      filter.id,
      Object.values(getDashcards(state)),
    ),
  );
  const embeddedParameterVisibility = useSelector((state) =>
    getEmbeddedParameterVisibility(state, filter.slug),
  );
  return (
    <Popover
      opened={isOpen}
      position="left-start"
      width={360}
      closeOnClickOutside={false}
      onChange={onOpenChange}
    >
      <Popover.Target>{children}</Popover.Target>
      <Popover.Dropdown p="lg" data-testid="filter-settings-popover">
        <Flex justify="space-between" align="center" mb="md">
          <Text fw="bold">{t`Filter settings`}</Text>
          <Button
            variant="subtle"
            size="compact-md"
            onClick={() => onOpenChange(false)}
          >{t`Done`}</Button>
        </Flex>
        <ParameterSettings
          parameter={filter}
          editingParameterInlineDashcard={inlineDashcard ?? undefined}
          embeddedParameterVisibility={embeddedParameterVisibility}
          hasMapping={dashboard != null && hasMapping(filter, dashboard)}
          isParameterSlugUsed={(value) =>
            parameters.some(
              (other) =>
                other.id !== filter.id && other.slug === slugify(value),
            )
          }
          onChangeName={(name) => setParameterName(filter.id, name)}
          onChangeType={(type, sectionId) =>
            setParameterType(filter.id, type, sectionId)
          }
          onChangeDefaultValue={(value) =>
            setParameterDefaultValue(filter.id, value)
          }
          onChangeIsMultiSelect={(isMultiSelect) =>
            setParameterIsMultiSelect(filter.id, isMultiSelect)
          }
          onChangeQueryType={(queryType) =>
            setParameterQueryType(filter.id, queryType)
          }
          onChangeSourceType={(sourceType) =>
            setParameterSourceType(filter.id, sourceType)
          }
          onChangeSourceConfig={(sourceConfig) =>
            setParameterSourceConfig(filter.id, sourceConfig)
          }
          onChangeRequired={(value) => setParameterRequired(filter.id, value)}
          onChangeTemporalUnits={(units) =>
            setParameterTemporalUnits(filter.id, units)
          }
        />
      </Popover.Dropdown>
    </Popover>
  );
}

/** The warning of a pill with no column: the new icon, or in Version C the app's */
function WarningIcon() {
  const usesAppIcons = useUsesAppIcons();
  if (usesAppIcons) {
    return (
      <Icon
        name="warning"
        size={SMALL_ICON_SIZE}
        c="feedback-warning-strong"
        aria-hidden
      />
    );
  }
  return (
    <Box
      component="span"
      className={S.WarningIcon}
      style={{ maskImage: WARNING_ICON_MASK }}
      aria-hidden
    />
  );
}

const getTargetKey = (target: unknown) => JSON.stringify(target);

/** The name of one of the card's questions: the name of its series */
function getCardLabel(draft: CardDraft, card: Card) {
  const series = draft.series.find((series) => series.cardId === card.id);
  return series == null ? card.name : getSeriesLabel(series);
}

/** The column of one of the card's questions that a filter is connected to, to pick */
function FilterColumnSelect({
  filter,
  dashcard,
  card,
  seriesLabel,
}: {
  filter: UiParameter;
  dashcard: QuestionDashboardCard;
  card: Card;
  seriesLabel: string;
}) {
  const dispatch = useDispatch();
  const buildQuestion = useQuestionFromCardBuilder();
  const [isOpen, setIsOpen] = useState(false);
  const options = getParameterMappingOptions(
    buildQuestion(card),
    filter,
    card,
    dashcard,
    dashcard,
  );
  const mapping = (dashcard.parameter_mappings ?? []).find(
    (mapping) =>
      mapping.parameter_id === filter.id && mapping.card_id === card.id,
  );
  const selected =
    mapping == null
      ? undefined
      : options.find(
          (option) =>
            getTargetKey(option.target) === getTargetKey(mapping.target),
        );
  const items = options.map((option) => ({
    key: getTargetKey(option.target),
    label: option.name,
    group: "sectionName" in option ? option.sectionName : undefined,
    icon: "filter" as const,
  }));

  return (
    <PickerPopover
      isOpen={isOpen}
      offset={SELECT_MENU_OFFSET}
      sections={[{ key: "columns", items }]}
      selectedKey={mapping == null ? null : getTargetKey(mapping.target)}
      onOpenChange={setIsOpen}
      onPick={(key) => {
        const option = options.find(
          (option) => getTargetKey(option.target) === key,
        );
        if (option != null) {
          dispatch(
            setParameterMapping(filter.id, dashcard.id, card.id, option.target),
          );
        }
      }}
    >
      <UnstyledButton
        className={S.Pill}
        data-active={isOpen || undefined}
        data-error={mapping == null || undefined}
        data-testid="filter-column-select"
        aria-label={
          selected == null
            ? t`Select a column of ${seriesLabel} for the filter ${filter.name}`
            : t`${selected.name}, the column of ${seriesLabel} for the filter ${filter.name}`
        }
        onClick={() => setIsOpen((isOpen) => !isOpen)}
      >
        <Text className={selected == null ? S.PillPlaceholder : S.PillLabel}>
          {selected?.name ??
            (options.length === 0 ? t`No column to filter` : t`Not filtered`)}
        </Text>
        <Text className={S.PillOrigin}>{seriesLabel}</Text>
        <Box className={S.ExpandIcon}>
          <PrototypeIcon name="expand_small" size={SMALL_ICON_SIZE} />
        </Box>
      </UnstyledButton>
    </PickerPopover>
  );
}

/**
 * "Add filter": the filter types, as in the dashboard's own "Add a filter" menu. The new filter
 * is a card-level filter of this card. Adding a filter opens its settings, so the card's panel
 * is opened again right after.
 */
function AddFilter({
  dashcardId,
  tone,
}: {
  dashcardId: DashCardId;
  tone?: AddTone;
}) {
  const dispatch = useDispatch();
  const [isOpen, setIsOpen] = useState(false);
  return (
    <AddFilterParameterMenu
      opened={isOpen}
      position="bottom-start"
      onChange={setIsOpen}
      onAdd={(options) => {
        dispatch(addParameter({ options, dashcardId }));
        dispatch(editCardQuery(dashcardId));
      }}
    >
      <Box>
        <AddButton
          aria-label={t`Add a filter`}
          label={tone == null ? t`Add filter` : t`Filter`}
          tone={tone}
          isActive={isOpen}
          onClick={() => setIsOpen((isOpen) => !isOpen)}
        />
      </Box>
    </AddFilterParameterMenu>
  );
}
