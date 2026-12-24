import type {
  ComboboxData,
  ComboboxItem,
  ComboboxItemGroup,
  SelectProps as MantineSelectProps,
  OptionsFilter,
} from "@mantine/core";
import { Select as MantineSelect, defaultOptionsFilter } from "@mantine/core";
import { mergeRefs } from "@mantine/hooks";
import { type Ref, forwardRef, useCallback, useMemo, useRef } from "react";

import type { IconComponent } from "metabase/ui/icons/StaticIcon";
import type { IconName } from "metabase-types/api/icon";

export type { DataAttributes, InputDescriptionProps } from "@mantine/core";
export * from "./SelectItem";

type SelectOptionBase<Value> = ComboboxItem & {
  value: Value;
  icon?: IconName | IconComponent;
};

export type SelectOption<Value = string | null> =
  | SelectOptionBase<Value>
  | (SelectOptionBase<Value> & Record<string, unknown>);

export type SelectData<Value extends string | null> =
  | SelectOption<Value>[]
  | ComboboxItemGroup<SelectOption<Value>>[]
  | Value[];

/**
 * Narrows Mantine's Select value type to string, plus null for a cleared select,
 * so that callers get typed `value` and `onChange`.
 */
export interface SelectProps<Value extends string | null = string> extends Omit<
  MantineSelectProps,
  "data" | "onChange" | "value" | "ref" | "size"
> {
  data: SelectData<Value>;
  value?: Value;
  onChange?: (newValue: Value) => void;
  size?: "sm" | "md" | "lg";
}

function dropEmptyGroups(filter: OptionsFilter): OptionsFilter {
  return (input) =>
    filter(input).filter((item) => !("group" in item) || item.items.length > 0);
}

function SelectWrapper<Value extends string | null>(
  props: SelectProps<Value>,
  ref: Ref<HTMLElement>,
) {
  const { data, onDropdownOpen, searchable, filter, onChange } = props;
  const inputRef = useRef<HTMLInputElement>(null);
  const combinedRef = useMemo(() => mergeRefs(ref, inputRef), [ref]);
  const filterWithoutEmptyGroups = useMemo(
    () =>
      dropEmptyGroups(
        // defaultOptionsFilter is typed for Primitive values but returns the string options it is given
        filter ?? (defaultOptionsFilter as OptionsFilter),
      ),
    [filter],
  );
  const handleDropdownOpen = useCallback(() => {
    if (searchable) {
      inputRef.current?.select();
    }
    onDropdownOpen?.();
  }, [searchable, onDropdownOpen]);

  return (
    <MantineSelect<string>
      role="combobox"
      {...props}
      ref={combinedRef}
      // Option values are always strings at runtime: Value only adds null for a cleared select
      data={data as ComboboxData<string>}
      // Mantine passes back an option's value, or null when a clearable Select is cleared.
      // Value includes null only if the caller asks for it, so this cast trusts callers of clearable Selects to type Value as `X | null`.
      onChange={onChange as MantineSelectProps["onChange"]}
      filter={filterWithoutEmptyGroups}
      // A bit confusing prop name but it actually means "on change of search input", not Select's value
      selectFirstOptionOnChange={
        props.selectFirstOptionOnChange ?? props.searchable
      }
      onDropdownOpen={handleDropdownOpen}
      attributes={{
        ...props.attributes,
        dropdown: {
          "data-element-id": "mantine-popover",
          ...props.attributes?.dropdown,
        },
      }}
    />
  );
}

// forwardRef is hard to type with generics
// see https://stackoverflow.com/questions/58469229/react-with-typescript-generics-while-using-react-forwardref
export const Select = forwardRef(SelectWrapper) as <
  Value extends string | null,
>(
  props: SelectProps<Value> & { ref?: Ref<HTMLElement> },
) => React.ReactNode;
