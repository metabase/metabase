import { Box } from "metabase/ui";

import S from "./ErrorBar.module.css";

type ErrorBarProps = {
  message: string;
};

export function ErrorBar({ message }: ErrorBarProps) {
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
      {message}
    </Box>
  );
}
