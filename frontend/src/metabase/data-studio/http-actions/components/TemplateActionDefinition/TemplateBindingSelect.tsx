import _ from "underscore";

import { Select } from "metabase/ui";

import { SHORT_INPUT_WIDTH } from "../../utils";

type TemplateBindingSelectProps = {
  /** The slot of the provider, whose own name it always offers. */
  slot: string;
  label: string;
  description: string;
  /** The names of this instance's secrets or variables. */
  names: string[];
  /** The name the slot reads. */
  value: string;
  error: string | undefined;
  disabled: boolean;
  onChange: (name: string) => void;
};

/** Picks the secret or variable that a slot of the template reads. */
export function TemplateBindingSelect({
  slot,
  names,
  value,
  onChange,
  ...fieldProps
}: TemplateBindingSelectProps) {
  return (
    <Select
      {...fieldProps}
      w={SHORT_INPUT_WIDTH}
      data={_.uniq([slot, value, ...names])}
      value={value}
      allowDeselect={false}
      searchable
      onChange={(name: string | null) => {
        if (name !== null) {
          onChange(name);
        }
      }}
    />
  );
}
