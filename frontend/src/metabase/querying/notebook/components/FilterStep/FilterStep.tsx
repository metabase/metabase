import { useMemo } from "react";
import { c, t } from "ttag";

import ErrorBoundary from "metabase/common/components/ErrorBoundary";
import { useLocale } from "metabase/common/hooks";
import { useTranslateContent } from "metabase/content-translation/hooks";
import { FilterPicker } from "metabase/querying/filters/components/FilterPicker";
import { getTranslatedFilterDisplayName } from "metabase/querying/filters/utils/display";
import {
  getRequiredColumnName,
  isLockedRequiredFilter,
} from "metabase/querying/required-filter";
import { memoize } from "metabase/utils/memoize";
import * as Lib from "metabase-lib";

import type { NotebookStepProps } from "../../types";
import { ClauseStep } from "../ClauseStep";
import { ClausePopover } from "../ClauseStep/ClausePopover";
import { useRequiredFilterState } from "../Notebook/context";
import { NotebookCellItem } from "../NotebookCell";

export function FilterStep({
  query,
  step,
  color,
  isLastOpened,
  readOnly,
  updateQuery,
}: NotebookStepProps) {
  const { stageIndex } = step;
  const requiredFilter = useRequiredFilterState();
  const tc = useTranslateContent();
  const { locale } = useLocale();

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
    const nextQuery = Lib.removeClause(query, stageIndex, clause);
    updateQuery(nextQuery);
  };

  const missingRequiredFilter =
    stageIndex === 0 && !readOnly ? requiredFilter?.violation : null;
  const requiredColumnName =
    missingRequiredFilter &&
    getRequiredColumnName(query, missingRequiredFilter);

  return (
    <ErrorBoundary>
      <ClauseStep
        items={filters}
        isItemRemovable={(filter) =>
          !isLockedRequiredFilter(requiredFilter, query, stageIndex, filter)
        }
        leadingContent={
          missingRequiredFilter &&
          requiredColumnName && (
            <ClausePopover
              renderItem={(onOpen) => (
                <NotebookCellItem color={color} inactive onClick={onOpen}>
                  {c("{0} is a column name")
                    .t`Add a filter on ${requiredColumnName} (required)`}
                </NotebookCellItem>
              )}
              renderPopover={(onClose) => (
                <FilterPopover
                  query={query}
                  stageIndex={stageIndex}
                  initialColumn={missingRequiredFilter.column}
                  onAddFilter={handleAddFilter}
                  onUpdateFilter={handleUpdateFilter}
                  onBack={onClose}
                  onClose={onClose}
                />
              )}
            />
          )
        }
        initialAddText={
          requiredColumnName ? undefined : t`Add filters to narrow your answer`
        }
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
            allowColumnChange={
              !filter ||
              !isLockedRequiredFilter(requiredFilter, query, stageIndex, filter)
            }
            onAddFilter={handleAddFilter}
            onUpdateFilter={handleUpdateFilter}
            onClose={onClose}
            readOnly={readOnly}
          />
        )}
        onReorder={handleReorderFilter}
        onRemove={handleRemoveFilter}
      />
    </ErrorBoundary>
  );
}

interface FilterPopoverProps {
  query: Lib.Query;
  stageIndex: number;
  filter?: Lib.FilterClause;
  filterIndex?: number;
  initialColumn?: Lib.ColumnMetadata;
  allowColumnChange?: boolean;
  onAddFilter: (filter: Lib.Filterable) => void;
  onUpdateFilter: (
    targetFilter: Lib.FilterClause,
    nextFilter: Lib.Filterable,
  ) => void;
  onBack?: () => void;
  onClose?: () => void;
  readOnly?: boolean;
}

function FilterPopover({
  query,
  stageIndex,
  filter,
  filterIndex,
  initialColumn,
  allowColumnChange,
  onAddFilter,
  onUpdateFilter,
  onBack,
  onClose,
  readOnly,
}: FilterPopoverProps) {
  return (
    <FilterPicker
      query={query}
      stageIndex={stageIndex}
      filter={filter}
      filterIndex={filterIndex}
      initialColumn={initialColumn}
      allowColumnChange={allowColumnChange}
      onSelect={(newFilter) => {
        if (filter) {
          onUpdateFilter(filter, newFilter);
        } else {
          onAddFilter(newFilter);
        }
      }}
      onBack={onBack}
      onClose={onClose}
      readOnly={readOnly}
    />
  );
}
