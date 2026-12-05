import { forwardRef, useMemo, useState } from "react";
import { msgid, ngettext, t } from "ttag";

import { useListPermissionsGroupsQuery } from "metabase/api";
import { EmptyState } from "metabase/common/components/EmptyState";
import { PaginationControls } from "metabase/common/components/PaginationControls";
import { useDebouncedValue } from "metabase/common/hooks/use-debounced-value";
import { useScrollOnMount } from "metabase/common/hooks/use-scroll-on-mount";
import { useSetting } from "metabase/settings";
import {
  Box,
  Flex,
  Icon,
  Input,
  Tabs,
  Text,
  TextInput,
  UnstyledButton,
} from "metabase/ui";
import {
  useListPreviewableUsersQuery,
  useListTenantsQuery,
} from "metabase-enterprise/api";
import type {
  GroupInfo,
  IconName,
  ListPreviewableUsersRequest,
  User,
} from "metabase-types/api";

import S from "./PreviewTargetSidebar.module.css";
import type { PreviewTarget } from "./types";

const SEARCH_DEBOUNCE_MS = 300;
const USER_PAGE_SIZE = 25;

interface RowData {
  id: number;
  name: string;
  icon: IconName;
  detail?: string;
  rightText?: string;
  target: PreviewTarget;
}

export type PreviewTab = "user" | "tenant-user" | "group";

interface PreviewTargetSidebarProps {
  initialTab: PreviewTab;
  target: PreviewTarget | null;
  onSelect: (target: PreviewTarget) => void;
}

export function PreviewTargetSidebar({
  initialTab,
  target,
  onSelect,
}: PreviewTargetSidebarProps) {
  const hasTenants = useSetting("use-tenants");
  const [tab, setTab] = useState(initialTab);
  const [search, setSearch] = useState("");

  const searchLabel = {
    user: t`Search for a user`,
    "tenant-user": t`Search for a tenant user`,
    group: t`Search for a group`,
  }[tab];

  return (
    <Flex
      component="aside"
      direction="column"
      flex="0 0 auto"
      w="20.75rem"
      style={{ borderRight: "1px solid var(--mb-color-border-neutral)" }}
    >
      {/* Laid out like the Data permissions sidebar (PermissionsSidebarContent.tsx), so the pills sit at the same height */}
      <Box pt="md" px="xl" flex="0 0 auto">
        <Box mt="0.5rem" />
        <Box py="0.25rem">
          <Tabs
            variant="pills"
            value={tab}
            onChange={(value) => {
              if (isPreviewTab(value)) {
                setTab(value);
                setSearch("");
              }
            }}
          >
            <Tabs.List className={S.tabList}>
              <Tabs.Tab value="user">{t`Users`}</Tabs.Tab>
              <Tabs.Tab value="group">{t`Groups`}</Tabs.Tab>
              {hasTenants && (
                <Tabs.Tab value="tenant-user">{t`Tenant users`}</Tabs.Tab>
              )}
            </Tabs.List>
          </Tabs>
        </Box>
        {tab === "group" && (
          <Text fz="sm" c="text-secondary" pt="sm">
            {t`Previews a stand-in member, not a real user.`}
          </Text>
        )}
      </Box>
      <TextInput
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
        {tab === "group" ? (
          <GroupList search={search} target={target} onSelect={onSelect} />
        ) : (
          <UserList
            key={tab}
            tenancy={tab === "user" ? "internal" : "external"}
            search={search}
            target={target}
            onSelect={onSelect}
          />
        )}
      </Box>
    </Flex>
  );
}

function isPreviewTab(value: string | null): value is PreviewTab {
  return value === "user" || value === "tenant-user" || value === "group";
}

interface ListProps {
  search: string;
  target: PreviewTarget | null;
  onSelect: (target: PreviewTarget) => void;
}

interface UserListProps extends ListProps {
  tenancy: ListPreviewableUsersRequest["tenancy"];
}

function UserList({ tenancy, search, target, onSelect }: UserListProps) {
  const query = useDebouncedValue(search, SEARCH_DEBOUNCE_MS);
  const [page, setPage] = useState(0);
  const [pageQuery, setPageQuery] = useState(query);
  // Any change to the search, clearing it included, starts again at the first page
  if (pageQuery !== query) {
    setPageQuery(query);
    setPage(0);
  }
  const usersResult = useListPreviewableUsersQuery({
    tenancy,
    query,
    limit: USER_PAGE_SIZE,
    offset: page * USER_PAGE_SIZE,
  });
  const tenantsResult = useListTenantsQuery(
    { status: "active" },
    { skip: tenancy === "internal" },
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

  const users = usersResult.data?.data ?? [];
  if (users.length === 0) {
    return <NoResults />;
  }

  const selectedId = target?.kind === "user" ? target.user.id : undefined;

  return (
    <>
      <PreviewRows
        rows={getUserRows(users, tenantNames)}
        selectedId={selectedId}
        onSelect={onSelect}
      />
      <Flex justify="flex-end" px="xl" py="sm">
        <PaginationControls
          showTotal
          total={usersResult.data?.total}
          itemsLength={users.length}
          page={page}
          pageSize={USER_PAGE_SIZE}
          onNextPage={() => setPage(page + 1)}
          onPreviousPage={() => setPage(page - 1)}
        />
      </Flex>
    </>
  );
}

/** Admins, and tenant users who can't sign in (their tenant is deactivated, or tenants are off), can't be previewed. */
export function isPreviewable(user: User, tenantNames: Map<number, string>) {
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
        isPreviewableGroup(group) &&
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
    <PreviewRows
      rows={getGroupRows(previewableGroups)}
      selectedId={selectedId}
      onSelect={onSelect}
    />
  );
}

/** The Administrators group and tenant groups can't be previewed. */
export function isPreviewableGroup(group: GroupInfo) {
  return group.magic_group_type !== "admin" && !group.is_tenant_group;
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
  return group.magic_group_type ? "bolt" : "group";
}

interface PreviewRowsProps {
  rows: RowData[];
  selectedId: number | undefined;
  onSelect: (target: PreviewTarget) => void;
}

function PreviewRows({ rows, selectedId, onSelect }: PreviewRowsProps) {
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
