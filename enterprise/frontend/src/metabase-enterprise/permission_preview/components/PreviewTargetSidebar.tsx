import { forwardRef, useMemo, useState } from "react";
import { msgid, ngettext, t } from "ttag";

import { useListPermissionsGroupsQuery, useListUsersQuery } from "metabase/api";
import { EmptyState } from "metabase/common/components/EmptyState";
import { useDebouncedValue } from "metabase/common/hooks/use-debounced-value";
import { useScrollOnMount } from "metabase/common/hooks/use-scroll-on-mount";
import { useSetting } from "metabase/settings";
import {
  Box,
  Flex,
  Icon,
  Input,
  SegmentedControl,
  Stack,
  Text,
  TextInput,
  UnstyledButton,
} from "metabase/ui";
import { useListTenantsQuery } from "metabase-enterprise/api";
import type { GroupInfo, IconName, User } from "metabase-types/api";

import S from "./PreviewTargetSidebar.module.css";
import type { PreviewTarget } from "./types";

const SEARCH_DEBOUNCE_MS = 300;
const USER_LIMIT = 100;

interface RowData {
  id: number;
  name: string;
  icon: IconName;
  detail?: string;
  rightText?: string;
  target: PreviewTarget;
}

interface PreviewTargetSidebarProps {
  target: PreviewTarget | null;
  onSelect: (target: PreviewTarget) => void;
}

export function PreviewTargetSidebar({
  target,
  onSelect,
}: PreviewTargetSidebarProps) {
  const [kind, setKind] = useState<PreviewTarget["kind"]>("user");
  const [search, setSearch] = useState("");

  const searchLabel =
    kind === "user" ? t`Search for a user` : t`Search for a group`;

  return (
    <Flex
      component="aside"
      direction="column"
      flex="0 0 auto"
      w="18.75rem"
      style={{ borderRight: "1px solid var(--mb-color-border-neutral)" }}
    >
      <Stack gap="sm" pt="md" px="xl" flex="0 0 auto">
        <SegmentedControl
          fullWidth
          aria-label={t`Preview as`}
          value={kind}
          onChange={(value) => {
            setKind(value === "group" ? "group" : "user");
            setSearch("");
          }}
          data={[
            { value: "user", label: t`User` },
            { value: "group", label: t`Group` },
          ]}
        />
        {kind === "group" && (
          <Text fz="sm" c="text-secondary">
            {t`Previews a stand-in member, not a real user.`}
          </Text>
        )}
      </Stack>
      <TextInput
        size="lg"
        py="md"
        px="xl"
        flex="0 0 auto"
        aria-label={searchLabel}
        placeholder={searchLabel}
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
        {kind === "user" ? (
          <UserList search={search} target={target} onSelect={onSelect} />
        ) : (
          <GroupList search={search} target={target} onSelect={onSelect} />
        )}
      </Box>
    </Flex>
  );
}

interface ListProps {
  search: string;
  target: PreviewTarget | null;
  onSelect: (target: PreviewTarget) => void;
}

function UserList({ search, target, onSelect }: ListProps) {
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

  const selectedId = target?.kind === "user" ? target.user.id : undefined;

  return (
    <>
      <Section
        title={hasTenants ? t`Internal users` : null}
        rows={getUserRows(internalUsers, tenantNames)}
        selectedId={selectedId}
        onSelect={onSelect}
      />
      <Section
        title={hasTenants ? t`Tenant users` : null}
        rows={getUserRows(tenantUsers, tenantNames)}
        selectedId={selectedId}
        onSelect={onSelect}
      />
    </>
  );
}

/** Admins, and tenant users who can't sign in (their tenant is deactivated, or tenants are off), can't be previewed. */
function isPreviewable(user: User, tenantNames: Map<number, string>) {
  if (user.is_superuser) {
    return false;
  }
  return !user.tenant_id || tenantNames.has(user.tenant_id);
}

function getTenantName(user: User, tenantNames: Map<number, string>) {
  return (user.tenant_id && tenantNames.get(user.tenant_id)) || "";
}

function getUserRows(
  users: User[],
  tenantNames: Map<number, string>,
): RowData[] {
  return users.map((user) => {
    const tenantName = getTenantName(user, tenantNames);

    return {
      id: user.id,
      name: user.common_name,
      icon: "person",
      detail: tenantName ? `${tenantName} · ${user.email}` : user.email,
      target: { kind: "user", user },
    };
  });
}

