import type { ReactNode } from "react";
import { t } from "ttag";

import CS from "metabase/css/core/bordered.module.css";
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
    <Flex align="stretch">
      <Center flex="none" className={CS.borderRight}>
        <Tooltip label={backLabel}>
          <ActionIcon
            variant="subtle"
            aria-label={backLabel}
            onClick={onBack}
            size="sm"
            w="2rem"
            h="100%"
          >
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
