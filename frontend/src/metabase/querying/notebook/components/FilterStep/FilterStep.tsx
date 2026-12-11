import { useMemo } from "react";
import { useUnmount } from "react-use";
import { t } from "ttag";

import ErrorBoundary from "metabase/common/components/ErrorBoundary";
import { useLocale } from "metabase/common/hooks";
import { useTranslateContent } from "metabase/content-translation/hooks";
import { FilterPicker } from "metabase/querying/filters/components/FilterPicker";
import { isCustomExpressionFilter } from "metabase/querying/filters/utils/custom-filter";
import { getTranslatedFilterDisplayName } from "metabase/querying/filters/utils/display";
import { memoize } from "metabase/utils/memoize";
import * as Lib from "metabase-lib";

import type { NotebookStepProps } from "../../types";
import { ClauseStep } from "../ClauseStep";
import { useNotebookEditor } from "../NotebookEditorProvider";

import { CustomFilterEditor } from "./CustomFilterEditor";

export function FilterStep({
  query,
  step,
  color,
  isLastOpened,
  readOnly,
  reportTimezone,
  draftPreview,
  updateQuery,
}: NotebookStepProps) {
  const { stageIndex } = step;
  const tc = useTranslateContent();
  const { locale } = useLocale();
  const { activeEditor, openEditor, closeEditor, runAfterDiscard } =
    useNotebookEditor();
  const editor = activeEditor?.stepId === step.id ? activeEditor : null;
  const editedFilter = editor?.target.type === "edit" ? editor.target : null;

  useUnmount(() => {
    if (editor != null) {
      closeEditor();
    }
  });

  const filters = useMemo(
    () => Lib.filters(query, stageIndex),
    [query, stageIndex],
  );

  const renderFilterName = useMemo(
    () =>
      memoize((filter: Lib.FilterClause) =>
        getTranslatedFilterDisplayName(query, stageIndex, filter, tc, locale),
      ),
    [query, stageIndex, tc, locale],
  );

  const handleAddFilter = (clause: Lib.Filterable) => {
    const nextQuery = Lib.filter(query, stageIndex, clause);
    updateQuery(nextQuery);
  };

  const handleUpdateFilter = (
    targetClause: Lib.FilterClause,
    newClause: Lib.Filterable,
  ) => {
    const nextQuery = Lib.replaceClause(
      query,
      stageIndex,
      targetClause,
      newClause,
    );
    updateQuery(nextQuery);
  };

  const handleReorderFilter = (
    sourceClause: Lib.FilterClause,
    targetClause: Lib.FilterClause,
  ) => {
    const nextQuery = Lib.swapClauses(
      query,
      stageIndex,
      sourceClause,
      targetClause,
    );
    updateQuery(nextQuery);
  };

  const handleRemoveFilter = (clause: Lib.FilterClause) => {
    const remove = () =>
      updateQuery(Lib.removeClause(query, stageIndex, clause));
    const isEdited =
      editedFilter !== null && Lib.isSameClause(editedFilter.clause, clause);
    if (isEdited) {
      runAfterDiscard(() => {
        closeEditor();
        remove();
      });
    } else {
      remove();
    }
  };

  const getInlineEditAction = (filter: Lib.FilterClause) =>
    isCustomExpressionFilter(query, stageIndex, filter)
      ? () => openEditor(step.id, { type: "edit", clause: filter })
      : undefined;

  return (
    <ErrorBoundary>
      <ClauseStep
        items={filters}
        initialAddText={t`Add filters to narrow your answer`}
        readOnly={readOnly}
        color={color}
        isLastOpened={isLastOpened}
        renderName={renderFilterName}
        renderPopover={({ item: filter, index, onClose }) => (
          <FilterPopover
            query={query}
            stageIndex={stageIndex}
            filter={filter}
            filterIndex={index}
            onAddFilter={handleAddFilter}
            onUpdateFilter={handleUpdateFilter}
            onClose={onClose}
            readOnly={readOnly}
          />
        )}
        getInlineEditAction={getInlineEditAction}
        onReorder={handleReorderFilter}
        onRemove={handleRemoveFilter}
      />
      {editor !== null && editedFilter !== null && (
        <CustomFilterEditor
          key={editor.session}
          query={query}
          stageIndex={stageIndex}
          filter={editedFilter.clause}
          reportTimezone={reportTimezone}
          draftPreview={draftPreview}
          updateQuery={updateQuery}
        />
      )}
    </ErrorBoundary>
  );
}

interface FilterPopoverProps {
  query: Lib.Query;
  stageIndex: number;
  filter?: Lib.FilterClause;
  filterIndex?: number;
  onAddFilter: (filter: Lib.Filterable) => void;
  onUpdateFilter: (
    targetFilter: Lib.FilterClause,
    nextFilter: Lib.Filterable,
  ) => void;
  onClose?: () => void;
  readOnly?: boolean;
}

function FilterPopover({
  query,
  stageIndex,
  filter,
  filterIndex,
  onAddFilter,
  onUpdateFilter,
  onClose,
  readOnly,
}: FilterPopoverProps) {
  return (
    <FilterPicker
      query={query}
      stageIndex={stageIndex}
      filter={filter}
      filterIndex={filterIndex}
      onSelect={(newFilter) => {
        if (filter) {
          onUpdateFilter(filter, newFilter);
        } else {
          onAddFilter(newFilter);
        }
      }}
      onClose={onClose}
      readOnly={readOnly}
    />
  );
}
