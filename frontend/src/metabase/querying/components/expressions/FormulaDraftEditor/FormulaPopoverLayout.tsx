import type { ReactNode } from "react";
import { t } from "ttag";

import { ActionIcon, Box, Center, Flex, Icon, Tooltip } from "metabase/ui";

type FormulaPopoverLayoutProps = {
  onBack: () => void;
  children: ReactNode;
};

export function FormulaPopoverLayout({
  onBack,
  children,
}: FormulaPopoverLayoutProps) {
  const backLabel = t`Back to the list of columns`;
  return (
    <Flex align="flex-start">
      <Center flex="none" h="4rem" pl="sm">
        <Tooltip label={backLabel}>
          <ActionIcon variant="subtle" aria-label={backLabel} onClick={onBack}>
            <Icon name="chevronleft" />
          </ActionIcon>
        </Tooltip>
      </Center>
      <Box flex={1} miw={0}>
        {children}
      </Box>
    </Flex>
  );
}
