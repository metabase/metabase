import type { ReactNode } from "react";

import { Text } from "metabase/ui";

type SidebarHeadingProps = {
  children?: ReactNode;
};

export function SidebarHeading({ children }: SidebarHeadingProps) {
  return (
    <Text
      component="h4"
      c="text-secondary"
      fz="xs"
      fw={700}
      lh="normal"
      tt="uppercase"
      lts="0.45px"
      ps="lg"
    >
      {children}
    </Text>
  );
}