function GroupList({ search, target, onSelect }: ListProps) {
  const { data: groups, isLoading, error } = useListPermissionsGroupsQuery({});
  const hasTenants = useSetting("use-tenants");

  if (error) {
    return <Message>{t`Couldn't load who can be previewed`}</Message>;
  }
  if (isLoading) {
    return null;
  }

  // built-in groups come first
  const previewableGroups = (groups ?? [])
    .filter(
      (group) =>
        group.magic_group_type !== "admin" &&
        group.magic_group_type !== "all-external-users" &&
        group.name.toLowerCase().includes(search.toLowerCase()),
    )
    .sort(
      (first, second) =>
        Number(Boolean(second.magic_group_type)) -
          Number(Boolean(first.magic_group_type)) ||
        first.name.localeCompare(second.name),
    );
  if (previewableGroups.length === 0) {
    return <NoResults />;
  }

  const selectedId = target?.kind === "group" ? target.group.id : undefined;

  return (
    <>
      <Section
        title={hasTenants ? t`Internal groups` : null}
        rows={getGroupRows(
          previewableGroups.filter((group) => !group.is_tenant_group),
        )}
        selectedId={selectedId}
        onSelect={onSelect}
      />
      <Section
        title={hasTenants ? t`Tenant groups` : null}
        rows={getGroupRows(
          previewableGroups.filter((group) => group.is_tenant_group),
        )}
        selectedId={selectedId}
        onSelect={onSelect}
      />
    </>
  );
}

function getGroupRows(groups: GroupInfo[]): RowData[] {
  return groups.map((group) => {
    const memberCount = group.member_count ?? 0;

    return {
      id: group.id,
      name: group.name,
      icon: getGroupIcon(group),
      rightText: ngettext(
        msgid`${memberCount} member`,
        `${memberCount} members`,
        memberCount,
      ),
      target: { kind: "group", group },
    };
  });
}

function getGroupIcon(group: GroupInfo): IconName {
  if (group.is_tenant_group) {
    return "globe";
  }
  return group.magic_group_type ? "bolt" : "group";
}

interface SectionProps {
  title: string | null;
  rows: RowData[];
  selectedId: number | undefined;
  onSelect: (target: PreviewTarget) => void;
}

function Section({ title, ...rowsProps }: SectionProps) {
  if (rowsProps.rows.length === 0) {
    return null;
  }

  return (
    <>
      {title && (
        <Text fw="bold" c="text-secondary" px="xl" pt="md" pb="xs">
          {title}
        </Text>
      )}
      <PreviewRows {...rowsProps} />
    </>
  );
}

function PreviewRows({
  rows,
  selectedId,
  onSelect,
}: Omit<SectionProps, "title">) {
  const selectedRef = useScrollOnMount<HTMLButtonElement>();

  return (
    <Box component="ul">
      {rows.map((row) => {
        const isSelected = row.id === selectedId;

        return (
          <Box component="li" display="block" key={row.id}>
            <PreviewRow
              ref={isSelected ? selectedRef : null}
              row={row}
              isSelected={isSelected}
              onClick={() => onSelect(row.target)}
            />
          </Box>
        );
      })}
    </Box>
  );
}

interface PreviewRowProps {
  row: RowData;
  isSelected: boolean;
  onClick: () => void;
}

const PreviewRow = forwardRef<HTMLButtonElement, PreviewRowProps>(
  function PreviewRow({ row, isSelected, onClick }, ref) {
    return (
      <UnstyledButton
        ref={ref}
        className={isSelected ? `${S.row} ${S.selected}` : S.row}
        display="flex"
        w="100%"
        pl="sm"
        pr="sm"
        aria-label={row.name}
        aria-current={isSelected}
        onClick={onClick}
      >
        <Flex align="center" p="xxs" opacity={0.5}>
          <Icon name={row.icon} />
        </Flex>
        <Box flex={1} miw={0} py="sm" pr="sm" pl="xxs">
          <Text
            c={isSelected ? "inherit" : "text-primary"}
            fw="bold"
            lh="normal"
            truncate
          >
            {row.name}
          </Text>
          {row.detail && (
            <Text fz="sm" lh="normal" c="inherit" truncate>
              {row.detail}
            </Text>
          )}
        </Box>
        {row.rightText && (
          <Flex align="center">
            <Text fz="sm" c="inherit" opacity={0.7}>
              {row.rightText}
            </Text>
          </Flex>
        )}
      </UnstyledButton>
    );
  },
);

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
