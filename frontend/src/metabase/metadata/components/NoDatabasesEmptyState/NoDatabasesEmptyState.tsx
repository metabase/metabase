/* eslint-disable @typescript-eslint/no-unsafe-assignment -- FIXME: any-typed values */
import { t } from "ttag";

import EmptyDashboardBot from "assets/img/dashboard-empty.svg";
import { EmptyState } from "metabase/common/components/EmptyState";
import { Link } from "metabase/common/components/Link";
import { Box, Button, Stack, rem } from "metabase/ui";

export const NoDatabasesEmptyState = () => {
  return (
    <Stack align="center" gap="xl" h="100%" justify="center">
      <Box maw={rem(268)}>
        <EmptyState
          illustrationElement={<img src={EmptyDashboardBot} alt="" />}
          title={t`No connected databases`}
          message={t`Once you connect to your data, you can add and edit metadata here.`}
        />
      </Box>

      {/* no need to check if user is admin because this page can only be viewed by admins */}
      <Button
        component={Link}
        to="/admin/databases/create"
        variant="filled"
        size="lg"
      >{t`Connect a database`}</Button>
    </Stack>
  );
};
