import { HoverCard, type MantineThemeOverride } from "@mantine/core";

import HoverCardStyles from "./HoverCard.module.css";

export const hoverCardOverrides: MantineThemeOverride["components"] = {
  HoverCard: HoverCard.extend({
    defaultProps: {
      radius: "xs",
      shadow: "sm",
      withinPortal: true,
      middlewares: { shift: true, flip: true, size: true },
      events: { touch: true }, // open on tap too, so info icons work on touch screens
    },
    classNames: {
      dropdown: HoverCardStyles.dropdown,
    },
  }),
};
