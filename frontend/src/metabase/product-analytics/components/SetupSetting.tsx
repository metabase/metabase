import type { ReactNode } from "react";

import { Box, Group, Icon, Text, Tooltip } from "metabase/ui";

/** The id of a setup setting's title, for its widget's `aria-labelledby`. */
export const getSetupSettingLabelId = (id: string) => `${id}-label`;

type SetupSettingProps = {
  /** The setting's key. */
  id: string;
  title: string;
  hint?: string;
  /** The widget goes beside the title, which is then its `<label>`. */
  inline?: boolean;
  children: ReactNode;
};

/** A setting in the setup panel: its title, and its widget below or beside it. */
export const SetupSetting = ({
  id,
  title,
  hint,
  inline = false,
  children,
}: SetupSettingProps) => {
  const labelId = getSetupSettingLabelId(id);
  const header = (
    <Group gap="xxs" wrap="nowrap" mb={inline ? 0 : "sm"}>
      {inline ? (
        <Text component="label" id={labelId} htmlFor={id} fw="bold" lh="normal">
          {title}
        </Text>
      ) : (
        <Text id={labelId} fw="bold" lh="normal">
          {title}
        </Text>
      )}
      {hint !== undefined && (
        <Tooltip label={hint}>
          <Icon name="info" size={14} />
        </Tooltip>
      )}
    </Group>
  );

  return inline ? (
    <Group justify="space-between" wrap="nowrap" mb="xl">
      {header}
      {children}
    </Group>
  ) : (
    <Box mb="xl">
      {header}
      {children}
    </Box>
  );
};
