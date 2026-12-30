import {
  Tooltip as MantineTooltip,
  type TooltipProps as MantineTooltipProps,
  useProps,
} from "@mantine/core";
import {
  type PropsWithChildren,
  createContext,
  forwardRef,
  useContext,
  useMemo,
} from "react";

import { useTooltipEventIsolation } from "./use-tooltip-event-isolation";
import { useTooltipVisibility } from "./use-tooltip-visibility";

export type TooltipProps = MantineTooltipProps & {
  /**
   * Shows the tooltip only while no other tooltip is open. For a tooltip on a
   * container whose content has tooltips of its own.
   */
  yieldToOthers?: boolean;
};

const TooltipPortalTargetContext = createContext<HTMLElement | null>(null);

export function TooltipPortalTargetProvider({
  target,
  children,
}: PropsWithChildren<{ target: HTMLElement | null }>) {
  return (
    <TooltipPortalTargetContext.Provider value={target}>
      {children}
    </TooltipPortalTargetContext.Provider>
  );
}

const TooltipImpl = forwardRef<HTMLDivElement, TooltipProps>(
  function TooltipImpl(props, ref) {
    const {
      label,
      portalProps,
      transitionProps,
      mod,
      yieldToOthers = false,
      disabled,
      opened,
      ...rest
    } = useProps("Tooltip", {}, props);
    const contextTarget = useContext(TooltipPortalTargetContext);
    const callerPortalTarget = props.portalProps?.target;
    const resolvedPortalProps = useMemo(
      () =>
        contextTarget && callerPortalTarget == null
          ? { ...portalProps, target: contextTarget }
          : portalProps,
      [contextTarget, callerPortalTarget, portalProps],
    );

    const {
      isHoverable,
      isReplaced,
      isEnteringInstantly,
      transitionProps: resolvedTransitionProps,
    } = useTooltipVisibility(transitionProps, {
      isControlled: opened !== undefined,
      yieldsToOthers: yieldToOthers,
    });

    const { tooltipProps, labelProps } = useTooltipEventIsolation(rest);

    return (
      <MantineTooltip
        {...rest}
        {...tooltipProps}
        // Mantine's `disabled` stops tracking hover and focus, so a tooltip
        // enabled under a resting pointer wouldn't open until it re-entered.
        // Holding it closed keeps the tracking, and its Escape handling stays off.
        opened={disabled ? false : opened}
        label={<div {...labelProps}>{label}</div>}
        mod={[
          {
            hoverable: isHoverable,
            replaced: isReplaced,
            "entering-instantly": isEnteringInstantly,
          },
          mod,
        ]}
        portalProps={resolvedPortalProps}
        transitionProps={resolvedTransitionProps}
        ref={ref}
      />
    );
  },
);

export const Tooltip = Object.assign(TooltipImpl, {
  Floating: MantineTooltip.Floating,
  Group: MantineTooltip.Group,
});
