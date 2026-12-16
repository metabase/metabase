import { Switch } from "metabase/ui";

type SwitchWidgetProps = {
  id: string;
  value: boolean;
  onChange: (value: boolean) => void;
  label: string;
  description: string;
};

export const SwitchWidget = ({
  id,
  value,
  onChange,
  label,
  description,
}: SwitchWidgetProps) => {
  const labelId = `${id}-label`;
  const descriptionId = `${id}-description`;

  return (
    <Switch
      id={id}
      checked={value}
      // Switch wraps both texts in its label, which would make the
      // description a part of the switch's name.
      aria-labelledby={labelId}
      aria-describedby={descriptionId}
      label={<span id={labelId}>{label}</span>}
      description={<span id={descriptionId}>{description}</span>}
      onChange={(event) => onChange(event.currentTarget.checked)}
    />
  );
};
