import { useState } from "react";
import { t } from "ttag";

import { ExternalLink } from "metabase/common/components/ExternalLink";
import { Link } from "metabase/common/components/Link";
import { useDocsUrl } from "metabase/common/hooks";
import { getUserIsAdmin } from "metabase/current-user";
import { useSelector } from "metabase/redux";
import {
  Badge,
  Box,
  Button,
  Card,
  Group,
  Stack,
  Text,
  Title,
} from "metabase/ui";
import type { HealthCheck } from "metabase-types/api";

import { SeverityBadge } from "../../components/SeverityBadge/SeverityBadge";
import { useShowMetabaseLinks } from "../../hooks/use-show-metabase-links";
import { HealthCheckItems } from "../HealthCheckItems/HealthCheckItems";
import { getHealthCheckSettingsUrl } from "../utils";

type HealthCheckCardProps = {
  check: HealthCheck;
};

export const HealthCheckCard = ({ check }: HealthCheckCardProps) => {
  const [isShowingDetails, setIsShowingDetails] = useState(false);
  // eslint-disable-next-line metabase/no-unconditional-metabase-links-render -- Rendered only when useShowMetabaseLinks allows it.
  const { url: docsUrl } = useDocsUrl(check.docs.page, {
    anchor: check.docs.anchor,
  });
  const showMetabaseLinks = useShowMetabaseLinks();
  const isAdmin = useSelector(getUserIsAdmin);
  const isFailing = check.status === "fail";
  const settingsUrl =
    isFailing && isAdmin ? getHealthCheckSettingsUrl(check.id) : null;

  return (
    <Card p="xxl" withBorder data-testid={`health-check-card-${check.id}`}>
      <Stack gap="lg">
        <Group
          gap="lg"
          justify="space-between"
          align="flex-start"
          wrap="nowrap"
        >
          <Stack gap="xs">
            <Group gap="sm">
              <Title order={4}>{check.title}</Title>
              <SeverityBadge
                severity={check.severity}
                isAffecting={isFailing}
                size="xs"
              />
            </Group>
            <Text c="text-secondary">{check.description}</Text>
          </Stack>
          {check.items.length > 0 && (
            <Button
              variant="subtle"
              onClick={() => setIsShowingDetails((isShowing) => !isShowing)}
            >
              {isShowingDetails ? t`Hide details` : t`Show details`}
            </Button>
          )}
        </Group>

        {isShowingDetails && <HealthCheckItems check={check} />}

        {isFailing && (
          <Box>
            <Group gap="sm">
              <Text fw={700}>
                {isAdmin ? t`How to fix` : t`How an admin can fix this`}
              </Text>
              {check.requires_restart && (
                <Badge color="neutral" variant="light" size="xs">
                  {t`Requires a restart`}
                </Badge>
              )}
            </Group>
            <Text c="text-secondary">{check.remediation}</Text>
          </Box>
        )}

        <Group gap="lg" mt="sm">
          {settingsUrl && (
            <Button component={Link} to={settingsUrl} variant="filled">
              {t`Open settings`}
            </Button>
          )}
          {showMetabaseLinks && (
            <Button component={ExternalLink} href={docsUrl} variant="default">
              {t`Read the docs`}
            </Button>
          )}
        </Group>
      </Stack>
    </Card>
  );
};
