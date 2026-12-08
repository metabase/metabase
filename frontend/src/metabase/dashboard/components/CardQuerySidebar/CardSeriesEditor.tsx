import cx from "classnames";
import { useState } from "react";
import { t } from "ttag";

import {
  ActionIcon,
  Box,
  Button,
  Icon,
  Popover,
  Select,
  Text,
  Tooltip,
  UnstyledButton,
} from "metabase/ui";
import type * as Lib from "metabase-lib";
import type { CardId } from "metabase-types/api";

import S from "./CardSeriesEditor.module.css";
import { OptionList } from "./OptionList";
import { SeriesSettings } from "./SeriesSettings";
import {
  type BreakoutDraft,
  type BuiltSeries,
  type CardDraft,
  type SeriesDraft,
  type TimeRange,
  type TimeUnit,
  addBreakout,
  getBreakoutLabel,
  getColumnName,
  getGroupingColumns,
  getSeriesLabel,
  isBuiltSeries,
  isTimeRange,
  isTimeUnit,
  removeBreakout,
  removeSeries,
  setBreakoutColumn,
  setView,
} from "./card-draft";
import { getItemKey } from "./summary/utils";

export type SeriesColors = ReadonlyMap<CardId, string>;

type EditorProps = {
  draft: CardDraft;
  /** The color each series has on the chart, by the id of its question. */
  colors: SeriesColors;
  onChange: (draft: CardDraft) => void;
};

/**
 * PROTOTYPE: the default state of the Data tab. Two wells: the card's series, and the groupings
 * they share. A grouping holds one pill per series with the column that series uses for it,
 * because the series can come from different tables.
 */
export function CardSeriesEditor({
  onAddSeries,
  onEditQuery,
  ...props
}: EditorProps & {
  onAddSeries: () => void;
  onEditQuery: (seriesId: string) => void;
}) {
  const { draft, onChange } = props;
  return (
    <>
      <Box className={S.Section}>
        <Box className={S.SectionHeader}>
          <Text className={S.SectionLabel}>{t`Series`}</Text>
          <AddButton label={t`Add series`} onClick={onAddSeries} />
        </Box>
        <SeriesWell {...props} onEditQuery={onEditQuery} />
      </Box>
      <Box className={S.Section}>
        <Box className={S.SectionHeader}>
          <Text className={S.SectionLabel}>{t`Group by`}</Text>
          <AddGrouping draft={draft} onChange={onChange} />
        </Box>
        {draft.breakouts.map((breakout) => (
          <GroupingWell key={breakout.id} breakout={breakout} {...props} />
        ))}
      </Box>
    </>
  );
}

function AddButton({
  label,
  disabled,
  onClick,
}: {
  label: string;
  disabled?: boolean;
  onClick?: () => void;
}) {
  return (
    <Button
      variant="subtle"
      size="compact-sm"
      leftSection={<Icon name="add" size={12} />}
      aria-label={label}
      disabled={disabled}
      onClick={onClick}
    >{t`Add`}</Button>
  );
}

