import { Icon, Switch, Tooltip } from "metabase/ui";

type SwitchWidgetProps = {
  id: string;
  value: boolean;
  onChange: (value: boolean) => void;
  label: string;
  description: string;
};

// The switch's input covers its whole label, so the icon is raised above it
// to get its own hover and clicks.
const ICON_STYLE = { zIndex: 1, verticalAlign: "text-bottom" };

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
      // The label holds the icon too, which isn't a part of the switch's name.
      aria-labelledby={labelId}
      aria-describedby={descriptionId}
      label={
        <>
          <span id={labelId}>{label}</span>
          {/* A no-break space keeps the icon on the line of the last word. */}
          {"\u00A0"}
          <Tooltip label={description} multiline maw="20rem">
            <Icon
              name="info"
              size={14}
              pos="relative"
              style={ICON_STYLE}
              // A click on anything in a label toggles its switch.
              onClick={(event) => event.preventDefault()}
            />
          </Tooltip>
          <span id={descriptionId} hidden>
            {description}
          </span>
        </>
      }
      onChange={(event) => onChange(event.currentTarget.checked)}
    />
  );
};
