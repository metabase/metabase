import { useId } from "react";
import { msgid, ngettext, t } from "ttag";

import { Link } from "metabase/common/components/Link";
import {
  Button,
  Ellipsified,
  FixedSizeIcon,
  Group,
  HoverCard,
  Menu,
  Stack,
  Text,
  type TreeTableColumnDef,
} from "metabase/ui";
import * as Urls from "metabase/urls";
import type { HttpRequestUsage } from "metabase-types/api";

import { getRowMenuColumn } from "../HttpListTable";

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
  return getRowMenuColumn(
    ({ stored }) =>
      stored === undefined ? undefined : (
        <>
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
        </>
      ),
    {
      width: ACTIONS_COLUMN_WIDTH,
      // names are unique ignoring case, so one that clashes with a stored name can't be created
      renderWithoutMenu: ({ name, caseClashName }) =>
        caseClashName === undefined ? (
          <Button
            size="compact-sm"
            ml="auto"
            onClick={() => onOpenModal({ type: "create", name })}
          >
            {t`Set value`}
          </Button>
        ) : null,
    },
  );
}