function Dot({ color }: { color: string | undefined }) {
  return <Box className={S.Dot} style={{ backgroundColor: color }} />;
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

/** The series well: one pill per series. Also shown on top of "Add series". */
export function SeriesWell({
  draft,
  colors,
  onChange,
  onEditQuery,
}: EditorProps & {
  /** Opens the series' query in the notebook; without it, the pills have no such action */
  onEditQuery?: (seriesId: string) => void;
}) {
  if (draft.series.length === 0) {
    return null;
  }
  return (
    <Box className={S.Well} data-testid="series-well">
      {draft.series.map((series) => (
        <SeriesPill
          key={series.id}
          series={series}
          draft={draft}
          color={colors.get(series.cardId)}
          onChange={onChange}
          onEditQuery={onEditQuery}
        />
      ))}
    </Box>
  );
}

/** Where a series comes from: its table, or what kind of saved thing it is. */
function getSeriesOrigin(series: SeriesDraft) {
  if (series.kind === "linked") {
    return t`Question`;
  }
  return series.value?.type === "metric"
    ? t`Metric`
    : series.value?.type === "measure"
      ? t`Measure`
      : series.sourceName;
}

/** Why the quick settings of a series (how it's summarized) can't be used */
function getNoSettingsReason(series: SeriesDraft) {
  if (series.kind === "linked") {
    return t`A saved question keeps its own summary. Edit the query to change it.`;
  }
  return series.value?.type === "metric" || series.value?.type === "measure"
    ? t`It's measured as its definition says`
    : t`Edit the query to change how it's summarized`;
}

/** Only a count or a summarized column can be changed here: a metric is what it is. */
const hasSettings = (series: SeriesDraft): series is BuiltSeries =>
  series.kind === "built" &&
  (series.value == null ||
    series.value.type === "count" ||
    series.value.type === "column");

function SeriesPill({
  series,
  draft,
  color,
  onChange,
  onEditQuery,
}: {
  series: SeriesDraft;
  draft: CardDraft;
  color: string | undefined;
  onChange: (draft: CardDraft) => void;
  onEditQuery?: (seriesId: string) => void;
}) {
  const [isSettingsOpen, setIsSettingsOpen] = useState(false);
  const label = getSeriesLabel(series);

  return (
    <Box
      className={S.Pill}
      data-active={isSettingsOpen || undefined}
      data-testid="series-pill"
    >
      <Dot color={color} />
      <PillText title={label} subtitle={getSeriesOrigin(series)} />
      <Box className={S.PillActions}>
        {onEditQuery && (
          <Tooltip
            label={
              series.kind === "linked"
                ? t`Edit the query. The dashboard gets its own copy, and the saved question doesn't change.`
                : t`Edit the query`
            }
          >
            <ActionIcon
              variant="subtle"
              aria-label={t`Edit the query of ${label}`}
              onClick={() => onEditQuery(series.id)}
            >
              <Icon name="notebook" />
            </ActionIcon>
          </Tooltip>
        )}
        {hasSettings(series) && (
          <Popover
            opened={isSettingsOpen}
            position="bottom-end"
            width={280}
            onChange={setIsSettingsOpen}
          >
            <Popover.Target>
              <ActionIcon
                variant="subtle"
                aria-label={t`Settings of ${label}`}
                onClick={() => setIsSettingsOpen((isOpen) => !isOpen)}
              >
                <Icon name="sliders" />
              </ActionIcon>
            </Popover.Target>
            <Popover.Dropdown p="sm">
              <SeriesSettings
                series={series}
                draft={draft}
                onChange={onChange}
                onClose={() => setIsSettingsOpen(false)}
              />
            </Popover.Dropdown>
          </Popover>
        )}
        {!hasSettings(series) && (
          <Tooltip label={getNoSettingsReason(series)}>
            <ActionIcon
              variant="subtle"
              aria-label={t`Settings of ${label}`}
              aria-disabled
              data-disabled
            >
              <Icon name="sliders" />
            </ActionIcon>
          </Tooltip>
        )}
        <ActionIcon
          variant="subtle"
          aria-label={t`Remove ${label}`}
          onClick={() => onChange(removeSeries(draft, series.id))}
        >
          <Icon name="close" />
        </ActionIcon>
      </Box>
    </Box>
  );
}

/** A grouping: its name on top, then the column every series uses for it. */
function GroupingWell({
  breakout,
  draft,
  colors,
  onChange,
}: EditorProps & { breakout: BreakoutDraft }) {
  const label = getBreakoutLabel(draft, breakout);
  return (
    <Box className={cx(S.Well, S.GroupingWell)} data-testid="grouping-well">
      <Box className={S.GroupingHeader}>
        {label}
        <Box className={S.PillActions}>
          <ActionIcon
            variant="subtle"
            aria-label={t`Remove the grouping by ${label}`}
            onClick={() => onChange(removeBreakout(draft, breakout.id))}
          >
            <Icon name="close" />
          </ActionIcon>
        </Box>
      </Box>
      <Box className={S.GroupingPills}>
        {draft.series.map((series) =>
          series.kind === "built" ? (
            <ColumnPill
              key={series.id}
              series={series}
              column={breakout.columns[series.id] ?? null}
              color={colors.get(series.cardId)}
              onChange={(column) =>
                onChange(
                  setBreakoutColumn(draft, breakout.id, series.id, column),
                )
              }
            />
          ) : (
            <Box key={series.id} className={S.Pill}>
              <Dot color={colors.get(series.cardId)} />
              <PillText
                title={t`Its own grouping`}
                subtitle={getSeriesLabel(series)}
              />
            </Box>
          ),
        )}
      </Box>
    </Box>
  );
}

function getColumnOptions(series: BuiltSeries) {
  const columns = getGroupingColumns(series.base);
  return {
    columns,
    options: columns.map((column) => ({
      key: getItemKey(series.base, column),
      label: getColumnName(series.base, column),
    })),
  };
}

/**
 * The column a series uses for a grouping. Clicking it picks another one. A series with no
 * column asks for one, and stays off the chart until it has it.
 */
function ColumnPill({
  series,
  column,
  color,
  onChange,
}: {
  series: BuiltSeries;
  column: Lib.ColumnMetadata | null;
  color: string | undefined;
  onChange: (column: Lib.ColumnMetadata) => void;
}) {
  const [isOpen, setIsOpen] = useState(false);
  const { columns, options } = getColumnOptions(series);

  return (
    <Popover
      opened={isOpen}
      position="bottom-end"
      width={280}
      onChange={setIsOpen}
    >
      <Popover.Target>
        <UnstyledButton
          className={S.Pill}
          data-active={isOpen || undefined}
          data-warning={column == null || undefined}
          data-testid="grouping-pill"
          onClick={() => setIsOpen((isOpen) => !isOpen)}
        >
          <Dot color={color} />
          <PillText
            title={
              column == null
                ? t`Pick a column`
                : getColumnName(series.base, column)
            }
            subtitle={getSeriesLabel(series)}
          />
          <Box className={S.PillActions}>
            <Icon name="chevrondown" size={12} />
          </Box>
        </UnstyledButton>
      </Popover.Target>
      <Popover.Dropdown p="sm">
        <OptionList
          options={options}
          selectedKey={column == null ? null : getItemKey(series.base, column)}
          onPick={(key) => {
            const picked = columns.find(
              (candidate) => getItemKey(series.base, candidate) === key,
            );
            if (picked != null) {
              onChange(picked);
            }
            setIsOpen(false);
          }}
        />
      </Popover.Dropdown>
    </Popover>
  );
}

/**
 * PROTOTYPE: the minimal way to add a grouping. It lists the columns of the first series built
 * here; the other series are matched to the one picked.
 */
function AddGrouping({ draft, onChange }: Omit<EditorProps, "colors">) {
  const [isOpen, setIsOpen] = useState(false);
  const reference = draft.series.find(isBuiltSeries);
  if (reference == null) {
    return <AddButton label={t`Add grouping`} disabled />;
  }
  const { columns, options } = getColumnOptions(reference);

  return (
    <Popover
      opened={isOpen}
      position="bottom-end"
      width={280}
      onChange={setIsOpen}
    >
      <Popover.Target>
        <Box>
          <AddButton
            label={t`Add grouping`}
            onClick={() => setIsOpen((isOpen) => !isOpen)}
          />
        </Box>
      </Popover.Target>
      <Popover.Dropdown p="sm">
        <OptionList
          options={options}
          onPick={(key) => {
            const picked = columns.find(
              (candidate) => getItemKey(reference.base, candidate) === key,
            );
            if (picked != null) {
              onChange(addBreakout(draft, reference, picked));
            }
            setIsOpen(false);
          }}
        />
      </Popover.Dropdown>
    </Popover>
  );
}

const getRangeOptions = (): { value: TimeRange; label: string }[] => [
  { value: "all", label: t`All time` },
  { value: "past-30-days", label: t`Previous 30 days` },
  { value: "past-3-months", label: t`Previous 3 months` },
  { value: "past-12-months", label: t`Previous 12 months` },
  { value: "this-year", label: t`This year` },
];

const getUnitOptions = (): { value: TimeUnit; label: string }[] => [
  { value: "day", label: t`by day` },
  { value: "week", label: t`by week` },
  { value: "month", label: t`by month` },
  { value: "quarter", label: t`by quarter` },
  { value: "year", label: t`by year` },
];

/**
 * PROTOTYPE: the view settings of a card grouped by time, for every series built here at once:
 * which dates to show and the unit of time. It stays at the bottom of the panel.
 */
export function ViewBar({ draft, onChange }: Omit<EditorProps, "colors">) {
  return (
    <Box className={S.ViewBar} data-testid="card-view-bar">
      <Select
        aria-label={t`Dates shown`}
        value={draft.view.range}
        data={getRangeOptions()}
        onChange={(range) => {
          if (isTimeRange(range)) {
            onChange(setView(draft, { range }));
          }
        }}
      />
      <Select
        aria-label={t`Time unit`}
        value={draft.view.unit}
        data={getUnitOptions()}
        onChange={(unit) => {
          if (isTimeUnit(unit)) {
            onChange(setView(draft, { unit }));
          }
        }}
      />
    </Box>
  );
}
