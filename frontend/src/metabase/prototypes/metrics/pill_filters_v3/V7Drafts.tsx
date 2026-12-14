import cx from "classnames";
import { type ReactNode, useMemo, useRef, useState } from "react";
import { useLatest } from "react-use";

import {
  skipToken,
  useGetTableQueryMetadataQuery,
  useListDatabasesQuery,
  useListTablesQuery,
} from "metabase/api";
import { useMetadataProvider } from "metabase/metadata-store";
import {
  Button,
  Group,
  Icon,
  Popover,
  Stack,
  Text,
  TextInput,
  UnstyledButton,
} from "metabase/ui";
import * as Lib from "metabase-lib";

import S from "../explorer_v3/Explorer.module.css";
import {
  type BarItem,
  DRAFT_PREFIX,
  DROPDOWN_WIDTH,
  InlineSuggest,
} from "../explorer_v3/TokenBar";
import { COLUMNS } from "../explorer_v3/catalog";
import { search } from "../explorer_v3/formula";

import {
  BACK_ITEM,
  type InlineSegments,
  TABLE_ITEMS,
  defaultMeasureName,
  expressionItems,
  expressionOf,
  isExpressionItem,
  useInlineMeasures,
} from "./inlineCreate";
import { MatchCount, useNumberColumnStats } from "./stats";
import { HistogramSlider } from "./stats/HistogramSlider";

const BACK_TO_TABLE = "back:table";

type MeasureStep = { table?: string; expressionId?: string };

/**
 * V7: New measure as a pill in the bar. Pick its table, type its
 * definition, then name it and save it to the library. Escape drops it.
 */
/** V7 custom expression: the formula editor, like `=` typed first. */
const CUSTOM_EXPRESSION_ITEM: BarItem = {
  id: "custom-expression",
  label: "Custom expression",
  icon: "function",
  hint: "=",
};

export function DraftMeasure({
  onCreated,
  onCancel,
  onExpression,
  initialTable,
}: {
  /** V7 custom expression 2: back from the popover, at the function step. */
  initialTable?: string;
  onCreated: (measureId: string) => void;
  onCancel: (isEscape: boolean) => void;
  /** V7 custom expression: `=` at the function hands the table to a formula. */
  onExpression?: (table: string) => void;
}) {
  const [step, setStep] = useState<MeasureStep>(
    initialTable != null ? { table: initialTable } : {},
  );
  const latestStep = useLatest(step);
  const isDone = useRef(false);
  const { create } = useInlineMeasures();
  // A new step, or the saved pill, swaps the input: its blur isn't a cancel.
  const cancel = (isEscape: boolean) => {
    if (!isDone.current && (isEscape || latestStep.current === step)) {
      onCancel(isEscape);
    }
  };

  if (step.table == null) {
    return (
      <span className={cx(S.seg, S.segEditing)}>
        <InlineSuggest
          key="table"
          placeholder="Table"
          getItems={(query) => search(TABLE_ITEMS, query)}
          onPick={(item) => setStep({ table: item.id })}
          onCancel={cancel}
        />
      </span>
    );
  }

  const { table } = step;
  const tablePart = (
    <span className={cx(S.seg, S.segMeasure)}>
      <Icon name="table" size={12} />
      {table}
    </span>
  );
  if (step.expressionId == null) {
    const openExpression = () => {
      // The input goes away; its blur isn't a cancel.
      isDone.current = true;
      onExpression?.(table);
    };
    return (
      <>
        {tablePart}
        <span className={cx(S.seg, S.segEditing)}>
          <InlineSuggest
            key="expression"
            placeholder="Sum([Total])"
            getItems={(query) => {
              const items = expressionItems(query, table);
              if (query.includes("(")) {
                return items;
              }
              const custom = onExpression ? [CUSTOM_EXPRESSION_ITEM] : [];
              return [BACK_ITEM(BACK_TO_TABLE), ...items, ...custom];
            }}
            onText={(value) => {
              const isExpression = onExpression != null && value === "=";
              if (isExpression) {
                openExpression();
              }
              return isExpression;
            }}
            onPick={(item) => {
              if (item.id === CUSTOM_EXPRESSION_ITEM.id) {
                openExpression();
              } else if (item.id === BACK_TO_TABLE) {
                setStep({});
              } else if (isExpressionItem(item)) {
                setStep({ table, expressionId: item.id });
              }
            }}
            onBackspaceEmpty={() => setStep({})}
            onCancel={cancel}
          />
        </span>
      </>
    );
  }

  const { expressionId } = step;
  return (
    <SaveStep
      initialName={defaultMeasureName(expressionId)}
      onBack={() => setStep({ table })}
      onCancel={cancel}
      onSave={async (name) => {
        const measureId = await create(table, expressionId, name);
        if (measureId) {
          isDone.current = true;
          onCreated(measureId);
        }
      }}
    >
      <span className={S.slot}>
        {tablePart}
        <span className={cx(S.seg, S.segMeasure)}>
          {expressionOf(expressionId)}
        </span>
      </span>
    </SaveStep>
  );
}

