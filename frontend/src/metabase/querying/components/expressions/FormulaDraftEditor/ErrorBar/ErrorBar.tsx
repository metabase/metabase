import type { ReactNode } from "react";

import { Box } from "metabase/ui";

import S from "./ErrorBar.module.css";

type ErrorBarProps = {
  children: ReactNode;
};

export function ErrorBar({ children }: ErrorBarProps) {
  return (
    <Box
      className={S.errorBar}
      role="alert"
      mih="2rem"
      px="xl"
      py="xs"
      bg="background_surface-warning"
      c="feedback-warning-strong"
      fz="sm"
      lh="1.25rem"
    >
      {children}
    </Box>
  );
}
