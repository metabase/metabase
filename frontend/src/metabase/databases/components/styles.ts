import type { SwitchProps } from "metabase/ui";

export function getSharedFieldStyleProps() {
  return {
    mb: "xl",
  };
}

export function getSharedSwitchProps(): SwitchProps {
  return {
    labelPosition: "left",
    styles: {
      body: {
        justifyContent: "space-between",
      },
      label: {
        fontWeight: "bold",
        fontSize: "var(--mantine-font-size-md)",
      },
    },
  };
}