/**
 * V7: New segment as a part of the pill. Type its condition, like a filter,
 * then name it and save it to the library.
 */
export function DraftSegment({
  measureId,
  inline,
  onCreated,
  onCancel,
}: {
  measureId: string;
  inline: InlineSegments;
  onCreated: (segmentId: string) => void;
  onCancel: (isEscape: boolean) => void;
}) {
  const [condition, setCondition] = useState<string | null>(null);
  const latestCondition = useLatest(condition);
  const isDone = useRef(false);
  const table = inline.tableOf(measureId);
  const cancel = (isEscape: boolean) => {
    if (
      !isDone.current &&
      (isEscape || latestCondition.current === condition)
    ) {
      onCancel(isEscape);
    }
  };

  /** Like the filter bar's, with a grey Back up one step instead of titles. */
  const conditionItems = (query: string) => {
    const items = inline
      .conditionsForTerm(measureId, query, [])
      // The histogram stands in for "Type a number".
      .filter(
        (item) =>
          item.id !== "hint:value" ||
          parseNumberCondition(query, table) == null,
      )
      .map((item) => ({ ...item, section: undefined, sectionIcon: undefined }));
    const labels = inline
      .conditionsForTerm(measureId, "", [])
      .flatMap((item) =>
        item.id.startsWith(DRAFT_PREFIX)
          ? [item.id.slice(DRAFT_PREFIX.length).trim()]
          : [],
      );
    const label = labels.find((candidate) => query.startsWith(`${candidate} `));
    if (label == null) {
      return items;
    }
    // Past the operator: back to the operators; else back to the columns.
    const isPastOperator = query.slice(label.length).trim() !== "";
    return [
      BACK_ITEM(`${DRAFT_PREFIX}${isPastOperator ? `${label} ` : ""}`),
      ...items,
    ];
  };

  if (condition != null) {
    return (
      <SaveStep
        initialName={condition}
        onBack={() => setCondition(null)}
        onCancel={cancel}
        onSave={(name) => {
          isDone.current = true;
          onCreated(inline.create(measureId, condition, name));
        }}
      >
        <span className={cx(S.seg, S.segFilter)}>
          <span className={S.pipe}>·</span>
          {condition}
        </span>
      </SaveStep>
    );
  }

  return (
    <span className={cx(S.seg, S.segEditing, S.draftPill)}>
      <span className={S.pipe}>·</span>
      <InlineSuggest
        key="condition"
        placeholder="Condition"
        getItems={(query) => conditionItems(query)}
        onPick={(item) => setCondition(item.id)}
        onCancel={cancel}
        customDropdown={(query, setQuery) => {
          const number = parseNumberCondition(query, table);
          return number ? (
            <Stack
              p="md"
              gap="sm"
              // Clicks keep the caret in the input.
              onMouseDown={(event) => event.preventDefault()}
            >
              <BackButton onClick={() => setQuery(`${number.spec.label} `)} />
              <ConditionHistogram
                table={table}
                query={query}
                onChange={setQuery}
              />
            </Stack>
          ) : null;
        }}
        onEnter={(query) =>
          parseNumberCondition(query, table)?.value != null &&
          setCondition(query.trim())
        }
      />
    </span>
  );
}

/** Grey "‹ Back" at the top of a step's popover. */
function BackButton({ onClick }: { onClick: () => void }) {
  return (
    <UnstyledButton onClick={onClick}>
      <Group gap="xs" c="text-secondary" wrap="nowrap">
        <Icon name="chevronleft" size={12} />
        <Text size="sm" c="inherit">
          Back
        </Text>
      </Group>
    </UnstyledButton>
  );
}

