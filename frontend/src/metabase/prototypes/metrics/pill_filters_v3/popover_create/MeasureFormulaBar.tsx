import cx from "classnames";
import { useCallback, useEffect, useRef, useState } from "react";
import { useLatest } from "react-use";

import {
  skipToken,
  useGetDatabaseQuery,
  useListMeasuresQuery,
} from "metabase/api";
import {
  FormulaEditor,
  type NamedExpression,
} from "metabase/querying/components/FormulaEditor";
import { Flex, Icon, Loader, Popover, Text, UnstyledButton } from "metabase/ui";
import type * as Lib from "metabase-lib";

import {
  type BarItem,
  DROPDOWN_WIDTH,
  SuggestionList,
  useSuggestionList,
} from "../../explorer_v3/TokenBar";
import { search } from "../../explorer_v3/formula";
import { TABLE_ITEMS, useInlineMeasures } from "../inlineCreate";

import S from "./MeasurePopover.module.css";
import { tableItems } from "./columnMeasures";

const SAVE_ERROR = "Couldn't save the measure.";

const CUSTOM_EXPRESSION: BarItem = {
  id: "custom-expression",
  label: "Custom expression",
  icon: "function",
  hint: "=",
  section: "Formula",
  sectionIcon: "function",
};

/** First the table, then a column, or a whole formula after `=`. */
type Step = "table" | "pick" | "formula";

/**
 * Bar below: New measure in a bar under the metric's bar, like Excel mode.
 * The table comes first, then a column of it, saved as Sum or Distinct.
 * Typing `=` or picking Custom expression opens Excel mode's formula editor,
 * and the measure is that formula.
 */
export function MeasureFormulaBar({
  initialName,
  initialTable,
  onNameChange,
  onPick,
  onCreated,
  onCancel,
}: {
  /** Text typed before New measure; empty to name it after the formula. */
  initialName: string;
  /** V7 custom expression: the table picked in the draft; straight to the formula. */
  initialTable?: string;
  onNameChange: (name: string) => void;
  /** A column, as a column option id, or a measure that already is it. */
  onPick: (itemId: string) => void;
  onCreated: (measureId: string) => void;
  onCancel: () => void;
}) {
  // Empty until picked: the table comes first.
  const [table, setTable] = useState<string | null>(initialTable ?? null);
  const isFormulaOnly = initialTable != null;
  const afterTable: Step = isFormulaOnly ? "formula" : "pick";
  const [step, setStep] = useState<Step>(isFormulaOnly ? "formula" : "table");
  // What follows the `=`, carried into the formula editor.
  const [formulaStart, setFormulaStart] = useState("");
  const { data: measures = [] } = useListMeasuresQuery();

  const openFormula = (start: string) => {
    setFormulaStart(start);
    setStep("formula");
  };

  return (
    <Flex className={S.formulaRow} align="flex-start">
      {step === "table" || table == null ? (
        <Flex className={S.formulaTable}>
          <Icon name="table" size={14} />
          <InlinePick
            className={cx(S.tableInput, { [S.tableInputEmpty]: table == null })}
            items={TABLE_ITEMS}
            placeholder={table ?? "Choose table…"}
            ariaLabel="Table"
            isSizedToText
            onPick={(item) => {
              setTable(item.id);
              setStep(afterTable);
            }}
            // Enter or leaving on nothing typed keeps the table picked before.
            onEnterEmpty={() => table != null && setStep(afterTable)}
            onEscape={onCancel}
            onBlur={() => table != null && setStep(afterTable)}
          />
        </Flex>
      ) : (
        <UnstyledButton
          className={S.formulaTable}
          aria-label="Table"
          onClick={() => setStep("table")}
        >
          <Icon name="table" size={14} />
          {table}
          <Icon name="chevrondown" size={10} />
        </UnstyledButton>
      )}
      {step === "pick" && table != null && (
        <InlinePick
          className={S.columnField}
          items={tableItems(table, measures)}
          trailingItems={[CUSTOM_EXPRESSION]}
          placeholder="Pick a column, or type = for a formula"
          ariaLabel="Column"
          onPick={(item) =>
            item.id === CUSTOM_EXPRESSION.id ? openFormula("") : onPick(item.id)
          }
          onText={(value) => {
            // `=` typed first: the rest goes to the formula editor.
            if (value.startsWith("=")) {
              openFormula(value.slice(1));
              return true;
            }
            return false;
          }}
          onEscape={onCancel}
          onBackspaceEmpty={() => setStep("table")}
        />
      )}
      {step === "formula" && table != null && (
        <FormulaStep
          table={table}
          initialSource={formulaStart}
          initialName={initialName}
          onNameChange={onNameChange}
          onCreated={onCreated}
          onCancel={() => {
            if (isFormulaOnly) {
              onCancel();
              return;
            }
            onNameChange("");
            setStep("pick");
          }}
        />
      )}
    </Flex>
  );
}

/**
 * An input typed in place, with the bar's suggestions under it: the table in
 * its chip, or the column after it, like Excel mode's well.
 */
