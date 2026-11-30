import { useState } from "react";
import { t } from "ttag";

import {
  useGetGroupPermissionsGraphQuery,
  useListDatabasesQuery,
  useListGroupTableAccessPoliciesQuery,
} from "metabase/api";
import {
  Box,
  Button,
  Flex,
  Icon,
  Popover,
  Text,
  TextInput,
  UnstyledButton,
} from "metabase/ui";
import { useListImpersonationsQuery } from "metabase-enterprise/api";
import type { GroupId, GroupPermissions } from "metabase-types/api";

import {
  type GroupAttribute,
  getGroupAttributes,
  getUseDescription,
} from "../utils/group-attributes";

import S from "./AttributeBar.module.css";

interface AttributeBarProps {
  groupId: GroupId;
  values: Record<string, string>;
  /** Called with an empty `value` for "No value" */
  onApply: (name: string, value: string) => void;
}

/** The user attributes a group's rules read, each with the value the preview uses. */
export function AttributeBar({ groupId, values, onApply }: AttributeBarProps) {
  const { data: policies = [] } = useListGroupTableAccessPoliciesQuery({
    group_id: groupId,
  });
  const { data: impersonations = [] } = useListImpersonationsQuery();
  const { data: databases } = useListDatabasesQuery({ include: "tables" });
  const { data: graph } = useGetGroupPermissionsGraphQuery(groupId);

  const attributes = getGroupAttributes({
    groupId,
    policies,
    impersonations,
    databases: databases?.data ?? [],
    viewableDatabaseIds: getViewableDatabaseIds(graph?.groups[groupId]),
  });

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

function getViewableDatabaseIds(permissions: GroupPermissions = {}) {
  return new Set(
    Object.entries(permissions)
      .filter(([, database]) => {
        const viewData = database["view-data"];
        return viewData != null && viewData !== "blocked";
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
          onClick={toggle}
        >
          <Text component="span" fw="bold" c="text-primary">
            {attribute.name}
          </Text>{" "}
          <Text
            component="span"
            ml="xxs"
            c={value ? "text-primary" : "text-secondary"}
          >
            {value ?? t`No value`}
          </Text>
          <Icon
            name="chevrondown"
            size={12}
            ml="sm"
            c="text-secondary"
            aria-hidden
          />
        </UnstyledButton>
      </Popover.Target>
      <Popover.Dropdown p="md" w="20rem">
        <TextInput
          data-autofocus
          label={attribute.name}
          description={attribute.uses.map((use) => (
            <Box component="span" display="block" key={use.kind}>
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
        <Flex justify="flex-end" mt="md">
          <Button variant="filled" onClick={apply}>{t`Apply`}</Button>
        </Flex>
      </Popover.Dropdown>
    </Popover>
  );
}
