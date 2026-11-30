import { type KeyboardEvent, useEffect, useState } from "react";
import { t } from "ttag";

import { getItemFromLink } from "metabase/embedding/permission-preview/item";
import { Icon, Menu, TextInput } from "metabase/ui";

const NUMERIC_ID_PATTERN = /^\d+$/;

const ITEM_TYPES = [
  { type: "question", getLabel: () => t`Question` },
  { type: "dashboard", getLabel: () => t`Dashboard` },
  { type: "collection", getLabel: () => t`Collection` },
];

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
 * Metabase link or path, or a numeric ID, for which it asks which item has it.
 * It shows no errors: the frame says when there is nothing to show.
 */
export function AddressBox({ linkText, frameKey, onOpen }: AddressBoxProps) {
  const [draft, setDraft] = useState(linkText);
  const [numericId, setNumericId] = useState<string | null>(null);

  useEffect(() => {
    setDraft(linkText);
  }, [linkText, frameKey]);

  function handleKeyDown(event: KeyboardEvent<HTMLInputElement>) {
    if (event.key !== "Enter") {
      return;
    }
    const text = draft.trim();

    if (NUMERIC_ID_PATTERN.test(text)) {
      setNumericId(text);
    } else {
      onOpen(getItemFromLink(text), text);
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
          placeholder={t`Paste a link or ID`}
          leftSection={<Icon name="link" />}
          rightSection={<Icon name="enter_or_return" c="text-secondary" />}
          value={draft}
          onChange={(event) => setDraft(event.currentTarget.value)}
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
