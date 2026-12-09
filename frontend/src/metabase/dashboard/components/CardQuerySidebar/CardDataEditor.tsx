import cx from "classnames";
import { useMemo, useState } from "react";
import { t } from "ttag";

import { useListCardsQuery, useListMeasuresQuery } from "metabase/api";
import {
  PrototypeIcon,
  type PrototypeIconName,
  getPrototypeIconName,
} from "metabase/prototype";
import warningSmallIcon from "metabase/prototype_img/icons/Icon=warning-small.svg?source";
import { useDispatch } from "metabase/redux";
import { Box, Icon, Text, Tooltip, UnstyledButton } from "metabase/ui";
import { getIconForVisualizationType } from "metabase/viz-core";
import type * as Lib from "metabase-lib";
import type {
  CardId,
  DashCardId,
  VisualizationDisplay,
} from "metabase-types/api";

import { useDashboardContext } from "../../context";

import S from "./CardDataEditor.module.css";
import {
  PickerDetails,
  type PickerItem,
  PickerPopover,
  type PickerSection,
} from "./PickerMenu";
import { addCardSeries, addQuestionPartToDashboard } from "./actions";
import { type SourceId, getQuestionVirtualTableId } from "./adhoc-card";
import {
  type BreakoutDraft,
  type BuiltSeries,
  type CardDraft,
  type DimensionType,
  type SeriesDraft,
  addBreakout,
  addSeriesSegment,
  getBreakoutLabel,
  getBreakoutType,
  getColumnName,
  getColumnsOfType,
  getGroupingChoices,
  getSeriesLabel,
  getSeriesSegments,
  removeBreakout,
  removeSeries,
  removeSeriesSegment,
  setBreakoutColumn,
} from "./card-draft";
import type { QuestionPart } from "./question-parts";
import { isSummarizedNotebookQuery } from "./summarized-query";
import { getItemKey } from "./summary/utils";
import { useQuestionParts } from "./use-question-parts";

const SMALL_ICON_SIZE = 12;
// The menu of an "Add" button opens over the button, a little above it
const ADD_MENU_OFFSET = -40;
const SELECT_MENU_OFFSET = 4;

// The icon is a mask, not an image, so that it takes a color of the theme. The file is inlined:
// see PrototypeIcon for why it isn't emitted.
const WARNING_ICON_MASK = `url("data:image/svg+xml;utf8,${encodeURIComponent(warningSmallIcon)}")`;

const DIMENSION_TYPES: readonly DimensionType[] = [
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
  ...props
}: EditorProps & { dashcardId: DashCardId }) {
  const { draft } = props;
  return (
    <>
      <Box className={S.Section} data-testid="card-data-section">
        <Text className={S.SectionLabel}>{t`Data`}</Text>
        {draft.series.length > 0 && (
          <Box className={S.Well}>
            {draft.series.map((series) => (
              <DataPill key={series.id} series={series} {...props} />
            ))}
          </Box>
        )}
        <AddData dashcardId={dashcardId} draft={draft} />
      </Box>
      <Box className={S.Section} data-testid="card-grouping-section">
        <Text className={S.SectionLabel}>{t`Group by`}</Text>
        {draft.breakouts.map((breakout) => (
          <DimensionContainer
            key={breakout.id}
            breakout={breakout}
            {...props}
          />
        ))}
        <AddGrouping {...props} />
      </Box>
    </>
  );
}

