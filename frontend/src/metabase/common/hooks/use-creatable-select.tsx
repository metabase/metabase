import { useState } from "react";
import { jt } from "ttag";
import _ from "underscore";

import { Loader, SelectItem, type SelectProps, Text } from "metabase/ui";

type UseCreatableSelectOpts = {
  data: string[];
  value: string | null;
  isLoading: boolean;
};

/**
 * Props for a `Select` that also accepts a typed value that is not one of its
 * options, so it works when the options are loading or could not be loaded.
 */
export function useCreatableSelect({
  data,
  value,
  isLoading,
}: UseCreatableSelectOpts) {
  const [searchValue, setSearchValue] = useState(value ?? "");

  return {
    data: _.uniq([...data, value ?? "", searchValue.trim()]).filter(
      (option) => option !== "",
    ),
    searchable: true,
    searchValue,
    rightSection: isLoading ? <Loader size="xs" /> : undefined,
    renderOption: ({ option }) => (
      <SelectItem>
        {data.includes(option.value) ? (
          option.value
        ) : (
          <Text c="inherit" lh="inherit">
            {jt`Use ${<strong key="name">{option.value}</strong>}`}
          </Text>
        )}
      </SelectItem>
    ),
    onSearchChange: setSearchValue,
  } satisfies SelectProps;
}
