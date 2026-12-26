import { useMemo } from "react";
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
import { ClauseStep, InlineClauseItem } from "../ClauseStep";
import { useStepEditor } from "../NotebookEditorProvider";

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
  const stepEditor = useStepEditor(step.id);
  const { editor } = stepEditor;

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

  const handleRemoveFilter = (clause: Lib.FilterClause) =>
    stepEditor.removeClause(clause, () =>
      updateQuery(Lib.removeClause(query, stageIndex, clause)),
    );

  const getInlineItem = (filter: Lib.FilterClause) =>
    isCustomExpressionFilter(query, stageIndex, filter)
      ? {
          clause: filter,
          name: renderFilterName(filter),
          isActive: stepEditor.isEdited(filter),
          onOpen: () => stepEditor.toggleClause(filter),
        }
      : undefined;

  return (
    <ErrorBoundary>
      <ClauseStep
        items={filters}
        initialAddText={t`Add filters to narrow your answer`}
        readOnly={readOnly}
        color={color}
        isLastOpened={isLastOpened}
        hasAddButton={!readOnly && !stepEditor.isDraftOpen}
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
            onOpenExpressionEditor={(clauseName) => {
              onClose();
              if (filter !== undefined) {
                stepEditor.openClause(filter);
              } else {
                stepEditor.openDraft(clauseName);
              }
            }}
            readOnly={readOnly}
          />
        )}
        getInlineItem={getInlineItem}
        isItemEdited={stepEditor.isEdited}
        extraItems={
          stepEditor.isDraftOpen && (
            <InlineClauseItem
              color={color}
              name={t`New filter`}
              readOnly={false}
              isActive
              hasRemoveButton
              onOpen={stepEditor.closeDraft}
              onRemove={stepEditor.closeDraft}
            />
          )
        }
        onReorder={handleReorderFilter}
        onRemove={handleRemoveFilter}
      />
      {editor !== null && (
        <CustomFilterEditor
          key={editor.session}
          query={query}
          stageIndex={stageIndex}
          target={editor.target}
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
  onOpenExpressionEditor: (clauseName?: Lib.DefinedClauseName) => void;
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
  onOpenExpressionEditor,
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
      onOpenExpressionEditor={onOpenExpressionEditor}
      readOnly={readOnly}
    />
  );
}
