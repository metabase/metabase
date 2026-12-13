import { ForwardRefLink } from "metabase/common/components/Link";
import { getUser } from "metabase/current-user";
import { useSelector } from "metabase/redux";
import { Avatar, Box, Group, Menu, Stack, Text } from "metabase/ui";
import * as Urls from "metabase/urls";

import { getUserInitials } from "../utils";

export function ProfileMenuItem() {
  const user = useSelector(getUser);

  return (
    <Box px="lg">
      <Menu.Item
        component={ForwardRefLink}
        to={Urls.accountSettings()}
        data-testid="mode-switcher-profile-link"
      >
        <Group wrap="nowrap">
          <Avatar color="core-brand" radius="lg" size={32}>
            {getUserInitials(user)}
          </Avatar>
          <Stack gap="xxs">
            <Text lh="xs">{user?.first_name}</Text>
            <Text c="text-secondary" fz="md" lh="xs">
              {user?.email}
            </Text>
          </Stack>
        </Group>
      </Menu.Item>
    </Box>
  );
}
