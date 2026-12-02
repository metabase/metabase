import { type KeyboardEvent, useEffect, useRef, useState } from "react";
import { t } from "ttag";

import { entityIdApi } from "metabase/api/entity-id";
import {
  NOT_FOUND_ITEM,
  getItemFromLink,
} from "metabase/embedding/permission-preview/item";
import { useDispatch } from "metabase/redux";
import { Icon, Loader, Menu, TextInput } from "metabase/ui";
import {
  type BaseEntityId,
  isBaseEntityID,
} from "metabase-types/api/entity-id";

const NUMERIC_ID_PATTERN = /^\d+$/;

const ITEM_TYPES = [
  { type: "question", entityType: "card", getLabel: () => t`Question` },
  { type: "dashboard", entityType: "dashboard", getLabel: () => t`Dashboard` },
  {
    type: "collection",
    entityType: "collection",
    getLabel: () => t`Collection`,
  },
] as const;

interface AddressBoxProps {
  /** The path of what the frame shows, such as `/question/12`. */
  linkText: string;
  /** Changes each time the frame loads, even at the same path. */
  frameKey: string | null;
  /** Called with the item to open (`dashboard/12`) and the box's text for it. */
  onOpen: (item: string, linkText: string) => void;
}

/**
 * Shows the path of what the frame shows, and opens what is typed in it: a
 * Metabase link or path, an entity ID, or a numeric ID, for which it asks which
 * item has it. It shows no errors: the frame says when there is nothing to show.
 */
export function AddressBox({ linkText, frameKey, onOpen }: AddressBoxProps) {
  const dispatch = useDispatch();
  const [draft, setDraft] = useState(linkText);
  const [numericId, setNumericId] = useState<string | null>(null);
  const [isResolving, setIsResolving] = useState(false);
  const latestLookup = useRef(0);

  useEffect(() => {
    cancelLookup();
    setDraft(linkText);
  }, [linkText, frameKey]);

  /** Drops a lookup still in flight: what the box or the frame shows is newer. */
  function cancelLookup() {
    latestLookup.current += 1;
    setIsResolving(false);
  }

  function handleKeyDown(event: KeyboardEvent<HTMLInputElement>) {
    if (event.key !== "Enter") {
      return;
    }
    const text = draft.trim();

    if (NUMERIC_ID_PATTERN.test(text)) {
      setNumericId(text);
    } else if (isBaseEntityID(text)) {
      openEntityId(text);
    } else {
      onOpen(getItemFromLink(text), text);
    }
  }

  async function openEntityId(entityId: BaseEntityId) {
    cancelLookup();
    const lookup = latestLookup.current;
    setIsResolving(true);
    // One request per kind: the answer is keyed by entity ID, so one request
    // for every kind would let a kind with no match replace the one with it.
    const matches = await Promise.all(
      ITEM_TYPES.map(async ({ type, entityType }) => {
        const { data } = await dispatch(
          entityIdApi.endpoints.translateEntityId.initiate(
            { [entityType]: [entityId] },
            // a failed request is cached as an empty answer, so Enter asks again
            { subscribe: false, forceRefetch: true },
          ),
        );
        const answer = data?.[entityId];
        return answer?.status === "ok" ? `${type}/${answer.id}` : null;
      }),
    );
    if (lookup !== latestLookup.current) {
      return;
    }
    setIsResolving(false);

    const item = matches.find((match) => match != null);

    if (item) {
      onOpen(item, `/${item}`);
    } else {
      onOpen(NOT_FOUND_ITEM, entityId);
    }
  }

  return (
    <Menu
      opened={numericId != null}
      position="bottom-end"
      onClose={() => setNumericId(null)}
    >
      <Menu.Target>
        <TextInput
          flex="1 1 auto"
          miw="12rem"
          styles={{ input: { fontSize: "var(--mantine-font-size-xs)" } }}
          aria-label={t`Address`}
          placeholder={t`Paste a link, entity ID, or ID`}
          leftSection={<Icon name="link" />}
          rightSection={
            isResolving ? (
              <Loader size="xs" />
            ) : (
              <Icon name="enter_or_return" c="text-secondary" />
            )
          }
          value={draft}
          onChange={(event) => {
            cancelLookup();
            setDraft(event.currentTarget.value);
          }}
          onKeyDown={handleKeyDown}
        />
      </Menu.Target>
      <Menu.Dropdown>
        <Menu.Label>{t`Which item has ID ${numericId}?`}</Menu.Label>
        {ITEM_TYPES.map(({ type, getLabel }) => (
          <Menu.Item
            key={type}
            onClick={() => {
              onOpen(`${type}/${numericId}`, `/${type}/${numericId}`);
              setNumericId(null);
            }}
          >
            {getLabel()}
          </Menu.Item>
        ))}
      </Menu.Dropdown>
    </Menu>
  );
}
