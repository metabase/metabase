import { useId } from "react";
import { match } from "ts-pattern";
import { msgid, ngettext, t } from "ttag";

import { Link } from "metabase/common/components/Link";
import {
  Ellipsified,
  FixedSizeIcon,
  Group,
  HoverCard,
  Stack,
  Text,
  type TreeTableColumnDef,
} from "metabase/ui";
import * as Urls from "metabase/urls";
import type { HttpRequestUsage } from "metabase-types/api";

import { HttpRequestValueRowActions } from "./HttpRequestValueRowActions";
import type {
  HttpRequestValueKind,
  HttpRequestValueModal,
  HttpRequestValueRow,
} from "./types";

const ACTIONS_COLUMN_WIDTH = 120;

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
                {getCaseClashMessage(kind, name, caseClashName)}
              </Text>
            </Group>
          )}
        </Stack>
      );
    },
  };
}

function getCaseClashMessage(
  kind: HttpRequestValueKind,
  usedName: string,
  storedName: string,
) {
  return match(kind)
    .with(
      "secret",
      () =>
        t`A secret named ${storedName} is set, but names must match exactly, case included. Rename that secret to ${usedName}, or change the actions that use ${usedName} to use ${storedName}.`,
    )
    .with(
      "env",
      () =>
        t`A variable named ${storedName} is set, but names must match exactly, case included. Rename that variable to ${usedName}, or change the actions that use ${usedName} to use ${storedName}.`,
    )
    .exhaustive();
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

type UsedByActionsProps = {
  usedBy: HttpRequestUsage[];
};

function UsedByActions({ usedBy }: UsedByActionsProps) {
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

type GetActionsColumnOpts<Stored> = {
  onOpenModal: (modal: HttpRequestValueModal<Stored>) => void;
};

export function getActionsColumn<Stored>({
  onOpenModal,
}: GetActionsColumnOpts<Stored>): TreeTableColumnDef<
  HttpRequestValueRow<Stored>
> {
  return {
    id: "actions",
    header: "",
    width: ACTIONS_COLUMN_WIDTH,
    cell: ({ row }) => (
      <HttpRequestValueRowActions
        row={row.original}
        onOpenModal={onOpenModal}
      />
    ),
  };
}
