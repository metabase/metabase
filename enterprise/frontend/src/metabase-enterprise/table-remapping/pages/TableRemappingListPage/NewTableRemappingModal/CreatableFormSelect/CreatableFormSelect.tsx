import { useField } from "formik";
import { useState } from "react";
import { jt } from "ttag";
import _ from "underscore";

import { FormSelect, type FormSelectProps } from "metabase/forms";
import { Loader, SelectItem, Text } from "metabase/ui";

type CreatableFormSelectProps = Omit<FormSelectProps, "data"> & {
  data: string[];
  isLoading: boolean;
};

/**
 * A select that also accepts a typed value that is not one of its options, so it
 * works when the options are loading or could not be loaded.
 */
export function CreatableFormSelect({
  data,
  name,
  isLoading,
  ...props
}: CreatableFormSelectProps) {
  const [{ value }] = useField<string | null>(name);
  const [searchValue, setSearchValue] = useState(value ?? "");
  const newValue = searchValue.trim();

  return (
    <FormSelect
      {...props}
      name={name}
      data={_.uniq([...data, value ?? "", newValue]).filter(
        (option) => option !== "",
      )}
      searchable
      rightSection={isLoading ? <Loader size="xs" /> : undefined}
      searchValue={searchValue}
      renderOption={({ option }) => (
        <SelectItem>
          {data.includes(option.value) ? (
            option.value
          ) : (
            <Text c="inherit" lh="inherit">
              {jt`Use ${<strong key="name">{option.value}</strong>}`}
            </Text>
          )}
        </SelectItem>
      )}
      onSearchChange={setSearchValue}
    />
  );
}
