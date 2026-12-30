import type { ReactNode } from "react";

import { Box } from "metabase/ui";

type SidebarSectionProps = {
  children?: ReactNode;
};

export function SidebarSection({ children }: SidebarSectionProps) {
  return (
    <Box mt="sm" mb="lg" px="lg">
      {children}
    </Box>
  );
}