function InlinePick({
  className,
  items,
  trailingItems = [],
  placeholder,
  ariaLabel,
  isSizedToText = false,
  onPick,
  onText,
  onEnterEmpty,
  onEscape,
  onBackspaceEmpty,
  onBlur,
}: {
  className: string;
  items: BarItem[];
  /** Always listed after the matches, like Custom expression. */
  trailingItems?: BarItem[];
  placeholder: string;
  ariaLabel: string;
  /** As wide as what's typed or its placeholder, like a chip. */
  isSizedToText?: boolean;
  onPick: (item: BarItem) => void;
  /** Takes the typed text first; true when it handled it. */
  onText?: (value: string) => boolean;
  onEnterEmpty?: () => void;
  onEscape: () => void;
  onBackspaceEmpty?: () => void;
  onBlur?: () => void;
}) {
  const [query, setQuery] = useState("");
  const [isFocused, setIsFocused] = useState(true);
  const matches = [...search(items, query), ...trailingItems];
  const list = useSuggestionList(matches, query);

  return (
    <Popover
      opened={isFocused}
      position="bottom-start"
      offset={4}
      shadow="md"
      width={DROPDOWN_WIDTH}
    >
      <Popover.Target>
        <input
          className={className}
          value={query}
          placeholder={placeholder}
          aria-label={ariaLabel}
          size={
            isSizedToText
              ? Math.max(query.length, placeholder.length, 1)
              : undefined
          }
          autoFocus
          onFocus={() => setIsFocused(true)}
          onBlur={() => {
            setIsFocused(false);
            onBlur?.();
          }}
          onChange={(event) => {
            const value = event.target.value;
            if (!onText?.(value)) {
              setQuery(value);
            }
          }}
          onKeyDown={(event) => {
            if (list.handleKeyDown(event, onPick)) {
              return;
            }
            if (event.key === "Enter" && query === "" && onEnterEmpty) {
              event.preventDefault();
              onEnterEmpty();
            }
            if (event.key === "Escape") {
              event.preventDefault();
              onEscape();
            }
            if (event.key === "Backspace" && query === "" && onBackspaceEmpty) {
              event.preventDefault();
              onBackspaceEmpty();
            }
          }}
        />
      </Popover.Target>
      <Popover.Dropdown p={0}>
        <SuggestionList
          items={matches}
          highlight={list.highlight}
          isSearching={query.trim() !== ""}
          onHover={list.setHighlight}
          onPick={onPick}
        />
      </Popover.Dropdown>
    </Popover>
  );
}

/** Excel mode's formula editor on the table; the measure is its formula. */
function FormulaStep({
  table,
  initialSource,
  initialName,
  onNameChange,
  onCreated,
  onCancel,
}: {
  table: string;
  initialSource: string;
  initialName: string;
  onNameChange: (name: string) => void;
  onCreated: (measureId: string) => void;
  onCancel: () => void;
}) {
  const { queryFor, createFromClause, databaseId, isReady } =
    useInlineMeasures();
  const { data: database } = useGetDatabaseQuery(
    databaseId != null ? { id: databaseId } : skipToken,
  );
  const [query, setQuery] = useState<Lib.Query | null>(null);
  const [isSaving, setIsSaving] = useState(false);
  const [error, setError] = useState<string | null>(null);
  // State updates too late to stop a second Enter during the same save.
  const isSavingRef = useRef(false);
  const loadQuery = useLatest(queryFor);
  const reportName = useLatest(onNameChange);
  // The editor reports its name in an effect keyed on this callback.
  const handleNameChange = useCallback(
    (name: string) => reportName.current(name),
    [reportName],
  );

  useEffect(() => {
    if (!isReady) {
      return;
    }
    let isCurrent = true;
    loadQuery.current(table).then((next) => isCurrent && setQuery(next));
    return () => {
      isCurrent = false;
    };
  }, [isReady, loadQuery, table]);

  const add = async ({ name, clause }: NamedExpression) => {
    if (query == null || isSavingRef.current) {
      return;
    }
    isSavingRef.current = true;
    setIsSaving(true);
    setError(null);
    const measureId = await createFromClause(table, query, clause, name).catch(
      () => null,
    );
    isSavingRef.current = false;
    setIsSaving(false);
    if (measureId) {
      onCreated(measureId);
    } else {
      setError(SAVE_ERROR);
    }
  };

  if (query == null) {
    return (
      <Flex className={S.formulaLoading} align="center">
        <Loader size="xs" />
      </Flex>
    );
  }
  return (
    <>
      <FormulaEditor
        query={query}
        stageIndex={-1}
        database={database}
        expressionMode="aggregation"
        initialSource={initialSource}
        initialName={initialName}
        submitLabel={isSaving ? "Saving…" : "Add measure"}
        triggerLocation="summary_values"
        onEditorCreate={(view) => view.focus()}
        onNameChange={handleNameChange}
        onSubmit={add}
        onCancel={onCancel}
      />
      {error && (
        <Text className={S.formulaSaveError} c="feedback-negative" size="sm">
          {error}
        </Text>
      )}
    </>
  );
}
