import type { ReactNode } from "react";
import { t } from "ttag";

import { getSearchErrorMessage } from "metabase/api/utils/errors";
import { SearchResult } from "metabase/common/components/SearchResult/SearchResult";
import { useListKeyboardNavigation } from "metabase/common/hooks/use-list-keyboard-navigation";
import { useNavigate } from "metabase/router";
import { Box, Stack } from "metabase/ui";
import { modelToUrl } from "metabase/urls";
import type {
  SearchContext,
  SearchModel,
  SearchResult as SearchResultType,
} from "metabase-types/api";

import { SearchEmptyState } from "../SearchEmptyState";
import { SearchLoadingSpinner } from "../SearchLoadingSpinner";

import { useDebouncedSearch } from "./hooks";

const FOOTER_ITEM = "footer";

type ListItem = SearchResultType | typeof FOOTER_ITEM;

type RenderFooterOpts = {
  total: number;
  isTotalCapped: boolean;
  isSelected: boolean;
};

type SearchResultsProps = {
  searchText?: string;
  models?: SearchModel[];
  context: SearchContext;
  renderFooter?: (opts: RenderFooterOpts) => ReactNode;
  forceEntitySelect?: boolean;
  onEntitySelect?: (result: SearchResultType) => void;
  onFooterSelect?: () => void;
};

export function SearchResults({
  searchText,
  models,
  context,
  renderFooter,
  forceEntitySelect = false,
  onEntitySelect,
  onFooterSelect,
}: SearchResultsProps) {
  const { results, total, isTotalCapped, isLoading, error } =
    useDebouncedSearch({
      searchText,
      models,
      context,
    });

  if (isLoading) {
    return <SearchLoadingSpinner />;
  }

  if (error != null) {
    return (
      <SearchEmptyState
        message={getSearchErrorMessage(error)}
        icon="warning"
        data-testid="search-results-error-state"
      />
    );
  }

  if (results.length === 0) {
    return (
      <SearchEmptyState
        message={t`Didn't find anything`}
        icon="search"
        data-testid="search-results-empty-state"
      />
    );
  }

  return (
    <SearchResultsList
      results={results}
      total={total}
      isTotalCapped={isTotalCapped}
      searchText={searchText}
      context={context}
      renderFooter={renderFooter}
      forceEntitySelect={forceEntitySelect}
      onEntitySelect={onEntitySelect}
      onFooterSelect={onFooterSelect}
    />
  );
}

type SearchResultsListProps = Omit<SearchResultsProps, "models"> & {
  results: SearchResultType[];
  total: number;
  isTotalCapped: boolean;
};

/**
 * Owns the keyboard navigation, so that the keyboard can only select results
 * that are on screen: it is not mounted while the search loads or fails.
 */
function SearchResultsList({
  results,
  total,
  isTotalCapped,
  searchText,
  context,
  renderFooter,
  forceEntitySelect,
  onEntitySelect,
  onFooterSelect,
}: SearchResultsListProps) {
  const navigate = useNavigate();

  const handleEnter = (item: ListItem) => {
    if (item === FOOTER_ITEM) {
      onFooterSelect?.();
    } else if (onEntitySelect) {
      onEntitySelect(item);
    } else {
      navigate(modelToUrl(item));
    }
  };

  const { getRef, selectedItem } = useListKeyboardNavigation<
    ListItem,
    HTMLElement
  >({
    list: renderFooter ? [...results, FOOTER_ITEM] : results,
    onEnter: handleEnter,
    // The list is a new array on each render, which would reset the selection.
    resetOnListChange: false,
  });

  return (
    <Stack
      gap={0}
      style={{ overflow: "hidden" }}
      data-testid="search-results-list"
    >
      <Box component="ul" p="sm" style={{ overflowY: "auto" }}>
        {results.map((item, index) => (
          <li key={`${item.model}:${item.id}`} ref={getRef(item)}>
            <SearchResult
              result={item}
              index={index}
              context={context}
              searchTerm={searchText}
              compact
              showDescription
              isSelected={item === selectedItem}
              onClick={
                forceEntitySelect || item.model === "indexed-entity"
                  ? onEntitySelect
                  : undefined
              }
            />
          </li>
        ))}
      </Box>
      {renderFooter && (
        <Box ref={getRef(FOOTER_ITEM)}>
          {renderFooter({
            total,
            isTotalCapped,
            isSelected: selectedItem === FOOTER_ITEM,
          })}
        </Box>
      )}
    </Stack>
  );
}
