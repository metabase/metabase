import cx from "classnames";
import type { ReactNode } from "react";
import { t } from "ttag";

import { Box, Menu, Text, UnstyledButton } from "metabase/ui";
import * as Lib from "metabase-lib";

import type { SeriesColors } from "./CardSeriesEditor";
import S from "./NotebookSeriesEditor.module.css";
import {
  type BreakoutDraft,
  type BuiltSeries,
  type CardDraft,
  type SeriesDraft,
  type TimeUnit,
  addBreakout,
  getBreakoutLabel,
  getColumnName,
  getColumnValue,
  getCountValue,
  getGroupingColumns,
  getOperatorChoices,
  getOperatorColumns,
  getOperatorShortName,
  getSeriesLabel,
  isBuiltSeries,
  removeBreakout,
  removeSeries,
  setBreakoutColumn,
  setSeriesValue,
  setView,
  withOperator,
} from "./card-draft";
import { getItemKey, getMetricLabel } from "./summary/utils";

type EditorProps = {
  draft: CardDraft;
  colors: SeriesColors;
  onChange: (draft: CardDraft) => void;
};

type MenuOption = { key: string; label: string };

/**
 * PROTOTYPE: the Data tab of the "Notebook" variant. Each series and each
 * grouping is a card. The header of the card picks how the series is
 * summarized or what the grouping is, and its rows are the series.
 */
export function NotebookSeriesEditor({
  onAddSeries,
  ...props
}: EditorProps & { onAddSeries: () => void }) {
  const { draft, onChange } = props;
  const reference = draft.series.find(isBuiltSeries);

  return (
    <>
      <Box className={S.Section}>
        <Text className={S.SectionLabel}>{t`Series`}</Text>
        {draft.series.map((series) => (
          <SeriesCard key={series.id} series={series} {...props} />
        ))}
        <UnstyledButton className={S.AddButton} onClick={onAddSeries}>
          {t`Add series`}
        </UnstyledButton>
      </Box>
      <Box className={S.Section}>
        <Text className={S.SectionLabel}>{t`Group by`}</Text>
        {draft.breakouts.map((breakout) => (
          <GroupingCard
            key={breakout.id}
            breakout={breakout}
            reference={reference}
            {...props}
          />
        ))}
        {reference != null && (
          <PickMenu
            options={getColumnOptions(reference)}
            onPick={(key) => {
              const column = findColumn(reference, key);
              if (column != null) {
                onChange(addBreakout(draft, reference, column));
              }
            }}
          >
            <UnstyledButton className={S.AddButton}>
              {t`Add grouping`}
            </UnstyledButton>
          </PickMenu>
        )}
      </Box>
    </>
  );
}

// The chevrons of the design ("lucide/chevrons-up-down"), in the text color
function UpDownIcon() {
  return (
    <svg
      className={S.UpDownIcon}
      width="12"
      height="12"
      viewBox="0 0 12 12"
      fill="none"
      aria-hidden
    >
      <path
        d="M3.5 7.5L6 10L8.5 7.5M3.5 4.5L6 2L8.5 4.5"
        stroke="currentColor"
        strokeWidth="1.15"
        strokeLinecap="round"
        strokeLinejoin="round"
      />
    </svg>
  );
}

// The cross of the design ("lucide/x")
function CloseIcon() {
  return (
    <svg width="12" height="12" viewBox="0 0 12 12" fill="none" aria-hidden>
      <path
        d="M9 3L3 9M3 3L9 9"
        stroke="currentColor"
        strokeWidth="1.15"
        strokeLinecap="round"
        strokeLinejoin="round"
      />
    </svg>
  );
}

function Dot({ color }: { color: string | undefined }) {
  return <Box className={S.Dot} style={{ backgroundColor: color }} />;
}

/** A list to pick one option from, opened by its child */
function PickMenu({
  options,
  selectedKey,
  onPick,
  children,
}: {
  options: MenuOption[];
  selectedKey?: string | null;
  onPick: (key: string) => void;
  children: ReactNode;
}) {
  return (
    <Menu position="bottom-start" width={256} disabled={options.length === 0}>
      <Menu.Target>{children}</Menu.Target>
      <Menu.Dropdown className={S.MenuDropdown}>
        {options.map((option) => (
          <Menu.Item
            key={option.key}
            className={cx({ [S.isSelected]: option.key === selectedKey })}
            onClick={() => onPick(option.key)}
          >
            {option.label}
          </Menu.Item>
        ))}
      </Menu.Dropdown>
    </Menu>
  );
}

