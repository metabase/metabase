import type {
  SegmentedControlProps as MantineSegmentedControlProps,
  MantineSpacing,
} from "@mantine/core";
import {
  SegmentedControl as MantineSegmentedControl,
  getSpacing,
} from "@mantine/core";
import {
  type FocusEvent,
  type KeyboardEvent,
  type ReactElement,
  useEffect,
  useId,
  useRef,
} from "react";

import type { IconName } from "metabase-types/api/icon";

import { useIsTruncated } from "../../../hooks/use-is-truncated";
import { Icon } from "../../icons";
import { Tooltip } from "../../overlays/Tooltip";

import S from "./SegmentedControl.module.css";
import { useItemTooltip } from "./use-item-tooltip";

export { segmentedControlOverrides } from "./SegmentedControl.config";

const LABELLED_ICON_SIZE = 12;
const ICON_ONLY_SIZE = 16;

type SegmentedControlIcon = IconName | ReactElement;

type SegmentedControlItemContent =
  | {
      label: string;
      /** Explains the option on hover and keyboard focus. */
      tooltip?: string;
      icon?: SegmentedControlIcon;
      ariaLabel?: never;
      withTooltip?: never;
    }
  | {
      ariaLabel: string;
      icon: SegmentedControlIcon;
      label?: never;
      tooltip?: never;
      /** Shows `ariaLabel` as a tooltip on hover and keyboard focus. */
      withTooltip?: boolean;
    };

export type SegmentedControlItem<Value extends string> = {
  value: Value;
  disabled?: boolean;
} & SegmentedControlItemContent;

export type SegmentedControlProps<Value extends string> = Omit<
  MantineSegmentedControlProps,
  | "data"
  | "value"
  | "onChange"
  | "c"
  | "color"
  | "size"
  | "radius"
  | "bg"
  | "variant"
  | "autoContrast"
  | "orientation"
  | "__vars"
> & {
  data: readonly SegmentedControlItem<Value>[];
  value?: Value;
  onChange?: (value: Value) => void;
  /** CSS length, e.g. `20ch`. Longer labels truncate at this width and show a tooltip. */
  labelMaxWidth?: string;
  /** Horizontal padding of each segment. Defaults to `md`. */
  itemPaddingX?: MantineSpacing;
};

export function SegmentedControl<Value extends string = string>({
  data,
  onChange,
  onFocus,
  onBlur,
  onKeyDown,
  labelMaxWidth,
  itemPaddingX,
  ...props
}: SegmentedControlProps<Value>) {
  const tooltip = useItemTooltip(data);

  const handleFocus = (event: FocusEvent<HTMLDivElement>) => {
    onFocus?.(event);
    tooltip.handleFocus(event);
  };

  const handleBlur = (event: FocusEvent<HTMLDivElement>) => {
    onBlur?.(event);
    tooltip.handleBlur();
  };

  const handleKeyDown = (event: KeyboardEvent<HTMLDivElement>) => {
    onKeyDown?.(event);
    tooltip.handleKeyDown(event);
  };

  const handleChange = (newValue: string) => {
    const item = data.find((item) => item.value === newValue);
    if (item) {
      onChange?.(item.value);
    }
  };

  const items = data.map((item) => {
    const { onMouseEnter, onMouseLeave, opened } = tooltip.getTargetProps(
      item.value,
      Boolean(item.tooltip),
    );
    return {
      value: item.value,
      disabled: item.disabled,
      label: (
        <SegmentedControlItemBody
          // Truncation is only re-measured on resize, so a new label needs a fresh mount.
          key={item.label}
          content={item}
          onMouseEnter={onMouseEnter}
          onMouseLeave={onMouseLeave}
          opened={opened}
        />
      ),
    };
  });

  return (
    <MantineSegmentedControl
      {...props}
      __vars={{
        "--segmented-control-label-max-width": labelMaxWidth,
        "--segmented-control-item-padding-x": getSpacing(itemPaddingX),
      }}
      data={items}
      onChange={handleChange}
      onFocus={handleFocus}
      onBlur={handleBlur}
      onKeyDown={handleKeyDown}
    />
  );
}

type SegmentedControlItemBodyProps = {
  content: SegmentedControlItemContent;
  opened: boolean;
  onMouseEnter: () => void;
  onMouseLeave: () => void;
};

function SegmentedControlItemBody({
  content,
  opened,
  onMouseEnter,
  onMouseLeave,
}: SegmentedControlItemBodyProps) {
  const hasLabel = content.label !== undefined;
  const help = content.tooltip;
  const helpId = useId();
  const helpRef = useRef<HTMLSpanElement>(null);

  useEffect(() => {
    // Mantine has no per-option input props. The native label identifies its radio.
    const control = helpRef.current?.closest("label")?.control;
    if (!help || !control) {
      return;
    }
    control.setAttribute("aria-describedby", helpId);
    return () => control.removeAttribute("aria-describedby");
  }, [help, helpId]);
  const { ref: labelTextRef, isTruncated } = useIsTruncated<HTMLSpanElement>({
    disabled: !hasLabel,
    ignoreHeightTruncation: true,
  });
  const tooltipLabel = hasLabel
    ? content.tooltip || (isTruncated ? content.label : undefined)
    : content.withTooltip
      ? content.ariaLabel
      : undefined;

  return (
    <Tooltip
      label={
        help ? (
          <div onMouseEnter={onMouseEnter} onMouseLeave={onMouseLeave}>
            {isTruncated && <div>{content.label}</div>}
            {help}
          </div>
        ) : (
          tooltipLabel
        )
      }
      style={help ? { pointerEvents: "auto" } : undefined}
      opened={Boolean(tooltipLabel) && opened}
      disabled={!tooltipLabel}
    >
      <span
        className={S.SegmentedControlItemBody}
        // The tooltip target is a span inside the radio's label.
        aria-describedby={undefined}
        onMouseEnter={onMouseEnter}
        onMouseLeave={onMouseLeave}
      >
        {hasLabel ? (
          <>
            {content.icon !== undefined && (
              <SegmentedControlItemIcon
                icon={content.icon}
                size={LABELLED_ICON_SIZE}
              />
            )}
            <span ref={labelTextRef} className={S.SegmentedControlLabelText}>
              {content.label}
            </span>
            {help && (
              <span id={helpId} ref={helpRef} hidden>
                {help}
              </span>
            )}
          </>
        ) : (
          <SegmentedControlItemIcon
            icon={content.icon}
            size={ICON_ONLY_SIZE}
            ariaLabel={content.ariaLabel}
          />
        )}
      </span>
    </Tooltip>
  );
}

type SegmentedControlItemIconProps = {
  icon: SegmentedControlIcon;
  size: number;
  ariaLabel?: string;
};

function SegmentedControlItemIcon({
  icon,
  size,
  ariaLabel,
}: SegmentedControlItemIconProps) {
  // Next to a visible label the icon is decorative: the label names the item.
  const isDecorative = ariaLabel === undefined;
  const ariaHidden = isDecorative ? true : undefined;

  if (typeof icon === "string") {
    return (
      <Icon
        name={icon}
        size={size}
        aria-label={ariaLabel}
        aria-hidden={ariaHidden}
      />
    );
  }

  return (
    <span
      className={S.SegmentedControlIconElement}
      role={isDecorative ? undefined : "img"}
      aria-label={ariaLabel}
      aria-hidden={ariaHidden}
    >
      {icon}
    </span>
  );
}
