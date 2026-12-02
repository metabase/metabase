import { useTimeout } from "@mantine/hooks";
import { t } from "ttag";

import { Flex, Icon, Paper, Text } from "metabase/ui";

import S from "./ReadOnlyToast.module.css";

const TOAST_DURATION_MS = 4000;

interface ReadOnlyToastProps {
  onClose: () => void;
}

export function ReadOnlyToast({ onClose }: ReadOnlyToastProps) {
  useTimeout(onClose, TOAST_DURATION_MS, { autoInvoke: true });

  return (
    <Flex pos="fixed" bottom="1.5rem" left={0} right={0} justify="center">
      <Paper
        role="status"
        px="xl"
        py="lg"
        radius="sm"
        shadow="lg"
        className={S.toast}
      >
        <Flex align="center" gap="md">
          <Icon name="lock" size={20} />
          <Text fz="lg" fw="bold" c="inherit">
            {t`This preview is read-only, so your change wasn't saved.`}
          </Text>
        </Flex>
      </Paper>
    </Flex>
  );
}
