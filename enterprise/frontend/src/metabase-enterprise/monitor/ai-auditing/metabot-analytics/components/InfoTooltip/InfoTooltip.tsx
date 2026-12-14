import { Icon, Tooltip, UnstyledButton } from "metabase/ui";

type InfoTooltipProps = {
  label: string;
  size?: number;
};

/**
 * An info icon that shows `label` in a tooltip on hover and on keyboard focus.
 * Put it next to a value or a header that has an explanation, so the user can
 * see that one exists.
 *
 * `Icon` with a `tooltip` is not focusable, so this wraps the icon in a button.
 * The button's accessible name is `label`: the tooltip sets no
 * `aria-describedby`, so a screen reader reads the explanation only from it.
 * Do not use it inside another button, such as `Accordion.Control`.
 */
export function InfoTooltip({ label, size = 14 }: InfoTooltipProps) {
  return (
    <Tooltip label={label}>
      <UnstyledButton aria-label={label} flex="none" style={{ lineHeight: 0 }}>
        <Icon name="info" c="text-secondary" size={size} />
      </UnstyledButton>
    </Tooltip>
  );
}
