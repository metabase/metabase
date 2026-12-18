import { Checkbox, Stack } from "metabase/ui";

export type CheckboxCardOption<Value extends string> = {
  value: Value;
  label: string;
  description: string;
  /** A CSS color for the checkbox while it's checked. */
  color: string;
};

type CheckboxCardsWidgetProps<Value extends string> = {
  id: string;
  value: readonly Value[];
  options: readonly CheckboxCardOption<Value>[];
  /** Gets the checked values in the order of `options`. */
  onChange: (value: Value[]) => void;
};

/** A setting with a card per option to check, named by the setting's title. */
export const CheckboxCardsWidget = <Value extends string>({
  id,
  value,
  options,
  onChange,
}: CheckboxCardsWidgetProps<Value>) => (
  <Checkbox.Group
    // Mantine names the group by the element with the id `${id}-label`, which is
    // the setting's title.
    id={id}
    value={[...value]}
    onChange={(checkedValues) =>
      onChange(
        options
          .map((option) => option.value)
          .filter((optionValue) => checkedValues.includes(optionValue)),
      )
    }
  >
    <Stack gap="sm">
      {options.map((option) => (
        <Checkbox.Card
          key={option.value}
          value={option.value}
          label={option.label}
          description={option.description}
          indicatorColor={option.color}
        />
      ))}
    </Stack>
  </Checkbox.Group>
);
