import { useDisclosure } from "@mantine/hooks";
import { c, t } from "ttag";

import { NewUserModal } from "metabase/admin/people/containers/NewUserModal";
import { useListEnginesQuery } from "metabase/api";
import { Link } from "metabase/common/components/Link";
import { useDocsUrl } from "metabase/common/hooks";
import { getHelpUrl } from "metabase/common/utils/help-url";
import { getUserIsAdmin } from "metabase/current-user";
import { useSelector } from "metabase/redux";
import { getIsPaidPlan } from "metabase/selectors/settings";
import { useSetting } from "metabase/settings";
import {
  ActionIcon,
  Box,
  Button,
  Flex,
  Icon,
  ScrollArea,
  Title,
} from "metabase/ui";
import type { EngineKey } from "metabase-types/api";

import S from "./DatabaseHelpSidePanel.module.css";
import {
  ENGINE_DOC_MAP,
  EmbeddedEngineDocContent,
} from "./EmbeddedEngineDocContent";

interface Props {
  engineKey: EngineKey;
  onClose: VoidFunction;
}

export const DatabaseHelpSidePanel = ({ engineKey, onClose }: Props) => {
  const { data: engines = {} } = useListEnginesQuery();
  const { url: fullDocsUrl, showMetabaseLinks } = useDocsUrl(
    `databases/connections/${ENGINE_DOC_MAP[engineKey]}`,
    { utm: { utm_campaign: "databases", utm_content: "database_help_panel" } },
  );
  const [showUserModal, { toggle: toggleUserModal }] = useDisclosure(false);
  const isPaidPlan = useSelector(getIsPaidPlan);
  const version = useSetting("version");
  const talkToExpertUrl = getHelpUrl(isPaidPlan, version.tag);
  const isAdmin = useSelector(getUserIsAdmin);

  if (!engines[engineKey]) {
    return null;
  }

  const driverName = engines[engineKey]?.["driver-name"];

  return (
    <ScrollArea
      component="aside"
      data-testid="database-help-side-panel"
      display="flex"
      flex={{ sm: "1 0 20rem", md: "1 0 26.5rem", base: "1 0 100%" }}
      h="100%"
      bg="background_page-primary"
    >
      <Box p="xxl" w="100%">
        <Flex align="baseline" justify="space-between" mb="lg">
          <Title order={2} size="h4">
            {c("{0} is the database engine name").t`Add ${driverName}`}
          </Title>
          <ActionIcon
            variant="subtle"
            aria-label={t`Close panel`}
            onClick={onClose}
          >
            <Icon name="close" />
          </ActionIcon>
        </Flex>
        {showMetabaseLinks && (
          <Box className={S.row} px="lg" py="md">
            <Button
              component={Link}
              leftSection={<Icon name="reference" />}
              target="_blank"
              to={fullDocsUrl}
              variant="transparent"
              size="compact-md"
            >
              {t`Read the full docs`}
            </Button>
          </Box>
        )}
        {isAdmin && (
          <Box className={S.row} px="lg" py="md">
            <Button
              leftSection={<Icon name="mail" />}
              onClick={toggleUserModal}
              variant="transparent"
              size="compact-md"
            >
              {t`Invite a teammate to help you`}
            </Button>
          </Box>
        )}
        {showMetabaseLinks && isPaidPlan && (
          <Box className={S.row} px="lg" py="md">
            <Button
              component={Link}
              leftSection={<Icon name="person" />}
              target="_blank"
              to={talkToExpertUrl}
              variant="transparent"
              size="compact-md"
            >
              {t`Talk to an expert`}
            </Button>
          </Box>
        )}
        <EmbeddedEngineDocContent engineKey={engineKey} />
      </Box>
      {showUserModal && <NewUserModal onClose={toggleUserModal} />}
    </ScrollArea>
  );
};
