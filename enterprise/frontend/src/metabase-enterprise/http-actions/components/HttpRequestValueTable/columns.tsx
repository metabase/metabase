import { msgid, ngettext, t } from "ttag";

import {
  Button,
  Ellipsified,
  FixedSizeIcon,
  Flex,
  Group,
  Menu,
  Stack,
  Text,
  type TreeTableColumnDef,
} from "metabase/ui";

import { HttpListRowMenu } from "../HttpListTable";

import { HttpRequestValueStatusBadge } from "./HttpRequestValueStatusBadge";
import {
  type HttpRequestValueKind,
  type HttpRequestValueRow,
  getHttpRequestValueCopy,
} from "./utils";

const ACTIONS_COLUMN_WIDTH = 120;

export type HttpRequestValueModalState<Stored> =
  | { type: "create"; name: string }
  | { type: "edit"; stored: Stored }
  | { type: "delete"; stored: Stored };

export function getNameColumn<Stored>(
  kind: HttpRequestValueKind,
): TreeTableColumnDef<HttpRequestValueRow<Stored>> {
  return {
    id: "name",
    accessorKey: "name",
    header: t`Name`,
    minWidth: 200,
    cell: ({ row }) => {
      const { name, caseClashName } = row.original;
      return (
        <Stack gap="xs" py="sm" miw={0}>
          <Ellipsified>{name}</Ellipsified>
          {kind === "env" && (
            <Text size="sm" c="text-secondary">
              {t`Use it as {{env.${name}}}`}
            </Text>
          )}
          {caseClashName !== undefined && (
            <Group gap="xs" wrap="nowrap">
              <FixedSizeIcon name="warning" c="feedback-warning" />
              <Text size="sm" c="text-secondary">
                {getHttpRequestValueCopy(kind).getCaseClashMessage(
                  name,
                  caseClashName,
                )}
              </Text>
            </Group>
          )}
        </Stack>
      );
    },
  };
}

/** Whether each value is set. */
export function getStatusColumn<Stored>(): TreeTableColumnDef<
  HttpRequestValueRow<Stored>
> {
  return {
    id: "status",
    header: t`Status`,
    minWidth: 100,
    cell: ({ row }) => (
      <HttpRequestValueStatusBadge isSet={row.original.stored !== undefined} />
    ),
  };
}

export function getUsedByColumn<Stored>(): TreeTableColumnDef<
  HttpRequestValueRow<Stored>
> {
  return {
    id: "used-by",
    accessorFn: (row) => row.usedBy.length,
    header: t`Used by`,
    minWidth: 100,
    cell: ({ row }) => {
      const count = row.original.usedBy.length;
      return ngettext(msgid`${count} action`, `${count} actions`, count);
    },
  };
}

export function getActionsColumn<Stored>(
  onOpenModal: (modal: HttpRequestValueModalState<Stored>) => void,
): TreeTableColumnDef<HttpRequestValueRow<Stored>> {
  return {
    id: "actions",
    header: "",
    width: ACTIONS_COLUMN_WIDTH,
    cell: ({ row }) => (
      <Flex justify="flex-end" w="100%">
        <RowActions row={row.original} onOpenModal={onOpenModal} />
      </Flex>
    ),
  };
}

type RowActionsProps<Stored> = {
  row: HttpRequestValueRow<Stored>;
  onOpenModal: (modal: HttpRequestValueModalState<Stored>) => void;
};

function RowActions<Stored>({
  row: { name, stored, caseClashName },
  onOpenModal,
}: RowActionsProps<Stored>) {
  if (stored !== undefined) {
    return (
      <HttpListRowMenu name={name}>
        <Menu.Item
          leftSection={<FixedSizeIcon name="pencil" />}
          onClick={() => onOpenModal({ type: "edit", stored })}
        >
          {t`Edit`}
        </Menu.Item>
        <Menu.Item
          leftSection={<FixedSizeIcon name="trash" />}
          onClick={() => onOpenModal({ type: "delete", stored })}
        >
          {t`Delete`}
        </Menu.Item>
      </HttpListRowMenu>
    );
  }
  // names are unique ignoring case, so one that clashes with a stored name can't be created
  return caseClashName === undefined ? (
    <Button
      size="compact-sm"
      onClick={() => onOpenModal({ type: "create", name })}
    >
      {t`Set value`}
    </Button>
  ) : null;
}