/** The header of a card: a menu trigger on the left and a remove button */
function CardHeader({
  label,
  options,
  selectedKey,
  removeLabel,
  onPick,
  onRemove,
  children,
}: {
  label: string;
  options?: MenuOption[];
  selectedKey?: string | null;
  removeLabel: string;
  onPick?: (key: string) => void;
  onRemove: () => void;
  /** More choices next to the label, e.g. the unit of time */
  children?: ReactNode;
}) {
  return (
    <Box className={S.CardHeader}>
      <Box className={S.HeaderChoices}>
        {options != null && onPick != null ? (
          <PickMenu options={options} selectedKey={selectedKey} onPick={onPick}>
            <UnstyledButton className={S.HeaderTrigger}>
              {label}
              <UpDownIcon />
            </UnstyledButton>
          </PickMenu>
        ) : (
          <Text className={S.HeaderLabel}>{label}</Text>
        )}
        {children}
      </Box>
      <UnstyledButton
        className={S.RemoveButton}
        aria-label={removeLabel}
        onClick={onRemove}
      >
        <CloseIcon />
      </UnstyledButton>
    </Box>
  );
}

// "Sum of …" and "Count of rows" without the trailing "…"
const getOperatorLabel = (label: string) => label.replace(/\s*(…|\.\.\.)$/, "");

function getSeriesHeader(series: SeriesDraft) {
  if (series.kind === "linked") {
    return t`Question`;
  }
  const { base, value } = series;
  if (value?.type === "metric") {
    return t`Metric`;
  }
  const shortName = getOperatorShortName(value);
  const choice = getOperatorChoices(base).find(
    (choice) => choice.shortName === shortName,
  );
  return choice == null ? t`Summarize` : getOperatorLabel(choice.label);
}

function getSeriesTitle(series: SeriesDraft) {
  if (series.kind === "linked") {
    return series.card.name;
  }
  const { base, value } = series;
  switch (value?.type) {
    case "column":
      return getColumnName(base, value.column);
    case "metric":
      return getMetricLabel(base, value.metric);
    case "count":
      return t`Rows`;
    default:
      return getSeriesLabel(series);
  }
}

/** One series: how it is summarized on top, then what and on which table */
function SeriesCard({
  series,
  draft,
  colors,
  onChange,
}: EditorProps & { series: SeriesDraft }) {
  const title = getSeriesTitle(series);
  const color = colors.get(series.cardId);
  const isBuilt = isBuiltSeries(series);
  const canPickOperator = isBuilt && series.value?.type !== "metric";
  const operator = isBuilt ? getOperatorShortName(series.value) : null;

  const handlePickOperator = (shortName: string) => {
    if (!isBuilt) {
      return;
    }
    const { base, value } = series;
    if (shortName === "count") {
      onChange(setSeriesValue(draft, series.id, getCountValue()));
      return;
    }
    // the column stays when the new summarization can use it, otherwise it
    // becomes the first column that can be summarized this way
    const columns = getOperatorColumns(base, shortName);
    const column =
      value?.type === "column" &&
      columns.some(
        (candidate) =>
          getItemKey(base, candidate) === getItemKey(base, value.column),
      )
        ? value.column
        : columns[0];
    const nextValue =
      value?.type === "column" && column === value.column
        ? withOperator(value, shortName)
        : column == null
          ? null
          : getColumnValue(base, column, shortName);
    if (nextValue != null) {
      onChange(setSeriesValue(draft, series.id, nextValue));
    }
  };

  const columns =
    isBuilt && series.value?.type === "column"
      ? getOperatorColumns(series.base, operator)
      : [];

  const row = (
    <>
      <Box className={S.RowTitle}>
        <Dot color={color} />
        <Text className={S.RowText} truncate>
          {title}
        </Text>
      </Box>
      {isBuilt && <Text className={S.SourceName}>{series.sourceName}</Text>}
    </>
  );

  return (
    <Box className={S.Card} data-testid="notebook-series-card">
      <CardHeader
        label={getSeriesHeader(series)}
        options={
          canPickOperator
            ? getOperatorChoices(series.base).map((choice) => ({
                key: choice.shortName,
                label: getOperatorLabel(choice.label),
              }))
            : undefined
        }
        selectedKey={operator}
        removeLabel={t`Remove ${title}`}
        onPick={handlePickOperator}
        onRemove={() => onChange(removeSeries(draft, series.id))}
      />
      {isBuilt && columns.length > 0 && series.value?.type === "column" ? (
        <PickMenu
          options={columns.map((column) => ({
            key: getItemKey(series.base, column),
            label: getColumnName(series.base, column),
          }))}
          selectedKey={getItemKey(series.base, series.value.column)}
          onPick={(key) => {
            const column = columns.find(
              (candidate) => getItemKey(series.base, candidate) === key,
            );
            if (column != null) {
              const value = getColumnValue(series.base, column, operator);
              if (value != null) {
                onChange(setSeriesValue(draft, series.id, value));
              }
            }
          }}
        >
          <UnstyledButton className={cx(S.Row, S.isClickable)}>
            {row}
          </UnstyledButton>
        </PickMenu>
      ) : (
        <Box className={S.Row}>{row}</Box>
      )}
    </Box>
  );
}

