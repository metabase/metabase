import { Icon, Tooltip } from "metabase/ui";

type InfoTooltipProps = {
  label: string;
  size?: number;
};

/**
 * An info icon that shows `label` in a tooltip on hover. Put it next to a value
 * or a header that has an explanation, so the user can see that one exists.
 */
export function InfoTooltip({ label, size = 14 }: InfoTooltipProps) {
  return (
    <Tooltip label={label}>
      <Icon name="info" c="text-secondary" size={size} />
    </Tooltip>
  );
}
