import { t } from "ttag";

import type { ComboboxItem, OptionsFilter } from "metabase/ui";
import type { FieldValue } from "metabase-types/api";

import { SEARCH_LIMIT } from "./constants";

export function shouldSearch(
  searchValue: string,
  searchQuery: string,
  fieldValues: FieldValue[],
) {
  const isExtensionOfLastSearch =
    searchQuery.length > 0 && searchValue.startsWith(searchQuery);
  const hasMoreValues = fieldValues.length === SEARCH_LIMIT;

  return !isExtensionOfLastSearch || hasMoreValues;
}

export function getEmptyResultsMessage(
  nothingFoundMessage: string | undefined,
  searchError: unknown,
  canSearch: boolean,
  isSearching: boolean,
) {
  if (!canSearch || isSearching) {
    return null;
  } else if (searchError) {
    return t`An error occurred.`;
  } else {
    return nothingFoundMessage;
  }
}

export function getStoredValuesEmptyMessage(searchValue: string) {
  return searchValue.trim().length > 0
    ? t`No matching stored values found.`
    : null;
}

function isOptionMatch({ value, label }: ComboboxItem, query: string) {
  return (
    value.toLowerCase().includes(query) || label.toLowerCase().includes(query)
  );
}

export const filterOptionsByValueOrLabel: OptionsFilter = ({
  options,
  search,
  limit,
}) => {
  const query = search.trim().toLowerCase();
  return options
    .map((item) =>
      "group" in item
        ? {
            ...item,
            items: item.items.filter((option) => isOptionMatch(option, query)),
          }
        : item,
    )
    .filter((item) =>
      "group" in item ? item.items.length > 0 : isOptionMatch(item, query),
    )
    .slice(0, limit);
};
