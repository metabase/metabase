import { type ReactNode, type RefCallback, useEffect } from "react";
import { t } from "ttag";

import { SearchResult } from "metabase/common/components/SearchResult/SearchResult";
import { SAMPLE_SEARCH_RESULTS } from "metabase/common/components/SearchResult/sample-search-results";
import {
  MeasuredSkeleton,
  SkeletonSwap,
} from "metabase/common/components/Skeletons";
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

import S from "./SearchResults.module.css";
import { useDebouncedSearch } from "./hooks";

const FOOTER_ITEM = "footer";

/** About as many rows as fit in the search bar's dropdown. */
const SAMPLE_RESULTS_COUNT = 6;

const SAMPLE_RESULTS = SAMPLE_SEARCH_RESULTS.slice(0, SAMPLE_RESULTS_COUNT);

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
  const navigate = useNavigate();
  const { results, total, isTotalCapped, isLoading } = useDebouncedSearch({
    searchText,
    models,
    context,
  });

  const handleEnter = (item: ListItem) => {
    if (item === FOOTER_ITEM) {
      onFooterSelect?.();
    } else if (onEntitySelect) {
      onEntitySelect(item);
    } else {
      navigate(modelToUrl(item));
    }
  };

  const { reset, getRef, selectedItem } = useListKeyboardNavigation<
    ListItem,
    HTMLElement
  >({
    list:
      renderFooter && results.length > 0 ? [...results, FOOTER_ITEM] : results,
    onEnter: handleEnter,
    resetOnListChange: false,
  });

  useEffect(() => {
    reset();
  }, [searchText, reset]);

  if (!isLoading && results.length === 0) {
    return (
      <SearchEmptyState
        message={t`Didn't find anything`}
        icon="search"
        data-testid="search-results-empty-state"
      />
    );
  }

  return (
    <SkeletonSwap
      loading={isLoading}
      skeleton={
        <MeasuredSkeleton className={S.skeleton}>
          <SearchResultsList results={SAMPLE_RESULTS} context={context} />
        </MeasuredSkeleton>
      }
    >
      <Stack
        gap={0}
        style={{ overflow: "hidden" }}
        data-testid="search-results-list"
      >
        <SearchResultsList
          results={results}
          context={context}
          searchText={searchText}
          selectedItem={selectedItem}
          getRef={getRef}
          forceEntitySelect={forceEntitySelect}
          onEntitySelect={onEntitySelect}
        />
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
    </SkeletonSwap>
  );
}

type SearchResultsListProps = {
  results: SearchResultType[];
  context: SearchContext;
  searchText?: string;
  selectedItem?: ListItem | null;
  getRef?: (item: SearchResultType) => RefCallback<HTMLLIElement> | undefined;
  forceEntitySelect?: boolean;
  onEntitySelect?: (result: SearchResultType) => void;
};

function SearchResultsList({
  results,
  context,
  searchText,
  selectedItem,
  getRef,
  forceEntitySelect = false,
  onEntitySelect,
}: SearchResultsListProps) {
  return (
    <Box component="ul" p="sm" style={{ overflowY: "auto" }}>
      {results.map((item, index) => (
        <li key={`${item.model}:${item.id}`} ref={getRef?.(item)}>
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
  );
}
