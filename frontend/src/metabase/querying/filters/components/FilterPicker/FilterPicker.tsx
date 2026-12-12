import { useDisclosure } from "@mantine/hooks";
import {
  startTransition,
  useCallback,
  useEffect,
  useLayoutEffect,
  useMemo,
  useState,
} from "react";

import * as Lib from "metabase-lib";

import {
  ExpressionWidget,
  ExpressionWidgetHeader,
} from "../../../components/expressions";
import { prefetchExpressionWidget } from "../../../components/expressions/ExpressionWidget";
import {
  FormulaDraftPopover,
  prefetchFormulaDraftPopover,
} from "../../../components/expressions/FormulaDraftEditor/lazy";
import { isCustomExpressionFilter } from "../../utils/custom-filter";

import {
  FilterColumnPicker,
  type FilterColumnPickerProps,
} from "./FilterColumnPicker";
import { FilterPickerBody } from "./FilterPickerBody";
import type {
  ColumnListItem,
  ExpressionClauseItem,
  SegmentListItem,
} from "./types";

export type FilterPickerProps = {
  className?: string;
  query: Lib.Query;
  stageIndex: number;
  filter?: Lib.FilterClause;
  filterIndex?: number;

  onSelect: (filter: Lib.Filterable) => void;
  onClose?: () => void;
  onBack?: () => void;
  readOnly?: boolean;
  /**
   * Edits an existing filter in the formula editor, in place of the expression widget. A
   * new filter, or one that starts from a function template, keeps the widget.
   */
  withFormulaEditor?: boolean;
  /** Opens the host's own expression editor, in place of the one in the picker. */
  onOpenExpressionEditor?: (clauseName?: Lib.DefinedClauseName) => void;
} & Pick<
  FilterColumnPickerProps,
  "withColumnItemIcon" | "withColumnGroupIcon" | "withCustomExpression"
>;

export function FilterPicker({
  className,
  query,
  stageIndex,
  filter: initialFilter,
  filterIndex,
  onSelect,
  onClose,
  onBack,
  withColumnItemIcon,
  withColumnGroupIcon,
  withCustomExpression,
  readOnly,
  withFormulaEditor = false,
  onOpenExpressionEditor,
}: FilterPickerProps) {
  const [filter, setFilter] = useState(initialFilter);
  const [column, setColumn] = useState(
    getInitialColumn(query, stageIndex, filter),
  );
  const stageIndexes = useMemo(() => [stageIndex], [stageIndex]);
  const [initialExpressionClause, setInitialExpressionClause] =
    useState<Lib.DefinedClauseName | null>(null);
  const availableColumns = useMemo(
    () => Lib.expressionableColumns(query, stageIndex),
    [query, stageIndex],
  );

  const [
    isEditingExpression,
    { open: openExpressionEditor, close: closeExpressionEditor },
  ] = useDisclosure(isExpressionEditorInitiallyOpen(query, stageIndex, filter));

  const isNewFilter = !initialFilter;

  useLayoutEffect(() => {
    setFilter(initialFilter);
  }, [initialFilter]);

  const handleChange = (filter: Lib.Filterable) => {
    onSelect(filter);
    onClose?.();
  };

  const handleBack = () => {
    setColumn(undefined);
    onBack?.();
  };

  const handleColumnSelect = (item: ColumnListItem) => {
    setColumn(item.column);
    setFilter(undefined);
  };

  const handleSegmentSelect = (item: SegmentListItem) => {
    handleChange(item.segment);
  };

  // The widget is a separate chunk. Fetching it while the user reads the column
  // list, and switching in a transition, keeps this list on screen until the whole
  // widget is ready, so it appears complete rather than as a shell that fills in.
  useEffect(() => {
    if (withFormulaEditor) {
      prefetchFormulaDraftPopover();
    }
    prefetchExpressionWidget();
  }, [withFormulaEditor]);

  const handleExpressionSelect = (clause?: Lib.DefinedClauseName) => {
    if (onOpenExpressionEditor !== undefined) {
      onOpenExpressionEditor(clause);
      return;
    }
    setInitialExpressionClause(clause ?? null);
    startTransition(() => {
      openExpressionEditor();
    });
  };

  const checkItemIsSelected = useCallback(
    (item: ColumnListItem | SegmentListItem | ExpressionClauseItem) => {
      return Boolean(
        filterIndex != null &&
        "filterPositions" in item &&
        item.filterPositions?.includes?.(filterIndex),
      );
    },
    [filterIndex],
  );

  const handleClauseChange = useCallback(
    (_name: string, clause: Lib.ExpressionClause | Lib.FilterClause) => {
      onSelect(clause);
      onClose?.();
    },
    [onSelect, onClose],
  );

  const isEditingFilterFormula =
    withFormulaEditor &&
    !readOnly &&
    filter != null &&
    initialExpressionClause === null;

  if (isEditingExpression && isEditingFilterFormula) {
    return (
      <FormulaDraftPopover
        query={query}
        stageIndex={stageIndex}
        expressionMode="filter"
        clause={filter}
        availableColumns={availableColumns}
        header={<ExpressionWidgetHeader onBack={closeExpressionEditor} />}
        onApply={onSelect}
        onCancel={closeExpressionEditor}
        onClose={onClose ?? closeExpressionEditor}
      />
    );
  }

  if (isEditingExpression) {
    return (
      <ExpressionWidget
        query={query}
        stageIndex={stageIndex}
        availableColumns={availableColumns}
        clause={filter}
        expressionMode="filter"
        header={<ExpressionWidgetHeader onBack={closeExpressionEditor} />}
        onChangeClause={handleClauseChange}
        onClose={closeExpressionEditor}
        initialExpressionClause={initialExpressionClause}
      />
    );
  }

  if (!column) {
    return (
      <FilterColumnPicker
        className={className}
        query={query}
        stageIndexes={stageIndexes}
        checkItemIsSelected={checkItemIsSelected}
        onColumnSelect={handleColumnSelect}
        onSegmentSelect={handleSegmentSelect}
        onExpressionSelect={handleExpressionSelect}
        withColumnGroupIcon={withColumnGroupIcon}
        withColumnItemIcon={withColumnItemIcon}
        withCustomExpression={withCustomExpression}
      />
    );
  }

  return (
    <FilterPickerBody
      query={query}
      stageIndex={stageIndex}
      column={column}
      filter={filter}
      isNew={isNewFilter}
      onChange={handleChange}
      onBack={handleBack}
      readOnly={readOnly}
    />
  );
}

function getInitialColumn(
  query: Lib.Query,
  stageIndex: number,
  filter?: Lib.FilterClause,
) {
  return filter
    ? Lib.filterParts(query, stageIndex, filter)?.column
    : undefined;
}

function isExpressionEditorInitiallyOpen(
  query: Lib.Query,
  stageIndex: number,
  filter?: Lib.FilterClause,
) {
  return filter != null && isCustomExpressionFilter(query, stageIndex, filter);
}
