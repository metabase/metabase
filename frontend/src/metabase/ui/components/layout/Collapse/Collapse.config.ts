import { Collapse, type MantineThemeOverride } from "@mantine/core";

export const collapseOverrides: MantineThemeOverride["components"] = {
  Collapse: Collapse.extend({
    defaultProps: {
      // v9 hides collapsed content in a React <Activity>, which unmounts its effects; keep v8's display: none
      keepMountedMode: "display-none",
    },
  }),
};
