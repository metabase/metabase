import { t } from "ttag";

import { Button, FixedSizeIcon, Flex, Menu } from "metabase/ui";

import { HttpActionRowMenu } from "../HttpActionTable";

import type { HttpRequestValueModal, HttpRequestValueRow } from "./types";

type HttpRequestValueRowActionsProps<Stored> = {
  row: HttpRequestValueRow<Stored>;
  onOpenModal: (modal: HttpRequestValueModal<Stored>) => void;
};

export function HttpRequestValueRowActions<Stored>({
  row,
  onOpenModal,
}: HttpRequestValueRowActionsProps<Stored>) {
  const { name, stored, caseClashName } = row;

  if (stored === undefined) {
    // names are unique ignoring case, so one that clashes with a stored name can't be created
    return caseClashName === undefined ? (
      <Flex justify="flex-end" w="100%">
        <Button
          size="compact-sm"
          onClick={() => onOpenModal({ type: "create", name })}
        >
          {t`Set value`}
        </Button>
      </Flex>
    ) : null;
  }

  return (
    <Flex justify="flex-end" w="100%">
      <HttpActionRowMenu name={name}>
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
      </HttpActionRowMenu>
    </Flex>
  );
}
