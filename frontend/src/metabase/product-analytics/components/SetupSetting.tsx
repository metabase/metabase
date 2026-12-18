import type { ReactNode } from "react";

import { Box, Text } from "metabase/ui";

/** The id of a setup setting's title, for its widget's `aria-labelledby`. */
export const getSetupSettingLabelId = (id: string) => `${id}-label`;

type SetupSettingProps = {
  /** The setting's key. */
  id: string;
  title: string;
  children: ReactNode;
};

/** A setting in the setup panel: its title, and its widget below it. */
export const SetupSetting = ({ id, title, children }: SetupSettingProps) => (
  <Box mb="xl">
    <Text id={getSetupSettingLabelId(id)} fw="bold" lh="normal" mb="sm">
      {title}
    </Text>
    {children}
  </Box>
);
