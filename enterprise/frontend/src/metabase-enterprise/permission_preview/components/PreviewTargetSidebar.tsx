import { forwardRef, useMemo, useState } from "react";
import { t } from "ttag";

import { useListUsersQuery } from "metabase/api";
import { EmptyState } from "metabase/common/components/EmptyState";
import { useDebouncedValue } from "metabase/common/hooks/use-debounced-value";
import { useScrollOnMount } from "metabase/common/hooks/use-scroll-on-mount";
import { useSetting } from "metabase/settings";
import {
  Box,
  Flex,
  Icon,
  Input,
  Text,
  TextInput,
  UnstyledButton,
} from "metabase/ui";
import { useListTenantsQuery } from "metabase-enterprise/api";
import type { User, UserId } from "metabase-types/api";

import S from "./PreviewTargetSidebar.module.css";

const SEARCH_DEBOUNCE_MS = 300;
const USER_LIMIT = 100;

interface PreviewTargetSidebarProps {
  selectedUserId: UserId | undefined;
  onSelect: (user: User) => void;
}

export function PreviewTargetSidebar({
  selectedUserId,
  onSelect,
}: PreviewTargetSidebarProps) {
  const [search, setSearch] = useState("");

  return (
    <Flex
      component="aside"
      direction="column"
      flex="0 0 auto"
      w="18.75rem"
      style={{ borderRight: "1px solid var(--mb-color-border-neutral)" }}
    >
      <TextInput
        size="lg"
        py="md"
        px="xl"
        flex="0 0 auto"
        aria-label={t`Search for a user`}
        placeholder={t`Search for a user`}
        leftSection={<Icon name="search" />}
        rightSectionPointerEvents="all"
        rightSection={
          search.length > 0 ? (
            <Input.ClearButton
              c="text-secondary"
              onClick={() => setSearch("")}
            />
          ) : null
        }
        value={search}
        onChange={(event) => setSearch(event.currentTarget.value)}
      />
      <Box flex={1} mih={0} style={{ overflowY: "auto" }}>
        <UserList
          search={search}
          selectedUserId={selectedUserId}
          onSelect={onSelect}
        />
      </Box>
    </Flex>
  );
}

interface UserListProps {
  search: string;
  selectedUserId: UserId | undefined;
  onSelect: (user: User) => void;
}

function UserList({ search, selectedUserId, onSelect }: UserListProps) {
  const query = useDebouncedValue(search, SEARCH_DEBOUNCE_MS);
  const hasTenants = useSetting("use-tenants");
  const usersResult = useListUsersQuery({
    tenancy: "all",
    query,
    limit: USER_LIMIT,
  });
  const tenantsResult = useListTenantsQuery(
    { status: "active" },
    { skip: !hasTenants },
  );

  const tenantNames = useMemo(
    () =>
      new Map(
        tenantsResult.data?.data.map((tenant) => [tenant.id, tenant.name]),
      ),
    [tenantsResult.data],
  );

  if (usersResult.error || tenantsResult.error) {
    return <Message>{t`Couldn't load who can be previewed`}</Message>;
  }
  if (usersResult.isLoading || tenantsResult.isLoading) {
    return null;
  }

  const users = (usersResult.data?.data ?? []).filter((user) =>
    isPreviewable(user, tenantNames),
  );
  if (users.length === 0) {
    return <NoResults />;
  }

  const internalUsers = users
    .filter((user) => !user.tenant_id)
    .sort((first, second) =>
      first.common_name.localeCompare(second.common_name),
    );
  const tenantUsers = users
    .filter((user) => user.tenant_id)
    .sort(
      (first, second) =>
        getTenantName(first, tenantNames).localeCompare(
          getTenantName(second, tenantNames),
        ) || first.common_name.localeCompare(second.common_name),
    );

  return (
    <>
      <Section
        title={hasTenants ? t`Internal users` : null}
        users={internalUsers}
        tenantNames={tenantNames}
        selectedUserId={selectedUserId}
        onSelect={onSelect}
      />
      <Section
        title={hasTenants ? t`Tenant users` : null}
        users={tenantUsers}
        tenantNames={tenantNames}
        selectedUserId={selectedUserId}
        onSelect={onSelect}
      />
    </>
  );
}

/** Admins and deactivated users, and tenant users who can't sign in (their tenant is deactivated, or tenants are off), can't be previewed. */
function isPreviewable(user: User, tenantNames: Map<number, string>) {
  if (user.is_superuser || !user.is_active) {
    return false;
  }
  return !user.tenant_id || tenantNames.has(user.tenant_id);
}

function getTenantName(user: User, tenantNames: Map<number, string>) {
  return (user.tenant_id && tenantNames.get(user.tenant_id)) || "";
}

interface SectionProps {
  title: string | null;
  users: User[];
  tenantNames: Map<number, string>;
  selectedUserId: UserId | undefined;
  onSelect: (user: User) => void;
}

function Section({ title, ...rowsProps }: SectionProps) {
  if (rowsProps.users.length === 0) {
    return null;
  }

  return (
    <>
      {title && (
        <Text fw="bold" c="text-secondary" px="xl" pt="md" pb="xs">
          {title}
        </Text>
      )}
      <UserRows {...rowsProps} />
    </>
  );
}

function UserRows({
  users,
  tenantNames,
  selectedUserId,
  onSelect,
}: Omit<SectionProps, "title">) {
  const selectedRef = useScrollOnMount<HTMLButtonElement>();

  return (
    <Box component="ul">
      {users.map((user) => {
        const isSelected = user.id === selectedUserId;

        return (
          <Box component="li" display="block" key={user.id}>
            <UserRow
              ref={isSelected ? selectedRef : null}
              user={user}
              tenantName={getTenantName(user, tenantNames)}
              isSelected={isSelected}
              onClick={() => onSelect(user)}
            />
          </Box>
        );
      })}
    </Box>
  );
}

interface UserRowProps {
  user: User;
  tenantName: string;
  isSelected: boolean;
  onClick: () => void;
}

const UserRow = forwardRef<HTMLButtonElement, UserRowProps>(function UserRow(
  { user, tenantName, isSelected, onClick },
  ref,
) {
  return (
    <UnstyledButton
      ref={ref}
      className={isSelected ? `${S.row} ${S.selected}` : S.row}
      display="flex"
      w="100%"
      pl="sm"
      pr="sm"
      aria-label={user.common_name}
      aria-current={isSelected}
      onClick={onClick}
    >
      <Flex align="center" p="xxs" opacity={0.5}>
        <Icon name="person" />
      </Flex>
      <Box flex={1} miw={0} py="sm" pr="sm" pl="xxs">
        <Text
          c={isSelected ? "inherit" : "text-primary"}
          fw="bold"
          lh="normal"
          truncate
        >
          {user.common_name}
        </Text>
        <Text fz="sm" lh="normal" c="inherit" truncate>
          {tenantName ? `${tenantName} · ${user.email}` : user.email}
        </Text>
      </Box>
    </UnstyledButton>
  );
});

function NoResults() {
  return (
    <Box mt="6.25rem">
      <EmptyState message={t`No results found`} icon="search" />
    </Box>
  );
}

function Message({ children }: { children: string }) {
  return (
    <Text c="text-secondary" px="xl" py="md">
      {children}
    </Text>
  );
}
