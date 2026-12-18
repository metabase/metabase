/* eslint-disable @typescript-eslint/no-unsafe-call -- FIXME: any-typed values */
import cx from "classnames";
import { Fragment } from "react";
import { msgid, ngettext, t } from "ttag";

import {
  useCreateMembershipMutation,
  useDeleteMembershipMutation,
  useListUserMembershipsQuery,
  useListUsersQuery,
  useUpdateMembershipMutation,
} from "metabase/api";
import { LoadingAndErrorWrapper } from "metabase/common/components/LoadingAndErrorWrapper";
import { PaginationControls } from "metabase/common/components/PaginationControls";
import {
  MeasuredSkeleton,
  SkeletonSwap,
} from "metabase/common/components/Skeletons";
import { useConfirmation } from "metabase/common/hooks/use-confirmation";
import AdminS from "metabase/css/admin.module.css";
import CS from "metabase/css/core/index.css";
import { dayjs } from "metabase/dayjs";
import { PLUGIN_GROUP_MANAGERS } from "metabase/plugins";
import { useDispatch } from "metabase/redux";
import { Box, Flex, Icon, Text } from "metabase/ui";
import type {
  GroupId,
  GroupInfo,
  Member,
  Membership,
  User,
  UserTenancy,
} from "metabase-types/api";

import { ACTIVE_STATUS, type ActiveStatus } from "../constants";

import { PeopleListRow } from "./PeopleListRow";

const defaultUsersValue: User[] = [];

// Typical names and addresses, so the skeleton has realistic line lengths
const SAMPLE_USERS: User[] = [
  { first_name: "Maria", last_name: "Chen", email: "maria.chen@example.com" },
  { first_name: "James", last_name: "Okafor", email: "jokafor@example.com" },
  { first_name: "Priya", last_name: "Raman", email: "priya@example.com" },
  { first_name: "Lucas", last_name: "Fernández", email: "lucas@example.com" },
  { first_name: "Hannah", last_name: "Schmidt", email: "hschmidt@example.com" },
].map(({ first_name, last_name, email }, index) => {
  // An hour to ten days ago, so "Last Login" reads naturally.
  const lastLogin = dayjs()
    .subtract(4 ** index, "hours")
    .toISOString();
  return {
    id: -(index + 1),
    first_name,
    last_name,
    common_name: `${first_name} ${last_name}`,
    email,
    locale: null,
    is_active: true,
    is_qbnewb: false,
    is_superuser: false,
    is_data_analyst: false,
    date_joined: lastLogin,
    first_login: lastLogin,
    last_login: lastLogin,
    updated_at: lastLogin,
    tenant_id: null,
    attributes: null,
    login_attributes: null,
    is_installer: false,
    has_invited_second_user: false,
    has_question_and_dashboard: false,
    can_write_any_collection: false,
    personal_collection_id: null,
    tenant_collection_id: null,
    sso_source: null,
    custom_homepage: null,
  };
});

interface PeopleListQueryProps {
  query: {
    searchText: string;
    status: ActiveStatus;
    page: number;
    pageSize: number;
    tenancy: UserTenancy;
  };
}

interface PeopleListProps extends PeopleListQueryProps {
  currentUser: User;
  groups: GroupInfo[];
  isAdmin: boolean;
  onNextPage?: () => void;
  onPreviousPage: () => void;
  external?: boolean;
  noResultsMessage: string;
}

export const PeopleList = ({
  isAdmin,
  currentUser,
  groups,
  query,
  onNextPage,
  onPreviousPage,
  external = false,
  noResultsMessage,
}: PeopleListProps) => {
  const { modalContent, show } = useConfirmation();

  const { data, isLoading, error } = useListUsersQuery({
    query: query.searchText,
    status: query.status === "active" ? undefined : query.status,
    limit: query.pageSize,
    offset: query.pageSize * query.page,
    tenancy: query.tenancy,
  });

  const dispatch = useDispatch();

  const [createMembership] = useCreateMembershipMutation();
  const [updateMembership] = useUpdateMembershipMutation();
  const [deleteMembership] = useDeleteMembershipMutation();

  const { data: membershipsByUser = {} } = useListUserMembershipsQuery();

  const { page, pageSize, status } = query;

  const handleChange = async (
    groupId: GroupId,
    membershipData: Partial<Member>,
    userId: User["id"],
  ) => {
    const membership = membershipsByUser[userId].find(
      (membership) => membership.group_id === groupId,
    );

    if (!membership) {
      console.error("Tried to update a membership that does not exist");
      return;
    }

    const updatedMembership = {
      ...membership,
      ...membershipData,
    };

    const confirmation = PLUGIN_GROUP_MANAGERS.getChangeMembershipConfirmation(
      currentUser,
      updatedMembership,
    );

    if (confirmation) {
      show({
        ...confirmation,
        onConfirm: async () => {
          await dispatch(
            PLUGIN_GROUP_MANAGERS.confirmUpdateMembershipAction(
              updatedMembership,
              membershipsByUser[currentUser.id],
              "people",
            ),
          );
        },
      });
    } else {
      await updateMembership(updatedMembership).unwrap();
    }
  };

  const handleRemove = async (groupId: GroupId, userId: User["id"]) => {
    const membership = membershipsByUser[userId].find(
      (membership) => membership.group_id === groupId,
    );

    if (!membership) {
      console.error("Tried to remove a membership that does not exist");
      return;
    }

    const confirmation = PLUGIN_GROUP_MANAGERS.getRemoveMembershipConfirmation(
      currentUser,
      membershipsByUser[currentUser.id],
      membership.membership_id,
    );

    if (confirmation) {
      show({
        ...confirmation,
        onConfirm: async () => {
          await dispatch(
            PLUGIN_GROUP_MANAGERS.confirmDeleteMembershipAction(
              membership,
              membershipsByUser[currentUser.id],
              "people",
            ),
          );
        },
      });
    } else {
      return await deleteMembership(membership).unwrap();
    }
  };

  const handleAdd = (groupId: GroupId, userId: User["id"]) => {
    return createMembership({ group_id: groupId, user_id: userId }).unwrap();
  };

  if (error) {
    return <LoadingAndErrorWrapper error={error} noWrapper />;
  }

  const sectionProps = {
    currentUserId: currentUser.id,
    groups,
    membershipsByUser,
    isAdmin,
    external,
    showDeactivated: status === ACTIVE_STATUS.deactivated,
    page,
    pageSize,
    noResultsMessage,
    isConfirmModalOpen: Boolean(modalContent),
    onNextPage,
    onPreviousPage,
    onAdd: handleAdd,
    onRemove: handleRemove,
    onChange: handleChange,
  };

  return (
    <SkeletonSwap
      loading={isLoading}
      skeleton={
        <MeasuredSkeleton>
          <PeopleListSection
            {...sectionProps}
            users={SAMPLE_USERS}
            total={SAMPLE_USERS.length}
          />
        </MeasuredSkeleton>
      }
    >
      <PeopleListSection
        {...sectionProps}
        users={data?.data ?? defaultUsersValue}
        total={data?.total ?? 0}
      />
      {modalContent}
    </SkeletonSwap>
  );
};

