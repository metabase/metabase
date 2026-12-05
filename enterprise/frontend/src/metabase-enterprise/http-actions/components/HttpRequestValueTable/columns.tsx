import { useId } from "react";
import { msgid, ngettext, t } from "ttag";

import { Link } from "metabase/common/components/Link";
import {
  Button,
  Ellipsified,
  FixedSizeIcon,
  Flex,
  Group,
  HoverCard,
  Menu,
  Stack,
  Text,
  type TreeTableColumnDef,
} from "metabase/ui";
import * as Urls from "metabase/urls";
import type { HttpRequestUsage } from "metabase-types/api";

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

/** Whether each value is set, or `getDefaultLabel` of its name while a default applies to it. */
export function getStatusColumn<Stored>(
  getDefaultLabel: (name: string) => string | undefined = () => undefined,
): TreeTableColumnDef<HttpRequestValueRow<Stored>> {
  return {
    id: "status",
    header: t`Status`,
    minWidth: 100,
    cell: ({ row }) => (
      <HttpRequestValueStatusBadge
        isSet={row.original.stored !== undefined}
        defaultLabel={getDefaultLabel(row.original.name)}
      />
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
    cell: ({ row }) => <UsedByActions usedBy={row.original.usedBy} />,
  };
}

function UsedByActions({ usedBy }: { usedBy: HttpRequestUsage[] }) {
  const titleId = useId();
  const count = usedBy.length;
  const label = ngettext(msgid`${count} action`, `${count} actions`, count);

  if (count === 0) {
    return label;
  }

  return (
    <HoverCard position="bottom-start">
      <HoverCard.Target>
        <Text component="span" td="underline">
          {label}
        </Text>
      </HoverCard.Target>
      <HoverCard.Dropdown>
        <Stack gap="sm" p="md">
          <Text id={titleId} fw="bold">
            {t`Used by`}
          </Text>
          <Stack component="ul" gap="sm" aria-labelledby={titleId}>
            {usedBy.map((action) => (
              <li key={action.id}>
                <Link to={Urls.dataStudioHttpAction(action.id)} variant="brand">
                  {action.name}
                </Link>
              </li>
            ))}
          </Stack>
        </Stack>
      </HoverCard.Dropdown>
    </HoverCard>
  );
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