function getColumnOptions(series: BuiltSeries): MenuOption[] {
  return getGroupingColumns(series.base).map((column) => ({
    key: getItemKey(series.base, column),
    label: getColumnName(series.base, column),
  }));
}

function findColumn(series: BuiltSeries, key: string) {
  return getGroupingColumns(series.base).find(
    (column) => getItemKey(series.base, column) === key,
  );
}

/**
 * One grouping: what it groups by on top, then the column of each series.
 * A time grouping has the dates and the unit of time under it.
 */
function GroupingCard({
  breakout,
  reference,
  draft,
  colors,
  onChange,
}: EditorProps & {
  breakout: BreakoutDraft;
  reference: BuiltSeries | undefined;
}) {
  const label = getBreakoutLabel(draft, breakout);
  const referenceColumn =
    reference == null ? null : breakout.columns[reference.id];
  const isTime = referenceColumn != null && Lib.isTemporal(referenceColumn);

  // Another grouping in the same place: the columns of the other series are
  // matched to the new one again
  const handlePickGrouping = (key: string) => {
    const column = reference == null ? null : findColumn(reference, key);
    if (reference == null || column == null) {
      return;
    }
    const added = addBreakout(draft, reference, column);
    const newBreakout = added.breakouts[added.breakouts.length - 1];
    onChange({
      ...added,
      breakouts: draft.breakouts.map((current) =>
        current.id === breakout.id ? newBreakout : current,
      ),
    });
  };

  return (
    <>
      <Box className={S.Card} data-testid="notebook-grouping-card">
        <CardHeader
          label={label}
          options={reference == null ? undefined : getColumnOptions(reference)}
          selectedKey={
            reference == null || referenceColumn == null
              ? null
              : getItemKey(reference.base, referenceColumn)
          }
          removeLabel={t`Remove the grouping by ${label}`}
          onPick={handlePickGrouping}
          onRemove={() => onChange(removeBreakout(draft, breakout.id))}
        >
          {isTime && <TimeUnitMenu draft={draft} onChange={onChange} />}
        </CardHeader>
        {draft.series.map((series) =>
          isBuiltSeries(series) ? (
            <ColumnRow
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
            <Box key={series.id} className={S.Row}>
              <Box className={S.RowTitle}>
                <Dot color={colors.get(series.cardId)} />
                <Text className={S.RowText} truncate>
                  {t`Its own grouping`}
                </Text>
              </Box>
            </Box>
          ),
        )}
      </Box>
    </>
  );
}

/** The column a series uses for a grouping. A series with none asks for one. */
function ColumnRow({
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
  return (
    <PickMenu
      options={getColumnOptions(series)}
      selectedKey={column == null ? null : getItemKey(series.base, column)}
      onPick={(key) => {
        const picked = findColumn(series, key);
        if (picked != null) {
          onChange(picked);
        }
      }}
    >
      <UnstyledButton
        className={cx(S.Row, S.isClickable, {
          [S.isMissing]: column == null,
        })}
        aria-label={t`Column of ${getSeriesLabel(series)}`}
      >
        <Box className={S.RowTitle}>
          <Dot color={color} />
          <Text className={S.RowText} truncate>
            {column == null
              ? t`Pick a column`
              : getColumnName(series.base, column)}
          </Text>
        </Box>
        <UpDownIcon />
      </UnstyledButton>
    </PickMenu>
  );
}

const getUnitOptions = (): { key: TimeUnit; label: string }[] => [
  { key: "day", label: t`by day` },
  { key: "week", label: t`by week` },
  { key: "month", label: t`by month` },
  { key: "quarter", label: t`by quarter` },
  { key: "year", label: t`by year` },
];

/** The unit of time of a time grouping, for every series at once */
function TimeUnitMenu({ draft, onChange }: Omit<EditorProps, "colors">) {
  const units = getUnitOptions();
  return (
    <PickMenu
      options={units}
      selectedKey={draft.view.unit}
      onPick={(key) => {
        const unit = units.find((option) => option.key === key);
        if (unit != null) {
          onChange(setView(draft, { unit: unit.key }));
        }
      }}
    >
      <UnstyledButton className={S.HeaderTrigger}>
        {units.find((option) => option.key === draft.view.unit)?.label}
        <UpDownIcon />
      </UnstyledButton>
    </PickMenu>
  );
}