/** The last step of a draft: Back, its name, and Save to library. */
function SaveStep({
  initialName,
  onBack,
  onCancel,
  onSave,
  children,
}: {
  initialName: string;
  onBack: () => void;
  onCancel: (isEscape: boolean) => void;
  onSave: (name: string) => void | Promise<void>;
  children: ReactNode;
}) {
  const [name, setName] = useState(initialName);
  const [isSaving, setIsSaving] = useState(false);
  const canSave = name.trim() !== "" && !isSaving;

  const save = async () => {
    if (!canSave) {
      return;
    }
    setIsSaving(true);
    await onSave(name.trim());
    setIsSaving(false);
  };

  return (
    <Popover
      opened
      position="bottom-start"
      offset={6}
      shadow="md"
      width={DROPDOWN_WIDTH}
      trapFocus
      returnFocus={false}
      closeOnEscape={false}
      onClose={() => onCancel(false)}
    >
      <Popover.Target>{children}</Popover.Target>
      <Popover.Dropdown p="sm">
        <Stack gap="sm">
          <BackButton onClick={onBack} />
          <TextInput
            aria-label="Name"
            value={name}
            data-autofocus
            onFocus={(event) => event.currentTarget.select()}
            onChange={(event) => setName(event.currentTarget.value)}
            onKeyDown={(event) => {
              if (event.key === "Enter") {
                event.preventDefault();
                save();
              } else if (event.key === "Escape") {
                event.preventDefault();
                onCancel(true);
              }
            }}
          />
          <Group justify="flex-end">
            <Button
              variant="filled"
              disabled={!canSave}
              loading={isSaving}
              onClick={save}
            >
              Save to library
            </Button>
          </Group>
        </Stack>
      </Popover.Dropdown>
    </Popover>
  );
}

const NUMBER_OPERATORS: Record<string, Lib.NumberFilterOperator> = {
  "=": "=",
  "≠": "!=",
  ">": ">",
  "≥": ">=",
  "<": "<",
  "≤": "<=",
};

/** A number condition being typed, like "Total ≥ 50", up to its value. */
function parseNumberCondition(query: string, table: string) {
  const spec = COLUMNS.find(
    (column) =>
      column.table === table &&
      column.via == null &&
      column.kind === "number" &&
      query.startsWith(`${column.label} `),
  );
  const match = spec
    ? query.slice(spec.label.length + 1).match(/^(=|≠|>|≥|<|≤)\s*(.*)$/)
    : null;
  if (!spec || !match) {
    return null;
  }
  const value = match[2].trim() === "" ? null : Number(match[2]);
  return {
    spec,
    symbol: match[1],
    operator: NUMBER_OPERATORS[match[1]],
    value: value != null && Number.isFinite(value) ? value : null,
  };
}

/** The filter prototype's histogram and slider, under a number condition. */
function ConditionHistogram({
  table,
  query,
  onChange,
}: {
  table: string;
  query: string;
  onChange: (query: string) => void;
}) {
  const parsed = parseNumberCondition(query, table);
  const column = useTableColumn(table, parsed?.spec.column);
  if (!parsed || !column) {
    return null;
  }
  return (
    <ColumnHistogram
      query={column.query}
      column={column.column}
      operator={parsed.operator}
      value={parsed.value}
      onChange={(value) =>
        onChange(`${parsed.spec.label} ${parsed.symbol} ${value}`)
      }
    />
  );
}

function ColumnHistogram({
  query,
  column,
  operator,
  value,
  onChange,
}: {
  query: Lib.Query;
  column: Lib.ColumnMetadata;
  operator: Lib.NumberFilterOperator;
  value: number | null;
  onChange: (value: number) => void;
}) {
  const { result, matchCount } = useNumberColumnStats({
    query,
    stageIndex: -1,
    column,
    filter: undefined,
    operator,
    values: [value],
  });
  if (!result) {
    return null;
  }
  return (
    <>
      <HistogramSlider
        operator={operator}
        histogram={result.histogram}
        min={result.range.min}
        max={result.range.max}
        step={result.step}
        values={[value]}
        onChange={([next]) => onChange(next)}
      />
      {matchCount != null && <MatchCount matchCount={matchCount} />}
    </>
  );
}

/** A Sample Database column of a table, with a query on the table. */
function useTableColumn(tableName: string, columnName: string | undefined) {
  const { data: databases } = useListDatabasesQuery();
  const sample = databases?.data.find((database) => database.is_sample);
  const { data: tables = [] } = useListTablesQuery(
    sample ? { dbId: sample.id } : skipToken,
  );
  const table = tables.find(
    (candidate) =>
      candidate.db_id === sample?.id && candidate.display_name === tableName,
  );
  const { isSuccess } = useGetTableQueryMetadataQuery(
    table && columnName ? { id: table.id } : skipToken,
  );
  const provider = useMetadataProvider(sample?.id ?? null);

  return useMemo(() => {
    if (!table || !columnName || !isSuccess) {
      return null;
    }
    const metadata = Lib.tableOrCardMetadata(provider, table.id);
    if (!metadata) {
      return null;
    }
    const query = Lib.queryFromTableOrCardMetadata(provider, metadata);
    const column = Lib.filterableColumns(query, -1).find(
      (candidate) =>
        Lib.displayInfo(query, -1, candidate).displayName === columnName,
    );
    return column ? { query, column } : null;
  }, [provider, table, columnName, isSuccess]);
}
