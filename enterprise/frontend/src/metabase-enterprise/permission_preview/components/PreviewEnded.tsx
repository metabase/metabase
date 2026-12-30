import { t } from "ttag";

import { Button, Flex, Icon, Text } from "metabase/ui";

interface PreviewEndedProps {
  onPreviewAgain: () => void;
}

/** Fills the frame's box once the preview's time has run out. */
export function PreviewEnded({ onPreviewAgain }: PreviewEndedProps) {
  return (
    <Flex
      h="100%"
      direction="column"
      align="center"
      justify="center"
      c="text-secondary"
    >
      <Icon name="clock" size={28} />
      <Text c="text-secondary" mt="xxs">
        {t`Your preview ended. A preview lasts 10 minutes from when it starts, however many questions or dashboards you open.`}
      </Text>
      <Button mt="lg" onClick={onPreviewAgain}>{t`Preview again`}</Button>
    </Flex>
  );
}