function AddButton({
  isActive,
  ...props
}: {
  isActive: boolean;
  disabled?: boolean;
  "aria-label": string;
  onClick: () => void;
}) {
  return (
    <UnstyledButton
      className={S.AddButton}
      data-active={isActive || undefined}
      {...props}
    >{t`Add`}</UnstyledButton>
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
  origin: string | null;
} {
  if (series.kind === "linked") {
    return { icon: "table", origin: t`Question` };
  }
  switch (series.value?.type) {
    case "metric":
      return { icon: "metric_small", origin: null };
    case "measure":
      return { icon: "measure_small", origin: series.sourceName };
    default:
      return { icon: "aggregation_small", origin: series.sourceName };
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

/**
 * One thing the card measures. Pointing at it swaps where it comes from for "Filter" and
 * "Remove". "Filter" picks a segment of its table; each segment it is filtered by is a row under
 * it, a little to the right.
 */
function DataPill({
  series,
  draft,
  onChange,
}: EditorProps & { series: SeriesDraft }) {
  const [isPickingSegment, setIsPickingSegment] = useState(false);
  const label = getSeriesLabel(series);
  const { icon, origin } = getPillParts(series);
  const { applied, available } =
    series.kind === "built"
      ? getSeriesSegments(series)
      : { applied: [], available: [] };
  const noSegmentReason = getNoSegmentReason(
    series,
    available.length,
    applied.length,
  );

  return (
    <>
      <PickerPopover
        isOpen={isPickingSegment}
        offset={SELECT_MENU_OFFSET}
        sections={[
          {
            key: "segments",
            items: available.map(({ name }, index) => ({
              key: String(index),
              label: name,
              icon: "filter",
            })),
          },
        ]}
        onOpenChange={setIsPickingSegment}
        onPick={(key) => {
          const picked = available[Number(key)];
          if (picked != null) {
            onChange(addSeriesSegment(draft, series.id, picked.segment));
          }
        }}
      >
        <Box
          className={S.Pill}
          data-active={isPickingSegment || undefined}
          data-testid="data-pill"
        >
          <PrototypeIcon name={icon} size={SMALL_ICON_SIZE} />
          <Text className={S.PillLabel}>{label}</Text>
          {origin != null && <Text className={S.PillOrigin}>{origin}</Text>}
          <Tooltip label={noSegmentReason ?? t`Filter by a segment`}>
            <UnstyledButton
              className={S.PillButton}
              aria-label={t`Filter ${label} by a segment`}
              aria-disabled={noSegmentReason != null}
              data-disabled={noSegmentReason != null || undefined}
              onClick={
                noSegmentReason == null
                  ? () => setIsPickingSegment((isOpen) => !isOpen)
                  : undefined
              }
            >
              <PrototypeIcon name="filter" size={SMALL_ICON_SIZE} />
            </UnstyledButton>
          </Tooltip>
          <RemoveButton
            label={t`Remove ${label}`}
            onClick={() => onChange(removeSeries(draft, series.id))}
          />
        </Box>
      </PickerPopover>
      {applied.map(({ name, filterIndex }) => (
        <Box
          key={filterIndex}
          className={cx(S.Pill, S.SegmentPill)}
          data-testid="segment-pill"
        >
          <PrototypeIcon name="filter" size={SMALL_ICON_SIZE} />
          <Text className={S.PillLabel}>{name}</Text>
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
  const { dashboardId } = useDashboardContext();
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
}: {
  dashcardId: DashCardId;
  draft: CardDraft;
}) {
  const dispatch = useDispatch();
  const [isOpen, setIsOpen] = useState(draft.series.length === 0);
  const { sections, sources, isLoading } = useDataSources(draft);

  return (
    <PickerPopover
      isOpen={isOpen}
      offset={ADD_MENU_OFFSET}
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
    ...(parts?.columns ?? []).map(({ label, type }, index) =>
      toChoice({ kind: "column", index }, label, DIMENSION_ICONS[type].menu),
    ),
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
function AddGrouping({ draft, onChange }: EditorProps) {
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
        label: choice.label,
        icon: DIMENSION_ICONS[type].menu,
      })),
  );

  return (
    <PickerPopover
      isOpen={isOpen}
      offset={ADD_MENU_OFFSET}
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

/**
 * The column one thing the card measures uses for a grouping, with what it is on the right. It
 * is a select of that thing's columns of the grouping's kind. With no column, it asks for one,
 * and what it stands for stays off the chart until it has one.
 */
function ColumnSelect({
  series,
  type,
  column,
  onChange,
}: {
  series: BuiltSeries;
  type: DimensionType;
  column: Lib.ColumnMetadata | null;
  onChange: (column: Lib.ColumnMetadata) => void;
}) {
  const [isOpen, setIsOpen] = useState(false);
  const columns = getColumnsOfType(series, type);
  const items = columns.map((candidate) => ({
    key: getItemKey(series.base, candidate),
    label: getColumnName(series.base, candidate),
    icon: DIMENSION_ICONS[type].menu,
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
            <Box
              component="span"
              className={S.WarningIcon}
              style={{ maskImage: WARNING_ICON_MASK }}
              aria-hidden
            />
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
