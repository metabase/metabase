import { useState } from "react";
import { c, t } from "ttag";

import {
  skipToken,
  useGetGroupPermissionsGraphQuery,
  useListDatabasesQuery,
  useListGroupTableAccessPoliciesQuery,
} from "metabase/api";
import { parseItem } from "metabase/embedding/permission-preview/item";
import {
  Box,
  Button,
  Ellipsified,
  Flex,
  Icon,
  Popover,
  Text,
  TextInput,
  UnstyledButton,
} from "metabase/ui";
import {
  useGetPermissionDebugQuery,
  useListImpersonationsQuery,
} from "metabase-enterprise/api";
import {
  DataPermissionValue,
  type GroupInfo,
  type GroupPermissions,
  type UserId,
} from "metabase-types/api";

import {
  type GroupAttribute,
  getGroupAttributes,
  getReadAttributeNames,
  getUseDescription,
} from "../utils/group-attributes";
import { useAllUsersGroup } from "../utils/use-all-users-group";

import S from "./AttributeBar.module.css";

interface AttributeBarProps {
  group: GroupInfo;
  /** The group's stand-in, `undefined` until its preview started */
  userId?: UserId;
  /** The item the frame shows, as `type/id` */
  item: string;
  values: Record<string, string>;
  /** Called with an empty `value` for "No value" */
  onApply: (name: string, value: string) => void;
}

/**
 * The user attributes read by the rules of the groups a group's stand-in is in,
 * each with the value the preview uses. With a question open, only the ones it
 * reads.
 */
export function AttributeBar({
  group,
  userId,
  item,
  values,
  onApply,
}: AttributeBarProps) {
  const magicGroup = useAllUsersGroup();
  // the endpoint lists every group's policies even when asked for one group
  const { data: policies = [] } = useListGroupTableAccessPoliciesQuery({
    group_id: group.id,
  });
  const { data: impersonations = [] } = useListImpersonationsQuery();
  const { data: databases } = useListDatabasesQuery();
  const { data: graph } = useGetGroupPermissionsGraphQuery(group.id);
  const { data: magicGraph } = useGetGroupPermissionsGraphQuery(
    magicGroup?.id ?? skipToken,
  );
  const itemAttributeNames = useItemAttributeNames(userId, item);

  const attributes = getGroupAttributes({
    groupIds: new Set([group.id, magicGroup?.id ?? group.id]),
    policies,
    impersonations,
    databases: databases?.data ?? [],
    viewableDatabaseIds: new Set([
      ...getViewableDatabaseIds(graph?.groups[group.id]),
      ...(magicGroup
        ? getViewableDatabaseIds(magicGraph?.groups[magicGroup.id])
        : []),
    ]),
  }).filter(({ name }) => itemAttributeNames?.has(name) ?? true);

  if (attributes.length === 0) {
    return null;
  }

  return (
    <Flex align="center" wrap="wrap" gap="sm">
      <Text c="text-secondary">{t`User attributes used by rules:`}</Text>
      {attributes.map((attribute) => (
        <AttributeChip
          key={attribute.name}
          attribute={attribute}
          value={values[attribute.name]}
          onApply={(value) => onApply(attribute.name, value)}
        />
      ))}
    </Flex>
  );
}

/** The attributes the open question or dashboard reads: `undefined` on other items, and until the check answers */
function useItemAttributeNames(userId: UserId | undefined, item: string) {
  const parsed = parseItem(item);
  const dataItem =
    parsed?.type === "question" || parsed?.type === "dashboard"
      ? parsed
      : undefined;
  const { currentData } = useGetPermissionDebugQuery(
    userId === undefined || !dataItem
      ? skipToken
      : {
          user_id: userId,
          model_id: dataItem.id,
          action_type:
            dataItem.type === "question" ? "card/query" : "dashboard/query",
        },
  );

  return currentData && getReadAttributeNames(currentData.reasons);
}

function getViewableDatabaseIds(permissions: GroupPermissions = {}) {
  return new Set(
    Object.entries(permissions)
      .filter(([, database]) => {
        const viewData = database["view-data"];
        return viewData != null && viewData !== DataPermissionValue.BLOCKED;
      })
      .map(([databaseId]) => Number(databaseId)),
  );
}

interface AttributeChipProps {
  attribute: GroupAttribute;
  value: string | undefined;
  onApply: (value: string) => void;
}

/** One attribute and its value, with a popover to pick another. */
function AttributeChip({ attribute, value, onApply }: AttributeChipProps) {
  const [isOpen, setIsOpen] = useState(false);
  const [draft, setDraft] = useState("");

  function toggle() {
    setDraft(value ?? "");
    setIsOpen((wasOpen) => !wasOpen);
  }

  function apply() {
    setIsOpen(false);
    onApply(draft.trim());
  }

  const nameAndValue = c("{0} is a user attribute's name, {1} is its value")
    .t`${attribute.name}: ${value ?? t`No value`}`;

  return (
    <Popover
      opened={isOpen}
      position="bottom-start"
      offset={4}
      onChange={setIsOpen}
    >
      <Popover.Target>
        <UnstyledButton
          className={S.chip}
          aria-expanded={isOpen}
          aria-haspopup="dialog"
          aria-label={nameAndValue}
          onClick={toggle}
        >
          <Ellipsified tooltip={nameAndValue}>
            <Text component="span" fw="bold" c="text-primary">
              {c("{0} is a user attribute's name, shown before its value")
                .t`${attribute.name}:`}
            </Text>
            <Text
              component="span"
              ml="xxs"
              c={value ? "text-primary" : "text-secondary"}
            >
              {value ?? t`No value`}
            </Text>
          </Ellipsified>
          <Icon
            className={S.chevron}
            name="chevrondown"
            size={12}
            ml="sm"
            c="text-secondary"
            aria-hidden
          />
        </UnstyledButton>
      </Popover.Target>
      <Popover.Dropdown p={0} w="20rem">
        <Box m="sm">
          <TextInput
            data-autofocus
            label={attribute.name}
            description={attribute.uses.map((use) => (
              <Box component="span" display="block" key={use}>
                {getUseDescription(use)}
              </Box>
            ))}
            placeholder={t`No value`}
            value={draft}
            onChange={(event) => setDraft(event.currentTarget.value)}
            onKeyDown={(event) => {
              if (event.key === "Enter") {
                apply();
              }
            }}
          />
        </Box>
        <Flex className={S.footer} justify="flex-end" p="sm">
          <Button variant="filled" onClick={apply}>{t`Apply`}</Button>
        </Flex>
      </Popover.Dropdown>
    </Popover>
  );
}