type PeopleListSectionProps = {
  users: User[];
  total: number;
  currentUserId: User["id"];
  groups: GroupInfo[];
  membershipsByUser: Record<User["id"], Membership[]>;
  isAdmin: boolean;
  external: boolean;
  showDeactivated: boolean;
  page: number;
  pageSize: number;
  noResultsMessage: string;
  isConfirmModalOpen: boolean;
  onNextPage?: () => void;
  onPreviousPage: () => void;
  onAdd: (groupId: GroupId, userId: User["id"]) => void;
  onRemove: (groupId: GroupId, userId: User["id"]) => void;
  onChange: (
    groupId: GroupId,
    membershipData: Partial<Member>,
    userId: User["id"],
  ) => void;
};

function PeopleListSection({
  users,
  total,
  currentUserId,
  groups,
  membershipsByUser,
  isAdmin,
  external,
  showDeactivated,
  page,
  pageSize,
  noResultsMessage,
  isConfirmModalOpen,
  onNextPage,
  onPreviousPage,
  onAdd,
  onRemove,
  onChange,
}: PeopleListSectionProps) {
  const hasUsers = users.length > 0;

  return (
    <Box component="section">
      <table
        data-testid="admin-people-list-table"
        className={cx(AdminS.ContentTable, CS.borderBottom)}
      >
        <thead>
          <tr>
            <th>{t`Name`}</th>
            <th />
            <th>{t`Email`}</th>
            {showDeactivated ? (
              <Fragment>
                {external && <th>{t`Tenant`}</th>}
                <th>{t`Deactivated`}</th>
                <th />
              </Fragment>
            ) : (
              <Fragment>
                {external ? <th>{t`Tenant`}</th> : <th>{t`Groups`}</th>}
                <th>{t`Last Login`}</th>
                <th />
              </Fragment>
            )}
          </tr>
        </thead>
        <tbody>
          {users.map((user) => (
            <PeopleListRow
              key={user.id}
              user={user}
              showDeactivated={showDeactivated}
              groups={groups}
              userMemberships={membershipsByUser[user.id]}
              isCurrentUser={currentUserId === user.id}
              isAdmin={isAdmin}
              onAdd={(groupId: GroupId) => onAdd(groupId, user.id)}
              onRemove={(groupId: GroupId) => onRemove(groupId, user.id)}
              onChange={(groupId: GroupId, membershipData: Partial<Member>) =>
                onChange(groupId, membershipData, user.id)
              }
              isConfirmModalOpen={isConfirmModalOpen}
            />
          ))}
        </tbody>
      </table>

      {hasUsers && (
        <Flex
          align="center"
          justify="space-between"
          p="lg"
          data-testid="people-list-footer"
        >
          <Box fw={700}>
            {ngettext(
              msgid`${total} person found`,
              `${total} people found`,
              total,
            )}
          </Box>
          <PaginationControls
            page={page}
            pageSize={pageSize}
            total={total}
            itemsLength={users.length}
            onNextPage={onNextPage}
            onPreviousPage={onPreviousPage}
          />
        </Flex>
      )}

      {!hasUsers && (
        <Flex
          align="center"
          justify="center"
          direction="column"
          px="xxl"
          pt="xxl"
          ta="center"
        >
          <Box my="xl">
            <Icon name="search" mb="sm" size={32} />
            <Text c="text-secondary" fz="lg" fw={700}>
              {noResultsMessage}
            </Text>
          </Box>
        </Flex>
      )}
    </Box>
  );
}
