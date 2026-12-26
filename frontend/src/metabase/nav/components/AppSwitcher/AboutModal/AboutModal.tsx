import { t } from "ttag";

import { LogoIcon } from "metabase/common/components/LogoIcon";
import { useSelector } from "metabase/redux";
import {
  getApplicationName,
  getIsWhiteLabeling,
} from "metabase/selectors/whitelabel";
import { useSetting } from "metabase/settings";
import { Box, Divider, Modal, Stack, Text, Title } from "metabase/ui";
import { capitalize } from "metabase/utils/formatting";

import { getVersionDetails } from "./utils";

type AboutModalProps = {
  opened: boolean;
  onClose: () => void;
};

export function AboutModal({ opened, onClose }: AboutModalProps) {
  const applicationName = useSelector(getApplicationName);

  return (
    <Modal
      opened={opened}
      onClose={onClose}
      size={475}
      layout="centered"
      illustration={
        <Box c="core-brand">
          <LogoIcon height={48} />
        </Box>
      }
      title={t`Thanks for using ${applicationName}!`}
    >
      <Stack gap={14}>
        <VersionInfo />
        <Trademark />
      </Stack>
    </Modal>
  );
}

function VersionInfo() {
  const version = useSetting("version");

  return (
    <>
      <Title order={5}>
        {t`You're on version`} {version.tag}
      </Title>
      <Text c="text-secondary" fw="bold">
        {t`Built on`} {version.date}
      </Text>
      {getVersionDetails(version).map(([key, value]) => (
        <Text key={key} c="text-secondary" fw="bold">
          {capitalize(key)}: {String(value)}
        </Text>
      ))}
    </>
  );
}

function Trademark() {
  const isWhiteLabeling = useSelector(getIsWhiteLabeling);
  if (isWhiteLabeling) {
    return null;
  }

  return (
    <>
      <Divider size={2} w="100%" />
      <Stack align="center" gap={0}>
        <Text fz="sm" fw="bold" c="text-secondary" lh="sm">
          {/* eslint-disable-next-line metabase/no-literal-metabase-strings -- This only shows on OSS instance */}
          {t`Metabase is a Trademark of Metabase, Inc`}
        </Text>
        <Text
          fz="sm"
          fw="bold"
          c="text-secondary"
          lh="sm"
        >{t`and is built with care by a team from all across this pale blue dot.`}</Text>
      </Stack>
    </>
  );
}
